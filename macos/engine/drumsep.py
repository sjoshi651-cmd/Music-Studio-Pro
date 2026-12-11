"""Native ARM64 CPU DrumSep worker; pinned hybrid model, four aligned drum stems."""
import json
from pathlib import Path
import sys
import tempfile
import time
from types import SimpleNamespace
import wave
import numpy as np
from roformer import require, sha, separate, relative

SHA="b05779ea756870f3fe359c63ac501dd12caf3b24d66237b1404bb4dd5b32839a"
BYTES=168050967
N=4096
H=1024
W=441000
F=431
B=2048
STEMS=("kick","snare","cymbals","toms")

def reflect(index,length):
    p=np.mod(index,2*(length-1))
    return np.where(p<length,p,2*(length-1)-p)

class DrumSpectral:
    def __init__(self):
        self.window=.5-.5*np.cos(2*np.pi*np.arange(N)/N)
        # Android hybrid convention: reflect first in the padded frame domain,
        # then reflect back into the original unpadded signal.
        indices=np.arange(F)[:,None]*H+np.arange(N)[None,:]
        self.indices=reflect(reflect(indices,F*H+3072)-1536,W)
        self.norm=np.zeros(W,dtype=np.float64)
        for t in range(-2,F+2):
            start=t*H-1536
            lo=max(0,start);hi=min(W,start+N)
            if hi>lo:self.norm[lo:hi]+=self.window[lo-start:hi-start]**2
        require(np.all(self.norm>0),"Invalid hybrid overlap normalization")

    def encode(self,mix):
        require(mix.shape==(2,W) and np.isfinite(mix).all(),"Invalid drum PCM")
        fft=np.fft.rfft(mix[:,self.indices]*self.window,axis=-1,norm="ortho")[...,:B]
        # channel-real/imag, bin, frame, Nyquist omitted.
        return np.ascontiguousarray(np.stack((fft.real,fft.imag),axis=1).reshape(4,F,B).transpose(0,2,1)[None],dtype=np.float32)

    def decode(self,freq):
        require(freq.shape==(4,B,F) and np.isfinite(freq).all(),"Invalid drum spectrum")
        z=freq[0::2].astype(np.float64)+1j*freq[1::2].astype(np.float64)
        frames=np.fft.irfft(np.pad(z,((0,0),(0,1),(0,0))).transpose(0,2,1),n=N,axis=-1,norm="ortho")
        sums=np.zeros((2,W),dtype=np.float64)
        for t in range(F):
            start=t*H-1536
            lo=max(0,start);hi=min(W,start+N)
            if hi>lo:sums[:,lo:hi]+=frames[:,t,lo-start:hi-start]*self.window[lo-start:hi-start]
        out=(sums/self.norm).astype(np.float32)
        require(np.isfinite(out).all(),"Nonfinite drum output")
        return out

class DrumEngine:
    stems=STEMS
    samples=W
    def __init__(self,model):
        import onnxruntime as ort
        require(model.stat().st_size==BYTES and sha(model)==SHA,"DrumSep checksum mismatch")
        options=ort.SessionOptions()
        # Preserve original memory-safe single-thread baseline.
        options.intra_op_num_threads=1
        options.inter_op_num_threads=1
        options.enable_mem_pattern=False
        options.enable_cpu_mem_arena=False
        self.session=ort.InferenceSession(str(model),sess_options=options,providers=["CPUExecutionProvider"])
        expected_in={"mix":(1,2,W),"mag":(1,4,B,F)}
        expected_out={"freq_out":(1,4,4,B,F),"time_out":(1,4,2,W)}
        for actual,expected in ((self.session.get_inputs(),expected_in),(self.session.get_outputs(),expected_out)):
            require({x.name:tuple(x.shape) for x in actual}==expected and all(x.type=="tensor(float)" for x in actual),"DrumSep graph signature mismatch")
        self.spectral=DrumSpectral()

    def waveforms(self,audio):
        mag=self.spectral.encode(audio)
        freq,temporal=self.session.run(["freq_out","time_out"],{"mix":audio[None],"mag":mag})
        require(freq.shape==(1,4,4,B,F) and temporal.shape==(1,4,2,W),"Invalid DrumSep output shape")
        for i in range(4):
            result=self.spectral.decode(freq[0,i])+temporal[0,i]
            require(np.isfinite(result).all(),"Nonfinite drum waveform")
            yield result

def smoke(model,report_path):
    dsp=DrumSpectral()
    t=np.arange(W)/44100
    audio=np.stack((.2*np.sin(2*np.pi*440*t),.2*np.sin(2*np.pi*330*t))).astype(np.float32)
    recovered=dsp.decode(dsp.encode(audio)[0])
    err=relative(recovered[:,4096:-4096],audio[:,4096:-4096])
    require(err<.001,"DrumSep interior spectral SNR below 60 dB")
    engine=DrumEngine(model)
    with tempfile.TemporaryDirectory() as tmp:
        root=Path(tmp)
        src=root/"drums.wav"
        count=W+4096
        n=np.arange(count,dtype=np.float64)
        v=(10000*np.sin(2*np.pi*80*n/44100)*np.exp(-(n%22050)/1800)).astype("<i2")
        with wave.open(str(src),"wb") as f:
            f.setparams((2,2,44100,count,"NONE","not compressed"))
            f.writeframes(np.stack((v,v),axis=1).tobytes())
        events=[]
        before=time.monotonic()
        separate(engine,src,root/"out",progress=lambda *args:events.append(args))
        duration=time.monotonic()-before
        require(len(events)==2 and events[-1][:2]==(count,count),"Expected two inference windows")
        nonzero=False
        for stem in STEMS:
            with wave.open(str(root/"out"/(stem+".wav")),"rb") as f:
                require(f.getnframes()==count,"Wrong drum stem length")
                data=f.readframes(count)
                require(len(data)==count*4,"Truncated drum stem")
                nonzero |= bool(np.any(np.frombuffer(data,dtype="<i2")))
        require(nonzero,"All drum stems silent")
        report={"spectral_interior_relative_l2":err,"windows":len(events),"frames":count,"stems":list(STEMS),"nonzero_output":nonzero,"elapsed_seconds":duration,"scope":"synthetic multiwindow inference, not independent model waveform parity"}
        report_path.write_text(json.dumps(report,indent=2))
        print(json.dumps(report),flush=True)

if __name__=="__main__":
    smoke(Path(sys.argv[1]),Path(sys.argv[2]))
