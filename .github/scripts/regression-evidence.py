#!/usr/bin/env python3
"""Fail closed on missing, skipped, failed or unexpected instrumentation cases."""
import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path("app/src/androidTest/java")
FIXTURE_TESTS = {
    "com.musicstudiopro.RoformerParityRuntimeTest#productionParity",
    "com.musicstudiopro.AdvancedPipelineRuntimeTest#combinedInference",
    "com.musicstudiopro.SwParityRuntimeTest#sixOutputParity",
}
ISOLATED = {
    "com.musicstudiopro.DrumSepRuntimeTest",
    "com.musicstudiopro.ModelManagerRuntimeTest",
    "com.musicstudiopro.Mdx23cCandidateRuntimeTest",
}

def inventory(root=ROOT):
    found = set()
    for path in sorted(root.rglob("*.kt")):
        src = path.read_text(encoding="utf-8")
        annotations = re.findall(r"(?m)^\s*@Test\b", src)
        if not annotations:
            continue
        package = re.search(r"(?m)^package\s+([\w.]+)", src)
        cls = re.search(r"(?m)^\s*(?:public\s+)?class\s+(\w+)", src)
        methods = re.findall(r"(?m)^\s*@Test(?:\([^\n]*?\))?\s+(?:public\s+)?fun\s+(\w+)\s*\(", src)
        if not package or not cls or len(methods) != len(annotations):
            raise ValueError(f"Unrecognized test source syntax: {path}")
        for method in methods:
            key = f"{package[1]}.{cls[1]}#{method}"
            if key in found:
                raise ValueError(f"Duplicate test: {key}")
            found.add(key)
    if not found or not FIXTURE_TESTS <= found:
        raise ValueError("Missing test inventory or required fixture tests")
    if not ISOLATED <= {case.split("#")[0] for case in found}:
        raise ValueError("Missing isolated test class")
    return found

def expected_for(group, cases):
    if group == "regression-results":
        return {c for c in cases if c.split("#")[0] not in ISOLATED and c not in FIXTURE_TESTS}
    if group in ISOLATED:
        return {c for c in cases if c.split("#")[0] == group}
    if group in FIXTURE_TESTS:
        return {group}
    raise ValueError(f"Unknown group: {group}")

def verify(root, expected):
    observed = {}
    for path in sorted(root.rglob("*.xml")):
        for case in ET.parse(path).iter("testcase"):
            key = f"{case.get('classname')}#{case.get('name')}"
            state = ("FAILED" if case.find("failure") is not None or case.find("error") is not None
                     else "SKIPPED" if case.find("skipped") is not None else "PASS")
            observed.setdefault(key, []).append(state)
    missing = sorted(expected - observed.keys())
    unexpected = sorted(observed.keys() - expected)
    nonpassing = {k: v for k, v in observed.items() if any(s != "PASS" for s in v)}
    duplicate = sorted(k for k, v in observed.items() if len(v) != 1)
    passed = bool(expected) and not (missing or unexpected or nonpassing or duplicate)
    return {"expected": sorted(expected), "observed": observed, "missing": missing,
            "unexpected": unexpected, "nonpassing": nonpassing, "duplicate": duplicate,
            "status": "PASS" if passed else "FAIL"}

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("group", nargs="?")
    parser.add_argument("xml_dir", nargs="?", type=Path)
    args = parser.parse_args()
    cases = inventory()
    if args.group is None:
        print(json.dumps({"total": len(cases), "tests": sorted(cases)}, indent=2))
        return 0
    if args.xml_dir is None:
        parser.error("xml_dir is required for a group")
    report = verify(args.xml_dir, expected_for(args.group, cases))
    (args.xml_dir / "coverage.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))
    return 0 if report["status"] == "PASS" else 1

if __name__ == "__main__":
    sys.exit(main())
