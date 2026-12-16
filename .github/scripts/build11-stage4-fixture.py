"""Restore exact private release assets, build fixture, and check packaging prerequisites."""
import json,os,sys,zipfile,shutil,struct
from pathlib import Path
sys.path.insert(0,str(Path("macos/engine").resolve()))
from specialist_runtime_suite import drive
from restore_parity_inputs import download
from desktop_job import APK_SHA
from mdx_model_store import NAME,verify_model,MODEL_SHA
from roformer import sha
from transcription import Note,write_midi
from soundfont import ReservedRegistry,render
root=Path(sys.argv[1]);root.mkdir()
helper=Path(sys.argv[2]).resolve()
api=drive()
meta=api.files().get(fileId="1OxY8VJykRE69MSplgKH7XRZRcK6kQMZ8",fields="id,size,sha256Checksum,ownedByMe,shared").execute()
assert meta["ownedByMe"] is True and meta["shared"] is False and meta["sha256Checksum"]=="7118831f3b0227b7bd6cffffc134006a75137dfd251824a2948b03247dae26a3"
quota=api.about().get(fields="storageQuota(limit,usage)").execute()["storageQuota"]
free=int(quota["limit"])-int(quota["usage"])
print(json.dumps({"base_build10_metadata_verified":True,"base_bytes":int(meta["size"]),"drive_free_bytes":free,"build11_capacity_estimate_ok":free>=int(meta["size"])+1024**3,"native_dmg_created":False}),flush=True)
m=json.loads(next(Path("conversion-evidence").rglob("candidate-drive.json")).read_text())
assert m["run"]==49754323006 and m["variant"]=="fp32" and m["model_sha256"]==MODEL_SHA and m["sha256"]=="6cfd871a6f2d542f8fe76556032413f7488ef409e9ec17e6845e7531dab7effa"
archive=root/"candidate.zip"
download(api,m["id"],archive,m["sha256"])
with zipfile.ZipFile(archive) as z:
    with z.open(NAME) as src,(root/NAME).open("xb") as dst:shutil.copyfileobj(src,dst)
verify_model(root/NAME);archive.unlink()
apk=root/"original.apk"
download(api,"1TBoQfbHX52eO9V9gfY-qQE8jFNgLBdwi",apk,APK_SHA)
assets=root/"assets/soundfonts";assets.mkdir(parents=True)
sf=assets/"GeneralUser-GS.sf2"
with zipfile.ZipFile(apk) as z:
    manifest=json.loads(z.read("assets/asset-sha256.json"))
    with z.open("assets/soundfonts/"+sf.name) as src,sf.open("xb") as dst:shutil.copyfileobj(src,dst)
assert sha(sf)==manifest["soundfonts/"+sf.name]
midi=root/"stem.mid"
write_midi([Note(0,.65,60,92,()),Note(.72,1.4,64,88,()),Note(1.5,2.25,67,96,())],midi,120)
render(helper,sf,midi,root/"piano.wav",132300,0,0,ReservedRegistry(root/"registry.json"),root/"cancel")
def chunk(tag,body):return tag+struct.pack("<I",len(body))+body+(b"\0" if len(body)%2 else b"")
def preset(n,p,b):return struct.pack("<20sHH14x",n,p,b)
body=b"sfbk"+chunk(b"LIST",b"INFO"+chunk(b"INAM",b"Reserved fixture, not real private bank"))+chunk(b"LIST",b"pdta"+chunk(b"phdr",preset(b"Test",0,0)+preset(b"EOP",0,0)))
(root/"SSCANINDIA-fixture.sf2").write_bytes(chunk(b"RIFF",body))
print("PASS verified exact model and bundled GeneralUser bank; real Linux FluidSynth fixture",flush=True)
