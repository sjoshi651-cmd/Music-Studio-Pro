# Phase 2A — native CPU SW reference worker

Phase 1 foundation CI passed (run 48710996649). This phase implements a standalone
local worker using ARM64 CPython, NumPy FFT and native ONNX Runtime 1.32.0, matching
the existing Android ONNX version. It is not yet packaged in the desktop DMG.
The Python worker is a development bridge; a distributable embedded runtime or
Swift/C++ binding and AVFoundation conversion/UI integration are still required.

The worker validates the exact approved SW manifest and graph/external tensor
SHA-256 and size, uses one CPU session for all six masks per four-second window,
centered reflect periodic Hann STFT, complex mask multiplication, inverse STFT,
and aligned PCM16 outputs with 25% crossfade. It exposes progress/ETA and
cooperative cancellation between inference windows; an active ONNX run cannot
yet be interrupted. It does not use network access during inference.

Native ARM64 CI installs the pinned dependencies, tests synthetic identity
masks, overlap alignment, cancellation and manifest rejection, privately restores
the pinned original APK SW graph and independently pinned PyTorch reference
archive, and checks spectral, six mask and six waveform relative L2 errors
against 0.001. Only metrics are uploaded. No claim of Mac parity until CI passes.

Local developer use (Python 3.11, Apple Silicon):
```sh
cd macos/engine
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
python -m unittest -v
python roformer.py --model-dir /path/to/VerifiedAssets/models/sw separate input-44100-stereo-pcm16.wav new-output-dir
```
Input must already be canonical stereo PCM16 WAV at 44.1 kHz. No model downloads
are performed in the worker. Use the existing private asset restoration tool.
The specialist 53-model engine, DrumSep, GUI integration, physical M4 benchmarks,
Core ML, and the production DMG integration remain pending. The Android branch
is not modified.
