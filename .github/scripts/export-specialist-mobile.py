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
from models.bs_roformer.attend import Attend
pathlib.Path('reports/upstream-revision.txt').write_text(subprocess.check_output(['git','-C','/tmp/mss-training','rev-parse','HEAD'],text=True))
repo="noblebarkrr/BS-Roformer-MVSep-Mega-53-stems"
rev="0677941f9cdfd891a6bc3336229244e197035327"
import os
target=os.environ["TARGET"]
name="v1/bs_mega_53stem_"+target+"_mvsep"
info=HfApi().model_info(repo,revision=rev,files_metadata=True)
p=pathlib.Path(hf_hub_download(repo,name+".ckpt",revision=rev))
meta=next(s for s in info.siblings if s.rfilename==name+".ckpt")
with p.open("rb") as f: assert hashlib.file_digest(f,"sha256").hexdigest()==meta.lfs.sha256
class Loader(yaml.SafeLoader): pass
Loader.add_constructor("tag:yaml.org,2002:python/tuple",lambda l,n:tuple(l.construct_sequence(n)))
cfg=yaml.load(pathlib.Path(hf_hub_download(repo,name+"_config.yaml",revision=rev)).read_text(),Loader=Loader)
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
samples=176400
assert samples<=int(cfg["audio"]["chunk_size"])
x=torch.randn(1,model.audio_channels,samples)*0.05
print("Production chunk samples:",samples,flush=True)
out="reports/"+target+"-production.onnx"
# Capture the real-valued spectral network boundaries from the verified reference.
# Export only the neural core; complex STFT and synthesis remain outside ONNX.
captured={}
def band_hook(module,inputs):
    captured["spectral"]=inputs[0].detach()
def mask_hook(module,inputs,output):
    captured["mask_input"]=inputs[0].detach()
    captured["mask"]=output.detach()
h=model.band_split.register_forward_pre_hook(band_hook)
masks=list(model.mask_estimators)
assert len(masks)==1
m=masks[0].register_forward_hook(mask_hook)
with torch.inference_mode(): y=model(x)
assert isinstance(y,torch.Tensor) and torch.isfinite(y).all()
print('Reference shape:',list(y.shape),flush=True)
memory('reference complete')
h.remove(); m.remove()
# Trace the exact real-valued operations between band splitting and mask estimation.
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
        return self.model.mask_estimators[0](z)
# Independent upstream reference was computed above. Only the export
# uses tiled queries; each query still attends to every key.
def tiled_attention(self,q,k,v):
    assert not self.training and not self.flash
    scale=self.scale if self.scale is not None else q.shape[-1] ** -0.5
    kt=k.transpose(-2,-1)
    parts=[]
    for start in range(0,q.shape[-2],32):
        sim=torch.matmul(q[...,start:start+32,:],kt)*scale
        parts.append(torch.matmul(sim.softmax(dim=-1),v))
    return torch.cat(parts,dim=-2)
assert any(isinstance(m,Attend) for m in model.modules())
Attend.forward=tiled_attention
core=Core(model).eval()
spectral=captured["spectral"]
with torch.no_grad(): reference_mask=core(spectral)
tiled_error=float(torch.linalg.vector_norm(reference_mask-captured["mask"])/torch.linalg.vector_norm(captured["mask"]).clamp_min(1e-12))
assert tiled_error<0.0002,tiled_error
reference_mask=captured["mask"]
print("Tiled attention versus original upstream mask:",tiled_error,flush=True)
print("Spectral core matches reference mask",flush=True)
del captured
gc.collect()
memory('before export')
with torch.no_grad():
    torch.onnx.export(core,spectral,out,input_names=['spectral'],output_names=['mask'],opset_version=18,dynamo=False,do_constant_folding=False)
memory('export complete')
onnx.checker.check_model(out)
opts=ort.SessionOptions()
opts.intra_op_num_threads=2
opts.enable_cpu_mem_arena=False
opts.enable_mem_pattern=False
opts.graph_optimization_level=ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED
opts.add_session_config_entry("session.disable_prepacking","1")
session=ort.InferenceSession(out,sess_options=opts,providers=["CPUExecutionProvider"])
memory('ORT session ready')
result=session.run(None,{"spectral":spectral.numpy()})[0]
assert result.shape==tuple(reference_mask.shape) and np.isfinite(result).all()
ref=reference_mask.detach().numpy()
error=float(np.linalg.norm(result-ref)/max(np.linalg.norm(ref),1e-12))
print("Relative L2 error:",error,flush=True)
pathlib.Path("reports/parity.json").write_text(json.dumps({"relative_l2":error,"input_shape":list(spectral.shape),"output_shape":list(reference_mask.shape),"diagnostic_only":False,"spectral_core_only":True},indent=2))
assert error<0.001,"ONNX parity failed"
# Reconstruct waveform with the exact upstream STFT convention.
from einops import rearrange
window=model.stft_window_fn(device=x.device)
stft=torch.stft(rearrange(x,"b s t -> (b s) t"),**model.stft_kwargs,window=window,return_complex=True)
stft=rearrange(stft,"(b s) f t -> b (f s) t",s=model.audio_channels)
mask=torch.view_as_complex(rearrange(torch.from_numpy(result),"b t (f c) -> b f t c",c=2).contiguous())
separated=rearrange(stft*mask,"b (f s) t -> (b s) f t",s=model.audio_channels)
if model.zero_dc: separated[:,0]=0
wave=torch.istft(separated,**model.stft_kwargs,window=window,return_complex=False,length=x.shape[-1])
wave=rearrange(wave,"(b s) t -> b 1 s t",s=model.audio_channels)
audio_error=float(torch.linalg.vector_norm(wave-y)/torch.linalg.vector_norm(y).clamp_min(1e-12))
print("Waveform relative L2 error:",audio_error,flush=True)
pathlib.Path("reports/waveform-parity.json").write_text(json.dumps({"relative_l2":audio_error,"stft":model.stft_kwargs,"zero_dc":model.zero_dc,"channels":model.audio_channels},indent=2))
assert audio_error<0.001,"Waveform parity failed"
for name, array in [('input',x.numpy()),('spectral',spectral.numpy()),('mask',reference_mask.numpy()),('waveform',y.numpy())]:
    np.asarray(array,dtype='<f4').tofile('reports/'+name+'.f32')
with open(out,"rb") as f: digest=hashlib.file_digest(f,"sha256").hexdigest()
pathlib.Path("reports/model-manifest.json").write_text(json.dumps({"target":target,"source_revision":rev,"onnx_sha256":digest,"onnx_bytes":pathlib.Path(out).stat().st_size,"input_shape":list(spectral.shape),"output_shape":list(reference_mask.shape),"audio_samples":samples,"sample_rate":cfg["audio"]["sample_rate"],"stft":model.stft_kwargs,"zero_dc":model.zero_dc,"channels":model.audio_channels,"mask_error":error,"waveform_error":audio_error,"diagnostic_only":False,"runtime_profile":"mobile-fp32-q32-4s-v1","checkpoint_sha256":meta.lfs.sha256,"attention_relative_l2":tiled_error},indent=2))
