"""Isolated experimental graph and local cache benchmark, no production promotion."""
import argparse
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from coreml_evaluation import launch,compare
from roformer import verify_sw

def cache_stats(path):
    files=[p for p in path.rglob("*") if p.is_file() and not p.is_symlink()]
    return {"files":len(files),"bytes":sum(p.stat().st_size for p in files)}

def run(root,fixtures,report,metal):
    verify_sw(root)
    with tempfile.TemporaryDirectory(prefix="studio-graph-eval-") as td:
        folder=Path(td)
        candidate=folder/"candidate"
        results={"production_backend":"CPU","metal":metal,"scope":"Derived graph experimental only; checkpoint RSS is not a continuous peak measurement on timeout. Cache timing includes other session setup. No physical GPU claim."}
        def save():
            report.write_text(json.dumps(results,indent=2))
            print(json.dumps(results),flush=True)
        baseline=launch(root,fixtures,"baseline",600,folder,label="original-cpu")
        results["original_cpu"]=baseline;save()
        if baseline.get("status")=="rejected":raise RuntimeError("CPU baseline failed")
        log=folder/"rewrite.log"
        try:
            with log.open("w") as f:
                proc=subprocess.run([sys.executable,str(Path(__file__).with_name("coreml_graph_opt.py")),str(root),str(candidate)],stdout=f,stderr=f,timeout=360)
            if proc.returncode!=0:raise RuntimeError("Graph build return code "+str(proc.returncode))
            results["rewrite"]=json.loads((candidate/"candidate-manifest.json").read_text())
        except (RuntimeError,subprocess.TimeoutExpired,OSError,ValueError) as e:
            with log.open("rb") as f:
                f.seek(max(0,log.stat().st_size-2500));tail=f.read().decode(errors="replace")
            results["rewrite"]={"status":"rejected","reason":str(e),"diagnostic_tail":tail}
            candidate=None
        save()
        if candidate is not None:
            cpu=launch(root,fixtures,"baseline",600,folder,candidate=candidate,label="derived-cpu")
            results["derived_cpu"]=cpu;save()
            if cpu.get("status")=="rejected":
                candidate=None
        results["graph_used_for_coreml"]="derived" if candidate is not None else "original"
        cache=folder/"cache";cache.mkdir()
        cold=launch(root,fixtures,"coreml-probe",900,folder,candidate=candidate,cache=cache,label="cold-cache")
        results["cold_cache"]=compare(baseline,cold,metal)
        results["cache_after_cold"]=cache_stats(cache);save()
        if results["cache_after_cold"]["files"]>0:
            warm=launch(root,fixtures,"coreml-probe",600,folder,candidate=candidate,cache=cache,parity_only=True,label="warm-cache")
            results["warm_cache"]=warm
            results["cache_after_warm"]=cache_stats(cache)
            if cold.get("session_initialization_seconds") and warm.get("session_initialization_seconds"):
                results["initialization_speedup"]=cold["session_initialization_seconds"]/warm["session_initialization_seconds"]
            elif cold.get("first_reference_parity") and warm.get("session_initialization_seconds"):
                results["initialization_speedup"]=cold["first_reference_parity"]["session_initialization_seconds"]/warm["session_initialization_seconds"]
        else:results["warm_cache"]={"status":"skipped","reason":"No cache files created"}
        save()

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("root",type=Path);p.add_argument("fixtures",type=Path);p.add_argument("report",type=Path);p.add_argument("--metal-report",required=True,type=Path)
    a=p.parse_args();run(a.root,a.fixtures,a.report,json.loads(a.metal_report.read_text()))
