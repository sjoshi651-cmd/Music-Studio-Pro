"""Local M4-only SW model benchmark. Does not enable production acceleration."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import platform
import subprocess
import sys
import zipfile

REF_SHA="36e0e8919e49481d202fa3a0e99abfb5496793ec9634335e58342cbf56441741"
MODES={"cpu":"baseline","gpu":"coreml-probe","ane":"coreml-ane-probe",
       "gpu-neuralnetwork":"coreml-neuralnetwork","ane-neuralnetwork":"coreml-ane-neuralnetwork"}

def require(condition,message):
    if not condition: raise ValueError(message)

def sha(path):
    with path.open("rb") as f: return hashlib.file_digest(f,"sha256").hexdigest()

def sysctl(key):
    return subprocess.check_output(["/usr/sbin/sysctl","-n",key],text=True).strip()

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--app",type=Path,default=Path("/Applications/Music Studio Pro.app"))
    p.add_argument("--reference",type=Path,required=True)
    p.add_argument("--output",type=Path,required=True)
    p.add_argument("--mode",choices=MODES,required=True)
    a=p.parse_args()
    require(sys.platform=="darwin" and platform.machine()=="arm64","Native Mac ARM64 required")
    chip=sysctl("machdep.cpu.brand_string");model=sysctl("hw.model")
    require(chip.startswith("Apple M4") and "Virtual" not in model,"M4-class non-virtual Mac required")
    bundle=a.app.resolve()/"Contents/Resources/OfflineBundle"
    python=bundle/"Runtime/python/bin/python3.11"
    require(Path(sys.executable).resolve()==python.resolve(),"Run using the bundled Python")
    from roformer import verify_sw, SW_STEMS
    from runtime_profile import profile
    from coreml_evaluation import child
    root=bundle/"VerifiedAssets/models/sw"
    verify_sw(root)
    require(sha(a.reference)==REF_SHA,"Reference ZIP SHA-256 mismatch")
    out=a.output.expanduser().resolve()
    out.mkdir(parents=True,exist_ok=False)
    fixtures=out/"fixtures";fixtures.mkdir()
    names=["input.f32","spectral.f32"]+[f"{s}-{kind}.f32" for s in SW_STEMS for kind in ("mask","waveform")]
    import shutil
    with zipfile.ZipFile(a.reference) as z:
        require(len(z.namelist())==len(set(z.namelist())),"Duplicate reference members")
        for name in names:
            with z.open("sw-reference/"+name) as src,(fixtures/name).open("xb") as dst:
                shutil.copyfileobj(src,dst,1024*1024)
    name=MODES[a.mode]
    raw=out/"result.json"
    cache=None
    if a.mode!="cpu":
        cache=out/"cache";cache.mkdir()
    # Same process performs actual inference so Instruments can record it.
    print("Physical candidate",chip,model,"PID",__import__("os").getpid(),"mode",name,flush=True)
    child(root,fixtures,raw,name,out,cache=cache)
    data=json.loads(raw.read_text())
    p=profile(name)
    windows=data.get("profiled_window_seconds",[])
    err=data.get("max_reference_relative_l2",float("inf"))
    events=data.get("execution",{}).get("kernel_events",{})
    parity=math.isfinite(err) and 0<=err<=.001
    full=len(windows)==2 and all(math.isfinite(t) and t>0 for t in windows)
    provider=events.get(p.provider,0)>0
    report={"chip":chip,"model":model,"macos":platform.mac_ver()[0],"memory_bytes":int(sysctl("hw.memsize")),
            "reference_sha256":REF_SHA,"mode":a.mode,"compute_units":p.compute_units if a.mode!="cpu" else "CPUOnly",
            "model_format":p.model_format if a.mode!="cpu" else None,
            "functional_passed":parity and full and provider,"hardware_execution_verified":False,
            "hardware_evidence_required":"Review process-attributed GPU or ANE prediction activity in Instruments; provider events alone are insufficient.",
            "production_backend":"CPU","metrics":data}
    (out/"physical-report.json").write_text(json.dumps(report,indent=2)+"\n")
    print(json.dumps({k:v for k,v in report.items() if k!="metrics"},indent=2),flush=True)
    require(report["functional_passed"],"Functional benchmark gate failed")
if __name__=="__main__":main()
