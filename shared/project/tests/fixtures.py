"""Generate identical valid/invalid data sets for both actual app validators."""
import copy,hashlib,json,sys
from pathlib import Path
root=Path(sys.argv[1]);root.mkdir(parents=True,exist_ok=True)
blobs=root/"blobs";blobs.mkdir(exist_ok=True)
assets={}
def asset(text):
    payload=text.encode()
    digest=hashlib.sha256(payload).hexdigest()
    (blobs/digest).write_bytes(payload);assets[digest]=len(payload);return digest
source=asset("original audio")
base={k:asset("base "+k) for k in ("bass","drums","other","vocals","guitar","piano")}
active=dict(base)
active.pop("drums")
for k in ("kick","snare","toms","hh","cymbals","drums_residual"):active[k]=asset("refined "+k)
midi=asset("fixture MIDI");render=asset("rendered replacement");mix=asset("approved mix")
font=asset("custom SoundFont fixture")
preset={"font":font,"name":"Piano","bank":0,"program":0}
tracks={k:{"source":v,"midi":None,"hits":[],"replacement":{"state":"original","preset":None,"audio":None,"requiresRender":False},"history":{"ranked":[],"tried":[]},"originalGroup":True,"midiSelected":False,"midiGroup":False,"groupChoice":"original","included":True} for k,v in active.items()}
tracks["piano"].update(midi={"blob":midi,"bpm":120,"key":"C major","noteCount":42},replacement={"state":"confirmed","preset":preset,"audio":render,"requiresRender":False},history={"ranked":[preset],"tried":[font+":0:0"]},midiGroup=True,groupChoice="confirmed")
p={"format":"music-studio-project","version":1,"projectId":"11111111-1111-4111-8111-111111111111","revisionId":"22222222-2222-4222-8222-222222222222","parents":[],"modifiedMs":1700000000000,"name":"Cross-platform गीत","source":{"blob":source,"name":"song.wav"},"assets":assets,"inspection":{"bpm":120,"key":"C major","estimatedBpm":119.9,"estimatedKey":"C major","report":"fixture"},"hits":[{"model":"yamnet.onnx","label":"Piano","score":0.9}],"selectedInstruments":["Piano"],"selectedTargets":["violin"],"useDrums":True,"separation":{"frames":44100,"base":base,"active":active},"tracks":tracks,"pendingMidi":None,"lastPreset":preset,"finalMix":{"blob":mix,"frames":44100,"inputs":dict(active,piano=render)}}
def write(name,value):
    (root/(name+".json")).write_text(json.dumps(value,ensure_ascii=False),encoding="utf8")
write("valid-complete",p)
draft=copy.deepcopy(p);draft["finalMix"]=None;del draft["assets"][mix]
draft["tracks"]["piano"]["replacement"]["state"]="draft";draft["tracks"]["piano"]["groupChoice"]="preview"
checkpoint=asset("checkpoint fixture")
draft["assets"][checkpoint]=assets[checkpoint]
draft["pendingMidi"]={"id":"33333333-3333-4333-8333-333333333333","targets":{"kick":active["kick"]},"bpm":120,"key":"C major","initialMidi":{},"checkpoints":[{"track":"kick","source":active["kick"],"blob":checkpoint,"model":"a"*64,"algorithm":"b"*64,"format":"basic-pitch-window-v1"}]}
write("valid-draft",draft)
raw=copy.deepcopy(p);raw["assets"]={source:assets[source]};raw.update(separation=None,tracks={},pendingMidi=None,lastPreset=None,finalMix=None);write("valid-imported",raw)
def bad(name,fn,value=None):
    x=copy.deepcopy(p if value is None else value);fn(x);write("invalid-"+name,x)
# Remove checkpoint from complete after generating draft fixture; complete on disk remains unchanged.
p["assets"].pop(checkpoint,None)
bad("local-path",lambda x:x["source"].update(name="/private/song.wav"))
bad("unknown-token",lambda x:x.update(accessToken="never allowed"))
bad("version",lambda x:x.update(version=2))
bad("stale-track",lambda x:x["tracks"]["piano"].update(source=base["bass"]))
bad("unconfirmed-mix",lambda x:x["tracks"]["piano"]["replacement"].update(state="draft"))
bad("stale-mix",lambda x:x["finalMix"]["inputs"].update(piano=base["piano"]))
bad("missing-blob",lambda x:x["assets"].pop(midi))
bad("duplicate-parent",lambda x:x["separation"]["active"].update(drums=base["drums"]))
bad("stale-batch",lambda x:x["pendingMidi"]["targets"].update(kick=base["drums"]),draft)
bad("reserved-bank",lambda x:x["tracks"]["piano"]["replacement"]["preset"].update(bank=128))
bad("bool-number",lambda x:x["inspection"].update(bpm=True))
bad("self-parent",lambda x:x.update(parents=[x["revisionId"]]))
print("Generated shared manifest fixtures")
