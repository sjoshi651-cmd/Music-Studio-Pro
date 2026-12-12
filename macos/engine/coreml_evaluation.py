"""Isolated reference parity and execution-provider evidence; never enable production GPU."""
import argparse
from collections import Counter
from dataclasses import replace
import json
from pathlib import Path
import platform
import re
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

class Stages:
    """Atomically preserve last entered phase and completed timings across child death."""
    def __init__(self,path):
        self.path=path;self.start=time.monotonic();self.previous=None;self.entered=self.start;self.completed=[]
    def mark(self,name):
        now=time.monotonic()
        if self.previous is not None:self.completed.append({"stage":self.previous,"seconds":now-self.entered})
        self.previous=name;self.entered=now
        data={"stage":name,"entered_after_seconds":now-self.start,"completed":self.completed,"peak_rss_bytes_at_checkpoint":resource.getrusage(resource.RUSAGE_SELF).ru_maxrss}
        tmp=self.path.with_suffix(".part")
        tmp.write_text(json.dumps(data));tmp.replace(self.path)
        print("STAGE",name,flush=True)

def small_graph(trace_dir,p,stages):
    import numpy as np
    import onnxruntime as ort
    import onnx
    from onnx import helper,TensorProto,numpy_helper
    from runtime_profile import configure,providers
    from roformer import require
    stages.mark("small_model_generation")
    x=np.arange(1024,dtype=np.float32).reshape(32,32)/1024-.5
    w=np.eye(32,dtype=np.float32)*.75
    model=helper.make_model(helper.make_graph(
        [helper.make_node("MatMul",["x","w"],["z"]),helper.make_node("Relu",["z"],["y"])],
        "coreml_sanity",[helper.make_tensor_value_info("x",TensorProto.FLOAT,[32,32])],
        [helper.make_tensor_value_info("y",TensorProto.FLOAT,[32,32])],[numpy_helper.from_array(w,"w")]),
        opset_imports=[helper.make_opsetid("",17)],ir_version=9)
    onnx.checker.check_model(model)
    path=trace_dir/"small.onnx";onnx.save(model,path)
    stages.mark("small_session_initialization")
    before=time.monotonic()
    session=ort.InferenceSession(str(path),sess_options=configure(ort,p),providers=providers(ort,p))
    session.disable_fallback()
    require(p.provider in session.get_providers(),"Core ML provider unavailable")
    load=time.monotonic()-before
    stages.mark("small_first_inference")
    before=time.monotonic()
    out=session.run(["y"],{"x":x})[0]
    elapsed=time.monotonic()-before
    error=float(np.linalg.norm(out-np.maximum(x@w,0))/np.linalg.norm(np.maximum(x@w,0)))
    require(np.isfinite(error) and error<=.001,"Small model parity failed")
    stages.mark("small_profile_collection")
    evidence=summarize_trace(Path(session.end_profiling()))
    return {"status":"passed" if evidence["kernel_events"].get("CoreMLExecutionProvider",0)>0 else "rejected",
            "model_format":p.model_format,"initialization_seconds":load,"first_inference_seconds":elapsed,
            "relative_l2":error,"execution":evidence,"scope":"Synthetic MatMul/Relu only"}

def child(root,fixtures,report,name,trace_dir,small=False,candidate=None,cache=None,parity_only=False):
    stages=Stages(trace_dir/"stages.json")
    stages.mark("runtime_import")
    import numpy as np
    import onnxruntime as ort
    from roformer import Engine,parity,require,verify_sw,SW_STEMS
    from runtime_profile import profile
    require(platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Native ARM64 Python 3.11 required")
    require(ort.__version__=="1.32.0","Pinned ONNX runtime required")
    p=replace(profile(name),trace_prefix=str(trace_dir/"ort-trace"),cache_dir=str(cache.resolve()) if cache is not None else None)
    if small:
        result=small_graph(trace_dir,p,stages)
    else:
        stages.mark("model_checksum_verification")
        start=time.monotonic()
        if candidate is None:graph,spec=verify_sw(root)
        else:
            from coreml_graph_opt import verified_candidate
            graph,spec=verified_candidate(root,candidate)
        verification=time.monotonic()-start
        # Separate the verified model hash scan from ORT session initialization.
        # ORT initialization includes graph partitioning, conversion, compilation and load.
        stages.mark("session_initialization")
        start=time.monotonic()
        engine=Engine.__new__(Engine);engine.stems=SW_STEMS
        engine._open(graph,spec,[f"mask_{i}" for i in range(6)],p.threads,p)
        load=time.monotonic()-start
        active=engine.session.get_providers()
        metrics=parity(engine,fixtures,stage=stages.mark)
        partial={"parity":metrics,"max_reference_relative_l2":max(max(v.values()) for v in metrics["stems"].values()),"session_initialization_seconds":load,"first_inference_seconds":metrics["inference_seconds"]}
        (trace_dir/"parity.json").write_text(json.dumps(partial))
        stages.mark("warm_input_preparation")
        s=engine.dsp.s
        audio=np.fromfile(fixtures/"input.f32",dtype="<f4").reshape(2,s.samples)
        windows=[]
        for i in range(0 if parity_only else 2):
            stages.mark("warm_window_"+str(i+1))
            start=time.monotonic()
            outputs=list(engine.waveforms(audio))
            windows.append(time.monotonic()-start)
            require(len(outputs)==6,"Missing output")
            del outputs
        stages.mark("profiling_collection")
        evidence=summarize_trace(Path(engine.session.end_profiling()))
        require(p.provider in engine.session.get_providers(),"Provider changed")
        result={"profile":name,"model_format":p.model_format if p.provider!="CPUExecutionProvider" else None,
                "threads":p.threads,"available_providers":ort.get_available_providers(),"active_providers":active,
                "requested_provider":p.provider,"verification_seconds":verification,"session_initialization_seconds":load,
                "first_inference_seconds":metrics["inference_seconds"],"profiled_window_seconds":windows,"median_seconds":statistics.median(windows) if windows else None,
                "peak_rss_bytes":resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
                "parity":metrics,"max_reference_relative_l2":max(max(v.values()) for v in metrics["stems"].values()),"execution":evidence}
    stages.mark("complete")
    result["stage_timings"]=json.loads(stages.path.read_text())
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

def log_evidence(path):
    result={"partition_reports":[],"zero_dimension_warnings":0}
    if not path.is_file():return result
    pattern=re.compile(r"number of partitions supported by CoreML: (\d+) number of nodes in the graph: (\d+) number of nodes supported by CoreML: (\d+)")
    with path.open(errors="replace") as f:
        for line in f:
            m=pattern.search(line)
            if m:result["partition_reports"].append({"partitions":int(m[1]),"graph_nodes":int(m[2]),"supported_nodes":int(m[3])})
            if "CoreML does not support shapes with dimension values of 0" in line:result["zero_dimension_warnings"]+=1
    return result

def failure_details(trace_dir,reason,**extra):
    stage=trace_dir/"stages.json"
    data=json.loads(stage.read_text()) if stage.is_file() else {"stage":"before_first_checkpoint","completed":[]}
    log=trace_dir/"worker.log"
    tail=""
    if log.is_file():
        with log.open("rb") as f:
            f.seek(max(0,log.stat().st_size-2500))
            tail=f.read().decode("utf-8",errors="replace")
    partial=trace_dir/"parity.json"
    return {"status":"rejected","reason":reason,"last_stage":data["stage"],"stage_timings":data,"diagnostic_tail":tail,"graph_diagnostics":log_evidence(log),"first_reference_parity":json.loads(partial.read_text()) if partial.is_file() else None,**extra}

def launch(root,fixtures,name,timeout,folder,small=False,candidate=None,cache=None,parity_only=False,label=None):
    trace_dir=folder/(label or name+("-small" if small else ""));trace_dir.mkdir()
    report=trace_dir/"result.json"
    command=[sys.executable,"-E","-s","-u",str(Path(__file__).resolve()),str(root.resolve()),str(fixtures.resolve()),str(report),
             "--child",name,"--trace-dir",str(trace_dir)]+(["--small"] if small else [])
    if candidate is not None:command+=["--candidate",str(candidate.resolve())]
    if cache is not None:command+=["--cache",str(cache.resolve())]
    if parity_only:command+=["--parity-only"]
    with (trace_dir/"worker.log").open("w") as log:
        try:r=subprocess.run(command,stdout=log,stderr=log,timeout=timeout)
        except subprocess.TimeoutExpired:return failure_details(trace_dir,"child timeout",timeout_seconds=timeout)
    if r.returncode!=0 or not report.is_file():
        return failure_details(trace_dir,"child failure",returncode=r.returncode)
    result=json.loads(report.read_text());result["graph_diagnostics"]=log_evidence(trace_dir/"worker.log");return result

def main():
    a=argparse.ArgumentParser()
    a.add_argument("root",type=Path);a.add_argument("fixtures",type=Path);a.add_argument("report",type=Path)
    a.add_argument("--metal-report",type=Path);a.add_argument("--child",choices=["baseline","coreml-probe","coreml-neuralnetwork","coreml-ane-probe","coreml-ane-neuralnetwork"])
    a.add_argument("--trace-dir",type=Path);a.add_argument("--small",action="store_true")
    a.add_argument("--candidate",type=Path);a.add_argument("--cache",type=Path);a.add_argument("--parity-only",action="store_true")
    args=a.parse_args()
    if args.child:
        child(args.root,args.fixtures,args.report,args.child,args.trace_dir,args.small,args.candidate,args.cache,args.parity_only);return
    metal={"device_count":0,"status":"not measured"}
    if args.metal_report and args.metal_report.is_file():metal=json.loads(args.metal_report.read_text())
    with tempfile.TemporaryDirectory(prefix="studio-coreml-") as td:
        folder=Path(td)
        cpu=launch(args.root,args.fixtures,"baseline",600,folder)
        if cpu.get("status")=="rejected":
            args.report.write_text(json.dumps({"baseline":cpu,"metal":metal,"status":"baseline_failed"},indent=2))
            raise RuntimeError("CPU reference evaluation failed")
        results={}
        for name,limit in (("coreml-probe",900),("coreml-neuralnetwork",600)):
            small=launch(args.root,args.fixtures,name,90,folder,small=True)
            print("SMALL",name,json.dumps(small),flush=True)
            full=launch(args.root,args.fixtures,name,limit,folder)
            results[name]={"small_model":small,"full_model":compare(cpu,full,metal)}
            partial={"baseline":cpu,"candidates":results,"metal":metal,"production_backend":"CPU",
                     "scope":"Fixed reference, two profiled windows. Session initialization includes graph conversion/compilation/load; first inference may include lazy compilation. ORT provider events do not prove GPU kernel placement."}
            args.report.write_text(json.dumps(partial,indent=2))
            print("FORMAT",name,json.dumps(results[name]),flush=True)
        report=partial
        args.report.write_text(json.dumps(report,indent=2))
        print(json.dumps(report),flush=True)
if __name__=="__main__":main()
