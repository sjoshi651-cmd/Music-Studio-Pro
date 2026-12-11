"""Same-run verified SW benchmark; no automatic accelerator activation."""
import argparse
import gc
import json
from pathlib import Path
import statistics
import time
import numpy as np
from roformer import Engine,parity
from runtime_profile import profile

def run(root,fixtures,name,repeats):
    p=profile(name)
    start=time.monotonic()
    engine=Engine(root,profile=p)
    load=time.monotonic()-start
    metrics=parity(engine,fixtures)
    s=engine.dsp.s
    audio=np.fromfile(fixtures/"input.f32",dtype="<f4").reshape(2,s.samples)
    samples=[]
    for _ in range(repeats):
        start=time.monotonic()
        outputs=list(engine.waveforms(audio))
        samples.append(time.monotonic()-start)
        del outputs
    del engine;gc.collect()
    return {"profile":name,"threads":p.threads,"extended":p.extended,"fft_batch_frames":p.fft_batch_frames,"provider_requested":p.provider,"load_seconds":load,"window_seconds":samples,"median_seconds":statistics.median(samples),"max_reference_relative_l2":max(max(v.values()) for v in metrics["stems"].values())}

def main():
    a=argparse.ArgumentParser()
    a.add_argument("root",type=Path);a.add_argument("fixtures",type=Path);a.add_argument("report",type=Path)
    a.add_argument("--coreml",action="store_true");a.add_argument("--repeats",type=int,default=2)
    args=a.parse_args()
    baseline=run(args.root,args.fixtures,"baseline",args.repeats)
    results={"baseline":baseline}
    for name in ["tuned"]+(["coreml-probe"] if args.coreml else []):
        try:
            result=run(args.root,args.fixtures,name,args.repeats)
            result["speedup"]=baseline["median_seconds"]/result["median_seconds"]
            result["passes_speed_gate"]=result["speedup"]>=1.1
            results[name]=result
        except Exception as e:
            results[name]={"status":"rejected","reason":str(e)[:1000]}
    results["scope"]="Hosted ARM64 runner, two steady-state windows, verified reference; provider requested is not proof of GPU execution. Baseline remains default."
    args.report.write_text(json.dumps(results,indent=2));print(json.dumps(results),flush=True)
if __name__=="__main__":main()
