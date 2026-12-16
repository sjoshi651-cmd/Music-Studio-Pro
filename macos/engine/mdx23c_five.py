"""Full-context five-head MDX23C FP32 candidate, native-compatible NumPy/ORT.
CPU candidate qualified on Linux; native release gates remain mandatory.
"""
from pathlib import Path
from contextlib import ExitStack
import math, shutil, time, wave
import numpy as np
from roformer import require, sha
N,H,W,F,B=2048,512,523776,1024,1024
STEP=W//4
BORDER=W-STEP
FADE=W//10
STEMS=("kick","snare","toms","hh","cymbals")
MODEL_SHA="05b3c473f5d2fcf25da1ab871b6edf1443bd02fe845bb0dcd543860b66810034"
MODEL_BYTES=437696663
WINDOW=.5-.5*np.cos(2*np.pi*np.arange(N)/N)
def check(cancelled):
    if cancelled():raise InterruptedError("Cancelled")
def reflect(i,length):
    require(length>1,"Reflection requires two samples")
    p=np.mod(i,2*(length-1))
    return np.where(p<length,p,2*(length-1)-p)
def encode(audio,cancelled=lambda:False):
    require(audio.shape==(2,W) and np.isfinite(audio).all(),"Invalid MDX input")
    out=np.empty((1,4,B,F),np.float32)
    for start in range(0,F,32):
        check(cancelled)
        end=min(F,start+32)
        ix=reflect(np.arange(start,end)[:,None]*H+np.arange(N)[None,:]-N//2,W)
        z=np.fft.rfft(audio[:,ix]*WINDOW,axis=-1)[...,:B]
        out[0,0::2,:,start:end]=z.real.transpose(0,2,1)
        out[0,1::2,:,start:end]=z.imag.transpose(0,2,1)
    return out
def decode(freq,cancelled=lambda:False):
    require(freq.shape==(4,B,F) and np.isfinite(freq).all(),"Invalid MDX spectrum")
    result=np.zeros((2,W),np.float64);norm=np.zeros(W,np.float64)
    for start in range(0,F,32):
        check(cancelled)
        end=min(F,start+32)
        z=freq[0::2,:,start:end].astype(np.float64)+1j*freq[1::2,:,start:end].astype(np.float64)
        frames=np.fft.irfft(np.pad(z,((0,0),(0,1),(0,0))).transpose(0,2,1),n=N,axis=-1)
        for i,t in enumerate(range(start,end)):
            p=t*H-N//2;lo=max(0,p);hi=min(W,p+N)
            if lo<hi:
                w=WINDOW[lo-p:hi-p]
                result[:,lo:hi]+=frames[:,i,lo-p:hi-p]*w
                norm[lo:hi]+=w*w
    require(np.all(norm>0),"Invalid inverse normalization")
    return (result/norm).astype(np.float32)
class FiveStemEngine:
    stems=STEMS
    def __init__(self,model):
        import onnxruntime as ort
        require(model.stat().st_size==MODEL_BYTES and sha(model)==MODEL_SHA,"MDX23C FP32 checksum mismatch")
        require(ort.__version__=="1.32.0","Pinned ORT required")
        options=ort.SessionOptions();options.intra_op_num_threads=2;options.inter_op_num_threads=1
        options.enable_mem_pattern=False;options.enable_cpu_mem_arena=False
        self.session=ort.InferenceSession(str(model),sess_options=options,providers=["CPUExecutionProvider"])
        for nodes,expected in ((self.session.get_inputs(),{"spectral":(1,4,B,F)}),(self.session.get_outputs(),{"separated_spectral":(1,5,4,B,F)})):
            require({n.name:tuple(n.shape) for n in nodes}==expected and all(n.type=="tensor(float)" for n in nodes),"MDX graph signature mismatch")
    def predict(self,audio,cancelled=lambda:False):
        data=self.session.run(["separated_spectral"],{"spectral":encode(audio,cancelled)})[0]
        require(data.shape==(1,5,4,B,F),"Invalid MDX output shape")
        for i in range(5):
            check(cancelled);yield decode(data[0,i],cancelled)
def demix(frames,read,predict,emit,cancelled=lambda:False,progress=lambda d,t:None):
    require(frames>0,"Empty drum input")
    border=BORDER if frames>2*BORDER else 0
    padded=frames+2*border
    sums=np.zeros((5,2,W),np.float32);counts=np.zeros(W,np.float32)
    emitted=0
    for start in range(0,padded,STEP):
        check(cancelled);length=min(W,padded-start)
        ix=(start+np.arange(length))%W
        w=np.ones(W,np.float32)
        if start:w[:FADE]=np.linspace(0,1,FADE,dtype=np.float32)
        if start+STEP<padded:w[-FADE:]=np.linspace(1,0,FADE,dtype=np.float32)
        counts[ix]+=w[:length]
        seen=0
        for i,head in enumerate(predict(read(start,length,border))):
            require(i<5 and head.shape==(2,W) and np.isfinite(head).all(),"Invalid MDX head")
            sums[i][:,ix]+=head[:,:length]*w[:length]
            seen+=1
        require(seen==5,"Missing MDX head")
        n=min(STEP,length);begin=max(start,border);end=min(start+n,border+frames)
        if end>begin:
            take=ix[begin-start:end-start]
            require(np.all(counts[take]>0),"Uncovered MDX sample")
            for i in range(5):emit(i,sums[i][:,take]/counts[take])
            emitted+=end-begin;progress(emitted,frames)
        counts[ix[:n]]=0;sums[:,:,ix[:n]]=0
    require(emitted==frames,"MDX output length mismatch")
def separate(engine,source,output,cancelled=lambda:False,progress=lambda *a:None):
    require(not output.exists(),"New output required")
    start_time=time.monotonic()
    with wave.open(str(source),"rb") as src:
        frames=src.getnframes()
        require((src.getnchannels(),src.getsampwidth(),src.getframerate(),src.getcomptype())==(2,2,44100,"NONE"),"Canonical PCM required")
        require(shutil.disk_usage(output.parent).free>=6*(44+frames*4)+32*1024**2,"Insufficient disk")
        output.mkdir()
        try:
            with ExitStack() as stack:
                writers=[stack.enter_context(wave.open(str(output/(n+".wav")),"wb")) for n in STEMS]
                for writer in writers:writer.setparams((2,2,44100,frames,"NONE","not compressed"))
                def read(start,length,border):
                    i=np.arange(W,dtype=np.int64)
                    valid=i<length
                    if length>W//2:
                        i=reflect(i,length);valid[:]=True
                    x=start+i-border
                    if border:x=reflect(x,frames)
                    valid &= (x>=0)&(x<frames)
                    lo=int(x[valid].min());hi=int(x[valid].max())+1
                    src.setpos(lo);raw=src.readframes(hi-lo)
                    require(len(raw)==4*(hi-lo),"Truncated input")
                    audio=np.zeros((2,W),np.float32)
                    audio[:,valid]=np.frombuffer(raw,dtype="<i2").reshape(-1,2)[x[valid]-lo].T/32768.
                    return audio
                def emit(i,block):
                    check(cancelled)
                    writers[i].writeframesraw(np.clip(np.floor(block.T*32768.+.5),-32768,32767).astype("<i2").tobytes())
                demix(frames,read,lambda audio:engine.predict(audio,cancelled),emit,cancelled,
                      lambda d,t:progress(d,t,(time.monotonic()-start_time)*(t-d)/max(1,d)))
            check(cancelled)
        except BaseException:
            shutil.rmtree(output);raise
