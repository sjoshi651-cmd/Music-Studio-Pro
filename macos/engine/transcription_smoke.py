"""Real-model smoke test using the original Android synthetic test tones."""
import json
import os
from pathlib import Path
import sys
import tempfile
import time
import wave
import zipfile
import numpy as np
from transcription import MODELS, verify_assets, transcribe, identify, write_midi
from desktop_job import APK_SHA
from restore_parity_inputs import download, extract
from google.oauth2.credentials import Credentials
from googleapiclient.discovery import build
from roformer import require

def main(report):
    creds=Credentials(None,refresh_token=os.environ["GOOGLE_REFRESH_TOKEN"],token_uri="https://oauth2.googleapis.com/token",client_id=os.environ["GOOGLE_CLIENT_ID"],client_secret=os.environ["GOOGLE_CLIENT_SECRET"],scopes=["https://www.googleapis.com/auth/drive.file"])
    drive=build("drive","v3",credentials=creds,cache_discovery=False)
    with tempfile.TemporaryDirectory() as td:
        root=Path(td)
        apk=root/"original.apk"
        download(drive,"1TBoQfbHX52eO9V9gfY-qQE8jFNgLBdwi",apk,APK_SHA)
        with zipfile.ZipFile(apk) as z:extract(z,"assets/models/",MODELS,root/"models")
        assets=verify_assets(root/"models",apk)
        apk.unlink()
        def tone(path,rate,samples):
            with wave.open(str(path),"wb") as f:
                f.setparams((1,2,rate,len(samples),"NONE","not compressed"))
                f.writeframes(samples.astype("<i2").tobytes())
        rate=22050;t=np.arange(rate*3)/rate
        pitch=root/"pitch.wav"
        tone(pitch,rate,np.where((t>=.2)&(t<=2.6),(np.sin(2*np.pi*440*t)+.3*np.sin(2*np.pi*880*t))*10000,0))
        before=time.monotonic()
        notes=transcribe(pitch,assets["nmp.onnx"])
        midi_seconds=time.monotonic()-before
        require(any(n.pitch==69 and n.end-n.start>.2 for n in notes),"Expected A4 transcription")
        require(all(0<=n.start<n.end<=3.001 for n in notes),"Invalid note timing")
        midi=root/"tone.mid"
        write_midi(notes,midi)
        require(midi.read_bytes().startswith(b"MThd") and midi.read_bytes().endswith(bytes([0,255,47,0])),"Invalid MIDI output")
        rate=32000;t=np.arange(rate*3)/rate
        classifier=root/"classifier.wav"
        tone(classifier,rate,12000*np.sin(2*np.pi*440*t)*np.exp(-(t%.5)*5))
        before=time.monotonic()
        hits,summary=identify(classifier,assets)
        classifier_seconds=time.monotonic()-before
        result={"basic_pitch":{"notes":len(notes),"A4_detected":True,"midi_bytes":midi.stat().st_size,"seconds":midi_seconds},"classifiers":summary,"classifier_seconds":classifier_seconds,"instrument_hits":hits,"scope":"real models on synthetic tones; no independent reference logits or real-song accuracy benchmark"}
        report.write_text(json.dumps(result,indent=2))
        print(json.dumps(result,indent=2),flush=True)

if __name__=="__main__":main(Path(sys.argv[1]))
