"""CI-only private download of pinned release graph and independent PyTorch fixture.
No credentials or proprietary model files are printed or published."""
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import sys
import zipfile
from google.oauth2.credentials import Credentials
from googleapiclient.discovery import build
from googleapiclient.http import MediaIoBaseDownload
from roformer import verify_sw, SW_STEMS

def download(drive, file_id, path, expected):
    if len(expected)!=64 or any(c not in "0123456789abcdef" for c in expected):
        raise ValueError("Invalid pinned SHA-256 for "+path.name)
    with path.open("wb") as f:
        d=MediaIoBaseDownload(f,drive.files().get_media(fileId=file_id),chunksize=8*1024*1024)
        done=False
        while not done:
            _,done=d.next_chunk(num_retries=5)
    with path.open("rb") as f:
        if hashlib.file_digest(f,"sha256").hexdigest()!=expected:
            raise ValueError("Pinned archive checksum mismatch: "+path.name)

def extract(z, prefix, names, target):
    target.mkdir(parents=True,exist_ok=False)
    members=z.namelist()
    if len(members)!=len(set(members)):
        raise ValueError("Duplicate archive member")
    for name in names:
        if PurePosixPath(name).name!=name or name in (".","..") or "\\" in name:
            raise ValueError("Invalid archive member")
        with z.open(prefix+name) as a,(target/name).open("xb") as b:
            shutil.copyfileobj(a,b,1024*1024)

def main(root):
    root.mkdir(parents=True,exist_ok=False)
    creds=Credentials(None,refresh_token=os.environ["GOOGLE_REFRESH_TOKEN"],token_uri="https://oauth2.googleapis.com/token",client_id=os.environ["GOOGLE_CLIENT_ID"],client_secret=os.environ["GOOGLE_CLIENT_SECRET"],scopes=["https://www.googleapis.com/auth/drive.file"])
    drive=build("drive","v3",credentials=creds,cache_discovery=False)
    apk=root/"original.apk"
    download(drive,"1TBoQfbHX52eO9V9gfY-qQE8jFNgLBdwi",apk,"4434a4de433ca86117aa16ef1645b2d4d800c4a0a1beed4eecf39cb7083735e3")
    with zipfile.ZipFile(apk) as z:
        prefix="assets/models/sw/"
        raw=z.read(prefix+"manifest.json")
        from roformer import SW_MANIFEST_SHA
        if hashlib.sha256(raw).hexdigest()!=SW_MANIFEST_SHA: raise ValueError("Wrong SW manifest")
        m=json.loads(raw)
        extract(z,prefix,["manifest.json",*m["files"]],root/"sw")
        from specialist import read_catalog_from_verified_zip
        catalog=read_catalog_from_verified_zip(z)
        (root/"catalog.json").write_text(json.dumps(catalog))
        extract(z,"assets/models/",["drumsep_v2.onnx"],root/"drumsep")
        from drumsep import SHA,BYTES
        drum=root/"drumsep/drumsep_v2.onnx"
        from roformer import sha
        if drum.stat().st_size!=BYTES or sha(drum)!=SHA:raise ValueError("DrumSep checksum mismatch")
    apk.unlink()
    verify_sw(root/"sw")
    archive=root/"reference.zip"
    download(drive,"160wGGXJDteJTxXVUitE9kjOlVggIRAFQ",archive,"36e0e8919e49481d202fa3a0e99abfb5496793ec9634335e58342cbf56441741")
    with zipfile.ZipFile(archive) as z:
        names=["input.f32","spectral.f32"]+[f"{s}-{kind}.f32" for s in SW_STEMS for kind in ("mask","waveform")]
        extract(z,"sw-reference/",names,root/"fixtures")
    archive.unlink()
    print("Pinned SW assets and independent reference fixtures restored.")
    if len(sys.argv)>2:
        ref=json.loads(Path(sys.argv[2]).read_text())
        if ref["run"]!=47995503438: raise ValueError("Wrong wind evidence run")
        wind=root/"wind.zip"
        download(drive,ref["id"],wind,ref["sha256"])
        with zipfile.ZipFile(wind) as z:
            names=["wind-production.onnx","model-manifest.json","input.f32","spectral.f32","mask.f32","waveform.f32"]
            if set(z.namelist())!=set(names): raise ValueError("Unexpected wind reference members")
            extract(z,"",names,root/"wind")
        wind.unlink()

if __name__=="__main__":
    main(Path(sys.argv[1]))
