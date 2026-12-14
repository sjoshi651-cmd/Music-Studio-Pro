# Phase 2C / 2D acceptance of the existing Mac build 10

The workflow tests the private read-only image identified by SHA-256
7118831f3b0227b7bd6cffffc134006a75137dfd251824a2948b03247dae26a3.
It does not rebuild or modify the delivered DMG or Android files.

- 2C: compile the existing Android Kotlin spectral implementation without modification;
  generate independent DSP references, use a separate CPU ONNX session on the exact
  pinned graph and compare the packaged Mac DrumSep spectral and four waveform outputs
  against the Kotlin path (relative L2 <= 0.001, absolute <= 1e-7 for near-zero waveforms).
  This establishes cross-implementation numerical parity, not parity against original
  training weights or real-song separation accuracy.
- 2D: a native Swift test imports audio and invokes the actual bundled Python bridge
  and models, runs six-stem separation then combined DrumSep plus wind, strings and
  acoustic-guitar refinement, verifies all expected active stems and exact residual
  reconstruction, reloads saved project and verifies failed/cancelled jobs preserve
  all published state. Cancellation here is pre-start, not interruption of an active
  ONNX inference. This is not GUI automation.
- Only aggregate reports and test output are uploaded; no private model, audio or DMG
  binaries are published. Physical M4 GUI, real-song acceptance and acceleration remain
  separate requirements. A failed/skipped numerical gate is not a pass.
