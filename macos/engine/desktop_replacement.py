"""Manual replacement worker. Only confirmed snapshots are used by the future mixer."""
import json
from dataclasses import asdict
from pathlib import Path
import platform
import sys
import wave
from desktop_job import atomic_json, APK_SHA
from roformer import require,sha
from soundfont import ReservedRegistry,render,digest
import zipfile

def run(config,job):
    require(platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Use ARM64 Python 3.11")
    project=Path(config["project"]).resolve(strict=True)
    job=job.resolve(strict=True)
    require(job.parent==project/"ReplacementJobs","Invalid replacement job")
    flag=job/"cancel"
    def cancelled():return flag.exists()
    def check():
        if cancelled():raise InterruptedError("Cancelled")
    def report(stage,done=0,total=0):
        atomic_json(job/"progress.json",{"stage":stage,"done":done,"total":total,"eta_seconds":0})
    def local(relative,folder,extension):
        p=Path(relative)
        require(not p.is_absolute() and ".." not in p.parts,"Invalid project path")
        p=(project/p).resolve(strict=True)
        require(p.is_relative_to(project/folder) and p.is_file() and p.suffix==extension,"Invalid project file")
        return p
    root=Path(config["font_root"]).resolve(strict=True)
    registry=ReservedRegistry(root/"reserved-identities.json")
    sf=Path(config["font"]).resolve(strict=True)
    # Bundled fonts are permitted only from the pinned APK and verified manifest.
    if sf.parent!=root:
        assets=Path(config["assets"]).resolve(strict=True)
        require(sf.parent==assets/"soundfonts" and sf.suffix.lower()==".sf2","SoundFont outside allowed library")
        apk=Path(config["original_apk"]).resolve(strict=True)
        require(sha(apk)==APK_SHA,"Wrong original APK")
        with zipfile.ZipFile(apk) as z:manifest=json.loads(z.read("assets/asset-sha256.json"))
        require(digest(sf,cancelled)==manifest["soundfonts/"+sf.name],"Bundled SoundFont digest mismatch")
    require(sf.suffix.lower()==".sf2","Choose an SF2 bank")
    check();report("Reading SoundFont presets")
    # Learn named/metadata reserved identities from installed banks before listing any standard presets.
    for bank in sorted(root.glob("*.sf2")):
        check()
        if bank.is_symlink() or not bank.is_file():continue
        try:registry.presets(bank,cancelled)
        except (ValueError,OSError):continue
    presets=registry.presets(sf,cancelled)
    mode=config["mode"]
    if mode=="catalog":
        atomic_json(job/"result.json",{"presets":[asdict(p) for p in presets]})
    elif mode=="render":
        source=local(config["source"],"AIJobs",".wav")
        midi=local(config["midi"],"AnalysisJobs",".mid")
        with wave.open(str(source),"rb") as f:
            require((f.getnchannels(),f.getsampwidth(),f.getframerate())==(2,2,44100),"Invalid source PCM")
            frames=f.getnframes()
        selected=[p for p in presets if p.bank==config["bank"] and p.program==config["program"]]
        require(len(selected)==1,"Unavailable or ambiguous preset")
        report("Rendering replacement audio")
        render(Path(config["helper"]),sf,midi,job/"preview.wav",frames,selected[0].bank,selected[0].program,registry,flag)
        check()
        atomic_json(job/"result.json",{"preset":asdict(selected[0]),"font":str(sf),"frames":frames})
    else:raise ValueError("Unknown replacement mode")
    check();report("Complete",1,1)

if __name__=="__main__":
    path=Path(sys.argv[1])
    run(json.loads(path.read_text()),path.parent)
