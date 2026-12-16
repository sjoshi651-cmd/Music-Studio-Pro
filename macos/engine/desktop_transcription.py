"""Desktop per-stem transcription and identification worker, offline."""
import json
from pathlib import Path
import platform
import sys
import time
from desktop_job import atomic_json
from transcription import verify_assets,transcribe,identify,write_midi
from roformer import require,sha
from midi_window_cache import WindowCache

def run(config,job):
    require(platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Use native ARM64 Python 3.11")
    project=Path(config["project"]).resolve(strict=True)
    job=job.resolve(strict=True)
    require(job.parent==project/"AnalysisJobs","Invalid analysis job location")
    relative=Path(config["source"])
    require(not relative.is_absolute() and ".." not in relative.parts,"Invalid source")
    source=(project/relative).resolve(strict=True)
    mode=config["mode"]
    if mode=="identify-original":
        require(source==job/"input.wav" and source.is_file(),"Invalid original analysis source")
    else:
        require(source.is_relative_to(project/"AIJobs") and source.is_file() and source.suffix==".wav","Invalid stem source")
    def cancelled():return (job/"cancel").exists()
    def check():
        if cancelled():raise InterruptedError("Cancelled")
    def progress(stage,done,total):
        nonlocal started,last
        if stage!=last:started=time.monotonic();last=stage
        eta=(time.monotonic()-started)*max(0,total-done)/max(1,done)
        atomic_json(job/"progress.json",{"stage":stage,"done":done,"total":total,"eta_seconds":eta})
    last=None;started=0
    check();progress("Verifying original models",0,0)
    assets=verify_assets(Path(config["assets"])/"models",Path(config["original_apk"]))
    check()
    if mode=="midi":
        checkpoint=None
        if config.get("midi_batch_id"):
            # Bind cache to actual transcriber source hash to invalidate on algorithm changes.
            checkpoint=WindowCache(project,config["midi_batch_id"],source,assets["nmp.onnx"],sha(Path(__file__).with_name("transcription.py")))
        notes=transcribe(source,assets["nmp.onnx"],cancelled,progress,checkpoint)
        if checkpoint is not None:print("MIDI_WINDOW_CACHE reused=%d inferred=%d"%(checkpoint.reused,checkpoint.inferred),flush=True)
        check()
        write_midi(notes,job/"stem.mid",config["bpm"],config.get("key"))
        payload={"noteCount":len(notes),"bpm":config["bpm"],"key":config.get("key") or ""}
    elif mode in ("identify","identify-original"):
        hits,models=identify(source,assets,cancelled,progress)
        payload={"hits":hits,"models":models}
    else:raise ValueError("Unknown analysis mode")
    check()
    atomic_json(job/"result.json",payload)
    progress("Complete",1,1)

if __name__=="__main__":
    path=Path(sys.argv[1])
    run(json.loads(path.read_text()),path.parent)
