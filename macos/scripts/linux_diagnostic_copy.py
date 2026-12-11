"""Create a disposable Linux x86_64 diagnostic copy; never alter production workers."""
import argparse
import json
from pathlib import Path
import platform
import shutil
import sys

def adapt(source,dest):
    if sys.platform!="linux" or platform.machine()!="x86_64" or sys.version_info[:2]!=(3,11):
        raise ValueError("Linux x86_64 Python 3.11 diagnostic required")
    if dest.exists():raise ValueError("Use a new diagnostic directory")
    dest.mkdir(parents=True)
    shutil.copytree(source/"engine",dest/"engine",ignore=shutil.ignore_patterns("reports","__pycache__","*.pyc"))
    shutil.copytree(source/"scripts",dest/"scripts",ignore=shutil.ignore_patterns("__pycache__","*.pyc"))
    edits={
        "engine/desktop_job.py":("platform.machine()==\"arm64\"","sys.platform==\"linux\" and platform.machine()==\"x86_64\""),
        "engine/desktop_transcription.py":("platform.machine()==\"arm64\"","sys.platform==\"linux\" and platform.machine()==\"x86_64\""),
        "engine/desktop_replacement.py":("platform.machine()==\"arm64\"","sys.platform==\"linux\" and platform.machine()==\"x86_64\""),
        "engine/specialist_runtime_suite.py":("sys.platform==\"darwin\" and platform.machine()==\"arm64\"","sys.platform==\"linux\" and platform.machine()==\"x86_64\""),
        "scripts/offline_runtime.py":("sys.platform==\"darwin\" and platform.machine()==\"arm64\"","sys.platform==\"linux\" and platform.machine()==\"x86_64\""),
        "engine/offline_readiness.py":("sys.platform==\"darwin\" and platform.machine()==\"arm64\"","sys.platform==\"linux\" and platform.machine()==\"x86_64\""),
    }
    for name,(old,new) in edits.items():
        p=dest/name;s=p.read_text()
        if s.count(old)!=1:raise ValueError("Unexpected architecture gate: "+name)
        s=s.replace(old,new)
        if name=="scripts/offline_runtime.py":
            s=s.replace('"architecture")=="arm64"','"architecture")=="x86_64"').replace('"architecture":"arm64"','"architecture":"x86_64"').replace('platform.machine()=="arm64"','platform.machine()=="x86_64"')
        p.write_text(s)
    # The Linux profile intentionally exercises the original sysctl-unavailable conservative fallback.
    print(json.dumps({"platform":"linux","architecture":"x86_64","adapted_files":list(edits),
       "scope":"Temporary diagnostic copy, production ARM64 checks unchanged; no Mac runtime certification"},indent=2))

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("source",type=Path)
    p.add_argument("dest",type=Path)
    a=p.parse_args();adapt(a.source,a.dest)
