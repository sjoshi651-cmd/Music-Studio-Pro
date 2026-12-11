"""Explicit Linux or native macOS CPU graph diagnostics; no production promotion."""
import argparse
import gc
import json
import math
from pathlib import Path
import platform
import resource
import statistics
import subprocess
import sys
import time

from roformer import Engine, SW_STEMS, parity, relative, require, sha, verify_sw
from coreml_graph_opt import verified_candidate
from runtime_profile import Profile, configure

def write(path,data):
    temp=path.with_suffix(".part")
    temp.write_text(json.dumps(data,indent=2,allow_nan=False))
    temp.replace(path)

def check_host(native_mac):
    expected=("darwin","arm64") if native_mac else ("linux","x86_64")
    require((sys.platform,platform.machine())==expected and sys.version_info[:2]==(3,11),"Unexpected diagnostic platform or Python version")

def build_candidate(root,dest,report):
    import onnx
    import onnxruntime as ort
    original,_=verify_sw(root)
    original_digest=sha(original)
    require(not dest.exists(),"Candidate directory already exists")
    data={"status":"incomplete","scope":"CPU-only experimental graph, no CoreML or production approval","platform":sys.platform,"architecture":platform.machine(),"original_graph_sha256":original_digest}
    write(report,data)
    try:
        script=Path(__file__).resolve().parents[1]/"engine/coreml_graph_opt.py"
        proc=subprocess.run([sys.executable,str(script),str(root),str(dest)],capture_output=True,text=True,timeout=360)
        for line in proc.stdout.splitlines():
            if line.startswith("GRAPH_REVIEW "):
                data["concat_review"]=json.loads(line[len("GRAPH_REVIEW "):])
        if proc.returncode==0:
            verified_candidate(root,dest)
            data["method"]="static_empty_concat"
            data["manifest"]=json.loads((dest/"candidate-manifest.json").read_text())
        else:
            # Only the documented no-safe-rewrite case permits this independent CPU fallback.
            require("No provably safe empty Concat input found" in proc.stderr and "concat_review" in data,"Static rewrite failed unexpectedly")
            require(dest.is_dir() and not any(dest.iterdir()),"Unexpected partial graph output")
            data["static_rewrite_status"]="no_safe_rewrite"
            data["method"]="ort_basic_cpu_serialization"
            write(report,data)
            require(ort.__version__=="1.32.0","Pinned ONNX Runtime required")
            p=Profile("diagnostic-basic",min(4,__import__("os").cpu_count() or 1))
            options=configure(ort,p)
            options.optimized_model_filepath=str(dest/"candidate.onnx")
            # External weights keep the protobuf smaller, if the runtime emits them.
            options.add_session_config_entry("session.optimized_model_external_initializers_file_name","weights.data")
            options.add_session_config_entry("session.optimized_model_external_initializers_min_size_in_bytes","1024")
            before=time.monotonic()
            session=ort.InferenceSession(str(original),sess_options=options,providers=["CPUExecutionProvider"])
            require(session.get_providers()==["CPUExecutionProvider"],"Unexpected provider")
            del session
            gc.collect()
            graph=dest/"candidate.onnx"
            require(graph.is_file() and {x.name for x in dest.iterdir()}<={"candidate.onnx","weights.data"},"Unexpected serialized graph files")
            onnx.checker.check_model(str(graph))
            before_model=onnx.load(str(original),load_external_data=False)
            after_model=onnx.load(str(graph),load_external_data=False)
            before_count=len(before_model.graph.node);after_count=len(after_model.graph.node)
            require(after_count<before_count or before_model.SerializeToString()!=after_model.SerializeToString(),"No serialized graph change")
            del before_model,after_model
            members={x.name:{"sha256":sha(x),"bytes":x.stat().st_size} for x in dest.iterdir() if x.is_file()}
            manifest={"original_graph_sha256":original_digest,"candidate_members":members,"nodes_before":before_count,"nodes_after":after_count,"build_seconds":time.monotonic()-before,"scope":"ORT basic CPU serialization, independent reference parity pending; not a CoreML rewrite"}
            write(dest/"candidate-manifest.json",manifest)
            data["manifest"]=manifest
        require(sha(original)==original_digest,"Original model graph changed")
        verify_sw(root)
        data["status"]="candidate_created"
    except Exception as e:
        data.update(status="rejected",error_type=type(e).__name__,reason=str(e)[:300])
        raise
    finally:
        write(report,data)
        print(json.dumps(data,allow_nan=False),flush=True)

def evaluate(root,fixtures,report,dest=None):
    import numpy as np
    import onnxruntime as ort
    require(ort.__version__=="1.32.0","Pinned ONNX Runtime required")
    p=Profile("diagnostic-basic",min(4,__import__("os").cpu_count() or 1))
    start=time.monotonic()
    if dest is None:
        engine=Engine(root,profile=p)
    else:
        graph,spec=verified_candidate(root,dest)
        engine=Engine.__new__(Engine);engine.stems=SW_STEMS
        engine._open(graph,spec,["mask_"+str(i) for i in range(6)],p.threads,p)
    load=time.monotonic()-start
    require(engine.session.get_providers()==["CPUExecutionProvider"],"Expected CPU execution only")
    metrics=parity(engine,fixtures)
    require(set(metrics["stems"])==set(SW_STEMS),"Missing stem reference evidence")
    errs=[metrics["spectral"]]+[row[k] for row in metrics["stems"].values() for k in ("mask_relative_l2","waveform_relative_l2")]
    require(all(math.isfinite(v) and 0<=v<=.001 for v in errs),"Independent reference parity failed")
    audio=np.fromfile(fixtures/"input.f32",dtype="<f4").reshape(2,engine.samples)
    times=[]
    for _ in range(2):
        t=time.monotonic()
        output=list(engine.waveforms(audio))
        times.append(time.monotonic()-t)
        require(len(output)==6,"Missing output")
        del output
    # Private, temporary outputs allow direct original-versus-candidate comparison.
    spectral=engine.dsp.encode(audio)
    masks=engine.masks(spectral)
    out=report.parent.parent/"private-comparison"/("candidate" if dest is not None else "original")
    out.mkdir(parents=True,exist_ok=False)
    for name,mask in zip(SW_STEMS,masks):
        np.save(out/(name+"-mask.npy"),mask,allow_pickle=False)
        np.save(out/(name+"-waveform.npy"),engine.dsp.reconstruct(spectral,mask),allow_pickle=False)
    data={"status":"passed","architecture":platform.machine(),"platform":sys.platform,"threads":p.threads,"reference_parity":metrics,"max_reference_relative_l2":max(errs),"load_seconds":load,"window_seconds":times,"median_seconds":statistics.median(times),"peak_rss_bytes":resource.getrusage(resource.RUSAGE_SELF).ru_maxrss*(1 if sys.platform=="darwin" else 1024)}
    write(report,data)
    print(json.dumps(data,allow_nan=False),flush=True)

def compare(root,reports):
    import numpy as np
    before=json.loads((reports/"original-cpu.json").read_text())
    after=json.loads((reports/"candidate-cpu.json").read_text())
    review=json.loads((reports/"graph-review.json").read_text())
    require(before["status"]==after["status"]=="passed" and review["status"]=="candidate_created","Incomplete graph evidence")
    require(before["platform"]==after["platform"]==sys.platform and before["architecture"]==after["architecture"]==platform.machine() and before["threads"]==after["threads"],"Mixed platform or CPU evidence")
    folder=reports.parent/"private-comparison"
    errors={}
    for stem in SW_STEMS:
        errors[stem]={}
        for kind in ("mask","waveform"):
            name=stem+"-"+kind+".npy"
            errors[stem][kind]=relative(np.load(folder/"candidate"/name,allow_pickle=False),np.load(folder/"original"/name,allow_pickle=False))
    max_error=max(v for row in errors.values() for v in row.values())
    intact=sha(verify_sw(root)[0])==review["original_graph_sha256"]
    passed=intact and math.isfinite(max_error) and 0<=max_error<=.001
    data={"status":"passed" if passed else "rejected","platform":sys.platform,"architecture":platform.machine(),"method":review["method"],"original_integrity":intact,"original_reference_l2":before["max_reference_relative_l2"],"candidate_reference_l2":after["max_reference_relative_l2"],"direct_relative_l2":errors,"max_direct_relative_l2":max_error,"speedup":before["median_seconds"]/after["median_seconds"],"peak_rss_reduction_percent":100*(1-after["peak_rss_bytes"]/before["peak_rss_bytes"]),"production_backend":"original CPU graph","coreml_verified":False,"physical_m4_verified":False}
    write(reports/"graph-comparison.json",data)
    print(json.dumps(data,allow_nan=False),flush=True)
    require(passed,"Derived graph direct parity or original integrity failed")

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--native-mac",action="store_true")
    p.add_argument("mode",choices=("build","original","candidate","compare"))
    p.add_argument("root",type=Path);p.add_argument("fixtures",type=Path)
    p.add_argument("reports",type=Path);p.add_argument("candidate",type=Path)
    a=p.parse_args()
    check_host(a.native_mac)
    if a.mode=="build":build_candidate(a.root,a.candidate,a.reports/"graph-review.json")
    elif a.mode=="original":evaluate(a.root,a.fixtures,a.reports/"original-cpu.json")
    elif a.mode=="candidate":evaluate(a.root,a.fixtures,a.reports/"candidate-cpu.json",a.candidate)
    else:compare(a.root,a.reports)
