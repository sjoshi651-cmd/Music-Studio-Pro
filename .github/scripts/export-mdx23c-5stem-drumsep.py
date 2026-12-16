"""Stage 1: export the exact user-approved five-stem MDX23C spectral network.
The app must reproduce the original STFT, ISTFT and demix overlap separately.
Never activate a candidate merely because ONNX export succeeded.
"""
import argparse
import gc
import hashlib
import json
import math
import pathlib
import resource
import sys
import time
import types

import numpy as np
import onnx
import onnxruntime as ort
import torch
from onnx import TensorProto, helper, numpy_helper

CHECKPOINT_SHA = "d96a7ee673899e6ae14a26bfd9679101c691b15269497695fe5c6ee74497cb4e"
UPSTREAM = "cb4779eedeca4f55ba498df8e234e2b5f4b90aaf"
STEMS = ["kick", "snare", "toms", "hh", "cymbals"]

def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()

class SpectralNetwork(torch.nn.Module):
    """Use the original network modules, excluding only STFT and ISTFT."""
    def __init__(self, net):
        super().__init__()
        self.net = net

    def forward(self, spectral):
        n = self.net
        mix = n.cac2cws(spectral)
        first = n.first_conv(mix)
        x = first.transpose(-1, -2)
        skips = []
        for block in n.encoder_blocks:
            x = block.tfc_tdf(x)
            skips.append(x)
            x = block.downscale(x)
        x = n.bottleneck_block(x)
        for block in n.decoder_blocks:
            x = block.upscale(x)
            x = block.tfc_tdf(torch.cat([x, skips.pop()], 1))
        x = x.transpose(-1, -2) * first
        x = n.cws2cac(n.final_conv(torch.cat([mix, x], 1)))
        return x.reshape(1, 5, 4, 1024, 1024)

def report_error(actual, expected, relative_limit, absolute_limit):
    assert actual.shape == expected.shape and np.isfinite(actual).all()
    rows = []
    for i, name in enumerate(STEMS):
        a = actual[0, i].astype(np.float64)
        b = expected[0, i].astype(np.float64)
        rmse = float(np.sqrt(np.mean((a-b)**2)))
        rms = float(np.sqrt(np.mean(b*b)))
        rel = rmse/max(rms, 1e-12)
        assert math.isfinite(rel)
        assert rmse <= absolute_limit + relative_limit*rms, (name, rmse, rms, rel)
        rows.append(dict(stem=name, rmse=rmse, reference_rms=rms, relative_l2=rel))
    return rows

def fp16_storage(source, dest):
    """Compress weight initializers only; explicitly cast to FP32 for CPU ops.
    This is not a claim of FP16 CPU compute or reduced peak RAM.
    """
    graph = onnx.load(str(source))
    existing = {x.name for x in graph.graph.initializer}
    casts = []
    converted = 0
    for x in graph.graph.initializer:
        if x.data_type != TensorProto.FLOAT:
            continue
        values = numpy_helper.to_array(x)
        if values.size < 1024 or not np.isfinite(values).all():
            continue
        with np.errstate(over="ignore", under="ignore"):
            half = values.astype(np.float16)
        if not np.isfinite(half).all():
            continue
        name = x.name
        half_name = name+"__msp_fp16"
        assert half_name not in existing
        x.CopyFrom(numpy_helper.from_array(half, name=half_name))
        casts.append(helper.make_node("Cast",[half_name],[name],to=TensorProto.FLOAT,name=half_name+"_cast"))
        converted += 1
    assert converted > 0
    nodes = list(graph.graph.node)
    del graph.graph.node[:]
    graph.graph.node.extend(casts+nodes)
    onnx.checker.check_model(graph)
    onnx.save_model(graph,str(dest))
    return converted

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--checkpoint",type=pathlib.Path,required=True)
    p.add_argument("--upstream",type=pathlib.Path,required=True)
    p.add_argument("--out",type=pathlib.Path,required=True)
    args=p.parse_args()
    args.out.mkdir(parents=True,exist_ok=True)
    assert args.checkpoint.stat().st_size==437648758 and sha(args.checkpoint)==CHECKPOINT_SHA
    import subprocess
    assert subprocess.check_output(["git","-C",str(args.upstream),"rev-parse","HEAD"],text=True).strip()==UPSTREAM
    # Only import the pinned architecture and config, not the package CLI.
    package=types.ModuleType("mdxnet_infer")
    package.__path__=[str(args.upstream/"src/mdxnet_infer")]
    sys.modules["mdxnet_infer"]=package
    from mdxnet_infer.config import MDX23CConfig
    from mdxnet_infer.model import TFC_TDF_net
    from dataclasses import asdict
    config=MDX23CConfig.drumsep_5stem()
    config_path=args.out/"config-preset.json"
    config_path.write_text(json.dumps(asdict(config),sort_keys=True,indent=2))
    config_sha=sha(config_path)
    a=config.audio
    assert (a.sample_rate,a.num_channels,a.n_fft,a.hop_length,a.dim_f,a.chunk_size)==(44100,2,2048,512,1024,523776)
    assert config.training.instruments==STEMS and not config.training.target_instrument
    assert config.inference.num_overlap==4
    torch.set_num_threads(2)
    torch.set_num_interop_threads(1)
    net=TFC_TDF_net(config,torch.device("cpu")).eval()
    checkpoint=torch.load(args.checkpoint,map_location="cpu",weights_only=True)
    if "state_dict" in checkpoint: checkpoint=checkpoint["state_dict"]
    elif "model_state_dict" in checkpoint: checkpoint=checkpoint["model_state_dict"]
    net.load_state_dict(checkpoint,strict=True)
    del checkpoint
    gc.collect()
    wrapper=SpectralNetwork(net).eval()
    rng=np.random.default_rng(2316)
    t=np.arange(a.chunk_size,dtype=np.float32)/a.sample_rate
    mix=np.zeros((1,2,a.chunk_size),np.float32)
    for pos in np.arange(0.08,11.7,0.43):
        dt=np.maximum(0,t-pos)
        envelope=(t>=pos)*np.exp(-dt*24)
        mix[0,0]+=0.25*np.sin(2*np.pi*65*dt)*envelope
        mix[0,1]+=0.18*np.sin(2*np.pi*110*dt)*envelope
        mix+=rng.normal(0,0.065,mix.shape).astype(np.float32)*envelope
    inputs=[("percussive",mix),("low_level_noise",rng.normal(0,0.003,mix.shape).astype(np.float32)),("silence",np.zeros_like(mix))]
    fixtures=[]
    assert (a.dim_t,config.inference.dim_t,config.inference.normalize)==(1024,512,False)
    # The pinned upstream demix uses audio.chunk_size (not inference.dim_t).
    # Batch one preserves per-example InstanceNorm and avoids doubling activation memory.
    with torch.inference_mode():
        for name,wave in inputs:
            w=torch.from_numpy(wave)
            spec=net.stft(w)
            assert tuple(spec.shape)==(1,4,1024,1024)
            reference=net(w)
            spectral=wrapper(spec)
            decoded=net.stft.inverse(spectral)
            assert tuple(reference.shape)==(1,5,2,a.chunk_size)
            torch.testing.assert_close(decoded,reference,rtol=1e-5,atol=1e-6)
            fixtures.append((name,spec.numpy().copy(),spectral.numpy().copy(),reference.numpy().copy(),wave))
        model=args.out/"mdx23c-5stem-drumsep-fp32.onnx"
        torch.onnx.export(wrapper,torch.from_numpy(fixtures[0][1]),str(model),input_names=["spectral"],output_names=["separated_spectral"],opset_version=17,dynamo=False,do_constant_folding=True)
    onnx.checker.check_model(str(model))
    report=dict(checkpoint_sha256=CHECKPOINT_SHA,config_sha256=config_sha,config_source="pinned upstream drumsep_5stem preset",inference_batch_size=1,reference_window_seconds=523776/44100,upstream_commit=UPSTREAM,stems=STEMS,sample_rate=44100,chunk_samples=523776,fft=2048,hop=512,overlap_count=4,input_shape=[1,4,1024,1024],output_shape=[1,5,4,1024,1024],fixture_scope="synthetic percussive, low-level noise and silence; not real-music quality or Android verification",variants={})
    for variant,path in [("fp32",model),("fp16_weights",args.out/"mdx23c-5stem-drumsep-fp16-weights.onnx")]:
        if variant=="fp16_weights":
            try:
                count=fp16_storage(model,path)
            except Exception as e:
                report["variants"][variant]=dict(status="rejected",error=str(e))
                path.unlink(missing_ok=True)
                continue
        opts=ort.SessionOptions()
        opts.intra_op_num_threads=2
        opts.inter_op_num_threads=1
        opts.enable_cpu_mem_arena=False
        opts.enable_mem_pattern=False
        try:
            session=ort.InferenceSession(str(path),sess_options=opts,providers=["CPUExecutionProvider"])
            assert session.get_inputs()[0].shape==report["input_shape"]
            assert session.get_outputs()[0].shape==report["output_shape"]
            results={}
            for name,spectral,expected,reference,wave in fixtures:
                begin=time.monotonic()
                actual=session.run(["separated_spectral"],{"spectral":spectral})[0]
                elapsed=time.monotonic()-begin
                with torch.inference_mode():
                    decoded=net.stft.inverse(torch.from_numpy(actual)).numpy()
                limit=0.001 if variant=="fp32" else 0.02
                results[name]=dict(seconds=elapsed,spectral=report_error(actual,expected,limit,1e-5),waveform=report_error(decoded,reference,limit,1e-6))
                if name=="percussive":
                    # Independent golden inputs/outputs for subsequent Android DSP/runtime tests.
                    np.savez_compressed(args.out/("fixture-"+variant+".npz"),wave=wave,spectral=spectral,reference_wave=reference,onnx_spectral=actual)
            report["variants"][variant]=dict(status="passed",sha256=sha(path),bytes=path.stat().st_size,fixtures=results)
            if variant=="fp16_weights": report["variants"][variant]["compressed_initializers"]=count
            del session
        except Exception as e:
            if variant=="fp32": raise
            report["variants"][variant]=dict(status="rejected",error=str(e))
            path.unlink(missing_ok=True)
            (args.out/("fixture-"+variant+".npz")).unlink(missing_ok=True)
        gc.collect()
    report["selected_candidate"]="fp16_weights" if report["variants"]["fp16_weights"]["status"]=="passed" else "fp32"
    report["peak_rss_bytes"]=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss*1024
    report["android_verified"]=False
    (args.out/"conversion-report.json").write_text(json.dumps(report,indent=2,allow_nan=False))
    print(json.dumps(report,indent=2,allow_nan=False))

if __name__=="__main__":
    main()
