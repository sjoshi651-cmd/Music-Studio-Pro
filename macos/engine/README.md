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
## Phase 2D: desktop development integration
The application now includes the separation workers and GUI controls for SW, specialist selection and DrumSep. The preview requires a user-configured native ARM64 Python 3.11 virtual environment with the pinned requirements. For example, from the repository on Apple Silicon:

```sh
cd macos/engine
python3.11 -m venv "$HOME/.musicstudio-venv"
"$HOME/.musicstudio-venv/bin/python" -m pip install -r requirements.txt
```

Select that exact venv/bin/python path and the verified asset directory in AI Engines. Restore the verified assets with scripts/restore_verified_assets.py; place downloaded and verified specialist model-manifest.json and <target>-production.onnx in specialists/<target>/ under that directory. Specialists also require selection of the exact original-release.apk to authenticate the catalog against its pinned APK digest. Do not substitute the current development DMG or another APK. The app never executes the APK. No cloud processing is used. Existing stem results are stored via an atomic project pointer; failed/cancelled new jobs preserve the previous result. The desktop worker uses stage-specific ETA and cooperative cancellation; conversion and model loading are indeterminate, and cancellation cannot interrupt an active ONNX call. Old successful job directories are preserved; disk cleanup and crash recovery are future work. CI exercises conversion and the process protocol using a synthetic fixture and a real SW subprocess, not GUI interaction. Python, ONNX libraries and model binaries are not bundled. Native app launch on physical M4, signing/notarization, all remaining specialist parity tests and production runtime packaging are pending.

## Phase 3A: transcription and instrument identification development CLI

Port of the Android Basic Pitch probability decoder, rational-clock windowed sinc resampling, SMF type 0 / 960 PPQ writer with pitch bends, optional tempo and key metadata, PANNs CNN14 (527 labels) and YAMNet (521 labels). Uses the exact original APK digest and per-asset manifest checks before loading any model. Mono/stereo PCM16 WAV input; CPU sessions are reused within each model stage. Cancellation is cooperative between windows, ETA is stage-specific. No automatic tempo/key detection or resume checkpoint journal yet. Instrument probabilities are independent model estimates, not calibrated identification certainty.

From the configured native ARM64 Python 3.11 environment:

```sh
python transcribe_cli.py --models /path/to/VerifiedAssets/models --original-apk /path/to/original-release.apk midi stem.wav new.mid --bpm 120
python transcribe_cli.py --models /path/to/VerifiedAssets/models --original-apk /path/to/original-release.apk identify stem.wav new-identification.json
```

The Phase 3A workflow checks resampling, polyphony, MIDI metadata and the real three model smoke tests on synthetic tones, not independent waveform/logit parity or real-song transcription/classification accuracy. Desktop per-stem MIDI and identification controls and packaging remain pending. Android source is unchanged.

## Phase 3B — desktop analysis
Every active stem has Convert to MIDI and Identify Instruments controls. Optional user-entered tempo/key metadata, note count, MIDI export and independent classifier estimates are persisted in stem-analysis.json by exact active source path. New separation paths do not reuse stale results. A failed or cancelled analysis leaves the previous index intact. The packaged app still needs the external verified Python environment, model files and pinned original APK. No MIDI audio synthesis, automatic tempo/key detection, checkpoint resume, physical-M4 GUI automation or final runtime bundling yet.

## Phase 4A — native FluidSynth development helper
The ARM64 C++ helper uses FluidSynth's sample-clock MIDI player, preserves independent melodic pitch-bend channels, forces the selected bank/program, and writes aligned stereo PCM16 WAV at 44.1 kHz. It checks cancellation while rendering, bounds playback duration, trims/pads to the requested source frame count and publishes via an exclusive hard link after completing the output. The Python wrapper scans bounded SF2 RIFF/INFO/phdr records, excludes bank 128 and reserved SSCANINDIA name, INFO and pinned SHA-256 identities, and persists learned reserved identities when encountered. This is not yet connected to the import/uninstall registry or GUI. The helper is a development executable linked against Homebrew FluidSynth; it is not bundled into the current app and will need a relocatable library package, license review, and runtime testing before distribution. CI restores GeneralUser-GS from the pinned original APK and verifies actual piano/violin render differences, velocity response, polyphonic energy, alignment and pre-cancel cleanup. Tests on physical M4, large SF2 files, live cancellation, automatic best/next preset ranking, preview/confirm/keep original, remembered presets, final mix/export, and GUI integration remain pending.

Developer build: install native fluidsynth and pkg-config, then run bash macos/native/build-synth.sh from the repository root. Use soundfont.render with the ReservedRegistry wrapper; do not use the raw helper to bypass preset restrictions. Android code is unchanged.

## Phase 4B — manual replacement GUI
Install the native Homebrew-linked helper as described above and choose its executable path in AI Engines. The development DMG includes the replacement Python worker but not the helper or its dynamic libraries. Choose an installed SF2 or a checksum-verified bundled bank, load presets, select a melodic bank/program, render aligned WAV, play the preview, and explicitly Confirm or Keep Original. Confirmed audio is indexed by exact source and MIDI identity; failed/cancelled jobs do not modify the index. Confirmed preset selection is remembered per project. Named reserved identities are learned at import and metadata identities when scanned; a never-scanned metadata-only bank removed before scan is not learned. Unconfirmed and old successful render directories are retained for now. Final mixing, automatic best-instrument selection, full runtime bundling and physical-M4 UI tests remain pending.

## Phase 4C — automatic best instrument
The desktop worker reads the exact generated SMF0/960 PPQ format and chooses a note-active three-second excerpt. It uses stem labels and previously computed PANNs/YAMNet hits (when present) to shortlist up to 24 standard eligible presets. It renders the same MIDI excerpt for each candidate with native FluidSynth, compares a 24-band normalized spectrum plus 12-bin envelope, and ranks by weighted similarity. Pitch bends are omitted in the ranking excerpt but retained for the full preview. This is a bounded heuristic, not a guarantee of original timbre or exhaustive matching. Classifier inference is not repeated automatically. SHA-256/bank/program identities deduplicate copies. Ranked and attempted identities persist by exact stem and MIDI path, and are reset only after explicit confirmation or source identity changes. Failed candidates are skipped; cancelled jobs preserve prior history. Preview does not alter confirmed audio. Unavailable candidates can cause early exhaustion, with an explicit Start Again option. Local runtime/helper setup still required. Real-song accuracy and physical M4 performance remain unverified.

## Phase 4D — final mix and WAV export
Native Swift streaming PCM16 mixer sums the selected aligned active stems, using confirmed replacement audio instead of its corresponding original. It measures peak before writing and attenuates only if the combined peak exceeds 29203 (about -1 dBFS); no upward normalization, per-track gain/pan controls or lossy export yet. Mix selection is saved by exact source path; the saved final WAV is only reusable when its selected source/replacement snapshot still matches. Unconfirmed previews never enter the mix. Cancellation is cooperative between blocks; temporary outputs are removed on failure. Stereo 44.1 kHz PCM16 WAV export only, with an atomic destination replacement. This relies on canonical WAV headers from the existing pipeline and does not verify stored output checksums or remove old successful jobs yet. Physical M4 UI/performance and real-song mix quality remain pending.

## Phase 5A — CPU optimization and experimental Core ML evaluation
The default stays on the verified CPU baseline (up to four threads, basic graph optimization, no arena/memory pattern/prepacking). An explicitly experimental tuned CPU profile uses up to six threads and extended graph optimization only on systems reporting at least 16 GiB physical memory, otherwise falls back to the baseline bounds. Available memory is not measured, so this is not dynamic load tuning. Worker windows reuse the PCM input buffer and sessions already reuse across inference windows. The benchmark compares both profiles with the same pinned SW reference and two warm four-second windows; a 10% speedup gate is reported, not used to auto-enable the profile. Core ML CPUAndGPU provider is an optional CI dispatch probe only; successful provider initialization does not prove GPU execution and no NPU mode is exposed. Production defaults are not changed; no physical M4 speed claim. Specialist tuned profile, if selected, has not been independently validated across all 53 models. DrumSep and transcription settings unchanged.

## Phase 5B — isolated Core ML evaluation
The dedicated macOS Core ML workflow requests CPUAndGPU / MLProgram / static shapes from the pinned ONNX Runtime. It records actual ORT per-provider node profiling events, Metal device visibility, CPU baseline and candidate parity against all six pinned SW masks and waveforms, warm window timings and process peak RSS. The child processes have independent time limits; an unavailable provider, crash, timeout, zero Core ML node events, parity failure or speedup below 1.10 is a rejected candidate, never a promoted production backend. Profiling indicates execution by Core ML EP but does not establish that physical GPU kernels executed. Metal visibility is a capability check, not execution proof. The standard hosted ARM64 runner is not a physical M4. CPU remains default; Python automatic provider retry is disabled only for experimental probes to avoid mislabeling CPU execution as successful acceleration. No ANE claim. Run locally using python coreml_evaluation.py <verified SW model directory> <independent fixtures directory> <report.json> after installing the pinned runtime, with the Metal probe optional. Only aggregate report JSON is uploaded, not ONNX traces or model files. Timing includes profiling overhead, excludes model loading, and is scoped to the fixed reference input.

## Phase 5B.1 — Core ML timeout diagnostics and alternative format
Run 48723936137 timed out after 900 seconds without a stage marker, so the root cause was not established. The new isolated evaluator atomically journals stage entries and completed durations before graph checksum verification, ORT session initialization, first inference, waveform parity, warm windows and profiling. Failure reports preserve the last stage and bounded worker diagnostics. Session initialization is a combined partition/conversion/compilation/load time; first inference may include deferred compilation. Both MLProgram and NeuralNetwork formats request CPUAndGPU, static shapes and disabled subgraph capture. Each runs a small MatMul/Relu model first, then the exact pinned full SW graph (small-model success does not establish full-model compatibility). The full MLProgram and NeuralNetwork child budgets are 900 and 600 seconds respectively. The original model is unchanged; CPU default remains. The small graph generator requires diagnostic-only onnx==1.19.1. Caching options exist but are not enabled by the benchmark, so no cache speedup is claimed. A successful Core ML EP trace still cannot prove actual GPU execution, especially on a virtual Metal device. No numerical or speed improvement is claimed until measurements complete.

## Phase 5B.2 — derived graph and compile-cache evaluation
The separate experiment infers static ONNX shapes and removes only Concat inputs proven empty along the concatenation axis with all other dimensions and dtype matching, then deletes unreachable pure nodes. It refuses unknown shapes and never edits the pinned source. Candidate graph and external weights get a fresh manifest and hashes, and must pass all six independent reference masks and waveforms on CPU before any Core ML candidate run. If no safe rewrite is discovered or CPU parity fails, the cache test uses the original verified graph and records the rejection. Full MLProgram cold-cache evaluation records partition counts, zero-dimension warnings, reference parity (even if a later warm window times out), checkpoint RSS, and separate initialization/inference. The fresh process warm-cache test reuses the same private directory and repeats reference parity; cache presence and timing do not prove a cache hit. Cache artifacts and derived graphs stay private and temporary. No production model, accelerator default or Android settings change. If graph inference or serialization exceeds runner resources, the experiment reports rejection instead of modifying source assets. Physical M4 validation is still required.

## Phase 5C — bounded CPU processing (source implementation)
The app exposes an opt-in tuned CPU profile; baseline remains default. Tuned SW and specialist inference use batches of 64 spectral frames for FFT and inverse FFT, preserving FP64 arithmetic, tensor layout, normalization, and overlap-add order. The profile caps CPU threads at 2 below 8 GiB or unknown memory, 3 from 8 to below 16 GiB, and 6 from 16 GiB, also bounded by detected CPU count. Physical memory is not a guarantee of available RAM. Existing ORT session reuse is retained within a job; refinement opens one model at a time. Input PCM normalization reuses the window and overlap ramp; residual subtraction streams one child block at a time, and refinement preflights output disk space. DrumSep and GPU/ANE defaults are unchanged. Regression tests compare full and bounded FFT with nontrivial masks at 4096, 176400 and 441000 samples. Actual model parity, peak RSS and speed measurements remain pending. No automatic promotion.

## Phase 5D — all 53 specialist integration review
The checked-in source catalog (run 47087195291) lists all 53 targets, matching Python routing and Swift UI exactly: other 39, guitar 3, vocals 3, bass 1, piano 2, drums 5. All 53 source digest pairs have valid SHA-256 syntax; 106 Drive file identifiers are distinct and size records are bounded. This is not the approved catalog: production must read the Android-verified catalog from the exact pinned APK (run 47995503438), including mobile profile and per-model checkpoint identity. Verification now cross-checks the checkpoint and profile against the pinned manifest and rejects duplicate file IDs. The repository source catalog alone cannot authorize inference.
From repository root, run `python macos/engine/specialist_audit.py --report specialist-source-audit.json` for the target-level static review. Add `--apk /path/to/pinned.apk --assets /path/to/assets` to verify all installed graphs and manifests, without inference. Missing or invalid binaries are reported individually and cause nonzero exit. This does not mark models runtime-tested. Previously verified wind parity remains historical evidence; all remaining 52 models need Mac runtime testing, and the new tuned profile needs all-model parity. No private files or model binaries are uploaded by this audit.

### Phase 5D — verified specialist installation and serial real-model gate
The bundled offline installer accepts local target directories containing the exact model-manifest.json and <target>-production.onnx. Run `python specialist_install.py --apk /path/to/pinned.apk --source /path/to/downloaded-pairs --assets /path/to/verified-assets` (optional repeated --target). It verifies the original APK digest, approved catalog, source pair and staged copy before publishing each new target directory. Existing valid targets are reused; damaged or conflicting targets are never overwritten automatically. A failed target produces a nonzero exit and leaves earlier verified installations intact. Use a single installer process. No network credentials are needed for local installation.
The dedicated CI workflow uses one ARM64 runner and one model child process at a time. It fetches the pinned original APK, then each private Drive graph and manifest using only the Mac secrets; Drive size/checksum metadata and downloaded SHA-256 are checked. A synthetic four-second stereo PCM refinement runs on both baseline and tuned CPU profiles, verifies route names, base preservation and exact PCM residual, and compares float mask and waveform relative L2 at 0.001. Per-model timeout is 300 seconds including download; reports are checkpointed per target and only aggregate JSON is uploaded. No private graphs, audio, credentials or reference binaries are artifacts. A failure or timeout is not a pass. This is an actual synthetic inference smoke and cross-profile consistency gate, not independent PyTorch parity or proof of physical M4 speed. Only wind has historical independent Mac parity; 52 independent reference sets remain unavailable. The CLI supports repeated --target for smaller local runs. No production accelerator changes.
