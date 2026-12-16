import contextlib,json,os,sys,tempfile,uuid,wave,platform,shutil,io
from pathlib import Path
from unittest.mock import patch
import numpy as np
sys.path.insert(0,str(Path("macos/engine").resolve()))
import desktop_job,desktop_transcription,transcription
from mdx_model_store import install,verify_model
from roformer import sha,SW_STEMS
from midi_window_cache import WindowCache
from mdx23c_five import STEMS

def write(path,data):
    with wave.open(str(path),"wb") as f:
        f.setparams((2,2,44100,len(data),"NONE","not compressed"))
        f.writeframes(data.astype("<i2").tobytes())
def read(path):
    with wave.open(str(path),"rb") as f:return np.frombuffer(f.readframes(f.getnframes()),dtype="<i2").astype(np.int32)

def main():
    inputs=Path(sys.argv[1]).resolve()
    native=sys.platform=="darwin" and platform.machine()=="arm64"
    assert native or sys.platform=="linux"
    # Only architecture guard is adapted in this Linux diagnostic. No production code replacement.
    scope=contextlib.nullcontext() if native else patch.object(platform,"machine",return_value="arm64")
    with tempfile.TemporaryDirectory(dir=os.environ.get("RUNNER_TEMP")) as tmp,scope:
        root=Path(tmp).resolve()
        storage=root/"storage";storage.mkdir()
        model=install(inputs/"mdx23c-5stem-drumsep-fp32.onnx",storage)
        assert verify_model(model)==model
        assert install(model,storage)==model
        bad=root/"bad.onnx";bad.write_bytes(b"invalid")
        try:verify_model(bad)
        except ValueError:pass
        else:raise AssertionError("Invalid model accepted")
        print("PASS model storage exact copy, hash and invalid input rejection",flush=True)
        project=root/"project";project.mkdir()
        parent=project/"AIJobs"/str(uuid.uuid4());parent.mkdir(parents=True)
        frames=44100*4+123
        t=np.arange(frames)/44100
        data=np.stack([3000*np.sin(2*np.pi*110*t),2000*np.sin(2*np.pi*140*t)],axis=1).astype("<i2")
        base={}
        for n in SW_STEMS:
            p=parent/(n+".wav");write(p,data);base[n]=p.relative_to(project).as_posix()
        active=dict(base)
        active.pop("other")
        for n in ("violin","other_residual"):
            p=parent/(n+".wav");write(p,data//2);active[n]=p.relative_to(project).as_posix()
        original={v:sha(project/v) for v in set(base.values())|set(active.values())}
        j=project/"AIJobs"/str(uuid.uuid4());j.mkdir()
        config=dict(project=str(project),assets=str(inputs/"assets"),mode="refine",base=base,active=active,targets=[],drumsep=True,drum_engine="mdx23c",mdx_model=str(model))
        desktop_job.run(config,j)
        result=json.loads((j/"result.json").read_text())
        assert result["base"]==base
        assert set(result["active"])==set(active)-{"drums"}|set(STEMS)|{"drums_residual"}
        assert all(result["active"][n]==v for n,v in active.items() if n!="drums")
        combined=sum((read(project/result["active"][n]) for n in (*STEMS,"drums_residual")))
        assert np.array_equal(combined,read(project/base["drums"]))
        assert all(sha(project/v)==digest for v,digest in original.items())
        assert any(np.any(read(project/result["active"][n])) for n in STEMS)
        print("PASS production MDX23C five-head routing, exact residual and unchanged other tracks",flush=True)
        # Explicit invalid model path must never fall back.
        j2=project/"AIJobs"/str(uuid.uuid4());j2.mkdir()
        try:desktop_job.run(dict(config,mdx_model=str(bad)),j2)
        except ValueError:pass
        else:raise AssertionError("Bad explicit model was accepted")
        assert not (j2/"result.json").exists()
        # Actual desktop worker, cancellation after first persisted inference window.
        analysis=project/"AnalysisJobs";analysis.mkdir()
        midi_config=dict(project=str(project),source=base["piano"],assets=str(inputs/"assets"),original_apk=str(inputs/"original.apk"),mode="midi",bpm=90.,key="C major")
        def newjob():
            p=analysis/str(uuid.uuid4());p.mkdir();return p
        baseline=newjob();desktop_transcription.run(midi_config,baseline)
        paused=newjob();batch=str(uuid.uuid4());midi_config["midi_batch_id"]=batch
        original_publish=desktop_transcription.atomic_json
        def stop_after_window(path,value):
            original_publish(path,value)
            if path.name=="progress.json" and value["stage"]=="Basic Pitch":
                (paused/"cancel").touch()
        try:
            with patch.object(desktop_transcription,"atomic_json",side_effect=stop_after_window):desktop_transcription.run(midi_config,paused)
        except InterruptedError:pass
        else:raise AssertionError("Pause did not interrupt")
        assert not (paused/"result.json").exists()
        files=list((project/"MIDICheckpoints"/batch).rglob("*.npz"))
        assert len(files)==1
        resumed=newjob()
        capture=io.StringIO()
        with contextlib.redirect_stdout(capture):desktop_transcription.run(midi_config,resumed)
        log=capture.getvalue()
        assert "reused=1 inferred=" in log,log
        assert (baseline/"stem.mid").read_bytes()==(resumed/"stem.mid").read_bytes()
        assert json.loads((baseline/"result.json").read_text())==json.loads((resumed/"result.json").read_text())
        assert json.loads((resumed/"result.json").read_text())["noteCount"]>0
        print("PASS paused/resumed real MIDI byte equality; "+log.strip(),flush=True)
        # Corrupt one output cache; only this window may be recomputed.
        files[0].write_bytes(b"corrupt cache")
        repaired=newjob();capture=io.StringIO()
        with contextlib.redirect_stdout(capture):desktop_transcription.run(midi_config,repaired)
        log=capture.getvalue()
        assert "inferred=1" in log,log
        assert (repaired/"stem.mid").read_bytes()==(baseline/"stem.mid").read_bytes()
        print("PASS corrupt window recomputed only; "+log.strip(),flush=True)
        print(json.dumps({"mdx_production":True,"model_storage":True,"midi_window_resume":True,"native_mac_verified":native}),flush=True)
if __name__=="__main__":main()
