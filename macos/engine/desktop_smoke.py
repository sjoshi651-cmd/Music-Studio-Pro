"""Exercise the real desktop job protocol with the verified SW model."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import wave
import numpy as np
from roformer import SW_STEMS,require

def main(root,report):
    with tempfile.TemporaryDirectory() as tmp:
        p=Path(tmp)
        assets=p/"assets"
        (assets/"models").mkdir(parents=True)
        (assets/"models/sw").symlink_to(root/"sw",target_is_directory=True)
        project=p/"project"
        job=project/"AIJobs"/"test"
        job.mkdir(parents=True)
        count=44100
        audio=np.fromfile(root/"fixtures/input.f32",dtype="<f4").reshape(2,-1)[:,:count]
        with wave.open(str(job/"input.wav"),"wb") as f:
            f.setparams((2,2,44100,count,"NONE","not compressed"))
            f.writeframes(np.floor(np.clip(audio,-1,1)*32767+.5).T.astype("<i2").tobytes())
        config=job/"job.json"
        config.write_text(json.dumps({"project":str(project),"assets":str(assets),"mode":"sw"}))
        subprocess.run([sys.executable,"-E","-s","-u",str(Path(__file__).with_name("desktop_job.py")),str(config)],check=True)
        result=json.loads((job/"result.json").read_text())
        progress=json.loads((job/"progress.json").read_text())
        require(set(result["base"])==set(SW_STEMS) and result["base"]==result["active"] and progress["stage"]=="Complete","Invalid desktop result")
        for name,path in result["active"].items():
            with wave.open(str(project/path),"rb") as f:
                require(f.getnframes()==count and len(f.readframes(count))==count*4,"Desktop output alignment failed")
        report.write_text(json.dumps({"stems":list(SW_STEMS),"frames":count,"worker_protocol":"passed","scope":"real SW worker subprocess, not graphical UI automation"},indent=2))
if __name__=="__main__":main(Path(sys.argv[1]),Path(sys.argv[2]))
