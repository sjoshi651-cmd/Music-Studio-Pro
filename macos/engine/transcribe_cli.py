"""Local developer CLI for verified transcription and instrument identification."""
import argparse
from dataclasses import asdict
import json
from pathlib import Path
import platform
import sys
import time
from transcription import verify_assets,transcribe,identify,write_midi
from roformer import require

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--models",required=True,type=Path)
    p.add_argument("--original-apk",required=True,type=Path)
    p.add_argument("--cancel-file",type=Path)
    sub=p.add_subparsers(dest="mode",required=True)
    m=sub.add_parser("midi");m.add_argument("source",type=Path);m.add_argument("output",type=Path);m.add_argument("--bpm",type=float,default=120);m.add_argument("--key")
    i=sub.add_parser("identify");i.add_argument("source",type=Path);i.add_argument("output",type=Path)
    args=p.parse_args()
    require(platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Use ARM64 Python 3.11")
    assets=verify_assets(args.models,args.original_apk)
    require(not args.output.exists(),"Choose new output")
    def cancelled():return args.cancel_file is not None and args.cancel_file.exists()
    state={"stage":None,"start":0.}
    def progress(stage,done,total):
        if stage!=state["stage"]:state.update(stage=stage,start=time.monotonic())
        eta=(time.monotonic()-state["start"])*max(0,total-done)/max(1,done)
        print(json.dumps({"stage":stage,"done":done,"total":total,"eta_seconds":eta}),flush=True)
    if args.mode=="midi":
        notes=transcribe(args.source,assets["nmp.onnx"],cancelled,progress)
        if cancelled():raise InterruptedError("Cancelled")
        write_midi(notes,args.output,args.bpm,args.key)
    else:
        hits,summary=identify(args.source,assets,cancelled,progress)
        if cancelled():raise InterruptedError("Cancelled")
        with args.output.open("x") as f:json.dump({"hits":hits,"models":summary},f,indent=2)
if __name__=="__main__":main()
