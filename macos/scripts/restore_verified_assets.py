"""Local, offline asset restoration from the exact pinned Android release.
Never copy APK binaries, Android libraries, or diagnostic model exports.
Usage: python3 restore_verified_assets.py /path/to/original-release.apk /new/asset/directory
"""
import argparse
import hashlib
import json
import pathlib
import shutil
import tempfile
import zipfile

APK_SHA = "4434a4de433ca86117aa16ef1645b2d4d800c4a0a1beed4eecf39cb7083735e3"
SW_SHA = "6b3c86d38ea02d571b5ee60f5d28d2cb026858b4242e70be200dc70bb01b2561"
EVIDENCE_RUN = 47995503438

def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def require(value, message):
    if not value:
        raise ValueError(message)

def restore(apk, output):
    require(digest(apk) == APK_SHA, "Wrong pinned release APK")
    require(not output.exists(), "Choose a new asset directory")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        root = pathlib.Path(tmp) / "assets"
        root.mkdir()
        with zipfile.ZipFile(apk) as z:
            names = [n for n in z.namelist() if n.startswith("assets/") and not n.endswith("/") and not n.startswith("assets/dexopt/")]
            require(names and len(names) == len(set(names)), "Duplicate or empty assets")
            for n in names:
                path = pathlib.PurePosixPath(n)
                require(".." not in path.parts and "\\" not in n and "demucs" not in n.lower() and not n.startswith(("assets/sw-reference/", "assets/roformer-test/")), "Unexpected asset")
                dest = root.joinpath(*path.parts[1:])
                dest.parent.mkdir(parents=True, exist_ok=True)
                with z.open(n) as source, dest.open("wb") as target:
                    shutil.copyfileobj(source, target, 1024*1024)
        manifest = json.loads((root/"asset-sha256.json").read_text())
        for name, sha in manifest.items():
            file = (root/name).resolve()
            require(file.is_relative_to(root.resolve()) and digest(file) == sha, "Asset checksum mismatch")
        swdir = root/"models/sw"
        require(digest(swdir/"manifest.json") == SW_SHA, "SW manifest checksum mismatch")
        sw = json.loads((swdir/"manifest.json").read_text())
        approval = json.loads((root/"multi-roformer-approved.json").read_text())
        require(approval["sw_manifest_sha256"] == SW_SHA and sw["android_verified"] is True and sw["android_evidence_run"] == EVIDENCE_RUN, "SW approval mismatch")
        for name, record in sw["files"].items():
            file = (swdir/name).resolve()
            require(file.parent == swdir.resolve() and file.stat().st_size == record["bytes"] and digest(file) == record["sha256"], "SW graph checksum mismatch")
        cat = json.loads((root/"private-model-catalog.json").read_text())
        require(cat["source_run"] == EVIDENCE_RUN and cat["android_verified"] is True and len(cat["models"]) == 53, "Wrong specialist catalog")
        require(len({m["target"] for m in cat["models"]}) == 53 and all(m["android_verified"] is True and m["android_evidence_run"] == EVIDENCE_RUN for m in cat["models"]), "Unapproved specialist model record")
        root.rename(output)
    print("Verified pinned SW graph and bundled assets, 53 specialist catalog records. Specialist binaries require separate verified installation; macOS parity not established.")

if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("apk", type=pathlib.Path)
    p.add_argument("output", type=pathlib.Path)
    a = p.parse_args()
    restore(a.apk, a.output)
