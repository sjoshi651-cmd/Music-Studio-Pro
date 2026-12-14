"""Phase 3A: exact mounted models, Kotlin resampling/decoder, separate ORT CPU session.
Cross-port numerical parity, not a trained-model accuracy benchmark."""
import argparse,json,math,platform,subprocess,sys,tempfile,wave
from pathlib import Path
import numpy as np

def require(ok,message):
    if not ok:raise ValueError(message)
def l2(a,b):
    require(a.shape==b.shape and np.isfinite(a).all() and np.isfinite(b).all(),"Invalid tensor")
    a=a.astype(np.float64);b=b.astype(np.float64)
    return float(np.linalg.norm(a-b)/max(np.linalg.norm(b),1e-12))
def main():
    p=argparse.ArgumentParser()
    p.add_argument("app",type=Path);p.add_argument("jar",type=Path);p.add_argument("report",type=Path)
    a=p.parse_args()
    resource=a.app/"Contents/Resources";bundle=resource/"OfflineBundle"
    sys.path.insert(0,str(resource/"Engine"))
    import transcription as tr
    import onnxruntime as ort
    require(sys.platform=="darwin" and platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Native ARM64 runtime required")
    require(ort.__version__=="1.32.0" and np.__version__=="2.2.6","Pinned runtime required")
    require(Path(sys.executable).resolve().is_relative_to(bundle.resolve()),"Use bundled runtime")
    assets=tr.verify_assets(bundle/"VerifiedAssets/models",bundle/"original-release.apk")
    report={"scope":"Exact shipped models, Kotlin DSP and decoder reference with separate CPU ONNX sessions; synthetic audio only","status":"incomplete","models":{}}
    a.report.parent.mkdir(parents=True,exist_ok=True)
    def save():a.report.write_text(json.dumps(report,indent=2)+"\n")
    save()
    with tempfile.TemporaryDirectory(prefix="msp-phase3-") as td:
        root=Path(td)
        def kotlin(mode,data,*args):
            x=root/"input.f32";y=root/"reference.dat"
            np.asarray(data,dtype="<f4").tofile(x);y.unlink(missing_ok=True)
            subprocess.run(["java","-jar",str(a.jar.resolve()),mode,str(x),str(y),*map(str,args)],check=True,timeout=120)
            return y
        rate=44100;count=rate*4+123;t=np.arange(count,dtype=np.float64)/rate
        envelope=np.minimum(1,np.maximum(0,(t-.2)*20))*np.minimum(1,np.maximum(0,(3.7-t)*20))
        left=.14*np.sin(2*np.pi*440*t)+.035*np.sin(2*np.pi*880*t)
        right=.12*np.sin(2*np.pi*440*t)+.025*np.sin(2*np.pi*659.255*t)
        pcm=np.rint(np.stack((left*envelope,right*envelope),axis=1)*32768).astype("<i2")
        audio=root/"tone.wav"
        with wave.open(str(audio),"wb") as f:
            f.setparams((2,2,rate,count,"NONE","not compressed"));f.writeframes(pcm.tobytes())
        mono=(pcm.astype(np.float64).mean(axis=1)/32768).astype(np.float32)
        reference={}
        for target in (22050,32000,16000):
            ref=np.fromfile(kotlin("resample",mono,rate,target),dtype="<f4")
            got=np.concatenate(list(tr.resampled_blocks(audio,target)))
            error=l2(got,ref)
            require(len(ref)==(count*target+rate-1)//rate and error<=1e-6,"Kotlin resampling mismatch")
            reference[target]=ref
            report.setdefault("resample_relative_l2",{})[str(target)]=error
        save()
        # Capture the exact shipped worker session inputs/outputs without altering inference.
        original=tr.session;captures={}
        class Observed:
            def __init__(self,model):
                self.s=original(model);self.rows=captures.setdefault(Path(model).name,[])
            def __getattr__(self,n):return getattr(self.s,n)
            def run(self,names,feeds):
                out=self.s.run(names,feeds)
                self.rows.append((list(names),next(iter(feeds.values())).copy(),[x.copy() for x in out]))
                return out
        tr.session=Observed
        try:
            notes=tr.transcribe(audio,assets["nmp.onnx"])
            hits,summary=tr.identify(audio,assets)
        finally:tr.session=original
        # Reference window construction is independent of the production streaming implementation.
        def pitch_windows(samples):
            padded=np.pad(samples,(3840,0));start=0;frame=0
            while frame*256<len(samples):
                x=np.zeros(43844,np.float32);n=min(len(padded)-start,len(x))
                if n>0:x[:n]=padded[start:start+n]
                valid=min(142,math.ceil(len(samples)/256)-frame)
                yield x.reshape(1,43844,1),valid
                frame+=valid;start+=142*256
        ref_windows=list(pitch_windows(reference[22050]))
        actual=captures["nmp.onnx"]
        require(len(actual)==len(ref_windows),"Basic Pitch window count mismatch")
        ref_session=original(assets["nmp.onnx"]);inp=ref_session.get_inputs()[0].name
        rows=[];worst=0.;input_error=0.
        for (names,actual_input,actual_out),(ref_input,valid) in zip(actual,ref_windows):
            input_error=max(input_error,l2(actual_input,ref_input))
            c,n,o=ref_session.run(names,{inp:ref_input})
            for x,y in zip(actual_out,(c,n,o)):worst=max(worst,l2(x,y))
            rows.append(np.concatenate((n[0,15:15+valid],o[0,15:15+valid],c[0,15:15+valid]),axis=1))
        require(input_error<=1e-6 and worst<=.001,"Basic Pitch probability parity rejected")
        data=kotlin("decode",np.concatenate(rows),len(reference[22050])/22050).read_text()
        ref_notes=[]
        for line in data.splitlines():
            parts=line.split("\t");require(len(parts)==5,"Invalid Kotlin note")
            ref_notes.append((float(parts[0]),float(parts[1]),int(parts[2]),int(parts[3]),tuple(map(int,parts[4].split(","))) if parts[4] else ()))
        require(len(notes)==len(ref_notes) and len(notes)>0,"Note count mismatch")
        for n,b in zip(notes,ref_notes):
            require(abs(n.start-b[0])<1e-7 and abs(n.end-b[1])<1e-7 and n.pitch==b[2] and n.velocity==b[3] and n.bends==b[4],"Kotlin note decoding mismatch")
        require(any(n.pitch==69 and n.end-n.start>.2 for n in notes),"Expected A4 note")
        midi=root/"tone.mid";tr.write_midi(notes,midi,90,"C major")
        raw=midi.read_bytes()
        require(raw[:14]==b"MThd\x00\x00\x00\x06\x00\x00\x00\x01\x03\xc0" and int.from_bytes(raw[18:22],"big")==len(raw)-22 and raw[-4:]==b"\x00\xff\x2f\x00","Invalid SMF")
        report["models"]["Basic Pitch"]={"status":"passed","windows":len(actual),"probability_relative_l2":worst,"input_relative_l2":input_error,"notes":len(notes),"kotlin_note_parity":True,"midi_bytes":len(raw)}
        print("PHASE3 Basic Pitch",report["models"]["Basic Pitch"],flush=True);save()
        del ref_session
        for name,label_file,target,size,classes in tr.SPECS:
            samples=reference[target];windows=[]
            for i in range(0,len(samples),size):
                x=np.zeros(size,np.float32);part=samples[i:i+size];x[:len(part)]=part;windows.append(x[None])
            actual=captures[name];require(len(actual)==len(windows),"Classifier window count mismatch")
            session=original(assets[name]);inp=session.get_inputs()[0].name
            maxima=np.zeros(classes,np.float32);worst=0.;input_error=0.
            for (names,x,out),y in zip(actual,windows):
                input_error=max(input_error,l2(x,y))
                scores=session.run(["probs"],{inp:y})[0]
                require(np.isfinite(scores).all() and scores.shape[-1]==classes,"Invalid reference scores")
                worst=max(worst,l2(out[0],scores))
                np.maximum(maxima,scores.max(axis=0),out=maxima)
            labels=assets[label_file].read_text().splitlines()
            selected=sorted((i for i in range(classes) if tr.WORDS.search(labels[i]) and maxima[i]>=.15),key=lambda i:-float(maxima[i]))[:15]
            got=[h for h in hits if h["model"]==name]
            require(input_error<=1e-6 and worst<=.001 and len(labels)==classes,"Classifier parity rejected")
            require(abs(summary[name]["max_score"]-float(maxima.max()))<=.001,"Classifier maximum mismatch")
            require([h["label"] for h in got]==[labels[i] for i in selected] and all(abs(h["score"]-float(maxima[i]))<=.001 for h,i in zip(got,selected)),"Classifier hit mismatch")
            report["models"][name]={"status":"passed","classes":classes,"windows":len(windows),"probability_relative_l2":worst,"input_relative_l2":input_error,"hit_count":len(got)}
            print("PHASE3",name,report["models"][name],flush=True);save()
            del session
        require(len(report["models"])==3,"Incomplete model coverage")
        report["status"]="passed";save()
if __name__=="__main__":main()
