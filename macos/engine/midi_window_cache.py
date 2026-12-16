"""Atomic per-window Basic Pitch output cache, scoped to an explicit saved batch.
No pickle; no reuse for a different source/model/algorithm or input window.
"""
import hashlib,json,os,tempfile,uuid,zipfile
from pathlib import Path
import numpy as np
from roformer import require,sha

class WindowCache:
    def __init__(self,project,batch,source,model,algorithm):
        require(str(uuid.UUID(batch)).lower()==batch.lower(),"Invalid MIDI batch ID")
        project=Path(project).resolve(strict=True)
        root=project/"MIDICheckpoints"
        root.mkdir(exist_ok=True)
        require(root.resolve()==root and not root.is_symlink(),"Invalid MIDI checkpoint root")
        parent=root/batch.lower()
        parent.mkdir(exist_ok=True)
        require(parent.resolve()==parent and not parent.is_symlink(),"Invalid MIDI batch path")
        identity=dict(version=1,source=str(source.resolve().relative_to(project)),source_sha256=sha(source),model_sha256=sha(model),algorithm=algorithm)
        key=hashlib.sha256(json.dumps(identity,sort_keys=True).encode()).hexdigest()
        self.root=parent/key
        self.root.mkdir(exist_ok=True)
        require(self.root.resolve()==self.root and not self.root.is_symlink(),"Invalid checkpoint path")
        self.reused=0;self.inferred=0
    def get(self,index,window,compute):
        name=self.root/("%09d.npz"%index)
        digest=hashlib.sha256(window.astype("<f4",copy=False).tobytes()).hexdigest()
        def validate(values):
            require(len(values)==3 and all(x.dtype==np.float32 and x.shape==(1,172,w) and np.isfinite(x).all() for x,w in zip(values,(264,88,88))),"Invalid cached Basic Pitch outputs")
            return values
        if name.exists():
            try:
                require(not name.is_symlink() and name.stat().st_size<1024*1024,"Invalid checkpoint file")
                with np.load(name,allow_pickle=False) as z:
                    require(set(z.files)=={"input_sha","c","n","o","output_sha"} and z["input_sha"].item()==digest,"Window input changed")
                    result=validate([z[k] for k in ("c","n","o")])
                    actual=hashlib.sha256(b"".join(x.tobytes() for x in result)).hexdigest()
                    require(actual==z["output_sha"].item(),"Checkpoint output checksum mismatch")
                self.reused+=1;return result
            except (ValueError,OSError,KeyError,EOFError,TypeError,zipfile.BadZipFile):
                # Never trust damaged cached outputs; recompute this window only.
                pass
        result=validate(compute())
        output_sha=hashlib.sha256(b"".join(x.tobytes() for x in result)).hexdigest()
        with tempfile.NamedTemporaryFile(dir=self.root,prefix=".window-",delete=False) as f:
            temp=Path(f.name)
            try:
                np.savez(f,input_sha=digest,output_sha=output_sha,c=result[0],n=result[1],o=result[2])
                f.flush();os.fsync(f.fileno());os.replace(temp,name)
            finally:temp.unlink(missing_ok=True)
        self.inferred+=1
        return result
