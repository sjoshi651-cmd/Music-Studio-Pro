"""Phase 2B development worker. Catalog must originate from the exact verified APK.
The CLI here is a parity harness, not an untrusted catalog installer."""
import json
from pathlib import Path
import re
import sys
import time
import numpy as np
from roformer import Engine, Spec, sha, require, relative, separate, SW_STEMS

EVIDENCE_RUN=47995503438
OTHER=set("accordion banjo bassoon bells cello clarinet congas dobro double-bass flute french-horn glockenspiel harmonica harp harpsichord mandolin marimba oboe organ saxophone sitar synth tambourine timpani triangle trombone trumpet tuba ukulele viola violin wind-chimes bowed_strings brass keys percussion strings wind woodwind".split())
DIRECT={
    "acoustic-guitar":"guitar","electric-guitar":"guitar","guitar":"guitar",
    "back-vocal":"vocals","lead-vocal":"vocals","vocal":"vocals",
    "bass":"bass","digital-piano":"piano","piano":"piano",
    "drums":"drums","hh":"drums","kick":"drums","snare":"drums","toms":"drums"
}
GROUPS={
    "bowed_strings":set("cello double-bass viola violin".split()),
    "strings":set("bowed_strings cello double-bass viola violin harp banjo dobro mandolin sitar ukulele".split()),
    "brass":set("french-horn trombone trumpet tuba".split()),
    "keys":set("accordion harpsichord organ synth".split()),
    "percussion":set("bells congas glockenspiel marimba tambourine timpani triangle wind-chimes".split()),
    "woodwind":set("bassoon clarinet flute oboe saxophone".split()),
    "wind":set("woodwind brass bassoon clarinet flute oboe saxophone french-horn trombone trumpet tuba harmonica".split())
}
TARGETS=OTHER|set(DIRECT)

def parent_for(target):
    require(target in TARGETS,"Unknown specialist target")
    return DIRECT.get(target,"other")

def output_name(target):
    parent_for(target)
    return target+"_refined" if target in SW_STEMS else target

def validate_targets(targets,drumsep=False):
    require(len(targets)==len(set(targets)) and set(targets)<=TARGETS,"Invalid or repeated targets")
    require(not drumsep or all(parent_for(t)!="drums" for t in targets),"DrumSep conflicts with drum specialist")
    for p in SW_STEMS:
        entries=[t for t in targets if parent_for(t)==p]
        require(len(entries)<=1 or ("vocal" if p=="vocals" else p) not in entries,"Overlapping full parent and child")
    for t in targets:
        require(not (GROUPS.get(t,set())&set(targets)),"Overlapping group and individual target")
    def leaves(target):
        if target not in GROUPS:return {target}
        return set().union(*(leaves(child) for child in GROUPS[target]))
    seen=set()
    for target in sorted(set(targets)&OTHER):
        instruments=leaves(target)
        require(not seen.intersection(instruments),"Overlapping specialist group or instrument")
        seen.update(instruments)

def validate_metadata(catalog):
    """Structural audit only; raw repository metadata does NOT approve a model."""
    models=catalog["models"]
    require(len(models)==53 and {m["target"] for m in models}==TARGETS,"Wrong specialist catalog targets")
    ids=[]
    for m in models:
        require(all(isinstance(m[k],str) and re.fullmatch("[a-f0-9]{64}",m[k]) for k in ("onnx_sha256","manifest_sha256")),"Invalid digest")
        require(type(m["onnx_bytes"]) is int and 0<m["onnx_bytes"]<=800*1024*1024,"Invalid model size")
        for key in ("model_file_id","manifest_file_id"):
            require(isinstance(m[key],str) and re.fullmatch("[A-Za-z0-9_-]+",m[key]),"Invalid model file ID")
            ids.append(m[key])
    require(len(set(ids))==106,"Repeated model or manifest file ID")
    return catalog

def validate_catalog(catalog):
    require(catalog["source_run"]==EVIDENCE_RUN and catalog["android_verified"] is True,"Unapproved catalog")
    validate_metadata(catalog)
    require(catalog["runtime_profile"]=="mobile-fp32-q32-4s-v1","Unapproved catalog profile")
    for m in catalog["models"]:
        require(m["android_verified"] is True and m["android_evidence_run"]==EVIDENCE_RUN,"Unapproved model record")
        require(m["runtime_profile"]==catalog["runtime_profile"] and re.fullmatch("[a-f0-9]{64}",m["checkpoint_sha256"]),"Invalid catalog checkpoint/profile")
    return catalog

def read_catalog_from_verified_zip(z):
    # Caller has already checked the complete original APK against the pinned SHA.
    return validate_catalog(json.loads(z.read("assets/private-model-catalog.json")))

def verify_specialist(root,catalog,target):
    validate_catalog(catalog)
    parent_for(target)
    record=next(m for m in catalog["models"] if m["target"]==target)
    root=root.resolve()
    manifest=(root/"model-manifest.json").resolve()
    graph=(root/(target+"-production.onnx")).resolve()
    require(manifest.parent==root and graph.parent==root,"Invalid model path")
    require(0<manifest.stat().st_size<=65536 and sha(manifest)==record["manifest_sha256"],"Specialist manifest checksum mismatch")
    require(graph.stat().st_size==record["onnx_bytes"] and sha(graph)==record["onnx_sha256"],"Specialist graph checksum mismatch")
    m=json.loads(manifest.read_text())
    require(m["target"]==target and m["diagnostic_only"] is False,"Wrong or diagnostic specialist")
    require(m["source_revision"]=="0677941f9cdfd891a6bc3336229244e197035327","Unexpected model revision")
    require(m["sample_rate"]==44100 and m["channels"]==2,"Invalid audio spec")
    st=m["stft"]
    require(st["n_fft"]==2048 and st["hop_length"]==512 and st["win_length"]==2048 and st["normalized"] is False and m["zero_dc"] is True,"Invalid specialist STFT")
    require(m.get("runtime_profile")==record["runtime_profile"] and m["checkpoint_sha256"]==record["checkpoint_sha256"],"Catalog/manifest checkpoint or profile mismatch")
    require(m["audio_samples"]==176400 and 0<=m["attention_relative_l2"]<=.0002,"Invalid mobile export")
    require(m["onnx_sha256"]==record["onnx_sha256"] and m["onnx_bytes"]==record["onnx_bytes"],"Inconsistent graph record")
    require(0<=m["mask_error"]<=.001 and 0<=m["waveform_error"]<=.001,"Original parity evidence failed")
    spec=Spec(m["audio_samples"],512,2048,False,True)
    require(tuple(m["input_shape"])==spec.shape and tuple(m["output_shape"])==spec.shape,"Invalid specialist tensor shape")
    return graph,spec

class SpecialistEngine(Engine):
    def __init__(self,root,catalog,target,threads=4,profile=None):
        graph,spec=verify_specialist(root,catalog,target)
        self.target=target
        self.stems=(output_name(target),)
        self._open(graph,spec,["mask"],threads,profile)

    def refine(self,parent,output,**kwargs):
        require(parent.name==parent_for(self.target)+".wav","Wrong six-stem parent")
        separate(self,parent,output,**kwargs)

def parity(engine,fixtures):
    s=engine.dsp.s
    def read(name,shape):
        return np.fromfile(fixtures/(name+".f32"),dtype="<f4").reshape(shape)
    spectral=engine.dsp.encode(read("input",(2,s.samples)))
    report={"target":engine.target,"spectral_relative_l2":relative(spectral,read("spectral",s.shape))}
    require(report["spectral_relative_l2"]<=.001,"Specialist STFT parity failed")
    before=time.monotonic()
    mask=engine.masks(spectral)[0]
    report["inference_seconds"]=time.monotonic()-before
    report["mask_relative_l2"]=relative(mask,read("mask",s.shape))
    report["waveform_relative_l2"]=relative(engine.dsp.reconstruct(spectral,mask),read("waveform",(2,s.samples)))
    require(max(report["mask_relative_l2"],report["waveform_relative_l2"])<=.001,"Specialist parity failed")
    return report

if __name__=="__main__":
    catalog=json.loads(Path(sys.argv[1]).read_text())
    root=Path(sys.argv[2])
    report=parity(SpecialistEngine(root,catalog,"wind"),root)
    Path(sys.argv[3]).write_text(json.dumps(report,indent=2))
