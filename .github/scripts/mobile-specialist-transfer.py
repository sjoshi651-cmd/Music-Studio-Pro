import argparse, hashlib, json, os, pathlib, zipfile
from google.oauth2.credentials import Credentials
from googleapiclient.discovery import build
from googleapiclient.http import MediaFileUpload, MediaIoBaseDownload

PROFILE="mobile-fp32-q32-4s-v1"
RUN=int(os.environ["GITHUB_RUN_ID"])
ROOT=pathlib.Path("app/src/main/assets/roformer-test")
def sha(p):
    with p.open("rb") as f: return hashlib.file_digest(f,"sha256").hexdigest()
def drive():
    creds=Credentials(None,refresh_token=os.environ["GOOGLE_REFRESH_TOKEN"],token_uri="https://oauth2.googleapis.com/token",client_id=os.environ["GOOGLE_CLIENT_ID"],client_secret=os.environ["GOOGLE_CLIENT_SECRET"],scopes=["https://www.googleapis.com/auth/drive.file"])
    return build("drive","v3",credentials=creds,cache_discovery=False)
def put(api,p,name,mime):
    req=api.files().create(body={"name":name},media_body=MediaFileUpload(str(p),mimetype=mime,chunksize=8*1024*1024,resumable=True),fields="id,size,sha256Checksum")
    item=None
    while item is None: _,item=req.next_chunk(num_retries=5)
    assert int(item["size"])==p.stat().st_size and item["sha256Checksum"]==sha(p)
    perms=api.permissions().list(fileId=item["id"],fields="nextPageToken,permissions(type,role)").execute()
    assert not perms.get("nextPageToken") and all(x["type"]=="user" and x["role"]=="owner" for x in perms["permissions"])
    return item["id"]
def manifest(target):
    p=ROOT/"model-manifest.json"
    m=json.loads(p.read_text())
    g=ROOT/(target+"-production.onnx")
    assert m["target"]==target and m["runtime_profile"]==PROFILE and m["source_revision"]=="0677941f9cdfd891a6bc3336229244e197035327"
    assert m["audio_samples"]==176400 and m["diagnostic_only"] is False
    assert 0<=m["mask_error"]<.001 and 0<=m["waveform_error"]<.001 and 0<=m["attention_relative_l2"]<.0002
    assert g.stat().st_size==m["onnx_bytes"] and sha(g)==m["onnx_sha256"]
    return m,p,g
def archive():
    m,p,g=manifest("wind")
    files=[g,p]+[ROOT/(n+".f32") for n in ("input","spectral","mask","waveform")]
    z=pathlib.Path(os.environ["RUNNER_TEMP"])/"mobile-wind.zip"
    with zipfile.ZipFile(z,"w",zipfile.ZIP_STORED,allowZip64=True) as out:
        for f in files: out.write(f,f.name)
    item={"id":put(drive(),z,f"MSP-mobile-wind-reference-{RUN}-{os.environ['GITHUB_RUN_ATTEMPT']}.zip","application/zip"),"sha256":sha(z),"run":RUN}
    pathlib.Path("mobile-wind-archive.json").write_text(json.dumps(item))
    print("Private wind reference archive verified:",item)
    z.unlink()
def transfer(target):
    m,p,g=manifest(target)
    # Executed only after the exact Android test(s) passed on the 4 GB emulator.
    api=drive()
    prefix=f"MSP-mobile-{target}-{RUN}-{os.environ['GITHUB_RUN_ATTEMPT']}"
    mid=put(api,g,prefix+".onnx","application/octet-stream")
    jid=put(api,p,prefix+"-manifest.json","application/json")
    row={"target":target,"model_file_id":mid,"manifest_file_id":jid,"manifest_sha256":sha(p),"onnx_sha256":m["onnx_sha256"],"onnx_bytes":m["onnx_bytes"],"android_verified":True,"android_evidence_run":RUN,"runtime_profile":PROFILE,"checkpoint_sha256":m["checkpoint_sha256"]}
    pathlib.Path("mobile-entry.json").write_text(json.dumps(row))
    print("Private mobile specialist verified:",target)
def restore_and_catalog():
    base=pathlib.Path("mobile-evidence")
    old=pathlib.Path("app/src/main/assets/private-model-catalog.json")
    legacy=json.loads(old.read_text())
    assert sha(old)=="dadf2dcbd09f0dac50341bfae7ec0890382c839131f9bb22820cb7b37c05a803"
    old_targets={x["target"]:x for x in legacy["models"]}
    entries=[json.loads(p.read_text()) for p in base.glob("*/mobile-entry.json")]
    assert len(entries)==53 and {e["target"] for e in entries}==set(old_targets)
    assert len({e["onnx_sha256"] for e in entries})==53 and len({e["manifest_sha256"] for e in entries})==53
    assert len({e[k] for e in entries for k in ("model_file_id","manifest_file_id")})==106
    for e in entries:
        assert e["android_verified"] is True and e["android_evidence_run"]==RUN and e["runtime_profile"]==PROFILE
        e["legacy_onnx_sha256"]=old_targets[e["target"]]["onnx_sha256"]
    catalog={"source_run":RUN,"runtime_profile":PROFILE,"android_verified":True,"folder_id":"root","models":sorted(entries,key=lambda e:e["target"])}
    old.write_text(json.dumps(catalog,indent=2)+"\n")
    with open(os.environ["GITHUB_ENV"],"a") as f: f.write("MOBILE_CATALOG_SHA256="+sha(old)+"\n")
    refs=list(base.glob("*/mobile-wind-archive.json"))
    assert len(refs)==1
    ref=json.loads(refs[0].read_text());assert ref["run"]==RUN
    z=pathlib.Path(os.environ["RUNNER_TEMP"])/"mobile-wind.zip"
    with z.open("wb") as f:
        d=MediaIoBaseDownload(f,drive().files().get_media(fileId=ref["id"]),chunksize=8*1024*1024)
        done=False
        while not done: _,done=d.next_chunk(num_retries=5)
    assert sha(z)==ref["sha256"]
    ROOT.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(z) as f:
        expected={"wind-production.onnx","model-manifest.json","input.f32","spectral.f32","mask.f32","waveform.f32"}
        assert set(f.namelist())==expected and len(f.namelist())==len(expected)
        f.extractall(ROOT)
    m,p,g=manifest("wind")
    wind=next(e for e in entries if e["target"]=="wind")
    assert sha(p)==wind["manifest_sha256"] and sha(g)==wind["onnx_sha256"]
    z.unlink()
    print("Verified mobile catalog: all 53 same-run Android passes; exact wind fixture restored.")
if __name__=="__main__":
    ap=argparse.ArgumentParser()
    ap.add_argument("command",choices=["archive","transfer","restore"])
    ap.add_argument("--target")
    a=ap.parse_args()
    if a.command=="archive": archive()
    elif a.command=="transfer": transfer(a.target)
    else: restore_and_catalog()
