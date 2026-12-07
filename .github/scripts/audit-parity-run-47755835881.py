#!/usr/bin/env python3
"""Recover numerical evidence from the known reporting-only failure run, without rerunning inference."""
import importlib.util
import json
import os
import subprocess
import tempfile
from pathlib import Path

RUN = "47755835881"
SOURCE = "1ea65a890a9a7abc99f0f734d33d18135f2becfc"
CASE = "com.musicstudiopro.RoformerParityRuntimeTest#productionParity"
repo = os.environ["GITHUB_REPOSITORY"]
spec = importlib.util.spec_from_file_location("metrics", Path(__file__).with_name("verify-parity-metrics.py"))
metrics = importlib.util.module_from_spec(spec)
spec.loader.exec_module(metrics)

def gh(*args):
    return subprocess.check_output(["gh", *args], text=True)

run = json.loads(gh("api", f"repos/{repo}/actions/runs/{RUN}"))
assert run["head_sha"] == SOURCE and run["status"] == "completed"
jobs = json.loads(gh("api", f"repos/{repo}/actions/runs/{RUN}/jobs?per_page=100"))["jobs"]
catalog = json.loads(Path("app/src/main/assets/private-model-catalog.json").read_text())
targets = {m["target"] for m in catalog["models"]}
assert len(targets) == 53 and len(jobs) == 53
by_name = {j["name"]: j for j in jobs}
assert set(by_name) == {f"parity ({t})" for t in targets}
results = {}
with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    for target in sorted(targets):
        try:
            job = by_name[f"parity ({target})"]
            assert job["status"] == "completed"
            steps = {s["name"]: s["conclusion"] for s in job["steps"]}
            assert steps["Verify exact production model and reference fixtures"] == "success"
            assert steps["Verify exact native dependencies"] == "success"
            if job["conclusion"] != "success":
                assert job["conclusion"] == "failure"
                assert [n for n, c in steps.items() if c == "failure"] == ["Run Android production parity"]
                logs = gh("api", f"repos/{repo}/actions/jobs/{job['id']}/logs")
                assert 'Syntax error: end of file unexpected (expecting "done")' in logs
            out = root / target
            gh("run", "download", RUN, "--repo", repo, "--name", f"android-production-parity-{target}", "--dir", str(out))
            coverage, = out.rglob("coverage.json")
            log, = out.rglob("parity-errors.txt")
            report = json.loads(coverage.read_text())
            assert report["status"] == "PASS" and report["expected"] == [CASE]
            assert report["observed"] == {CASE: ["PASS"]}
            assert all(not report[k] for k in ("missing","unexpected","nonpassing","duplicate"))
            values = metrics.verify_metrics(target, log.read_text())
            results[target] = {"status": "PASS", "job_id": job["id"], "metrics": values}
        except Exception as exc:
            results[target] = {"status": "FAIL", "reason": repr(exc)}
        print(target, json.dumps(results[target]), flush=True)
passed = sum(r["status"] == "PASS" for r in results.values())
report = {"source_run": RUN, "source_commit": SOURCE, "passed": passed, "total": 53, "targets": results}
Path("parity-audit.json").write_text(json.dumps(report, indent=2)+"\n")
print(f"Verified numerical parity: {passed}/53")
raise SystemExit(0 if passed == 53 else 1)
