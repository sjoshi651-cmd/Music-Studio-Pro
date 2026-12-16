"""Offline readiness report. Verification is not model inference or performance evidence."""
import argparse
import json
from pathlib import Path
import platform
import subprocess
import sys
import zipfile
import hashlib

def sha(path):
    with path.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()

def check_report(apk,assets,helper=None,all_specialists=False,require_mdx=False):
    report={"scope":"Offline file and runtime readiness only; no model inference","checks":{}}
    checks=report["checks"]
    def record(name,fn):
        try:
            result=fn()
            checks[name]={"status":"passed","detail":result}
        except Exception as e:
            checks[name]={"status":"failed","detail":str(e)[:500]}
    def runtime():
        import numpy as np
        import onnxruntime as ort
        if not (sys.platform=="darwin" and platform.machine()=="arm64" and sys.version_info[:2]==(3,11) and np.__version__=="2.2.6" and ort.__version__=="1.32.0" and "CPUExecutionProvider" in ort.get_available_providers()):
            raise ValueError("Use the pinned native macOS ARM64 Python 3.11 environment")
        return {"numpy":np.__version__,"onnxruntime":ort.__version__,"providers":ort.get_available_providers()}
    record("runtime",runtime)
    catalog=None
    manifest=None
    try:
        from specialist_install import approved_catalog
        catalog=approved_catalog(apk)
        with zipfile.ZipFile(apk) as z:manifest=json.loads(z.read("assets/asset-sha256.json"))
        checks["pinned_apk"]={"status":"passed","detail":"53 approved catalog records"}
    except Exception as e:
        checks["pinned_apk"]={"status":"failed","detail":str(e)[:500]}
    def verify_bundled():
        if manifest is None:raise ValueError("Pinned APK verification required")
        root=assets.resolve(strict=True)
        for name,digest in manifest.items():
            p=(root/name).resolve(strict=True)
            if not p.is_relative_to(root) or not p.is_file() or sha(p)!=digest:raise ValueError("Invalid bundled asset: "+name)
        from roformer import verify_sw
        verify_sw(root/"models/sw")
        from drumsep import BYTES,SHA
        drum=root/"models/drumsep_v2.onnx"
        if drum.stat().st_size!=BYTES or sha(drum)!=SHA:raise ValueError("DrumSep integrity failed")
        from transcription import verify_assets
        verify_assets(root/"models",apk)
        return {"asset_records":len(manifest)}
    record("bundled_assets",verify_bundled)
    if require_mdx:
        def mdx():
            from mdx_model_store import verify_model,NAME,MODEL_SHA
            p=verify_model(assets/"models"/NAME)
            return {"bytes":p.stat().st_size,"sha256":MODEL_SHA}
        record("mdx23c_fp32",mdx)
    if all_specialists:
        def specialists():
            if catalog is None:raise ValueError("Pinned APK verification required")
            from specialist import TARGETS,verify_specialist
            root=assets.resolve(strict=True)
            ok=[];failed={}
            for target in sorted(TARGETS):
                try:
                    folder=(root/"specialists"/target).resolve(strict=True)
                    if not folder.is_relative_to(root):raise ValueError("Specialist folder escapes library")
                    verify_specialist(folder,catalog,target);ok.append(target)
                except Exception as e:failed[target]=str(e)[:160]
            return {"verified":len(ok),"failed":failed}
        record("specialists",specialists)
        row=checks["specialists"]
        if row["status"]=="passed" and row["detail"]["verified"]!=53:row["status"]="failed"
    else:checks["specialists"]={"status":"not_requested"}
    if helper is not None:
        def synth():
            if not helper.is_file():raise ValueError("Missing native helper")
            result=subprocess.run([str(helper.resolve()),"--self-test"],capture_output=True,text=True,timeout=15,check=True)
            data=json.loads(result.stdout)
            if data.get("status")!="ok":raise ValueError("FluidSynth helper self-test failed")
            return data
        record("fluidsynth",synth)
    else:checks["fluidsynth"]={"status":"not_requested"}
    report["ready_for_requested_scope"]=all(v["status"]!="failed" for v in checks.values())
    return report

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--apk",type=Path,required=True)
    p.add_argument("--assets",type=Path,required=True)
    p.add_argument("--helper",type=Path)
    p.add_argument("--all-specialists",action="store_true")
    p.add_argument("--require-mdx",action="store_true")
    a=p.parse_args()
    report=check_report(a.apk,a.assets,a.helper,a.all_specialists,a.require_mdx)
    print(json.dumps(report,indent=2))
    if not report["ready_for_requested_scope"]:raise SystemExit(1)
if __name__=="__main__":main()
