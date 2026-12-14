"""Synthetic FFT allocation stress; no real ONNX model or Apple hardware claim."""
import hashlib,json,resource,subprocess,sys,time
from pathlib import Path


def child(batch,samples):
    import numpy as np
    from roformer import Spec,Spectral
    rng=np.random.default_rng(20261214)
    x=rng.normal(0,.07,(2,samples)).astype(np.float32)
    start=time.monotonic()
    engine=Spectral(Spec(samples),batch)
    z=engine.encode(x)
    mask=rng.normal(0,.3,z.shape).astype(np.float32)
    y=engine.reconstruct(z,mask)
    assert np.isfinite(z).all() and np.isfinite(y).all()
    return {"batch":batch,"samples":samples,"numpy":np.__version__,"spectral_sha256":hashlib.sha256(z.tobytes()).hexdigest(),"waveform_sha256":hashlib.sha256(y.tobytes()).hexdigest(),"seconds":time.monotonic()-start,"peak_rss_bytes":resource.getrusage(resource.RUSAGE_SELF).ru_maxrss*(1 if sys.platform=="darwin" else 1024)}


def main():
    cases=[]
    for samples in (176401,441001,882017):
        rows=[json.loads(subprocess.check_output([sys.executable,__file__,"--child",str(batch),str(samples)],text=True,timeout=120)) for batch in (0,64)]
        a,b=rows
        assert all(a[k]==b[k] for k in ("spectral_sha256","waveform_sha256")),"Bounded FFT changed results"
        reduction=100*(1-b["peak_rss_bytes"]/a["peak_rss_bytes"])
        cases.append({"samples":samples,"exact_parity":True,"baseline":a,"bounded":b,"peak_rss_reduction_percent":reduction})
    assert cases[-1]["peak_rss_reduction_percent"]>0,"Memory stress did not demonstrate a reduction"
    result={"status":"passed","scope":"synthetic DSP only; no real model or native M4 performance claim","cases":cases}
    Path(sys.argv[1]).write_text(json.dumps(result,indent=2)+"\n")
    print(json.dumps(result),flush=True)


if __name__=="__main__":
    if sys.argv[1]=="--child":print(json.dumps(child(int(sys.argv[2]),int(sys.argv[3]))))
    else:main()
