import torch, yaml, inspect, hashlib, pathlib, json, gc, resource
def memory(stage):
    print(stage, 'peak RSS KiB:',resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,flush=True)
    print(pathlib.Path('/proc/meminfo').read_text().splitlines()[:3],flush=True)
import numpy as np
import onnx, onnxruntime as ort
from huggingface_hub import HfApi, hf_hub_download
import sys, subprocess
sys.path.insert(0, '/tmp/mss-training')
from models.bs_roformer.bs_roformer import BSRoformer
pathlib.Path('reports/upstream-revision.txt').write_text(subprocess.check_output(['git','-C','/tmp/mss-training','rev-parse','HEAD'],text=True))
import os
kind="sw"
assert os.environ.get("MODEL_KIND","sw")=="sw", "Only SW conversion is supported"
sources={
 "sw":("FractalSurfer/BS-RoFormer-SW-6stem","2b98254b19bdab07ce225d884ec4aa9dd8aafce1","BS-Rofo-SW-Fixed.ckpt","BS-Rofo-SW-Fixed.yaml","24e7d35ee9c64415673d3fd33e06a67cac2c103c5df6267ba1576459c775916e",699412152,6)
}
repo,rev,checkpoint,config,sha,size,count=sources[kind]
p=pathlib.Path(hf_hub_download(repo,checkpoint,revision=rev))
assert p.stat().st_size==size
with p.open("rb") as f: assert hashlib.file_digest(f,"sha256").hexdigest()==sha
class Loader(yaml.SafeLoader): pass
Loader.add_constructor("tag:yaml.org,2002:python/tuple",lambda l,n:tuple(l.construct_sequence(n)))
cfg=yaml.load(pathlib.Path(hf_hub_download(repo,config,revision=rev)).read_text(),Loader=Loader)
names=list(cfg["training"]["instruments"])
assert len(names)==count and len(set(names))==count
assert names==["bass","drums","other","vocals","guitar","piano"]
args=dict(cfg["model"])
args["flash_attn"]=False
print("Architecture signature:",inspect.signature(BSRoformer),flush=True)
print("Model arguments:",args,flush=True)
# Only omit unsupported options explicitly known to be disabled.
signature=inspect.signature(BSRoformer)
disabled={"linear_transformer_depth":0,"skip_connection":False,"use_torch_checkpoint":False}
omitted={}
for key in list(args):
    if key not in signature.parameters:
        if key in disabled and args[key]==disabled[key]:
            omitted[key]=args.pop(key)
pathlib.Path("reports/architecture.json").write_text(json.dumps({"signature":str(signature),"omitted_disabled_options":omitted,"arguments":args},indent=2))
print("Omitted disabled options:",omitted,flush=True)
model=BSRoformer(**args).eval()
state=torch.load(p,map_location="cpu",weights_only=True)
weights=state.get("state_dict",state)
expected=model.state_dict()
diagnostic={"missing":sorted(set(expected)-set(weights)),"unexpected":sorted(set(weights)-set(expected)),"shape_mismatch":{k:[list(expected[k].shape),list(weights[k].shape)] for k in expected.keys() & weights.keys() if expected[k].shape!=weights[k].shape}}
pathlib.Path("reports/state-compatibility.json").write_text(json.dumps(diagnostic,indent=2))
print("State compatibility:",json.dumps(diagnostic),flush=True)
model.load_state_dict(weights,strict=True)
torch.set_num_threads(2)
torch.manual_seed(42)
# Original production chunk, not a real-song quality test.
del state, weights, expected
gc.collect()
memory('weights loaded')
samples=int(os.environ.get("SW_AUDIO_SAMPLES",str(cfg["audio"]["chunk_size"])))
assert 44100<samples<=int(cfg["audio"]["chunk_size"])
x=torch.randn(1,model.audio_channels,samples)*0.05
print("Android inference chunk samples:",samples,flush=True)
out="reports/"+kind+"-production.onnx"
# Exact checkpoint, full set of output heads. Training chunk is the initial
# memory-bounded Android candidate, not an assertion of recommended inference quality.
assert model.audio_channels==2 and cfg["audio"]["sample_rate"]==44100
assert len(model.mask_estimators)==count
captured={}
h=model.band_split.register_forward_pre_hook(lambda m,inputs: captured.update(spectral=inputs[0].detach()))
reference_masks={}
hooks=[m.register_forward_hook(lambda m,i,o,k=k: reference_masks.update({k:o.detach().cpu()})) for k,m in enumerate(model.mask_estimators)]
with torch.inference_mode(): y=model(x)
h.remove()
for hook in hooks: hook.remove()
assert y.shape==(1,count,2,samples) and torch.isfinite(y).all()
spectral=captured["spectral"]
# Retain the exact independent PyTorch reference for Android, outside release assets.
fixtures=pathlib.Path("sw-reference")
fixtures.mkdir(exist_ok=True)
np.asarray(x.numpy(),dtype="<f4").tofile(fixtures/"input.f32")
np.asarray(spectral.numpy(),dtype="<f4").tofile(fixtures/"spectral.f32")
for i,name in enumerate(names):
    np.asarray(reference_masks[i].numpy(),dtype="<f4").tofile(fixtures/(name+"-mask.f32"))
    np.asarray(y[:,i].numpy(),dtype="<f4").tofile(fixtures/(name+"-waveform.f32"))
class Core(torch.nn.Module):
    def __init__(self,model):
        super().__init__()
        self.model=model
    def forward(self,spectral):
        from einops import rearrange, pack, unpack
        z=self.model.band_split(spectral)
        store=[None]*len(self.model.layers)
        for i,block in enumerate(self.model.layers):
            if len(block)==3:
                linear,time_transformer,freq_transformer=block
                z,ps=pack([z],"b * d")
                z=linear(z)
                z,=unpack(z,ps,"b * d")
            else:
                time_transformer,freq_transformer=block
            if self.model.skip_connection:
                for j in range(i):
                    z=z+store[j]
            z=rearrange(z,"b t f d -> b f t d")
            z,ps=pack([z],"* t d")
            z=time_transformer(z)
            z,=unpack(z,ps,"* t d")
            z=rearrange(z,"b f t d -> b t f d")
            z,ps=pack([z],"* f d")
            z=freq_transformer(z)
            z,=unpack(z,ps,"* f d")
            if self.model.skip_connection:
                store[i]=z
        z=self.model.final_norm(z)
        return tuple(estimator(z) for estimator in self.model.mask_estimators)
core=Core(model).eval()
output_names=["mask_"+str(i) for i in range(count)]
with torch.no_grad():
    torch.onnx.export(core,spectral,out,input_names=["spectral"],output_names=output_names,opset_version=18,dynamo=False,do_constant_folding=False,external_data=True)
onnx.checker.check_model(out)
from einops import rearrange
window=model.stft_window_fn(device=x.device)
stft=torch.stft(rearrange(x,"b s t -> (b s) t"),**model.stft_kwargs,window=window,return_complex=True)
stft=rearrange(stft,"(b s) f t -> b (f s) t",s=model.audio_channels)
stft_kwargs=dict(model.stft_kwargs)
zero_dc=bool(model.zero_dc)
del core,model
gc.collect()
opts=ort.SessionOptions()
opts.intra_op_num_threads=2
opts.enable_cpu_mem_arena=False
opts.enable_mem_pattern=False
opts.graph_optimization_level=ort.GraphOptimizationLevel.ORT_DISABLE_ALL
session=ort.InferenceSession(out,sess_options=opts,providers=["CPUExecutionProvider"])
metrics={}
for i,name in enumerate(names):
    mask=session.run([output_names[i]],{"spectral":spectral.numpy()})[0]
    ref=reference_masks[i].numpy()
    assert mask.shape==ref.shape and np.isfinite(mask).all()
    err=float(np.linalg.norm(mask-ref)/max(np.linalg.norm(ref),1e-12))
    complex_mask=torch.view_as_complex(rearrange(torch.from_numpy(mask),"b t (f c) -> b f t c",c=2).contiguous())
    separated=rearrange(stft*complex_mask,"b (f s) t -> (b s) f t",s=2)
    if zero_dc: separated[:,0]=0
    wave=torch.istft(separated,**stft_kwargs,window=window,length=samples).reshape(1,2,samples)
    wave_error=float(torch.linalg.vector_norm(wave-y[:,i])/torch.linalg.vector_norm(y[:,i]).clamp_min(1e-12))
    assert np.isfinite(err) and np.isfinite(wave_error) and err<0.001 and wave_error<0.001,(name,err,wave_error)
    metrics[name]={"mask_relative_l2":err,"waveform_relative_l2":wave_error}
    print(name,metrics[name],flush=True)
    del mask,ref,complex_mask,separated,wave
# External ONNX data are mandatory for graphs above 2 GiB; hash every file.
graph=onnx.load(out,load_external_data=False)
files={pathlib.Path(out).name}
for tensor in graph.graph.initializer:
    for entry in tensor.external_data:
        if entry.key=="location":
            path=pathlib.Path(entry.value)
            assert not path.is_absolute() and len(path.parts)==1
            files.add(path.name)
hashes={}
for name in sorted(files):
    f=pathlib.Path("reports")/name
    with f.open("rb") as stream: hashes[name]={"sha256":hashlib.file_digest(stream,"sha256").hexdigest(),"bytes":f.stat().st_size}
manifest={"kind":kind,"checkpoint_sha256":sha,"source_revision":rev,"stems":names,"outputs":output_names,"audio_samples":samples,"sample_rate":44100,"channels":2,"stft":stft_kwargs,"zero_dc":zero_dc,"input_shape":list(spectral.shape),"files":hashes,"metrics":metrics,"android_verified":False}
pathlib.Path("reports/manifest.json").write_text(json.dumps(manifest,indent=2))
print("CPU mask and waveform parity passed for",len(names),"outputs")
