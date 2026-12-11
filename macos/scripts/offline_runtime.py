"""Prepare and install an offline Apple Silicon Python wheelhouse.

Prepare on a trusted network-connected ARM64 Mac; install on an offline ARM64 Mac.
The manifest detects changed files, not the authenticity of an untrusted wheelhouse.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile

REQUIREMENTS=("numpy==2.2.6","onnxruntime==1.32.0")
MANIFEST="wheelhouse.json"

def require(ok,message):
    if not ok:raise ValueError(message)

def sha(path):
    with path.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()

def native():
    require(sys.platform=="darwin" and platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Native Apple Silicon Python 3.11 required")

def inventory(root):
    records={}
    for p in sorted(root.iterdir()):
        if p.name==MANIFEST:continue
        require(not p.is_symlink() and p.is_file() and re.fullmatch(r"[A-Za-z0-9_.+-]+\.whl",p.name),"Unexpected wheelhouse member")
        require(0<p.stat().st_size<=1024**3,"Unexpected wheel size")
        records[p.name]={"bytes":p.stat().st_size,"sha256":sha(p)}
    require(records,"Wheelhouse is empty")
    return records

def verify(root):
    root=root.resolve(strict=True)
    manifest=root/MANIFEST
    require(not manifest.is_symlink() and manifest.is_file() and manifest.stat().st_size<=1024*1024,"Missing wheelhouse manifest")
    record=json.loads(manifest.read_text())
    require(record.get("schema")==1 and record.get("python")=="3.11" and record.get("architecture")=="arm64" and record.get("requirements")==list(REQUIREMENTS),"Wrong wheelhouse profile")
    require(record.get("wheels")==inventory(root),"Wheelhouse integrity mismatch")
    return [root/name for name in sorted(record["wheels"])]

def prepare(output):
    native()
    require(not output.exists() and not output.is_symlink() and output.parent.is_dir(),"Choose a new wheelhouse directory")
    with tempfile.TemporaryDirectory(prefix=".wheelhouse-",dir=output.parent) as tmp:
        stage=Path(tmp)/"wheels";stage.mkdir()
        subprocess.run([sys.executable,"-m","pip","--isolated","--disable-pip-version-check","download","--only-binary=:all:","--dest",str(stage),*REQUIREMENTS],check=True)
        data={"schema":1,"python":"3.11","architecture":"arm64","requirements":list(REQUIREMENTS),"wheels":inventory(stage)}
        (stage/MANIFEST).write_text(json.dumps(data,indent=2)+"\n")
        verify(stage)
        require(not output.exists() and not output.is_symlink(),"Output changed")
        stage.rename(output)

def install(root,environment):
    native()
    wheels=verify(root)
    require(not environment.exists() and not environment.is_symlink() and environment.parent.is_dir(),"Choose a new environment directory")
    # venv embeds its absolute path: create it at the final destination, never relocate it.
    environment.mkdir()
    try:
        subprocess.run([sys.executable,"-m","venv",str(environment)],check=True)
        python=environment/"bin/python"
        subprocess.run([str(python),"-m","pip","--isolated","--disable-pip-version-check","install","--no-index","--no-deps",*map(str,wheels)],check=True)
        subprocess.run([str(python),"-m","pip","--isolated","--disable-pip-version-check","check"],check=True)
        subprocess.run([str(python),"-E","-s","-c",
            'import platform,sys,numpy,onnxruntime as ort; assert platform.machine()=="arm64" and sys.version_info[:2]==(3,11) and numpy.__version__=="2.2.6" and ort.__version__=="1.32.0" and "CPUExecutionProvider" in ort.get_available_providers()'],check=True)
    except BaseException:
        shutil.rmtree(environment)
        raise
    print("Verified offline runtime:",python)

def main():
    p=argparse.ArgumentParser()
    sub=p.add_subparsers(dest="mode",required=True)
    for mode in ("prepare","verify","install"):
        q=sub.add_parser(mode)
        q.add_argument("wheelhouse",type=Path)
        if mode=="install":q.add_argument("environment",type=Path)
    a=p.parse_args()
    if a.mode=="prepare":prepare(a.wheelhouse.absolute())
    elif a.mode=="verify":print("Verified wheels:",len(verify(a.wheelhouse)))
    else:install(a.wheelhouse,a.environment.absolute())
if __name__=="__main__":main()
