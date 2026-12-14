"""Create private synthetic 3s reference MIDI and actual bundled FluidSynth piano audio."""
import sys,platform,struct
from pathlib import Path
import zipfile,json
app=Path(sys.argv[1]);root=Path(sys.argv[2]);root.mkdir()
resources=app/"Contents/Resources";bundle=resources/"OfflineBundle"
sys.path.insert(0,str(resources/"Engine"))
from transcription import Note,write_midi
from soundfont import ReservedRegistry,render,digest
from desktop_job import APK_SHA
from roformer import require,sha
require(sys.platform=="darwin" and platform.machine()=="arm64" and sys.version_info[:2]==(3,11),"Native ARM64 required")
require(Path(sys.executable).resolve().is_relative_to(bundle.resolve()),"Use bundled Python")
apk=bundle/"original-release.apk"
require(sha(apk)==APK_SHA,"Pinned APK mismatch")
sf=bundle/"VerifiedAssets/soundfonts/GeneralUser-GS.sf2"
with zipfile.ZipFile(apk) as z:
    manifest=json.loads(z.read("assets/asset-sha256.json"))
require(digest(sf)==manifest["soundfonts/"+sf.name],"GeneralUser digest mismatch")
midi=root/"stem.mid"
write_midi([Note(0,.65,60,92,()),Note(.72,1.4,64,88,()),Note(1.5,2.25,67,96,())],midi)
render(bundle/"Native/studio-synth",sf,midi,root/"piano.wav",132300,0,0,ReservedRegistry(root/"registry.json"),root/"cancel")
# A metadata-only parser fixture, deliberately not the private SSCANINDIA bank.
# Test the reserved filename learning and renamed copy exclusion, never synthesize it.
def chunk(tag,body):
    return tag+struct.pack("<I",len(body))+body+(b"\0" if len(body)%2 else b"")
def preset(n,p,b):return struct.pack("<20sHH14x",n,p,b)
body=b"sfbk"+chunk(b"LIST",b"INFO"+chunk(b"INAM",b"Phase 4 reserved parser test"))+chunk(b"LIST",b"pdta"+chunk(b"phdr",preset(b"Test",0,0)+preset(b"EOP",0,0)))
(root/"reserved-fixture.sf2").write_bytes(chunk(b"RIFF",body))
print("Verified actual GeneralUser bank and created private real-synthesis fixture")
