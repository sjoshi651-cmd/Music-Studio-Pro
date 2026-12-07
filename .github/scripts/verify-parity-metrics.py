#!/usr/bin/env python3
"""Verify exact target, three finite numerical parity metrics, and strict threshold."""
import argparse
import json
import math
import re
from pathlib import Path

METRICS = ("STFT", "ONNX mask", "Waveform")
LIMIT = 0.001

def verify_metrics(target, text):
    metrics = {}
    for metric in METRICS:
        pattern = r"(?m)^.*\bI RoformerParity: " + re.escape(target+" "+metric+" relative L2=") + r"(\S+)\s*$"
        values = re.findall(pattern, text)
        if len(values) != 1:
            raise ValueError(f"{target} {metric}: expected one result, got {len(values)}")
        value = float(values[0])
        if not math.isfinite(value) or not 0 <= value < LIMIT:
            raise ValueError(f"{target} {metric}: out of tolerance: {value}")
        metrics[metric] = value
    return metrics

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("target")
    parser.add_argument("log", type=Path)
    args = parser.parse_args()
    metrics = verify_metrics(args.target, args.log.read_text())
    print(json.dumps({"target": args.target, "status": "PASS", "metrics": metrics}, indent=2))

if __name__ == "__main__":
    main()
