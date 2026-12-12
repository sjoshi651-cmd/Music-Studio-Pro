# Physical M4 verification — private offline DMG 1.1.7

The already delivered development DMG stays unchanged and production remains CPU.
Use the installed app's Python/ONNX runtime and verified SW six-stem graph.
The test code lives in this checkout, not in the previously signed DMG.

1. Install the private offline app in /Applications.
2. Download the exact independent fixture ZIP from your private Drive:
   https://drive.google.com/file/d/160wGGXJDteJTxXVUitE9kjOlVggIRAFQ/view
   SHA-256: 36e0e8919e49481d202fa3a0e99abfb5496793ec9634335e58342cbf56441741
3. Clone this branch and run in Terminal from the repository root. Adjust REF if
   the downloaded filename differs. Do not extract the ZIP manually.

```sh
PY="/Applications/Music Studio Pro.app/Contents/Resources/OfflineBundle/Runtime/python/bin/python3.11"
REF="$HOME/Downloads/Music-Studio-Pro-SW-mobile-candidate-47977065460-1.zip"
OUT="$HOME/msp-m4-verification"
mkdir -p "$OUT"
"$PY" -E -s -B macos/engine/physical_m4_verify.py --reference "$REF" --output "$OUT/cpu" --mode cpu
"$PY" -E -s -B macos/engine/physical_m4_verify.py --reference "$REF" --output "$OUT/gpu" --mode gpu
"$PY" -E -s -B macos/engine/physical_m4_verify.py --reference "$REF" --output "$OUT/ane" --mode ane
```

Run each mode sequentially. Each requires a fresh output directory; keep successful
reports and use a new directory for a failed mode retry. Optional alternative
formats: gpu-neuralnetwork and ane-neuralnetwork. No model conversion or app
settings changes are made. Each test checks the pinned independent fixture, the
original graph and six-stem parity, two timed windows, provider kernel events
and memory. Compare median window times to CPU; require at least 1.10x speedup
for acceleration candidacy. Cold initialization and first inference are reported
separately, not a warm-cache validation. This does not test all 53 specialist
models on M4.

For actual hardware attribution, install Xcode Instruments. Record the GPU and
ANE commands separately using the Core ML/Core AI instrument and GPU/Neural
Engine instruments available on your Xcode release (all-process recording or
attach to the printed Python PID). Match model prediction activity to the test
process and compute device; save traces or screenshots. Merely seeing the
device, requested compute units, or provider events is not proof of placement.
CPU fallback remains allowed. The JSON deliberately never claims physical GPU
or ANE use without separately reviewed evidence.

Share only physical-report.json for each mode and the relevant trace screenshots
privately; do not upload model files, caches, or fixture outputs publicly.
