"""Offline native ARM64 ONNX CPU worker, development-only until parity passes."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import time
import wave
from dataclasses import dataclass
import numpy as np
from runtime_profile import Profile,configure,providers

SW_STEMS = ("bass", "drums", "other", "vocals", "guitar", "piano")
SW_MANIFEST_SHA = "6b3c86d38ea02d571b5ee60f5d28d2cb026858b4242e70be200dc70bb01b2561"
CHECKPOINT_SHA = "24e7d35ee9c64415673d3fd33e06a67cac2c103c5df6267ba1576459c775916e"

def require(ok, msg):
    if not ok:
        raise ValueError(msg)

def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()

@dataclass(frozen=True)
class Spec:
    samples: int
    hop: int = 512
    n: int = 2048
    normalized: bool = False
    zero_dc: bool = True

    def __post_init__(self):
        require(self.n == 2048 and 0 < self.hop <= self.n and self.samples > self.n//2, "Invalid STFT")

    @property
    def frames(self):
        return 1 + self.samples//self.hop

    @property
    def shape(self):
        return (1, self.frames, (self.n//2+1)*4)

class Spectral:
    def __init__(self, spec, batch_frames=0):
        require(isinstance(batch_frames,int) and batch_frames>=0,"Invalid FFT batch size")
        self.s = spec
        self.batch_frames = batch_frames
        self.window = 0.5 - 0.5*np.cos(2*np.pi*np.arange(spec.n)/spec.n)
        self.norm = np.zeros(spec.samples+spec.n, dtype=np.float64)
        for t in range(spec.frames):
            self.norm[t*spec.hop:t*spec.hop+spec.n] += self.window**2
        self.norm = self.norm[spec.n//2:spec.n//2+spec.samples]
        require(np.all(self.norm > 1e-11), "Invalid overlap normalization")

    def encode(self, audio):
        s = self.s
        require(audio.shape == (2,s.samples) and np.isfinite(audio).all(), "Bad PCM window")
        padded = np.pad(audio, ((0,0),(s.n//2,s.n//2)), mode="reflect")
        frames = np.lib.stride_tricks.sliding_window_view(padded,s.n,axis=1)[:,::s.hop,:]
        if self.batch_frames:
            out=np.empty(s.shape,dtype=np.float32)
            layout=out.reshape(s.frames,s.n//2+1,2,2)
            for start in range(0,s.frames,self.batch_frames):
                end=min(start+self.batch_frames,s.frames)
                z=np.fft.rfft(frames[:,start:end,:]*self.window,axis=-1,norm="ortho" if s.normalized else "backward").transpose(1,2,0)
                layout[start:end,...,0]=z.real
                layout[start:end,...,1]=z.imag
            return out
        fft = np.fft.rfft(frames*self.window, axis=-1, norm="ortho" if s.normalized else "backward")
        # frame, frequency, channel, real/imag: same as Android and PyTorch export.
        z = fft.transpose(1,2,0)
        out = np.stack((z.real,z.imag),axis=-1).reshape(s.shape)
        return np.ascontiguousarray(out,dtype=np.float32)

    def reconstruct(self, spectral, mask):
        s = self.s
        require(spectral.shape == mask.shape == s.shape and np.isfinite(mask).all(), "Invalid mask")
        if self.batch_frames:
            # Bound intermediate FFT allocations; preserve double precision and overlap order.
            a=spectral.reshape(s.frames,s.n//2+1,2,2)
            b=mask.reshape(a.shape)
            result=np.zeros((2,s.samples+s.n),dtype=np.float64)
            for start in range(0,s.frames,self.batch_frames):
                end=min(start+self.batch_frames,s.frames)
                aa=a[start:end].astype(np.float64)
                bb=b[start:end].astype(np.float64)
                z=(aa[...,0]+1j*aa[...,1])*(bb[...,0]+1j*bb[...,1])
                if s.zero_dc:z[:,0,:]=0
                frames=np.fft.irfft(z.transpose(2,0,1),n=s.n,axis=-1,norm="ortho" if s.normalized else "backward")
                for i,t in enumerate(range(start,end)):
                    result[:,t*s.hop:t*s.hop+s.n]+=frames[:,i,:]*self.window
            out=(result[:,s.n//2:s.n//2+s.samples]/self.norm).astype(np.float32)
            require(np.isfinite(out).all(),"Nonfinite waveform")
            return out
        a = spectral.reshape(s.frames,s.n//2+1,2,2).astype(np.float64)
        b = mask.reshape(a.shape).astype(np.float64)
        z = (a[...,0]+1j*a[...,1])*(b[...,0]+1j*b[...,1])
        if s.zero_dc:
            z[:,0,:] = 0
        frames = np.fft.irfft(z.transpose(2,0,1),n=s.n,axis=-1,norm="ortho" if s.normalized else "backward")
        result = np.zeros((2,s.samples+s.n),dtype=np.float64)
        for t in range(s.frames):
            result[:,t*s.hop:t*s.hop+s.n] += frames[:,t,:]*self.window
        result = (result[:,s.n//2:s.n//2+s.samples]/self.norm).astype(np.float32)
        require(np.isfinite(result).all(),"Nonfinite waveform")
        return result

def verify_sw(root):
    root = root.resolve()
    manifest = root/"manifest.json"
    require(sha(manifest)==SW_MANIFEST_SHA,"Unapproved SW manifest")
    m = json.loads(manifest.read_text())
    require(m["kind"]=="sw" and m["checkpoint_sha256"]==CHECKPOINT_SHA and m["android_verified"] is True,"Wrong SW model")
    require(m["sample_rate"]==44100 and m["channels"]==2 and m["audio_samples"]==176400,"Wrong audio spec")
    require(tuple(m["stems"])==SW_STEMS and m["outputs"]==[f"mask_{i}" for i in range(6)],"Wrong output mapping")
    st = m["stft"]
    require(st["n_fft"]==st["win_length"]==2048,"Wrong STFT window")
    spec = Spec(m["audio_samples"],st["hop_length"],st["n_fft"],st["normalized"],m["zero_dc"])
    require(tuple(m["input_shape"])==spec.shape,"Wrong input shape")
    require("sw-production.onnx" in m["files"],"Missing graph")
    for name, record in m["files"].items():
        require(re.fullmatch(r"[A-Za-z0-9_.-]+",name) and name not in (".",".."),"Unsafe graph member")
        path = (root/name).resolve()
        require(path.parent==root and path.is_file() and path.stat().st_size==record["bytes"] and sha(path)==record["sha256"],"Graph checksum mismatch: "+name)
    require(set(m["metrics"])==set(SW_STEMS) and all(0<=x[k]<=.001 for x in m["metrics"].values() for k in ("mask_relative_l2","waveform_relative_l2")),"Invalid original parity evidence")
    return root/"sw-production.onnx",spec

class Engine:
    def __init__(self, root, threads=4, profile=None):
        graph,spec = verify_sw(root)
        self.stems = SW_STEMS
        self._open(graph,spec,[f"mask_{i}" for i in range(6)],threads,profile)

    def _open(self, graph, spec, names, threads, profile=None):
        import onnxruntime as ort
        self.names = names
        p = profile or Profile("baseline",max(1,min(threads,os.cpu_count() or 1)))
        self.dsp = Spectral(spec,p.fft_batch_frames)
        self.profile = p
        self.session = ort.InferenceSession(str(graph),sess_options=configure(ort,p),providers=providers(ort,p))
        require(p.provider in self.session.get_providers(),"Requested provider did not initialize")
        if p.provider!="CPUExecutionProvider":
            # A failed accelerator inference must be reported, not silently retried by Python ORT.
            # CPU partitions inside a successful Core ML graph remain permitted.
            self.session.disable_fallback()
        ins,outs = self.session.get_inputs(),self.session.get_outputs()
        require(len(ins)==1 and ins[0].name=="spectral" and tuple(ins[0].shape)==spec.shape and ins[0].type=="tensor(float)","Invalid graph input")
        require({x.name for x in outs}==set(self.names) and all(tuple(x.shape)==spec.shape and x.type=="tensor(float)" for x in outs),"Invalid graph outputs")

    @property
    def samples(self):
        return self.dsp.s.samples

    def waveforms(self,audio):
        spectral=self.dsp.encode(audio)
        for mask in self.masks(spectral):
            yield self.dsp.reconstruct(spectral,mask)

    def masks(self, spectral):
        # Session is reused across every window of a job.
        out=self.session.run(self.names,{"spectral":spectral})
        require(all(x.shape==self.dsp.s.shape and np.isfinite(x).all() for x in out),"Invalid inference output")
        return out

def relative(actual,expected):
    require(actual.shape==expected.shape and np.isfinite(actual).all() and np.isfinite(expected).all(),"Invalid reference")
    a=actual.astype(np.float64)
    b=expected.astype(np.float64)
    return float(np.linalg.norm(a-b)/max(np.linalg.norm(b),1e-12))

def parity(engine, fixtures, stage=lambda name:None):
    def read(name,shape):
        return np.fromfile(fixtures/(name+".f32"),dtype="<f4").reshape(shape)
    stage("reference_input_and_stft")
    s=engine.dsp.s
    audio=read("input",(2,s.samples))
    spectral=engine.dsp.encode(audio)
    report={"spectral":relative(spectral,read("spectral",s.shape)),"stems":{}}
    require(report["spectral"]<=.001,"STFT parity failed")
    stage("first_inference")
    before=time.monotonic()
    masks=engine.masks(spectral)
    report["inference_seconds"]=time.monotonic()-before
    stage("reference_waveform_parity")
    for name,mask in zip(SW_STEMS,masks):
        wave_out=engine.dsp.reconstruct(spectral,mask)
        metrics={"mask_relative_l2":relative(mask,read(name+"-mask",s.shape)),
                 "waveform_relative_l2":relative(wave_out,read(name+"-waveform",(2,s.samples)))}
        report["stems"][name]=metrics
        print(name,json.dumps(metrics),flush=True)
        require(max(metrics.values())<=.001,name+" parity failed")
    return report

def separate(engine, source, output, cancelled=lambda:False, progress=lambda done,total,eta:None):
    # Input is canonical PCM16 stereo 44.1kHz; native audio conversion is a later UI step.
    samples=engine.samples
    stems=engine.stems
    require(bool(stems) and len(set(stems))==len(stems) and all(re.fullmatch(r"[a-z0-9_-]+",x) for x in stems),"Invalid stem names")
    overlap=samples//4
    stride=samples-overlap
    with wave.open(str(source),"rb") as src:
        require((src.getnchannels(),src.getsampwidth(),src.getframerate(),src.getcomptype())==(2,2,44100,"NONE"),"Input must be 44.1kHz stereo PCM16 WAV")
        total=src.getnframes()
        require(0<total<=(2**32-44)//4,"Invalid WAV frame count")
        require(not output.exists() and output.parent.is_dir(),"Choose a new output directory")
        require(shutil.disk_usage(output.parent).free>=len(stems)*(44+4*total)+16*1024*1024,"Insufficient disk space")
        output.mkdir()
        streams=[]
        try:
            for name in stems:
                dst=wave.open(str(output/(name+".wav")),"wb")
                streams.append(dst)
                dst.setparams((2,2,44100,total,"NONE","not compressed"))
            tail=np.zeros((len(stems),2,overlap),dtype=np.float32)
            ramp=(np.arange(overlap,dtype=np.float32)+1)/(overlap+1)
            inverse_ramp=1-ramp
            audio=np.zeros((2,samples),dtype=np.float32)
            start=0
            before=time.monotonic()
            while start<total:
                if cancelled(): raise InterruptedError("Cancelled")
                valid=min(samples,total-start)
                last=start+valid==total
                emit=valid if last else stride
                src.setpos(start)
                raw=src.readframes(valid)
                require(len(raw)==valid*4,"Truncated input")
                audio.fill(0)
                np.divide(np.frombuffer(raw,dtype="<i2").reshape(valid,2).T,32768.0,out=audio[:,:valid])
                count=0
                for k,wav in enumerate(engine.waveforms(audio)):
                    if cancelled(): raise InterruptedError("Cancelled")
                    require(k<len(stems) and wav.shape==(2,samples) and np.isfinite(wav).all(),"Invalid stem waveform")
                    count+=1
                    if start:
                        n=min(overlap,emit)
                        wav[:,:n]=tail[k,:,:n]*inverse_ramp[:n]+wav[:,:n]*ramp[:n]
                    pcm=np.floor(np.clip(wav[:,:emit],-1,1)*32767+.5).T.astype("<i2")
                    streams[k].writeframesraw(pcm.tobytes())
                    if not last: tail[k]=wav[:,stride:]
                require(count==len(stems),"Invalid stem count")
                done=start+emit
                progress(done,total,(time.monotonic()-before)*(total-done)/done)
                if last: break
                start+=stride
            for dst in streams: dst.close()
            for name in stems:
                with wave.open(str(output/(name+".wav")),"rb") as f:
                    require(f.getnframes()==total and len(f.readframes(1))==4,"Output alignment failure")
        except BaseException:
            for dst in streams:
                try: dst.close()
                except Exception: pass
            shutil.rmtree(output)
            raise

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--model-dir",required=True,type=Path)
    parser.add_argument("--threads",type=int,default=4)
    sub=parser.add_subparsers(dest="cmd",required=True)
    p=sub.add_parser("parity");p.add_argument("fixtures",type=Path);p.add_argument("report",type=Path)
    p=sub.add_parser("separate");p.add_argument("source",type=Path);p.add_argument("output",type=Path);p.add_argument("--cancel-file",type=Path)
    args=parser.parse_args()
    engine=Engine(args.model_dir,args.threads)
    if args.cmd=="parity":
        report=parity(engine,args.fixtures)
        args.report.write_text(json.dumps(report,indent=2))
    else:
        separate(engine,args.source,args.output,
                 cancelled=lambda:args.cancel_file is not None and args.cancel_file.exists(),
                 progress=lambda done,total,eta:print(json.dumps({"done":done,"total":total,"eta_seconds":eta}),flush=True))
if __name__=="__main__":
    main()
