"""Real FluidSynth synthesis on the original verified bundled GeneralUser bank."""
import json
import os
from pathlib import Path
import sys
import subprocess
import shutil
import tempfile
import time
import wave
import zipfile
import numpy as np
from google.oauth2.credentials import Credentials
from googleapiclient.discovery import build
from restore_parity_inputs import download,extract
from desktop_job import APK_SHA
from roformer import sha,require
from soundfont import ReservedRegistry,render
from transcription import Note,write_midi

def main(helper,report):
    creds=Credentials(None,refresh_token=os.environ["GOOGLE_REFRESH_TOKEN"],token_uri="https://oauth2.googleapis.com/token",client_id=os.environ["GOOGLE_CLIENT_ID"],client_secret=os.environ["GOOGLE_CLIENT_SECRET"],scopes=["https://www.googleapis.com/auth/drive.file"])
    drive=build("drive","v3",credentials=creds,cache_discovery=False)
    with tempfile.TemporaryDirectory() as td:
        root=Path(td);apk=root/"original.apk"
        download(drive,"1TBoQfbHX52eO9V9gfY-qQE8jFNgLBdwi",apk,APK_SHA)
        name="GeneralUser-GS.sf2"
        with zipfile.ZipFile(apk) as z:
            manifest=json.loads(z.read("assets/asset-sha256.json"))
            extract(z,"assets/soundfonts/",[name],root/"fonts")
        sf=root/"fonts"/name
        require(sha(sf)==manifest["soundfonts/"+name],"SoundFont digest mismatch")
        apk.unlink()
        registry=ReservedRegistry(root/"reserved.json")
        presets=registry.presets(sf)
        require({(0,0),(0,40)}<={(p.bank,p.program) for p in presets},"Missing piano or violin")
        cancel=root/"cancel"
        frames=44100
        def run(label,velocity,poly,program):
            midi=root/(label+".mid")
            notes=[Note(0,.5,60,velocity,())]
            if poly:notes.append(Note(0,.5,67,velocity,()))
            write_midi(notes,midi)
            out=root/(label+".wav")
            before=time.monotonic()
            render(helper,sf,midi,out,frames,0,program,registry,cancel)
            elapsed=time.monotonic()-before
            with wave.open(str(out),"rb") as f:
                a=np.frombuffer(f.readframes(frames),dtype="<i2").reshape(-1,2).astype(np.float64)
            require(np.sqrt(np.mean(a[:11025]**2))>1,"Silent synthesis")
            return a,elapsed
        piano,pt=run("piano",100,False,0)
        violin,vt=run("violin",100,False,40)
        quiet,_=run("quiet",35,False,0)
        chord,_=run("chord",100,True,0)
        rms=lambda a:float(np.sqrt(np.mean(a[:11025]**2)))
        require(not np.array_equal(piano,violin),"Preset does not change waveform")
        require(rms(piano)>1.2*rms(quiet),"Velocity response failed")
        def power(a,hz):
            x=a[:16000,0]*np.hanning(16000)
            return float(abs(np.sum(x*np.exp(-2j*np.pi*hz*np.arange(len(x))/44100)))**2)
        require(power(chord,392)>4*power(piano,392) and power(chord,261.63)>.1*power(piano,261.63),"Polyphonic energy test failed")
        cancel.touch()
        out=root/"cancelled.wav"
        try:render(helper,sf,root/"piano.mid",out,frames,0,0,registry,cancel)
        except InterruptedError:pass
        else:raise ValueError("Expected cancellation")
        require(not out.exists(),"Cancelled output published")
        data={"preset_count":len(presets),"frames":frames,"sample_rate":44100,"piano_seconds":pt,"violin_seconds":vt,"piano_rms":rms(piano),"quiet_rms":rms(quiet),"preset_difference":True,"polyphonic_energy":True,"pre_cancel_no_output":True,"scope":"real synthetic MIDI and pinned SF2; no real-song or physical M4 benchmark"}
        project=root/"project"
        source=project/"AIJobs/test/piano.wav";source.parent.mkdir(parents=True)
        shutil.copyfile(root/"piano.wav",source)
        midi=project/"AnalysisJobs/test/stem.mid";midi.parent.mkdir(parents=True)
        shutil.copyfile(root/"piano.mid",midi)
        job=project/"ReplacementJobs/test";job.mkdir(parents=True)
        config={"project":str(project),"font_root":str(sf.parent),"font":str(sf),"mode":"catalog"}
        cfg=job/"job.json";cfg.write_text(json.dumps(config))
        cmd=[sys.executable,"-E","-s","-u",str(Path(__file__).with_name("desktop_replacement.py")),str(cfg)]
        subprocess.run(cmd,check=True)
        catalog=json.loads((job/"result.json").read_text())["presets"]
        require(len(catalog)==len(presets),"Desktop preset catalog mismatch")
        config.update(mode="render",source=str(source.relative_to(project)),midi=str(midi.relative_to(project)),bank=0,program=40,helper=str(helper.resolve()))
        cfg.write_text(json.dumps(config))
        subprocess.run(cmd,check=True)
        result=json.loads((job/"result.json").read_text())
        require(result["frames"]==frames and result["preset"]["program"]==40,"Invalid desktop preview result")
        with wave.open(str(job/"preview.wav"),"rb") as f:
            require(f.getnframes()==frames and f.getframerate()==44100,"Invalid desktop preview audio")
        data["desktop_replacement_protocol"]="passed"
        from best_instrument import rank
        from dataclasses import asdict
        candidates=[{"font":str(sf),"sha256":sha(sf),"preset":asdict(p)} for p in presets if (p.bank,p.program) in {(0,0),(0,40)}]
        ordered=rank(source,midi,"piano",candidates,[],helper,registry,job/"rank-cancel",lambda *a:None)
        require(len(ordered)==2 and ordered[0]["preset"]["program"]==0,"Piano reference must rank piano ahead of violin")
        config.update(mode="best",stem="piano",history={"ranked":ordered,"tried":[]})
        bestjob=project/"ReplacementJobs/best";bestjob.mkdir()
        cfg=bestjob/"job.json";cfg.write_text(json.dumps(config))
        subprocess.run([sys.executable,"-E","-s","-u",str(Path(__file__).with_name("desktop_replacement.py")),str(cfg)],check=True)
        first=json.loads((bestjob/"result.json").read_text())
        require(first["render"]["preset"]["program"]==0 and len(first["history"]["tried"])==1,"Invalid first match")
        config["history"]=first["history"]
        nextjob=project/"ReplacementJobs/next";nextjob.mkdir()
        cfg=nextjob/"job.json";cfg.write_text(json.dumps(config))
        subprocess.run([sys.executable,"-E","-s","-u",str(Path(__file__).with_name("desktop_replacement.py")),str(cfg)],check=True)
        second=json.loads((nextjob/"result.json").read_text())
        require(second["render"]["preset"]["program"]==40 and len(second["history"]["tried"])==2,"Next match repeated or lost history")
        config["history"]=second["history"]
        donejob=project/"ReplacementJobs/exhausted";donejob.mkdir()
        cfg=donejob/"job.json";cfg.write_text(json.dumps(config))
        subprocess.run([sys.executable,"-E","-s","-u",str(Path(__file__).with_name("desktop_replacement.py")),str(cfg)],check=True)
        done=json.loads((donejob/"result.json").read_text())
        require(done["render"] is None and done["history"]==second["history"] and not (donejob/"preview.wav").exists(),"Invalid exhaustion")
        data["best_instrument_protocol"]={"ranked":[c["preset"]["program"] for c in ordered],"first":0,"next":40,"exhausted":True,"scope":"two real presets, synthetic piano reference"}
        report.write_text(json.dumps(data,indent=2));print(json.dumps(data),flush=True)
if __name__=="__main__":main(Path(sys.argv[1]),Path(sys.argv[2]))
