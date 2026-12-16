"""Transactional six-stem refinement with exact PCM16 residuals."""
from contextlib import ExitStack
from dataclasses import dataclass
from pathlib import Path
import shutil
import wave
import numpy as np
from roformer import SW_STEMS, require, separate
from specialist import parent_for, output_name, validate_targets

def pcm_frames(reader):
    require((reader.getnchannels(),reader.getsampwidth(),reader.getframerate(),reader.getcomptype())==(2,2,44100,"NONE"),"Invalid aligned PCM")
    count=reader.getnframes()
    require(0<count<=(2**32-44)//4,"Invalid frame count")
    return count

def residual(parent,children,output,cancelled=lambda:False):
    require(bool(children) and not output.exists(),"Invalid residual destination")
    paths=[p.resolve() for p in [parent,*children]]
    require(len(set(paths))==len(paths) and output.resolve() not in paths,"Residual paths overlap")
    created=False
    try:
        with ExitStack() as stack:
            readers=[stack.enter_context(wave.open(str(p),"rb")) for p in paths]
            frames=pcm_frames(readers[0])
            require(all(pcm_frames(r)==frames for r in readers),"Unaligned stems")
            raw=stack.enter_context(output.open("xb"));created=True
            dst=stack.enter_context(wave.open(raw,"wb"))
            dst.setparams((2,2,44100,frames,"NONE","not compressed"))
            remaining=frames
            while remaining:
                if cancelled():raise InterruptedError("Cancelled")
                n=min(8192,remaining)
                raw=readers[0].readframes(n)
                require(len(raw)==n*4,"Truncated PCM")
                value=np.frombuffer(raw,dtype="<i2").astype(np.int64)
                for reader in readers[1:]:
                    raw=reader.readframes(n)
                    require(len(raw)==n*4,"Truncated PCM")
                    value-=np.frombuffer(raw,dtype="<i2")
                require(np.all((value>=-32768)&(value<=32767)),"Residual exceeds PCM16 range; preserve parent instead")
                dst.writeframesraw(value.astype("<i2").tobytes())
                remaining-=n
    except BaseException:
        if created:output.unlink(missing_ok=True)
        raise

@dataclass(frozen=True)
class Plan:
    active: dict
    preserved: dict

def refine(base,targets,open_specialist,output,open_drum=None,cancelled=lambda:False,progress=lambda target,done,total,eta:None,*,drum_separate=separate,drum_count=4):
    """Factories open one verified model at a time; no models are retained between targets."""
    require(set(base)==set(SW_STEMS) and len({p.resolve() for p in base.values()})==6,"Invalid base stems")
    validate_targets(targets,open_drum is not None)
    require(not output.exists() and output.parent.is_dir(),"Choose new refinement directory")
    lengths=[]
    for p in base.values():
        with wave.open(str(p),"rb") as f:lengths.append(pcm_frames(f))
    require(len(set(lengths))==1,"Unaligned base stems")
    grouped={}
    for target in targets:grouped.setdefault(parent_for(target),[]).append(target)
    if open_drum is not None:grouped["drums"]=[]
    # Reserve a lower bound for every child and parent residual before opening models.
    require(drum_count in (4,5),"Invalid drum head count")
    outputs=len(targets)+(drum_count if open_drum is not None else 0)+len(grouped)
    require(shutil.disk_usage(output.parent).free>=outputs*(44+4*lengths[0])+16*1024*1024,"Insufficient disk space for refinement")
    output.mkdir()
    active=dict(base)
    try:
        for parent,selected in sorted(grouped.items()):
            if cancelled():raise InterruptedError("Cancelled")
            children={}
            if parent=="drums" and open_drum is not None:
                engine=open_drum()
                folder=output/"drumsep"
                try:
                    require(len(engine.stems)==drum_count,"Unexpected drum head count")
                    drum_separate(engine,base[parent],folder,cancelled,lambda d,t,e:progress("drumsep",d,t,e))
                    children.update({n:folder/(n+".wav") for n in engine.stems})
                finally:del engine
            else:
                for target in selected:
                    if cancelled():raise InterruptedError("Cancelled")
                    engine=open_specialist(target)
                    folder=output/target
                    try:
                        require(engine.target==target and tuple(engine.stems)==(output_name(target),),"Wrong specialist engine")
                        separate(engine,base[parent],folder,cancelled,lambda d,t,e:progress(target,d,t,e))
                        n=output_name(target);children[n]=folder/(n+".wav")
                    finally:del engine
            require(children and not (set(children)&set(active)),"Duplicate active stems")
            name=parent+"_residual"
            path=output/(name+".wav")
            residual(base[parent],list(children.values()),path,cancelled)
            active.pop(parent)
            active.update(children)
            active[name]=path
        return Plan(active,dict(base))
    except BaseException:
        shutil.rmtree(output)
        raise
