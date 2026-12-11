"""Bounded offline ranking of a shared MIDI excerpt against the original stem."""
from dataclasses import asdict
from pathlib import Path
import math
import re
import struct
import tempfile
import wave
import numpy as np
from roformer import require
from transcription import Note,write_midi
from soundfont import render

RATE=44100
CLIP=3*RATE
MAX_CANDIDATES=24
ALIASES={"guitar":["guitar","nylon","steel"],"piano":["piano","keys","keyboard"],"bowed strings":["violin","viola","cello","strings"],"wind":["flute","clarinet","oboe","bassoon","sax","wind","horn","trumpet"],"woodwind":["flute","clarinet","oboe","bassoon","sax"],"brass":["trumpet","trombone","tuba","horn","brass"],"drums":["drum","percussion","timpani","tom","snare","kick"],"vocals":["voice","choir","vocal","ahh","ooh"],"synth":["synth","lead","pad"],"double bass":["contrabass","double bass","bass"]}
def normalize(s):return re.sub("[^a-z0-9]+"," ",s.lower()).strip()
def terms(s):
    n=normalize(s).removesuffix(" refined").removesuffix(" residual")
    return ALIASES.get(n,[w for w in n.split() if len(w)>=3 and w not in ("other","musical","instrument","residual","refined")])
def label_score(stem,name,hits):
    n=normalize(name)
    return 2*any(t in n for t in terms(stem))+max((float(h["score"]) for h in hits if any(t in n for t in terms(h["label"]))),default=0)

def read_notes(path,cancelled):
    """Exact full-status SMF0/960 PPQ emitted by our writer; no running status."""
    require(26<=path.stat().st_size<=128*1024*1024,"Invalid MIDI size")
    with path.open("rb") as f:
        def read(n):
            b=f.read(n);require(len(b)==n,"Truncated MIDI");return b
        def vlq():
            v=0
            for _ in range(4):
                b=read(1)[0];v=(v<<7)|(b&127)
                if b<128:return v
            raise ValueError("Invalid MIDI delta")
        require(read(18)==bytes.fromhex("4d546864000000060000000103c04d54726b"),"Invalid MIDI header")
        size=struct.unpack(">I",read(4))[0];end=22+size
        require(end==path.stat().st_size,"Invalid MIDI track length")
        active={};notes=[];tempo=500000;t=0.;events=0;finished=False
        while f.tell()<end:
            if cancelled():raise InterruptedError("Cancelled")
            events+=1;require(events<=2000000,"MIDI too complex")
            t+=vlq()*tempo/960000000.
            status=read(1)[0]
            if status==255:
                kind=read(1)[0];n=vlq()
                require(f.tell()+n<=end,"Invalid meta length")
                if kind==81:
                    require(n==3,"Invalid tempo");tempo=int.from_bytes(read(3),"big");require(tempo>0,"Invalid tempo")
                elif kind==47:
                    require(n==0 and f.tell()==end,"Invalid end of track");finished=True;break
                else:f.seek(n,1)
            else:
                kind=status&240;require(128<=kind<=224,"Unsupported MIDI event")
                a=read(1)[0];b=0 if kind in (192,208) else read(1)[0]
                require(a<128 and b<128,"Invalid MIDI data")
                k=(status&15,a)
                if kind==144 and b:active[k]=(t,b)
                elif kind in (128,144) and k in active:
                    start,velocity=active.pop(k)
                    if t>start:notes.append(Note(start,t,a,velocity,()))
        require(finished and not active,"Incomplete MIDI notes")
        return notes

def excerpt(notes,frames):
    groups={}
    for n in notes:
        if n.start<frames/RATE:
            k=int(n.start//3);groups[k]=groups.get(k,0)+min(n.end-n.start,.6)*n.velocity
    require(groups,"No MIDI notes to match")
    start=max(groups,key=groups.get)*3
    end=min(frames/RATE,start+3)
    clip=[Note(max(0,n.start-start),min(end,n.end)-start,n.pitch,n.velocity,()) for n in notes if n.end>start and n.start<end]
    return start*RATE,clip

def sample(path,offset=0):
    with wave.open(str(path),"rb") as f:
        require((f.getnchannels(),f.getsampwidth(),f.getframerate())==(2,2,RATE),"Invalid aligned WAV")
        f.setpos(offset)
        data=f.readframes(min(CLIP,f.getnframes()-offset))
    a=np.frombuffer(data,dtype="<i2").astype(np.float64)
    out=np.zeros(CLIP//4)
    n=len(a)//8
    out[:n]=a[:n*8].reshape(n,8).mean(axis=1)/32768
    return out

def descriptor(x):
    n=256;blocks=x[:len(x)//n*n].reshape(-1,n)
    energy=np.sum(blocks**2,axis=1)
    require(float(energy.sum())>1e-7,"Silent matching excerpt")
    envelope=np.bincount(np.minimum(11,np.arange(len(blocks))*n*12//len(x)),weights=energy,minlength=12)
    freq=55*2**(np.arange(24)/4)
    basis=np.exp(-2j*np.pi*np.arange(n)[:,None]*freq[None,:]/(RATE/4))*np.hanning(n)[:,None]
    spectral=np.sum(np.abs(blocks[energy>=1e-8]@basis)**2,axis=0)
    def norm(a):return np.sqrt(a/max(float(a.sum()),1e-12))
    return np.concatenate((norm(spectral),norm(envelope)))
def similarity(a,b):return float(.85*np.dot(a[:24],b[:24])+.15*np.dot(a[24:],b[24:]))
def identity(c):return (c["sha256"],c["preset"]["bank"],c["preset"]["program"])
def rank(source,midi,stem,candidates,hits,helper,registry,flag,progress):
    cancelled=flag.exists
    with wave.open(str(source),"rb") as f:frames=f.getnframes()
    offset,notes=excerpt(read_notes(midi,cancelled),frames)
    reference=descriptor(sample(source,offset))
    shortlist=sorted(candidates,key=lambda c:(-label_score(stem,c["preset"]["name"],hits),Path(c["font"]).stat().st_size,c["font"],c["preset"]["bank"],c["preset"]["program"]))[:MAX_CANDIDATES]
    scores=[]
    with tempfile.TemporaryDirectory(dir=flag.parent) as td:
        root=Path(td);short=root/"excerpt.mid";write_midi(notes,short)
        for i,c in enumerate(shortlist):
            if cancelled():raise InterruptedError("Cancelled")
            progress("Comparing instrument presets",i,len(shortlist))
            out=root/"candidate.wav";p=c["preset"]
            try:
                render(helper,Path(c["font"]),short,out,CLIP,p["bank"],p["program"],registry,flag)
                score=similarity(reference,descriptor(sample(out)))
                if math.isfinite(score):scores.append((score,c))
            except Exception:
                if cancelled():raise InterruptedError("Cancelled")
            finally:out.unlink(missing_ok=True)
    require(scores,"No matching preset could be rendered")
    return [c for _,c in sorted(scores,key=lambda pair:-pair[0])]
