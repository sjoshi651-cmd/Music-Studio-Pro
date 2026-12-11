"""Serial, isolated ARM64 specialist smoke/parity gate. No model/audio artifacts uploaded."""
import argparse
import gc
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tempfile
import time
import wave
import numpy as np
from desktop_job import atomic_json,APK_SHA
from roformer import SW_STEMS,require,relative
from specialist import TARGETS,SpecialistEngine,parent_for,output_name,validate_catalog
from specialist_install import approved_catalog,install
from refinement import refine
from runtime_profile import profile

APK_ID="1TBoQfbHX52eO9V9gfY-qQE8jFNgLBdwi"
SAMPLES=176400
def drive():
    from google.oauth2.credentials import Credentials
    from googleapiclient.discovery import build
    creds=Credentials(None,refresh_token=os.environ["GOOGLE_REFRESH_TOKEN"],
        token_uri="https://oauth2.googleapis.com/token",client_id=os.environ["GOOGLE_CLIENT_ID"],
        client_secret=os.environ["GOOGLE_CLIENT_SECRET"],scopes=["https://www.googleapis.com/auth/drive.file"])
    return build("drive","v3",credentials=creds,cache_discovery=False)

def fetch_pair(api,record,root):
    from restore_parity_inputs import download
    root.mkdir()
    for key,digest,name,expected in (
        ("manifest_file_id","manifest_sha256","model-manifest.json",None),
        ("model_file_id","onnx_sha256",record["target"]+"-production.onnx",record["onnx_bytes"])):
        meta=api.files().get(fileId=record[key],fields="size,sha256Checksum").execute(num_retries=2)
        size=int(meta["size"])
        require((0<size<=65536 if expected is None else size==expected),"Unexpected Drive file size")
        require(meta.get("sha256Checksum")==record[digest],"Drive checksum metadata mismatch")
        download(api,record[key],root/name,record[digest])

def pcm(path):
    with wave.open(str(path),"rb") as f:
        require((f.getnchannels(),f.getsampwidth(),f.getframerate(),f.getnframes())==(2,2,44100,SAMPLES),"Invalid smoke WAV")
        raw=f.readframes(SAMPLES)
    require(len(raw)==SAMPLES*4,"Truncated smoke WAV")
    return np.frombuffer(raw,dtype="<i2").astype(np.int32)

def base_audio(root):
    root.mkdir()
    t=np.arange(SAMPLES,dtype=np.float64)/44100
    result={}
    for i,name in enumerate(SW_STEMS):
        a=.035*np.sin(2*np.pi*(110+53*i)*t)+.015*np.sin(2*np.pi*(257+37*i)*t)
        b=.03*np.cos(2*np.pi*(173+41*i)*t)+.01*np.sin(2*np.pi*509*t)
        samples=np.rint(np.stack((a,b),axis=1)*32768).astype("<i2")
        path=root/(name+".wav")
        with wave.open(str(path),"wb") as f:
            f.setparams((2,2,44100,SAMPLES,"NONE","not compressed"))
            f.writeframes(samples.tobytes())
        result[name]=path
    return result

def check_runtime():
    import onnxruntime as ort
    require(sys.platform=="darwin" and platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Native macOS ARM64 Python 3.11 required")
    require(ort.__version__=="1.32.0" and "CPUExecutionProvider" in ort.get_available_providers(),"Pinned CPU runtime required")

def run_profile(root,catalog,target,base,name):
    captured={}
    class Observed(SpecialistEngine):
        def waveforms(self,audio):
            spectral=self.dsp.encode(audio)
            mask=self.masks(spectral)[0]
            result=self.dsp.reconstruct(spectral,mask)
            captured["mask"]=mask.copy()
            captured["waveform"]=result.copy()
            yield result
    p=profile(name)
    before=time.monotonic()
    plan=refine(base,[target],lambda t:Observed(root,catalog,t,profile=p),root.parent.parent/("out-"+name))
    elapsed=time.monotonic()-before
    parent=parent_for(target)
    child=output_name(target)
    require(set(plan.active)==(set(SW_STEMS)-{parent})|{child,parent+"_residual"},"Incorrect refinement mapping")
    require(plan.preserved==base,"Base stems not preserved")
    require(np.array_equal(pcm(plan.active[child])+pcm(plan.active[parent+"_residual"]),pcm(base[parent])),"PCM residual mismatch")
    require(set(captured)=={"mask","waveform"} and np.isfinite(captured["mask"]).all() and np.isfinite(captured["waveform"]).all(),"Invalid actual inference")
    return captured,{"status":"passed","threads":p.threads,"seconds":elapsed,
                     "mask_l2":float(np.linalg.norm(captured["mask"])),
                     "waveform_l2":float(np.linalg.norm(captured["waveform"]))}

def worker(target,catalog_file,root,result):
    check_runtime()
    catalog=validate_catalog(json.loads(catalog_file.read_text()))
    record=next(r for r in catalog["models"] if r["target"]==target)
    report={"target":target,"parent":parent_for(target),"status":"incomplete","stage":"download"}
    atomic_json(result,report)
    fetch_pair(drive(),record,root/"download")
    assets=root/"assets";assets.mkdir()
    install(root/"download",assets,catalog,target)
    shutil.rmtree(root/"download")
    report.update(binary="verified",stage="baseline")
    atomic_json(result,report)
    base=base_audio(root/"base")
    model=assets/"specialists"/target
    a,report["baseline"]=run_profile(model,catalog,target,base,"baseline")
    report["stage"]="tuned"
    atomic_json(result,report)
    gc.collect()
    b,report["tuned"]=run_profile(model,catalog,target,base,"tuned")
    errors={k:relative(b[k],a[k]) for k in a}
    report["relative_l2"]=errors
    report["status"]="passed" if max(errors.values())<=.001 else "parity_rejected"
    report["stage"]="complete"
    atomic_json(result,report)
    require(report["status"]=="passed","Tuned comparison failed")

def suite(report_path,targets):
    from restore_parity_inputs import download
    check_runtime()
    report={"scope":"Real pinned model synthetic refinement smoke and tuned-vs-baseline comparison; NOT independent reference parity or physical M4","requested":targets,"models":[]}
    atomic_json(report_path,report)
    with tempfile.TemporaryDirectory(prefix="msp-specialists-") as td:
        root=Path(td)
        apk=root/"original.apk"
        try:
            download(drive(),APK_ID,apk,APK_SHA)
            catalog=approved_catalog(apk)
        except Exception as e:
            report["setup_error"]=type(e).__name__
            atomic_json(report_path,report)
            raise SystemExit("Pinned APK access/verification failed; inspect OAuth and Drive permissions")
        apk.unlink()
        catalog_file=root/"catalog.json"
        catalog_file.write_text(json.dumps(catalog))
        for target in targets:
            with tempfile.TemporaryDirectory(prefix="model-",dir=root) as tmp:
                folder=Path(tmp);out=folder/"result.json"
                try:
                    proc=subprocess.run([sys.executable,"-E","-s",__file__,"--worker",target,
                         "--catalog",str(catalog_file),"--root",str(folder),"--report",str(out)],
                         timeout=300,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
                    row=json.loads(out.read_text()) if out.exists() else {"target":target}
                    if proc.returncode!=0:
                        row["exit_code"]=proc.returncode
                        if row.get("status") in (None,"incomplete","passed"):row["status"]="failed"
                except subprocess.TimeoutExpired:
                    row=json.loads(out.read_text()) if out.exists() else {"target":target}
                    row["status"]="timeout"
                report["models"].append(row)
                report["passed"]=sum(m.get("status")=="passed" for m in report["models"])
                report["binary_verified"]=sum(m.get("binary")=="verified" for m in report["models"])
                atomic_json(report_path,report)
                print(target,row.get("status"),row.get("stage","startup"),flush=True)
    require(len(report["models"])==len(targets) and report["passed"]==len(targets),"One or more specialist gates did not pass")

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--report",type=Path,required=True)
    p.add_argument("--target",choices=sorted(TARGETS),action="append")
    p.add_argument("--worker",choices=sorted(TARGETS))
    p.add_argument("--catalog",type=Path)
    p.add_argument("--root",type=Path)
    a=p.parse_args()
    if a.worker:
        require(a.catalog is not None and a.root is not None,"Worker parameters required")
        try:
            worker(a.worker,a.catalog,a.root,a.report)
        except Exception as e:
            row=json.loads(a.report.read_text()) if a.report.exists() else {"target":a.worker}
            row["error_type"]=type(e).__name__
            if row.get("status") in (None,"incomplete","passed"):row["status"]="failed"
            atomic_json(a.report,row)
            raise SystemExit(1)
    else:
        targets=a.target or sorted(TARGETS)
        require(len(set(targets))==len(targets),"Repeated target")
        suite(a.report,targets)
if __name__=="__main__":main()
