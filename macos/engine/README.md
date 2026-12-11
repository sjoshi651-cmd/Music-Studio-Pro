# Phase 2 — ARM64 RoFormer development workers

Phase 1 foundation CI passed (run 48710996649). Phase 2A adds standalone local
CPU inference using ARM64 CPython, NumPy FFT and native ONNX Runtime 1.32.0.
The first Phase 2A CI run passed all three synthetic tests and installed the native
runtime, but reference restoration failed due to an incorrectly transcribed
SHA-256. The corrected pin is taken from the existing successful Android workflow;
checksum verification is not relaxed.

Phase 2B implements the shared CPU worker and verified specialist catalog
validation and single-target routing for all 53 specialists. It rejects
overlapping target/group selections and validates individual model bytes, manifest,
shapes and previous Android evidence. The real wind specialist parity harness
uses the original independent fixture archive and pinned model/catalog.
One wind test is not a validation of all 53 model binaries. Catalogs passed to the
development harness must be restored from the exact pinned APK by CI; the
standalone harness is not a public untrusted model installer.

The SW worker validates the exact approved SW manifest and graph/external tensor
SHA-256 and size, uses one CPU session for all six masks per four-second window,
centered reflect periodic Hann STFT, complex mask multiplication, inverse STFT,
and aligned PCM16 outputs with 25% crossfade. The specialist worker reuses the
same DSP/streaming code with a single mask and the matching base parent.
Progress/ETA and cooperative cancellation operate between windows; an active ONNX
run cannot yet be interrupted. No network access is used during inference.

Native ARM64 CI tests synthetic DSP/streaming and specialist routing, restores
private pinned inputs, checks six SW masks and waveforms and one wind mask and
waveform against independent reference fixtures (relative L2 <= 0.001).
Only parity metrics are uploaded. Actual runtime parity remains pending.

Local developer SW use (Python 3.11, Apple Silicon):
```sh
cd macos/engine
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
python -m unittest -v
python roformer.py --model-dir /path/to/VerifiedAssets/models/sw separate input-44100-stereo-pcm16.wav new-output-dir
```
Input must be canonical stereo PCM16 WAV at 44.1 kHz. No model downloads occur
in inference. The Python bridge is not bundled in the desktop DMG. Specialist
bulk installation, residual/active-track transaction handling, DrumSep, GUI and
native conversion, physical M4 benchmarks, Core ML, and production runtime/DMG
packaging remain pending. Android branch unchanged.

## Phase 2C: DrumSep and transactional refinement
The hybrid spectral worker ports the original 4096-point normalized FFT, reflection,
Nyquist omission, inverse overlap normalization, four outputs and time/frequency
sum. The exact original model is restored with its pinned digest and byte count.
The two-window native smoke test checks shape, nonzero output and alignment, not
independent model parity. Refinement preserves original six stems and replaces
selected parents with children plus exact PCM16 residuals; overflow, invalid
input or cancellation aborts the entire new directory. Unit tests cover these
paths. Desktop GUI, bulk specialist asset installation and production packaging
are not yet implemented.\n