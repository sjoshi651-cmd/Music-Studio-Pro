#!/usr/bin/env python3
"""Download the exact private inputs using the owner's authorized Drive OAuth.
Run locally. Never print credentials, upload models, or overwrite invalid files.
Verified models survive an interrupted run and are not downloaded again.
"""
import argparse
from pathlib import Path
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]/"engine"))
from restore_parity_inputs import download
from specialist_runtime_suite import APK_ID, APK_SHA, drive, fetch_pair
from specialist_install import approved_catalog
from specialist import verify_specialist
from roformer import sha, require

def prepare(root):
    root.mkdir(parents=True, exist_ok=True)
    require(root.is_dir() and not root.is_symlink(), "Unsafe output folder")
    api = drive()
    apk = root/"original-release.apk"
    if not apk.exists():
        with tempfile.TemporaryDirectory(dir=root) as td:
            tmp = Path(td)/apk.name
            download(api, APK_ID, tmp, APK_SHA)
            require(not apk.exists(), "Output changed")
            tmp.rename(apk)
    require(not apk.is_symlink() and sha(apk) == APK_SHA, "Pinned APK mismatch")
    catalog = approved_catalog(apk)
    models = root/"specialists"
    require(not models.is_symlink(), "Unsafe model folder")
    models.mkdir(exist_ok=True)
    for record in sorted(catalog["models"], key=lambda x:x["target"]):
        target = record["target"]
        dst = models/target
        require(not dst.is_symlink(), "Unsafe specialist folder")
        if dst.exists():
            verify_specialist(dst, catalog, target)
            print(target, "already_verified", flush=True)
            continue
        with tempfile.TemporaryDirectory(dir=models) as td:
            tmp = Path(td)/target
            fetch_pair(api, record, tmp)
            verify_specialist(tmp, catalog, target)
            require(not dst.exists(), "Output changed")
            tmp.rename(dst)
        print(target, "downloaded_verified", flush=True)
    print("Private pinned APK and 53 verified specialist pairs ready.")

if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("output", type=lambda s:Path(s).expanduser().absolute())
    p.add_argument("--confirm-private-use", action="store_true")
    a=p.parse_args()
    require(a.confirm_private_use, "Confirm lawful private use")
    prepare(a.output)
