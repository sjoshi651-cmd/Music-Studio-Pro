"""Conservative CPU tuning and explicit experimental accelerator probe policy."""
from dataclasses import dataclass
import os
import subprocess

@dataclass(frozen=True)
class Profile:
    name:str
    threads:int
    extended:bool=False
    provider:str="CPUExecutionProvider"
    trace_prefix:str|None=None
    model_format:str="MLProgram"
    compute_units:str="CPUAndGPU"
    cache_dir:str|None=None
    fft_batch_frames:int=0

def memory_bytes():
    try:return int(subprocess.check_output(["/usr/sbin/sysctl","-n","hw.memsize"],text=True,timeout=2).strip())
    except (OSError,ValueError,subprocess.SubprocessError):return 0

def profile(name="baseline",cores=None,memory=None):
    cores=max(1,cores if cores is not None else os.cpu_count() or 1)
    if name=="baseline":return Profile(name,min(4,cores))
    if name=="tuned":
        memory=memory_bytes() if memory is None else memory
        # Keep memory-safe settings; do not assume available unified memory.
        return Profile(name,min(6 if memory>=16*1024**3 else 3 if memory>=8*1024**3 else 2,cores),memory>=16*1024**3,fft_batch_frames=64)
    if name in ("coreml-probe","coreml-neuralnetwork","coreml-ane-probe","coreml-ane-neuralnetwork"):
        return Profile(name,min(4,cores),False,"CoreMLExecutionProvider",model_format="NeuralNetwork" if name.endswith("neuralnetwork") else "MLProgram",compute_units="CPUAndNeuralEngine" if name.startswith("coreml-ane-") else "CPUAndGPU")
    raise ValueError("Unknown runtime profile")

def configure(ort,p):
    options=ort.SessionOptions()
    options.intra_op_num_threads=p.threads
    options.inter_op_num_threads=1
    options.enable_mem_pattern=False
    options.enable_cpu_mem_arena=False
    options.graph_optimization_level=ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED if p.extended else ort.GraphOptimizationLevel.ORT_ENABLE_BASIC
    options.add_session_config_entry("session.disable_prepacking","1")
    options.add_session_config_entry("session.intra_op.allow_spinning","0")
    if p.trace_prefix is not None:
        options.enable_profiling=True
        options.profile_file_prefix=p.trace_prefix
    return options

def providers(ort,p):
    if p.provider=="CPUExecutionProvider":return ["CPUExecutionProvider"]
    if p.provider not in ort.get_available_providers():raise RuntimeError("Core ML provider unavailable")
    # FP32-oriented probe only. Core ML may partition graph and fall back to CPU.
    options={"MLComputeUnits":p.compute_units,"ModelFormat":p.model_format,"RequireStaticInputShapes":"1","EnableOnSubgraphs":"0"}
    if p.cache_dir is not None:options["ModelCacheDirectory"]=p.cache_dir
    return [("CoreMLExecutionProvider",options),"CPUExecutionProvider"]
