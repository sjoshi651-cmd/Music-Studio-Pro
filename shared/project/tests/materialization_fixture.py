import json,hashlib,sys,struct,wave
from pathlib import Path
root=Path(sys.argv[1]);root.mkdir();(root/"blobs").mkdir()
assets={}
def asset(data):
    h=hashlib.sha256(data).hexdigest();(root/"blobs"/h).write_bytes(data);assets[h]=len(data);return h
def wav(n):
    pcm=struct.pack("<h",n)*882
    return asset(b"RIFF"+struct.pack("<I",36+len(pcm))+b"WAVEfmt "+struct.pack("<IHHIIHH",16,1,2,44100,176400,4,16)+b"data"+struct.pack("<I",len(pcm))+pcm)
source=wav(500);base={k:wav(1000+i) for i,k in enumerate(("bass","drums","other","vocals","guitar","piano"))}
mid=asset(bytes([77,84,104,100,0,0,0,6,0,0,0,1,3,192,77,84,114,107,0,0,0,4,0,255,47,0]))
font=asset(b"fixture identity not a production SoundFont")
render=wav(2000);mix=wav(7000)
preset={"font":font,"name":"Piano","bank":0,"program":0}
tracks={k:{"source":v,"midi":None,"hits":[],"replacement":{"state":"original","preset":None,"audio":None,"requiresRender":False},"history":{"ranked":[],"tried":[]},"originalGroup":True,"midiSelected":False,"midiGroup":False,"groupChoice":"original","included":True} for k,v in base.items()}
tracks["piano"].update(midi={"blob":mid,"bpm":120,"key":"C major","noteCount":0},replacement={"state":"confirmed","preset":preset,"audio":render,"requiresRender":False},history={"ranked":[preset],"tried":[font+":0:0"]},midiGroup=True,groupChoice="confirmed")
p={"format":"music-studio-project","version":1,"projectId":"11111111-1111-4111-8111-111111111111","revisionId":"22222222-2222-4222-8222-222222222222","parents":[],"modifiedMs":1700000000000,"name":"Portable fixture","source":{"blob":source,"name":"song.wav"},"assets":assets,"inspection":{"bpm":120,"key":"C major","estimatedBpm":120,"estimatedKey":"C major","report":""},"hits":[],"selectedInstruments":[],"selectedTargets":["violin"],"useDrums":False,"separation":{"frames":441,"base":base,"active":base},"tracks":tracks,"pendingMidi":None,"lastPreset":preset,"finalMix":{"blob":mix,"frames":441,"inputs":dict(base,piano=render)}}
(root/"manifest.json").write_text(json.dumps(p))
