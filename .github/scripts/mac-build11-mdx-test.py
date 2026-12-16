import sys,json
from pathlib import Path
import numpy as np
sys.path.insert(0,str(Path("macos/engine").resolve()))
from mdx23c_five import *
from refinement_ownership import merge_active
def rel(a,b):
    return float(np.linalg.norm(a.astype(np.float64)-b.astype(np.float64))/max(np.linalg.norm(b.astype(np.float64)),1e-12))
def main():
    # Identity overlap on two lengths incl. reflected border and short tail.
    for length in (W//2+13,2*BORDER+123):
        rng=np.random.default_rng(123)
        original=rng.normal(0,.03,(2,length)).astype(np.float32)
        got=[[] for _ in STEMS]
        def read(start,n,border):
            i=np.arange(W);valid=i<n
            if n>W//2:i=reflect(i,n);valid[:]=True
            ix=start+i-border
            if border:ix=reflect(ix,length)
            x=np.zeros((2,W),np.float32);x[:,valid]=original[:,ix[valid]]
            return x
        demix(length,read,lambda x:(x for _ in STEMS),lambda i,b:got[i].append(b.copy()))
        for rows in got:
            result=np.concatenate(rows,axis=1)
            assert result.shape==original.shape and rel(result,original)<1e-6
    old={"kick":"k","drums_residual":"d","violin":"v","other_residual":"o","bass":"b"}
    new={"drums":"base","strings":"s","other_residual":"r","bass":"base-b"}
    assert merge_active(old,new,{"other"})=={"kick":"k","drums_residual":"d","strings":"s","other_residual":"r","bass":"b"}
    print("PASS bounded four-way overlap and independent refinement preservation")
    if len(sys.argv)>1:
        model=Path(sys.argv[1]);fixture=Path(sys.argv[2])
        with np.load(fixture,allow_pickle=False) as f:
            audio=f["wave"][0];spectral=encode(audio);e=rel(spectral,f["spectral"])
            assert e<=.001,e
            engine=FiveStemEngine(model)
            rows=[]
            for i,w in enumerate(engine.predict(audio)):
                err=rel(w,f["reference_wave"][0,i]);assert err<=.001, (STEMS[i],err)
                rows.append({"stem":STEMS[i],"relative_l2":err})
            print("MDX23C_REAL_PARITY",json.dumps({"spectral_relative_l2":e,"heads":rows,"native_mac_verified":False}))
if __name__=="__main__":main()
