"""Offline desktop bridge. Run in a user-selected ARM64 Python 3.11 environment."""
import argparse
import json
import os
from pathlib import Path
import platform
import sys
import zipfile
from roformer import Engine, SW_STEMS, require, sha, separate
from specialist import SpecialistEngine, read_catalog_from_verified_zip, validate_targets
from drumsep import DrumEngine
from mdx23c_five import FiveStemEngine, separate as separate_five
from mdx_model_store import verify_model
from refinement import refine
from refinement_ownership import merge_active
from specialist import parent_for
from runtime_profile import profile

APK_SHA="4434a4de433ca86117aa16ef1645b2d4d800c4a0a1beed4eecf39cb7083735e3"

def atomic_json(path,value):
    temp=path.with_suffix(".part")
    temp.write_text(json.dumps(value),encoding="utf-8")
    os.replace(temp,path)

def run(config,job):
    import onnxruntime as ort
    require(platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Use native ARM64 Python 3.11")
    require(ort.__version__=="1.32.0" and "CPUExecutionProvider" in ort.get_available_providers(),"Install pinned ONNX Runtime 1.32.0")
    project=Path(config["project"]).resolve(strict=True)
    job=job.resolve(strict=True)
    require(job.parent.parent==project and job.parent.name=="AIJobs","Invalid job location")
    assets=Path(config["assets"]).resolve(strict=True)
    def contained(relative):
        require(isinstance(relative,str) and not Path(relative).is_absolute(),"Invalid project path")
        p=(project/relative).resolve(strict=True)
        require(p.is_relative_to(project) and p.is_file(),"Project path outside project")
        return p
    def rel(p):
        p=p.resolve(strict=True)
        require(p.is_relative_to(project),"Invalid result path")
        return p.relative_to(project).as_posix()
    def cancelled():return (job/"cancel").exists()
    def check():
        if cancelled():raise InterruptedError("Cancelled")
    def report(stage,done,total,eta):
        atomic_json(job/"progress.json",{"stage":stage,"done":done,"total":total,"eta_seconds":eta})
    check()
    report("Loading verified models",0,0,0)
    mode=config["mode"]
    # Only the explicitly selected CPU profile is permitted for ordinary jobs.
    choice=config.get("runtime_profile","baseline")
    require(choice in ("baseline","tuned"),"Experimental GPU probe is not a production mode")
    runtime=profile(choice)
    if mode=="sw":
        engine=Engine(assets/"models/sw",profile=runtime)
        check()
        output=job/"stems"
        separate(engine,job/"input.wav",output,cancelled,lambda d,t,e:report("BS-RoFormer SW ("+runtime.name+")",d,t,e))
        base={n:rel(output/(n+".wav")) for n in SW_STEMS}
        active=dict(base)
    elif mode=="refine":
        base=config["base"]
        require(set(base)==set(SW_STEMS),"Invalid base tracks")
        targets=config["targets"]
        drums=config["drumsep"]
        require(isinstance(drums,bool) and isinstance(targets,list) and bool(targets or drums),"Select refinement targets")
        validate_targets(targets,drums)
        catalog=None
        if targets:
            # Never trust an edited JSON catalog from an arbitrary directory.
            apk=Path(config["original_apk"]).resolve(strict=True)
            require(sha(apk)==APK_SHA,"Original pinned APK required for specialist catalog")
            with zipfile.ZipFile(apk) as z:catalog=read_catalog_from_verified_zip(z)
        def open_specialist(target):
            check()
            report("Loading "+target,0,0,0)
            return SpecialistEngine(assets/"specialists"/target,catalog,target,profile=runtime)
        drum_engine=config.get("drum_engine","legacy")
        require(drum_engine in ("legacy","mdx23c"),"Unknown drum engine")
        def open_drum():
            check()
            if drum_engine=="mdx23c":
                report("Loading verified MDX23C five-stem FP32",0,0,0)
                model=Path(config.get("mdx_model") or assets/"models/mdx23c-5stem-drumsep-fp32.onnx")
                verify_model(model)
                return FiveStemEngine(model)
            report("Loading explicitly selected legacy DrumSep",0,0,0)
            return DrumEngine(assets/"models/drumsep_v2.onnx")
        plan=refine({n:contained(p) for n,p in base.items()},targets,open_specialist,job/"refined",
                    open_drum if drums else None,cancelled,report,
                    drum_separate=separate_five if drum_engine=="mdx23c" else separate,
                    drum_count=5 if drum_engine=="mdx23c" else 4)
        active={n:rel(p) for n,p in plan.active.items()}
        if "active" in config:
            previous=config["active"]
            require(isinstance(previous,dict) and previous,"Invalid active tracks")
            for path in previous.values():contained(path)
            parents={parent_for(t) for t in targets}
            if drums:parents.add("drums")
            active=merge_active(previous,active,parents)
    else:raise ValueError("Unknown job mode")
    check()
    atomic_json(job/"result.json",{"base":base,"active":active})
    report("Complete",1,1,0)

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("config",type=Path)
    args=p.parse_args()
    run(json.loads(args.config.read_text()),args.config.parent)
