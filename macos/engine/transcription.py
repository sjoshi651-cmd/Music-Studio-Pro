"""Phase 3A offline Basic Pitch and AudioSet classifiers, native ARM64 CPU."""
from dataclasses import dataclass
import json
from pathlib import Path
import math
import re
import struct
import tempfile
import wave
import zipfile
import numpy as np
from roformer import sha,require
from desktop_job import APK_SHA

RATE=22050
WINDOW=43844
HOP=256
ROWS=172
OVERLAP=30
STRIDE=(ROWS-OVERLAP)*HOP
MODELS=("nmp.onnx","panns-cnn14-3s.onnx","yamnet.onnx","panns-labels.txt","yamnet-labels.txt")
SPECS=(("panns-cnn14-3s.onnx","panns-labels.txt",32000,96000,527),("yamnet.onnx","yamnet-labels.txt",16000,15600,521))
WORDS=re.compile("instrument|guitar|piano|keyboard|organ|synthesizer|violin|fiddle|cello|bass|drum|cymbal|percussion|flute|saxophone|trumpet|trombone|clarinet|oboe|harp|accordion|banjo|mandolin|ukulele|harmonica|xylophone|marimba|tabla|sitar|gong|tambourine|castanet|didgeridoo|bagpipe",re.I)

def verify_assets(root,apk):
    require(sha(apk)==APK_SHA,"Wrong original APK")
    with zipfile.ZipFile(apk) as z:
        manifest=json.loads(z.read("assets/asset-sha256.json"))
    root=root.resolve()
    result={}
    for n in MODELS:
        p=(root/n).resolve()
        require(p.parent==root and sha(p)==manifest["models/"+n],"Invalid asset: "+n)
        result[n]=p
    return result

def resampled_blocks(path,target,cancelled=lambda:False):
    """Bounded random-access PCM16 reader; Android rational-clock 64-tap sinc."""
    with wave.open(str(path),"rb") as f:
        rate=f.getframerate();channels=f.getnchannels();count=f.getnframes()
        require(1000<=rate<=384000 and 0<count and channels in (1,2) and f.getsampwidth()==2 and f.getcomptype()=="NONE","Expected mono/stereo PCM16 WAV")
        total=(count*target+rate-1)//rate
        offsets=np.arange(-31,33,dtype=np.int64)
        cutoff=min(1.,target/rate)*.94
        for start in range(0,total,4096):
            if cancelled():raise InterruptedError("Cancelled")
            end=min(total,start+4096)
            numerator=np.arange(start,end,dtype=np.int64)*rate
            centers=numerator//target
            if rate==target:
                lo=start;hi=end
            else:
                lo=max(0,int(centers[0])-31);hi=min(count,int(centers[-1])+33)
            f.setpos(lo)
            data=f.readframes(hi-lo)
            require(len(data)==(hi-lo)*channels*2,"Truncated audio")
            mono=np.frombuffer(data,dtype="<i2").reshape(-1,channels).mean(axis=1)/32768.
            if rate==target:yield mono.astype(np.float32);continue
            indices=centers[:,None]+offsets
            distance=offsets[None,:]-(numerator%target)[:,None]/target
            weights=cutoff*np.sinc(cutoff*distance)*(.5+.5*np.cos(np.pi*distance/32))
            valid=(indices>=0)&(indices<count)
            value=np.where(valid,mono[np.clip(indices-lo,0,len(mono)-1)],0)
            yield np.clip((value*weights).sum(axis=1)/weights.sum(axis=1),-1,1).astype(np.float32)

@dataclass(frozen=True)
class Note:
    start:float
    end:float
    pitch:int
    velocity:int
    bends:tuple

class NoteDecoder:
    def __init__(self):
        self.active=[None]*88
        self.notes=[]
        self.last=-1
    def close(self,p,end):
        a=self.active[p]
        self.active[p]=None
        if a is None or end-a[0]<5:return
        start,peak,bends,_=a
        self.notes.append(Note(start*HOP/RATE,end*HOP/RATE,p+21,max(1,min(127,math.floor(peak*127+.5))),tuple(bends[:end-start])))
    def accept(self,frame,notes,onsets,contour):
        self.last=frame
        for p in range(88):
            a=self.active[p]
            if a is not None and onsets[p]>=.5 and frame-a[0]>=5 and a[3]>0:
                self.close(p,frame-a[3]);a=None
            if a is None and (onsets[p]>=.5 or notes[p]>=.5):
                a=[frame,float(notes[p]),[],0];self.active[p]=a
            if a is not None:
                a[1]=max(a[1],float(notes[p]))
                a[3]=a[3]+1 if notes[p]<.3 else 0
                center=p*3
                lo=max(0,center-3);hi=min(264,center+4)
                best=lo+int(np.argmax(contour[lo:hi]))
                a[2].append(int((best-center)*100/3) if contour[best]>=.3 else 0)
                if a[3]>=4:self.close(p,frame-a[3]+1)
    def finish(self,duration):
        for p in range(88):self.close(p,self.last+1)
        return sorted((Note(n.start,min(n.end,duration),n.pitch,n.velocity,n.bends) for n in self.notes if n.start<duration),key=lambda n:(n.start,n.pitch))

def session(model):
    import onnxruntime as ort
    require(ort.__version__=="1.32.0","Wrong ONNX Runtime version")
    options=ort.SessionOptions()
    options.intra_op_num_threads=2
    options.inter_op_num_threads=1
    options.enable_mem_pattern=False
    options.enable_cpu_mem_arena=False
    return ort.InferenceSession(str(model),sess_options=options,providers=["CPUExecutionProvider"])

def transcribe(path,model,cancelled=lambda:False,progress=lambda *a:None,checkpoint=None):
    sess=session(model)
    inputs=sess.get_inputs()
    require(len(inputs)==1 and inputs[0].type=="tensor(float)","Wrong Basic Pitch input")
    names=["StatefulPartitionedCall:0","StatefulPartitionedCall:1","StatefulPartitionedCall:2"]
    require(set(names)=={x.name for x in sess.get_outputs()},"Wrong Basic Pitch outputs")
    window=np.zeros(WINDOW,dtype=np.float32)
    used=OVERLAP*HOP//2
    samples=frame=window_index=0
    decoder=NoteDecoder()
    with wave.open(str(path),"rb") as f:total=(f.getnframes()*RATE+f.getframerate()-1)//f.getframerate()
    def infer(final):
        nonlocal frame,window_index
        if cancelled():raise InterruptedError("Cancelled")
        def compute():return sess.run(names,{inputs[0].name:window.reshape(1,WINDOW,1)})
        c,n,o=checkpoint.get(window_index,window,compute) if checkpoint is not None else compute()
        window_index+=1
        require(all(x.shape==(1,ROWS,width) and np.isfinite(x).all() for x,width in ((c,264),(n,88),(o,88))),"Bad Basic Pitch probabilities")
        for i in range(OVERLAP//2,ROWS-OVERLAP//2):
            if final and frame*HOP>=samples:break
            decoder.accept(frame,n[0,i],o[0,i],c[0,i]);frame+=1
        progress("Basic Pitch",samples,total)
    for block in resampled_blocks(path,RATE,cancelled):
        offset=0
        while offset<len(block):
            n=min(WINDOW-used,len(block)-offset)
            window[used:used+n]=block[offset:offset+n]
            offset+=n;used+=n;samples+=n
            if used==WINDOW:
                infer(False)
                window[:WINDOW-STRIDE]=window[STRIDE:].copy()
                used=WINDOW-STRIDE
    while frame*HOP<samples:
        window[used:]=0
        infer(True)
        window[:WINDOW-STRIDE]=window[STRIDE:].copy()
        used=WINDOW-STRIDE
    if cancelled():raise InterruptedError("Cancelled")
    return decoder.finish(samples/RATE)

def identify(path,assets,cancelled=lambda:False,progress=lambda *a:None):
    hits=[];summary={}
    for name,label_file,rate,size,classes in SPECS:
        labels=assets[label_file].read_text().splitlines()
        require(len(labels)==classes and all(x.strip() for x in labels),"Invalid label file")
        sess=session(assets[name])
        ins=sess.get_inputs()
        require(len(ins)==1 and ins[0].type=="tensor(float)" and "probs" in {x.name for x in sess.get_outputs()},"Wrong classifier signature")
        maxima=np.zeros(classes,dtype=np.float32)
        window=np.zeros(size,dtype=np.float32);used=processed=0
        with wave.open(str(path),"rb") as f:total=(f.getnframes()*rate+f.getframerate()-1)//f.getframerate()
        def infer():
            nonlocal used,processed
            if cancelled():raise InterruptedError("Cancelled")
            scores=sess.run(["probs"],{ins[0].name:window.reshape(1,size)})[0]
            require(scores.ndim==2 and scores.shape[1]==classes and len(scores)>0 and np.isfinite(scores).all() and np.all((scores>=0)&(scores<=1)),"Invalid classifier probabilities")
            np.maximum(maxima,scores.max(axis=0),out=maxima)
            processed+=used;used=0;progress(name,processed,total)
        for block in resampled_blocks(path,rate,cancelled):
            offset=0
            while offset<len(block):
                n=min(size-used,len(block)-offset)
                window[used:used+n]=block[offset:offset+n];offset+=n;used+=n
                if used==size:infer()
        if used:window[used:]=0;infer()
        summary[name]={"classes":classes,"max_score":float(maxima.max())}
        require(maxima.max()>0,"Classifier returned all zero scores")
        indices=sorted((i for i in range(classes) if WORDS.search(labels[i]) and maxima[i]>=.15),key=lambda i:-float(maxima[i]))[:15]
        hits.extend({"model":name,"label":labels[i],"score":float(maxima[i])} for i in indices)
        del sess
    return hits,summary

def vlq(value):
    require(0<=value<=0x0fffffff,"MIDI delta too large")
    out=[value&127];value>>=7
    while value:out.append((value&127)|128);value>>=7
    return bytes(reversed(out))

def write_midi(notes,output,bpm=120.,key=None):
    require(math.isfinite(bpm) and 20<=bpm<=300,"Invalid tempo")
    tempo=math.floor(60000000/bpm+.5)
    def tick(t):return math.floor(t*1000000*960/tempo+.5)
    events=[]
    def event(t,order,*data):events.append((t,order,bytes(x&255 for x in data)))
    event(0,0,255,81,3,tempo>>16,tempo>>8,tempo)
    match=re.fullmatch(r"([A-G][#b]?)\s+(major|minor)",key.strip(),re.I) if key else None
    if match:
        minor=match[2].lower()=="minor"
        names=("Ab Eb Bb F C G D A E B F# C# G# D# A#" if minor else "Cb Gb Db Ab Eb Bb F C G D A E B F# C#").split()
        def pc(s):return (dict(C=0,D=2,E=4,F=5,G=7,A=9,B=11)[s[0].upper()]+(1 if s[1:]=="#" else -1 if s[1:].lower()=="b" else 0))%12
        exact=next((i for i,n in enumerate(names) if n.lower()==match[1].lower()),None)
        i=exact if exact is not None else min((i for i,n in enumerate(names) if pc(n)==pc(match[1])),key=lambda i:abs(i-7))
        event(0,0,255,89,2,i-7,int(minor))
    channels=[c for c in range(16) if c!=9]
    ends=[0]*16
    for c in channels:
        for cc,v in ((101,0),(100,0),(6,2),(38,0),(101,127),(100,127)):event(0,0,0xb0+c,cc,v)
    for n in sorted(notes,key=lambda n:n.start):
        require(math.isfinite(n.start) and math.isfinite(n.end) and 0<=n.start<n.end and 0<=n.pitch<=127 and 1<=n.velocity<=127,"Invalid MIDI note")
        start=tick(n.start);end=max(start+1,tick(n.end))
        ch=next((c for c in channels if c!=0 and ends[c]<=start),0)
        ends[ch]=max(ends[ch],end)
        def bend(t,cents,order):
            value=max(0,min(16383,8192+int(max(-200,min(200,cents))*8192/200)))
            event(t,order,0xe0+ch,value&127,value>>7)
        if ch:
            bend(start,0,2);prev=0
            for i,cents in enumerate(n.bends):
                t=tick(n.start+i*HOP/RATE)
                if t>=end:break
                if cents!=prev:bend(t,cents,3);prev=cents
            bend(end,0,1)
        event(start,4,0x90+ch,n.pitch,n.velocity)
        event(end,0,0x80+ch,n.pitch,0)
    track=bytearray();last=0
    for t,order,data in sorted(events,key=lambda e:e[:2]):
        track.extend(vlq(t-last));track.extend(data);last=t
    track.extend(b"\x00\xff\x2f\x00")
    require(not output.exists(),"MIDI output already exists")
    with tempfile.NamedTemporaryFile(dir=output.parent,prefix="midi-",suffix=".part",delete=False) as f:
        temp=Path(f.name)
        try:
            f.write(b"MThd"+struct.pack(">IHHH",6,0,1,960)+b"MTrk"+struct.pack(">I",len(track))+track)
            f.flush()
            # Exclusive publication: do not overwrite existing project files.
            import os
            os.link(temp,output)
        finally:temp.unlink(missing_ok=True)
