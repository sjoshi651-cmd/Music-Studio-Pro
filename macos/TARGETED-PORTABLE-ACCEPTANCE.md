# Targeted portable and native checks
No model, APK or DMG assets are downloaded for these checks. Production remains CPU.
- Group playback: shared pause/resume state, end-of-playback cleanup, cancellation when leaving during preparation. Added multi-block sample-alignment/choice override and confirmed-vs-preview regression.
- Recovery: preserve malformed primary bytes and prior valid JSON backup; use validated recovery for analysis, replacement and best-instrument indexes. Restored results still require current source/MIDI identities.
- CoreML diagnostics: reject missing, zero, negative, non-finite or invalid timings and malformed parity/device evidence. Even a passing provider gate is only a physical-device candidate, not proof of GPU/ANE execution.
- CPU/memory: separate-process synthetic FFT stress for three non-window-aligned sizes; compare byte-identical spectral/waveform outputs and peak RSS. Does not run the actual models or measure physical M4 performance.
- Existing graph/cache candidate and physical accelerator verification remain separate; no change to pinned ONNX graphs or acceleration defaults.
- Local checks: four new Python policy tests passed; portable Swift recovery harness passed; extracted existing Spectral DSP stress passed with NumPy 2.3.5 on Linux. Pinned NumPy 2.2.6 repository CI and native SwiftUI verification pending. The existing Build 10 DMG is unchanged; the source changes need a subsequent Mac build.
