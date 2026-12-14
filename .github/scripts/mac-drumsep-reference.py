"""Numerical DrumSep comparison using shipped Mac workers and unchanged Kotlin DSP.
Same pinned ONNX graph with separately generated Kotlin spectral input and inverse FFT.
No claim of independent original trained-checkpoint or physical M4 parity.
"""
import argparse,json,math,platform,subprocess,sys,tempfile
from pathlib import Path
import numpy as np
import onnxruntime as ort

def require(condition,message):
    if not condition:raise ValueError(message)

def main():
    p=argparse.ArgumentParser()
    p.add_argument("app",type=Path)
    p.add_argument("jar",type=Path)
    p.add_argument("report",type=Path)
    a=p.parse_args()
    resource=a.app/"Contents/Resources"
    sys.path.insert(0,str(resource/"Engine"))
    from drumsep import DrumEngine,DrumSpectral,STEMS,W,B,F,SHA
    from roformer import relative,sha
    bundle=resource/"OfflineBundle"
    require(sys.platform=="darwin" and platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Native ARM64 Python required")
    require(ort.__version__=="1.32.0" and np.__version__=="2.2.6","Pinned runtime required")
    require(Path(sys.executable).resolve().is_relative_to(bundle.resolve()),"Use bundled runtime")
    model=bundle/"VerifiedAssets/models/drumsep_v2.onnx"
    require(sha(model)==SHA,"DrumSep digest mismatch")
    a.report.parent.mkdir(parents=True,exist_ok=True)
    report={"scope":"Kotlin DSP reference plus separate CPU ONNX session; exact shipped graph and worker; not original checkpoint parity","status":"incomplete","model_sha256":SHA,"cases":[]}
    def save():a.report.write_text(json.dumps(report,indent=2)+"\n")
    save()
    with tempfile.TemporaryDirectory(prefix="msp-drum-kotlin-") as d:
        root=Path(d)
        def kotlin(mode,x,shape):
            src=root/"input.f32";dst=root/"output.f32"
            np.asarray(x,dtype="<f4").tofile(src)
            dst.unlink(missing_ok=True)
            subprocess.run(["java","-jar",str(a.jar.resolve()),mode,str(src),str(dst)],check=True,timeout=180)
            y=np.fromfile(dst,dtype="<f4").reshape(shape)
            require(np.isfinite(y).all(),"Invalid Kotlin reference")
            return y
        # Two deliberately different stereo inputs exercise reflection, phase,
        # nonstationary transients and distinct channel values.
        t=np.arange(W,dtype=np.float64)/44100
        rng=np.random.default_rng(725)
        mix=np.stack((.025*np.sin(2*np.pi*83*t)*np.exp(-(t%.5)*21)+.004*rng.standard_normal(W),
                      .018*np.cos(2*np.pi*141*t)*np.exp(-(t%.37)*17)+.003*rng.standard_normal(W))).astype(np.float32)
        mix[:,0]+=[.055,-.035];mix[:,-1]+=[-.032,.049]
        cases={"stereo_transients":mix,"silence":np.zeros_like(mix)}
        # Separate reference session does not use DrumEngine or DrumSpectral.
        options=ort.SessionOptions();options.intra_op_num_threads=1;options.inter_op_num_threads=1
        options.enable_mem_pattern=False;options.enable_cpu_mem_arena=False
        session=ort.InferenceSession(str(model),sess_options=options,providers=["CPUExecutionProvider"])
        refs={}
        for name,audio in cases.items():
            mag=kotlin("encode",audio,(1,4,B,F))
            freq,temporal=session.run(["freq_out","time_out"],{"mix":audio[None],"mag":mag})
            require(freq.shape==(1,4,4,B,F) and temporal.shape==(1,4,2,W),"Reference output shape")
            waves=[kotlin("decode",freq[0,i],(2,W))+temporal[0,i] for i in range(4)]
            refs[name]=(mag,waves)
        del session,freq,temporal
        engine=DrumEngine(model)
        for name,audio in cases.items():
            mag,waves=refs[name]
            actual=engine.spectral.encode(audio)
            outputs=list(engine.waveforms(audio))
            require(len(outputs)==4,"Missing drum outputs")
            metrics={"spectral_relative_l2":relative(actual,mag),"stems":{}}
            for n,x,y in zip(STEMS,outputs,waves):
                metrics["stems"][n]={"relative_l2":relative(x,y),"max_absolute_error":float(np.max(np.abs(x-y))),"reference_peak":float(np.max(np.abs(y)))}
            if name!="silence":
                require(all(v["reference_peak"]>0 for v in metrics["stems"].values()),"Uninformative reference stem")
            # A truly zero reference is handled by an absolute limit.
            passed=metrics["spectral_relative_l2"]<=.001 and all(
                v["relative_l2"]<=.001 if v["reference_peak"]>1e-8 else v["max_absolute_error"]<=1e-7
                for v in metrics["stems"].values())
            report["cases"].append({"case":name,"passed":passed,**metrics});save()
            print(name,json.dumps(metrics),flush=True)
            require(passed,"DrumSep Kotlin reference parity rejected")
        report["status"]="passed";save()
if __name__=="__main__":main()
