#!/usr/bin/env python3
"""Phase 2B: independent original PyTorch references, exact existing ONNX on Mac.
Private reference ZIPs stay in owner-only Drive. Only aggregate metadata is an artifact.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import runpy
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT=Path(__file__).resolve().parents[2]
sys.path.insert(0,str(ROOT/"macos/engine"))
from desktop_job import APK_SHA,atomic_json
from roformer import require,sha
from specialist import TARGETS,validate_catalog,verify_specialist
from specialist_install import approved_catalog
from specialist_runtime_suite import drive,fetch_pair
from restore_parity_inputs import download
APK_ID="1TBoQfbHX52eO9V9gfY-qQE8jFNgLBdwi"
SOURCE="0677941f9cdfd891a6bc3336229244e197035327"
UPSTREAM="a939b38dcf606c6e444aadacd133ef741e4df507"
HF_REPO="noblebarkrr/BS-Roformer-MVSep-Mega-53-stems"
NAMES=("input","spectral","mask","waveform")
TOL=.001
def trusted_catalog(work):
    apk=work/"original.apk"
    download(drive(),APK_ID,apk,APK_SHA)
    catalog=approved_catalog(apk)
    apk.unlink()
    return catalog
def entry(catalog,target):
    return next(row for row in catalog["models"] if row["target"]==target)
def generate(target,catalog_path,work,upstream):
    import gc
    import numpy as np
    import torch
    import yaml
    import inspect
    from huggingface_hub import hf_hub_download
    catalog=validate_catalog(json.loads(catalog_path.read_text()))
    record=entry(catalog,target)
    require(subprocess.check_output(["git","-C",str(upstream),"rev-parse","HEAD"],text=True).strip()==UPSTREAM,"Wrong upstream revision")
    sys.path.insert(0,str(upstream))
    from models.bs_roformer.bs_roformer import BSRoformer
    torch.set_num_threads(2)
    torch.manual_seed(42)
    prefix="v1/bs_mega_53stem_"+target+"_mvsep"
    weights_path=Path(hf_hub_download(HF_REPO,prefix+".ckpt",revision=SOURCE,cache_dir=work/"hf"))
    require(sha(weights_path)==record["checkpoint_sha256"],"Original checkpoint does not match approved APK catalog")
    config_path=Path(hf_hub_download(HF_REPO,prefix+"_config.yaml",revision=SOURCE,cache_dir=work/"hf"))
    class Loader(yaml.SafeLoader):pass
    Loader.add_constructor("tag:yaml.org,2002:python/tuple",lambda l,n:tuple(l.construct_sequence(n)))
    cfg=yaml.load(config_path.read_text(),Loader=Loader)
    args=dict(cfg["model"]);args["flash_attn"]=False
    params=inspect.signature(BSRoformer).parameters
    for key,value in {"linear_transformer_depth":0,"skip_connection":False,"use_torch_checkpoint":False}.items():
        if key in args and key not in params and args[key]==value:args.pop(key)
    model=BSRoformer(**args).eval()
    state=torch.load(weights_path,map_location="cpu",weights_only=True)
    model.load_state_dict(state.get("state_dict",state),strict=True)
    del state;gc.collect()
    require(model.audio_channels==2 and cfg["audio"]["sample_rate"]==44100 and cfg["audio"]["chunk_size"]>=176400,"Unexpected reference audio configuration")
    require(len(model.mask_estimators)==1,"Expected single target mask")
    x=torch.randn(1,2,176400)*.05
    captured={}
    def spectral_hook(module,inputs):captured["spectral"]=inputs[0].detach()
    def mask_hook(module,inputs,output):captured["mask"]=output.detach()
    hook1=model.band_split.register_forward_pre_hook(spectral_hook)
    hook2=model.mask_estimators[0].register_forward_hook(mask_hook)
    try:
        # This is the original, unmodified upstream full attention PyTorch model.
        # No ONNX execution or tiled-attention substitution generates these references.
        with torch.inference_mode():y=model(x)
    finally:
        hook1.remove();hook2.remove()
    arrays={"input":x,"spectral":captured["spectral"],"mask":captured["mask"],"waveform":y}
    files={}
    for name,value in arrays.items():
        data=np.asarray(value.detach().cpu().numpy(),dtype="<f4")
        require(np.isfinite(data).all(),"Nonfinite reference "+name)
        f=work/(name+".f32")
        data.tofile(f)
        files[f.name]={"sha256":sha(f),"bytes":f.stat().st_size,"shape":list(data.shape)}
    report={"target":target,"source_revision":SOURCE,"upstream_revision":UPSTREAM,
            "checkpoint_sha256":record["checkpoint_sha256"],"onnx_sha256":record["onnx_sha256"],
            "catalog_apk_sha256":APK_SHA,"torch":torch.__version__,"numpy":np.__version__,
            "seed":42,"files":files}
    atomic_json(work/"reference.json",report)
    with zipfile.ZipFile(work/"reference.zip","w",zipfile.ZIP_STORED) as z:
        for name in ("reference.json",*(n+".f32" for n in NAMES)):z.write(work/name,name)
def rows_path(folder):
    folder.mkdir(parents=True,exist_ok=True)
    return folder/"references.json"
def generate_batch(targets,output,upstream):
    tools=runpy.run_path(str(ROOT/"macos/scripts/private-drive-offline.py"))
    api=drive();folder=tools["private_folder"](api)
    report={"scope":"Independent upstream PyTorch reference; private float fixtures only","rows":[]}
    result=rows_path(output);atomic_json(result,report)
    with tempfile.TemporaryDirectory(prefix="msp-phase2b-ref-") as td:
        work=Path(td);catalog=trusted_catalog(work)
        catalog_file=work/"catalog.json";atomic_json(catalog_file,catalog)
        for target in targets:
            row={"target":target,"status":"failed"}
            try:
                with tempfile.TemporaryDirectory(prefix=target+"-",dir=work) as sub:
                    p=Path(sub)
                    subprocess.run([sys.executable,"-u",__file__,"generate-one","--targets",target,"--catalog",str(catalog_file),"--output",str(p),"--upstream",str(upstream)],check=True,timeout=1500)
                    archive=p/("MSP-Mac-Phase2B-"+os.environ["GITHUB_RUN_ID"]+"-"+os.environ["GITHUB_RUN_ATTEMPT"]+"-"+target+".zip")
                    (p/"reference.zip").rename(archive)
                    require(tools["private_folder"](api)==folder,"Private destination changed")
                    tools["upload"](api,folder,archive)
                    row.update(status="ready",name=archive.name,sha256=sha(archive),bytes=archive.stat().st_size)
            except Exception as e:
                row["error_type"]=type(e).__name__
                print(target,"reference failed",type(e).__name__,flush=True)
            report["rows"].append(row);atomic_json(result,report)
            print(target,row["status"],flush=True)
    require(all(x["status"]=="ready" for x in report["rows"]),"Reference generation incomplete; completed private fixtures preserved")
def verify_one(target,catalog_path,folder,work,metadata_path,output):
    import math
    import numpy as np
    from specialist import SpecialistEngine,parity
    from specialist_runtime_suite import check_runtime
    check_runtime()
    catalog=validate_catalog(json.loads(catalog_path.read_text()))
    record=entry(catalog,target)
    row=json.loads(metadata_path.read_text())
    require(row["target"]==target and row["status"]=="ready" and row["bytes"]<=64*1024**2,"Invalid reference metadata")
    api=drive()
    name=row["name"]
    require(name.startswith("MSP-Mac-Phase2B-") and name.endswith("-"+target+".zip") and "'" not in name,"Unexpected reference name")
    q="'"+folder+"' in parents and trashed = false and name = '"+name+"'"
    found=api.files().list(q=q,fields="nextPageToken,files(id,size,sha256Checksum,ownedByMe,shared)",pageSize=100).execute()
    files=found.get("files",[])
    require(not found.get("nextPageToken") and len(files)==1,"Missing/ambiguous private reference")
    item=files[0]
    require(item.get("ownedByMe") is True and item.get("shared") is False and item.get("sha256Checksum")==row["sha256"] and int(item["size"])==row["bytes"],"Reference Drive integrity/privacy mismatch")
    archive=work/"reference.zip";download(api,item["id"],archive,row["sha256"])
    fixtures=work/"fixtures";fixtures.mkdir()
    with zipfile.ZipFile(archive) as z:
        expected={"reference.json",*(n+".f32" for n in NAMES)}
        require(len(z.namelist())==len(expected) and set(z.namelist())==expected,"Unexpected reference members")
        require(z.getinfo("reference.json").file_size<65536,"Reference manifest too large")
        manifest=json.loads(z.read("reference.json"))
        require(manifest["target"]==target and manifest["source_revision"]==SOURCE and manifest["upstream_revision"]==UPSTREAM and manifest["checkpoint_sha256"]==record["checkpoint_sha256"] and manifest["onnx_sha256"]==record["onnx_sha256"] and manifest["catalog_apk_sha256"]==APK_SHA and manifest["seed"]==42,"Reference provenance mismatch")
        for n in NAMES:
            fn=n+".f32";m=manifest["files"][fn]
            require(0<m["bytes"]<=16*1024**2 and z.getinfo(fn).file_size==m["bytes"],"Invalid reference tensor size")
            with z.open(fn) as src,(fixtures/fn).open("xb") as dst:shutil.copyfileobj(src,dst,1024*1024)
            require(sha(fixtures/fn)==m["sha256"],"Reference tensor checksum mismatch")
    model=work/"model";fetch_pair(api,record,model)
    _,spec=verify_specialist(model,catalog,target)
    shapes={"input":(2,spec.samples),"waveform":(2,spec.samples),"spectral":spec.shape,"mask":spec.shape}
    for n,shape in shapes.items():
        path=fixtures/(n+".f32")
        require(path.stat().st_size==math.prod(shape)*4 and np.isfinite(np.fromfile(path,dtype="<f4")).all(),"Invalid reference tensor "+n)
    metrics=parity(SpecialistEngine(model,catalog,target),fixtures)
    require(all(math.isfinite(metrics[k]) and 0<=metrics[k]<=TOL for k in ("spectral_relative_l2","mask_relative_l2","waveform_relative_l2")),"Independent parity rejected")
    atomic_json(output,{"target":target,"status":"passed","metrics":metrics,"reference_sha256":row["sha256"],"checkpoint_sha256":record["checkpoint_sha256"],"onnx_sha256":record["onnx_sha256"],"source_revision":SOURCE,"upstream_revision":UPSTREAM})
def verify_batch(targets,output,metadata):
    tools=runpy.run_path(str(ROOT/"macos/scripts/private-drive-offline.py"))
    folder=tools["private_folder"](drive())
    output.mkdir(parents=True,exist_ok=True)
    report={"scope":"Native ARM64 independent original PyTorch parity; fixed synthetic reference, not physical M4 or real-song quality","architecture":platform.machine(),"requested":targets,"models":[]}
    result=output/"parity-report.json";atomic_json(result,report)
    ready={x["target"]:x for x in json.loads(metadata.read_text())["rows"]}
    with tempfile.TemporaryDirectory(prefix="msp-phase2b-mac-") as td:
        root=Path(td);catalog_file=root/"catalog.json";atomic_json(catalog_file,trusted_catalog(root))
        for target in targets:
            row={"target":target,"status":"missing_reference"}
            if ready.get(target,{}).get("status")=="ready":
                try:
                    with tempfile.TemporaryDirectory(prefix=target+"-",dir=root) as sub:
                        p=Path(sub);m=p/"metadata.json";atomic_json(m,ready[target]);o=p/"result.json"
                        subprocess.run([sys.executable,"-u",__file__,"verify-one","--targets",target,"--catalog",str(catalog_file),"--folder",folder,"--metadata",str(m),"--output",str(o),"--work",str(p)],check=True,timeout=600)
                        row=json.loads(o.read_text())
                except Exception as e:row.update(status="failed",error_type=type(e).__name__)
            report["models"].append(row)
            report["passed"]=sum(x["status"]=="passed" for x in report["models"])
            atomic_json(result,report)
            print(target,row["status"],flush=True)
    require(report["passed"]==len(targets),"One or more independent Mac parity gates did not pass")
def main():
    p=argparse.ArgumentParser()
    p.add_argument("mode",choices=["reference","verify","generate-one","verify-one"])
    p.add_argument("--targets",required=True)
    p.add_argument("--output",type=Path,required=True)
    p.add_argument("--upstream",type=Path)
    p.add_argument("--catalog",type=Path)
    p.add_argument("--metadata",type=Path)
    p.add_argument("--folder")
    p.add_argument("--work",type=Path)
    a=p.parse_args();targets=a.targets.split(",")
    require(len(targets)==len(set(targets)) and set(targets)<=TARGETS and "wind" not in targets,"Only missing specialist targets, no duplicate/wind")
    if a.mode=="reference":generate_batch(targets,a.output,a.upstream)
    elif a.mode=="verify":verify_batch(targets,a.output,a.metadata)
    elif a.mode=="generate-one":generate(targets[0],a.catalog,a.output,a.upstream)
    else:verify_one(targets[0],a.catalog,a.folder,a.work,a.metadata,a.output)
if __name__=="__main__":main()
