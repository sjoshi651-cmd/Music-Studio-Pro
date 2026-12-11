"""Offline specialist integration audit. Source metadata never authorizes inference."""
import argparse
import json
from pathlib import Path
import re
import zipfile
from desktop_job import APK_SHA
from roformer import require,sha
from specialist import (TARGETS,parent_for,output_name,validate_targets,
                        validate_metadata,read_catalog_from_verified_zip,verify_specialist)

def audit(repo,apk=None,assets=None):
    source=validate_metadata(json.loads((repo/"app/src/main/assets/private-model-catalog.json").read_text()))
    swift=(repo/"macos/Sources/StudioCore/AIJob.swift").read_text()
    match=re.search(r'static let targets = "([^"]+)"',swift)
    require(match is not None,"Missing Swift target list")
    ui=match.group(1).split()
    require(len(ui)==53 and set(ui)==TARGETS,"Swift/Python target mismatch")
    require(assets is None or apk is not None,"Pinned APK is required for binary verification")
    approved=None
    if apk is not None:
        require(sha(apk)==APK_SHA,"Wrong pinned APK")
        with zipfile.ZipFile(apk) as z:
            approved=read_catalog_from_verified_zip(z)
    rows=[]
    for target in sorted(TARGETS):
        validate_targets([target])
        row={"target":target,"parent":parent_for(target),"output":output_name(target),
             "source_metadata":"checked","binary":"not_checked","macos_runtime":"not_tested_by_audit"}
        if assets is not None:
            root=(assets/"specialists"/target)
            try:
                require(root.resolve().is_relative_to(assets.resolve()),"Specialist directory escapes assets")
                verify_specialist(root,approved,target)
                row["binary"]="verified"
            except (ValueError,KeyError,OSError,TypeError) as exc:
                row["binary"]="missing_or_rejected"
                row["reason"]=str(exc)
        rows.append(row)
    return {"source_run":source["source_run"],"source_records":len(rows),
            "approved_apk_catalog_checked":approved is not None,
            "binary_verified":sum(r["binary"]=="verified" for r in rows),
            "scope":"Metadata and optional pinned binary checks only; no ONNX inference",
            "models":rows}

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--repo",type=Path,default=Path(__file__).resolve().parents[2])
    p.add_argument("--apk",type=Path)
    p.add_argument("--assets",type=Path)
    p.add_argument("--report",type=Path,required=True)
    a=p.parse_args()
    result=audit(a.repo,a.apk,a.assets)
    a.report.write_text(json.dumps(result,indent=2)+"\n")
    if a.assets is not None and result["binary_verified"]!=53:
        raise SystemExit(1)
if __name__=="__main__":main()
