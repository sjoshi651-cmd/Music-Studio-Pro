"""Bounded RIFF SF2 preset reading, reserved identities, and native synthesis."""
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import wave
from roformer import require

RESERVED="50297f0182d4b67f27069ef477986b4fbc9c35a44ed4a358216512ff7e96d42d"
MAX_BYTES=1500000000

@dataclass(frozen=True)
class Preset:
    name:str
    bank:int
    program:int

def named_reserved(name):
    return "sscanindia" in "".join(x for x in name.lower() if x.isalnum())

def inspect(path):
    require(path.is_file() and path.suffix.lower()==".sf2" and 12<=path.stat().st_size<=MAX_BYTES,"Invalid SF2 size or extension")
    with path.open("rb") as f:
        def exact(n):
            data=f.read(n);require(len(data)==n,"Truncated SF2");return data
        def chunks(end):
            while f.tell()<end:
                require(end-f.tell()>=8,"Invalid SF2 chunk header")
                tag=exact(4);size=struct.unpack("<I",exact(4))[0]
                start=f.tell();stop=start+size
                require(stop+(size&1)<=end,"Invalid SF2 chunk length")
                yield tag,size,stop
                f.seek(stop+(size&1))
        require(exact(4)==b"RIFF","Wrong RIFF signature")
        end=8+struct.unpack("<I",exact(4))[0]
        require(end==path.stat().st_size and exact(4)==b"sfbk","Wrong SF2 format")
        reserved=named_reserved(path.name);presets=None
        for tag,size,stop in chunks(end):
            if tag!=b"LIST":continue
            require(size>=4,"Invalid SF2 LIST")
            kind=exact(4)
            if kind==b"INFO":
                for field,n,_ in chunks(stop):
                    if field in (b"INAM",b"ICMT",b"IPRD",b"IENG"):
                        require(n<=65536,"Oversized SF2 INFO field")
                        reserved |= named_reserved(exact(n).decode("latin1"))
            elif kind==b"pdta":
                for field,n,_ in chunks(stop):
                    if field!=b"phdr":continue
                    require(presets is None and n>=38 and n%38==0 and n//38<=65536,"Invalid SF2 phdr")
                    presets=[]
                    for i in range(n//38):
                        name,program,bank=struct.unpack("<20sHH14x",exact(38))
                        name=name.split(b"\0",1)[0].decode("latin1").strip()
                        if i==n//38-1:require(name=="EOP","Missing EOP")
                        else:
                            require(program<=127 and bank<=16383,"Invalid preset")
                            presets.append(Preset(name,bank,program))
        require(presets,"No presets in SF2")
        return reserved,presets

def digest(path,cancelled=lambda:False):
    h=hashlib.sha256()
    with path.open("rb") as f:
        while True:
            if cancelled():raise InterruptedError("Cancelled")
            b=f.read(1024*1024)
            if not b:break
            h.update(b)
    return h.hexdigest()

class ReservedRegistry:
    """Private persistent learned identities, not an asset catalog or signature."""
    def __init__(self,path):
        self.path=path
        self.known=set(json.loads(path.read_text())) if path.exists() else set()
        require(all(isinstance(x,str) and len(x)==64 and all(c in "0123456789abcdef" for c in x) for x in self.known),"Invalid reserved registry")
    def remember(self,sha):
        if sha in self.known:return
        self.path.parent.mkdir(parents=True,exist_ok=True)
        updated=self.known|{sha}
        with tempfile.NamedTemporaryFile(mode="w",dir=self.path.parent,delete=False) as f:
            temp=Path(f.name)
            try:
                json.dump(sorted(updated),f);f.flush();os.fsync(f.fileno())
                os.replace(temp,self.path)
            finally:temp.unlink(missing_ok=True)
        self.known=updated
    def presets(self,path,cancelled=lambda:False):
        reserved,presets=inspect(path)
        sha=digest(path,cancelled)
        if reserved:self.remember(sha)
        if reserved or sha==RESERVED or sha in self.known:return []
        return [p for p in presets if p.bank!=128]

def render(helper,sf,midi,output,frames,bank,program,registry,cancel_file):
    cancelled=lambda:cancel_file.exists()
    require(0<frames<=(2**32-36)//4,"Invalid aligned output length")
    require(not output.exists() and output.parent.is_dir(),"Choose new output")
    require(shutil.disk_usage(output.parent).free>=44+frames*4+16*1024*1024,"Insufficient output storage")
    require(any(p.bank==bank and p.program==program for p in registry.presets(sf,cancelled)),"Reserved or missing preset")
    require(midi.is_file() and 26<=midi.stat().st_size<=128*1024*1024,"Invalid MIDI")
    if cancelled():raise InterruptedError("Cancelled")
    subprocess.run([str(helper.resolve()),str(sf.resolve()),str(midi.resolve()),str(output.resolve()),str(frames),str(bank),str(program),str(cancel_file.resolve())],check=True)
    try:
        with wave.open(str(output),"rb") as f:
            require((f.getnchannels(),f.getsampwidth(),f.getframerate(),f.getnframes())==(2,2,44100,frames) and output.stat().st_size==44+frames*4,"Invalid aligned render")
        if cancelled():raise InterruptedError("Cancelled")
    except BaseException:
        output.unlink(missing_ok=True);raise
