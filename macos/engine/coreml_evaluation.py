"""Isolated reference parity and execution-provider evidence; never enable production GPU."""
import argparse
from collections import Counter
from dataclasses import replace
import json
from pathlib import Path
import platform
import resource
import statistics
import subprocess
import sys
import tempfile
import time

def summarize_trace(path):
    events=json.loads(path.read_text())
    counts=Counter()
    duration=Counter()
    for e in events:
        args=e.get("args") or {}
        provider=args.get("provider")
        if e.get("cat")=="Node" and e.get("ph")=="X" and provider and e.get("name","").endswith("_kernel_time"):
            counts[provider]+=1
            duration[provider]+=max(0,e.get("dur",0))
    return {"kernel_events":dict(counts),"kernel_time_us":dict(duration)}

def child(root,fixtures,report,name,trace_dir):
    import numpy as np
    import onnxruntime as ort
    from roformer import Engine,parity,require
    from runtime_profile import profile
    require(platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Native ARM64 Python 3.11 required")
    require(ort.__version__=="1.32.0","Pinned ONNX runtime required")
    p=replace(profile(name),trace_prefix=str(trace_dir/"ort-trace"))
    start=time.monotonic()
    engine=Engine(root,profile=p)
    load=time.monotonic()-start
    active=engine.session.get_providers()
    metrics=parity(engine,fixtures)
    s=engine.dsp.s
    audio=np.fromfile(fixtures/"input.f32",dtype="<f4").reshape(2,s.samples)
    windows=[]
    for _ in range(2):
        start=time.monotonic()
        outputs=list(engine.waveforms(audio))
        windows.append(time.monotonic()-start)
        require(len(outputs)==6,"Missing output")
        del outputs
    trace=Path(engine.session.end_profiling())
    evidence=summarize_trace(trace)
    require(p.provider in engine.session.get_providers(),"Provider changed")
    result={"profile":name,"threads":p.threads,"available_providers":ort.get_available_providers(),"active_providers":active,
            "requested_provider":p.provider,"load_seconds":load,"profiled_window_seconds":windows,"median_seconds":statistics.median(windows),
            "peak_rss_bytes":resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
            "parity":metrics,"max_reference_relative_l2":max(max(v.values()) for v in metrics["stems"].values()),"execution":evidence}
    report.write_text(json.dumps(result,indent=2))

def compare(baseline,candidate,metal):
    if candidate.get("status")=="rejected":return candidate
    speed=baseline["median_seconds"]/candidate["median_seconds"]
    events=candidate["execution"]["kernel_events"].get("CoreMLExecutionProvider",0)
    gates={"reference_parity":candidate["max_reference_relative_l2"]<=.001,
           "coreml_execution_observed":events>0,
           "speedup_at_least_10_percent":speed>=1.10,
           "metal_device_visible":metal.get("device_count",0)>0}
    return dict(candidate,speedup=speed,gates=gates,status="candidate_for_physical_device_validation" if all(gates.values()) else "rejected")

def launch(root,fixtures,name,timeout,folder):
    trace_dir=folder/name;trace_dir.mkdir()
    report=trace_dir/"result.json"
    command=[sys.executable,"-E","-s","-u",str(Path(__file__).resolve()),str(root.resolve()),str(fixtures.resolve()),str(report),
             "--child",name,"--trace-dir",str(trace_dir)]
    with (trace_dir/"worker.log").open("w") as log:
        try:r=subprocess.run(command,stdout=log,stderr=log,timeout=timeout)
        except subprocess.TimeoutExpired:return {"status":"rejected","reason":"child timeout","timeout_seconds":timeout}
    if r.returncode!=0 or not report.is_file():
        # Diagnostic tail only; never upload full model traces.
        with (trace_dir/"worker.log").open("rb") as f:
            f.seek(max(0,(trace_dir/"worker.log").stat().st_size-2500))
            tail=f.read().decode("utf-8",errors="replace")
        return {"status":"rejected","reason":"child failure","returncode":r.returncode,"diagnostic_tail":tail}
    return json.loads(report.read_text())

def main():
    a=argparse.ArgumentParser()
    a.add_argument("root",type=Path);a.add_argument("fixtures",type=Path);a.add_argument("report",type=Path)
    a.add_argument("--metal-report",type=Path);a.add_argument("--child",choices=["baseline","coreml-probe"])
    a.add_argument("--trace-dir",type=Path)
    args=a.parse_args()
    if args.child:
        child(args.root,args.fixtures,args.report,args.child,args.trace_dir);return
    metal={"device_count":0,"status":"not measured"}
    if args.metal_report and args.metal_report.is_file():metal=json.loads(args.metal_report.read_text())
    with tempfile.TemporaryDirectory(prefix="studio-coreml-") as td:
        folder=Path(td)
        cpu=launch(args.root,args.fixtures,"baseline",600,folder)
        if cpu.get("status")=="rejected":
            args.report.write_text(json.dumps({"baseline":cpu,"metal":metal,"status":"baseline_failed"},indent=2))
            raise RuntimeError("CPU reference evaluation failed")
        gpu=launch(args.root,args.fixtures,"coreml-probe",900,folder)
        report={"baseline":cpu,"coreml":compare(cpu,gpu,metal),"metal":metal,"production_backend":"CPU",
                "scope":"Same host, fixed independent reference, two profiled windows. ORT provider events and Metal device visibility do not prove GPU kernel placement. No M4 speed or ANE claim."}
        args.report.write_text(json.dumps(report,indent=2))
        print(json.dumps(report),flush=True)
if __name__=="__main__":main()
