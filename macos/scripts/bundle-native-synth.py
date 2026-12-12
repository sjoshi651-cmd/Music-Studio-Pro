#!/usr/bin/env python3
"""Copy the transitive native FluidSynth Mach-O dependency closure, privately."""
import argparse
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tempfile

def require(ok, message):
    if not ok: raise ValueError(message)

def run(*args, **kwargs):
    return subprocess.run(list(map(str,args)), check=True, **kwargs)

def output(*args):
    return run(*args, capture_output=True, text=True).stdout

def system(dep):
    return dep.startswith(("/usr/lib/", "/System/Library/"))

def identity(path):
    lines=output("otool","-D",path).splitlines()
    return lines[1].strip() if len(lines)>1 else None

def deps(path):
    lines=output("otool","-L",path).splitlines()[1:]
    names=[line.strip().split(" (compatibility version ",1)[0] for line in lines if " (compatibility version " in line]
    return [d for d in names if d!=identity(path)]

def rpaths(path):
    return re.findall(r"\bpath (.*?) \(offset \d+\)",output("otool","-l",path))

def expand(value, owner, executable):
    for key,base in (("@loader_path",owner.parent),("@executable_path",executable.parent)):
        if value==key or value.startswith(key+"/"):
            return base / value[len(key):].lstrip("/")
    return Path(value) if value.startswith("/") else None

def resolve(dep, owner, executable, inherited):
    direct=expand(dep,owner,executable)
    if direct is not None:
        return direct.resolve(strict=True)
    if dep.startswith("@rpath/"):
        for root in (*rpaths(owner),*inherited):
            p=expand(root,owner,executable)
            if p is not None and (p/dep[7:]).is_file(): return (p/dep[7:]).resolve(strict=True)
    raise ValueError("Unresolved native dependency: "+dep)

def arch(path):
    require("arm64" in output("lipo","-archs",path).split(), "Missing ARM64: "+str(path))

def verify(root):
    helper=root/"studio-synth"
    lib=root/"lib"
    require(helper.is_file() and not helper.is_symlink() and lib.is_dir(),"Native bundle incomplete")
    files=[helper,*sorted(lib.iterdir())]
    for path in files:
        require(path.is_file() and not path.is_symlink(),"Invalid native member")
        arch(path)
        require(not rpaths(path),"Unexpected LC_RPATH in relocated binary")
        for dep in deps(path):
            if system(dep): continue
            require(dep.startswith("@loader_path/"),"External dependency: "+dep)
            p=expand(dep,path,helper)
            require(p is not None and p.resolve().parent==lib.resolve() and p.is_file(),"Missing local dependency: "+dep)
        run("codesign","--verify","--strict",path)
    env={k:v for k,v in os.environ.items() if not k.startswith(("DYLD_","HOMEBREW_"))}
    env["PATH"]="/usr/bin:/bin"
    env["DYLD_PRINT_LIBRARIES"]="1"
    proc=run(helper,"--self-test",env=env,capture_output=True,text=True,timeout=30)
    data=json.loads(proc.stdout)
    require(data.get("status")=="ok" and data.get("sample_rate")==44100,"Native self-test failed")
    trace=proc.stderr
    require("/opt/homebrew/" not in trace and "/usr/local/" not in trace,"External Homebrew library loaded")
    return {"status":"passed","architecture":"arm64","libraries":len(files)-1,"self_test":data,"external_homebrew_load_observed":False}

def build(helper,dest):
    require(platform.system()=="Darwin" and platform.machine()=="arm64","Native macOS ARM64 required")
    require(not dest.exists() and dest.parent.is_dir(),"Choose new native destination")
    helper=helper.resolve(strict=True)
    prefix=Path(output("brew","--prefix").strip()).resolve()
    require(prefix==Path("/opt/homebrew"),"Expected native Apple Silicon Homebrew")
    arch(helper)
    sources={}
    edges={}
    inherited=rpaths(helper)
    queue=[helper]
    while queue:
        owner=queue.pop(0)
        if owner in edges: continue
        edges[owner]={}
        for dep in deps(owner):
            if system(dep): continue
            src=resolve(dep,owner,helper,inherited)
            require(src.is_relative_to(prefix/"Cellar") and src.suffix==".dylib","Unapproved native dependency: "+str(src))
            arch(src)
            name=src.name
            require(name not in sources or sources[name]==src,"Native library basename collision: "+name)
            sources[name]=src
            edges[owner][dep]=src
            if src not in edges: queue.append(src)
    require(sources and any("fluidsynth" in x.lower() for x in sources),"FluidSynth missing")
    with tempfile.TemporaryDirectory(prefix=".native-",dir=dest.parent) as td:
        stage=Path(td)/"native";stage.mkdir()
        lib=stage/"lib";lib.mkdir()
        licenses=stage/"Licenses";licenses.mkdir()
        paths={helper:stage/"studio-synth"}
        for name,src in sources.items(): paths[src]=lib/name
        for src,out in paths.items():
            # Thin universal binaries so every packaged member is ARM64 only.
            if output("lipo","-archs",src).strip()=="arm64": shutil.copyfile(src,out)
            else: run("lipo",src,"-thin","arm64","-output",out)
            out.chmod(0o755)
        notices={}
        for src,out in paths.items():
            if src!=helper:
                run("install_name_tool","-id","@loader_path/"+out.name,out)
                parts=src.relative_to(prefix/"Cellar").parts
                formula,version=parts[:2]
                key=formula+"/"+version
                if key not in notices:
                    base=prefix/"Cellar"/formula/version
                    folder=licenses/formula/version;folder.mkdir(parents=True)
                    found=[]
                    for p in base.iterdir():
                        if p.is_file() and re.match(r"(LICENSE|LICENCE|COPYING|NOTICE|COPYRIGHT|AUTHORS)",p.name,re.I):
                            shutil.copyfile(p,folder/p.name);found.append(p.name)
                    if (base/"INSTALL_RECEIPT.json").is_file(): shutil.copyfile(base/"INSTALL_RECEIPT.json",folder/"INSTALL_RECEIPT.json")
                    notices[key]=sorted(found)
            for old,target in edges[src].items():
                new="@loader_path/"+("lib/" if src==helper else "")+paths[target].name
                run("install_name_tool","-change",old,new,out)
            for rp in dict.fromkeys(rpaths(src)):
                run("install_name_tool","-delete_rpath",rp,out)
            run("codesign","--force","--sign","-",out)
        report=verify(stage)
        report["formula_notices"]=notices
        report["scope"]="Private development use; redistribution license review separate"
        (stage/"native-report.json").write_text(json.dumps(report,indent=2)+"\n")
        require(not dest.exists(),"Destination changed")
        stage.rename(dest)
    return verify(dest)

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("mode",choices=("build","verify"))
    p.add_argument("path",type=Path)
    p.add_argument("destination",type=Path,nargs="?")
    a=p.parse_args()
    if a.mode=="build":
        require(a.destination is not None,"Destination required")
        result=build(a.path,a.destination.absolute())
    else: result=verify(a.path)
    print(json.dumps(result,indent=2))
