"""Fail-closed evidence check for the CPU development candidate.
Run only on reports produced by the current regression job, not imported reports.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path
import re

STEMS={"bass","drums","other","vocals","guitar","piano"}
def require(ok,message):
    if not ok:raise ValueError(message)

def small(value,limit=.001):
    return type(value) in (int,float) and math.isfinite(value) and 0<=value<=limit

def verify(root):
    def read(name):
        return json.loads((root/(name+".json")).read_text())
    source=read("specialist-source-audit")
    targets={r["target"] for r in source["models"]}
    require(source["source_records"]==len(source["models"])==len(targets)==53,"Incomplete source integration")
    require(all(r["source_metadata"]=="checked" for r in source["models"]),"Source audit failed")
    ready=read("offline-readiness")
    require(ready["ready_for_requested_scope"] is True and all(ready["checks"][k]["status"]=="passed" for k in ("runtime","pinned_apk","bundled_assets","fluidsynth")),"Offline readiness failed")
    require(read("fluidsynth-self-test")["status"]=="ok","Native helper failed")
    sw=read("sw-parity")
    require(small(sw["spectral"]) and set(sw["stems"])==STEMS and all(small(row[k]) for row in sw["stems"].values() for k in ("mask_relative_l2","waveform_relative_l2")),"SW independent parity failed")
    wind=read("wind-parity")
    require(wind["target"]=="wind" and all(small(wind[k]) for k in ("spectral_relative_l2","mask_relative_l2","waveform_relative_l2")),"Wind independent parity failed")
    drum=read("drumsep-smoke")
    require(drum["windows"]>=2 and drum["nonzero_output"] is True and set(drum["stems"])=={"kick","snare","cymbals","toms"} and small(drum["spectral_interior_relative_l2"]),"DrumSep smoke failed")
    desktop=read("desktop-smoke")
    require(desktop["worker_protocol"]=="passed" and set(desktop["stems"])==STEMS,"Desktop SW protocol failed")
    profiles=read("runtime-profiles")
    require(all(small(profiles[k]["max_reference_relative_l2"]) for k in ("baseline","tuned")),"CPU profile reference parity failed")
    midi=read("transcription-smoke")
    require(midi["basic_pitch"]["A4_detected"] is True and midi["desktop_worker_protocol"]=="passed for both modes" and set(midi["classifiers"])=={"panns-cnn14-3s.onnx","yamnet.onnx"},"MIDI/classification smoke failed")
    synth=read("synthesis-smoke")
    require(synth["preset_count"]>0 and all(synth[k] is True for k in ("preset_difference","polyphonic_energy","pre_cancel_no_output")) and synth["desktop_replacement_protocol"]=="passed" and synth["best_instrument_protocol"]["exhausted"] is True,"Synthesis protocol failed")
    specialists=read("specialist-runtime")
    rows=specialists["models"]
    require(len(specialists["requested"])==53 and set(specialists["requested"])==targets and len(rows)==53 and {r["target"] for r in rows}==targets and specialists["passed"]==specialists["binary_verified"]==53,"Incomplete specialist regression")
    for r in rows:
        require(r["status"]=="passed" and r["binary"]=="verified" and r["baseline"]["status"]==r["tuned"]["status"]=="passed" and set(r["relative_l2"])=={"mask","waveform"} and all(small(v) for v in r["relative_l2"].values()),"Rejected specialist: "+r["target"])
    return {"status":"cpu_regression_evidence_passed","specialist_binary_verified":53,"specialist_synthetic_inference_passed":53,
            "independent_specialist_parity":["wind"],"production_backend":"CPU","physical_m4_verified":False,
            "coreml_graph_cache_verified":False,"notarized":False,"self_contained_runtime":False,
            "scope":"Hosted ARM64 synthetic and independent reference tests as available, not physical M4 or real-song acceptance"}

def candidate(root,dist,revision,report):
    require(re.fullmatch("[0-9a-f]{40}",revision),"Invalid tested revision")
    files=list(dist.glob("*.dmg"))
    require(len(files)==1 and files[0].name=="Music-Studio-Pro-1.1.7-Mac-ARM64-development.dmg","Expected one development DMG")
    dmg=files[0]
    with dmg.open("rb") as f: digest=hashlib.file_digest(f,"sha256").hexdigest()
    require((dist/"SHA256.txt").read_text().strip()==digest+"  "+dmg.name,"DMG checksum mismatch")
    report.update(status="cpu_development_candidate_verified",revision=revision,dmg=dmg.name,sha256=digest,bytes=dmg.stat().st_size)
    (root/"release-candidate.json").write_text(json.dumps(report,indent=2)+"\n")

def main():
    p=argparse.ArgumentParser()
    p.add_argument("reports",type=Path)
    p.add_argument("--dist",type=Path)
    p.add_argument("--revision")
    a=p.parse_args()
    result=verify(a.reports)
    if a.dist is not None:
        require(a.revision is not None,"Tested revision required")
        candidate(a.reports,a.dist,a.revision,result)
    print(json.dumps(result,indent=2))
if __name__=="__main__":main()
