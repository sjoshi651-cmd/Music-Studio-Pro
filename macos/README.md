# Music Studio Pro 1.1.7 — Apple Silicon development

This is a separate native macOS port of Android commit 0205c083f9550bc3d8dc678338e155d731c28f54.
The Android release branch remains untouched. Target macOS 14 or newer, Apple Silicon ARM64.

## Phase 1: verified on native ARM64 CI
- SwiftUI/AppKit desktop interface, native AVFoundation import/inspection/playback.
- Named local projects with independent original audio copies and atomic JSON save/load.
- Project schema reserves per-project last preset and replacement history, not yet wired to replacement UI.
- SF2 streaming import up to 1,500,000,000 bytes, RIFF size/header checks, pinned SSCANINDIA hash/name marking, bulk selected uninstall. Native synth/preset validation not yet implemented.
- Swift unit tests and ARM64 macOS CI with ad-hoc signed development DMG.
- Offline exact-asset extraction tool for the previously pinned Android APK. The checked-in Android catalog predates the verified release; use the catalog extracted from the exact APK, not the stale source file.
- Phase 2D preview adds offline separation controls using a configured local ARM64 Python environment and verified assets. See engine/README.md. This is not feature-complete or notarized.

## Development and build
On an Apple Silicon Mac with Xcode Command Line Tools:
```sh
cd macos
swift test
bash scripts/package-app.sh
```
The DMG is ad-hoc signed, not Apple Developer ID signed/notarized.
No network is needed for app import, playback or local storage.
For the next phase obtain the exact pinned original-release.apk privately and run:
```sh
python3 scripts/restore_verified_assets.py /path/to/original-release.apk /path/to/new/VerifiedAssets
```
No Android native libraries are used. The asset tool does not download or upload anything.

## Remaining implementation and release gates
1. Native ONNX Runtime ARM64 integration, CPU baseline session configuration and reuse.
2. Port centered reflect Hann STFT / complex-mask layout / overlap-add, SW six-head routing, and specialist/DrumSep routing; compare masks and waveforms against independent reference fixtures (relative L2 <= 0.001).
3. Port Basic Pitch decoding and MIDI writing, PANNs/YAMNet identification; preserve all models and checksums.
4. Native FluidSynth, preset browsing, reserved bank exclusions including INFO metadata, automatic best/next best ranking, preview/confirm/keep original, final export and project state.
5. Cancellation, ETA, bounded memory, background processing, regression tests. Validate on physical M4, benchmark CPU vs Core ML and only use acceleration when parity and measured speed pass. Do not imply ANE or GPU utilization from provider registration alone.
6. Developer ID signing and notarization require an Apple signing identity and credentials, separate from Android signing.

## Phase 6A — workflow and UI
Project search, specialist search and clear selection, current project marker, automatic reopening of the last valid project, and runtime path readiness are available. The readiness indicator only verifies filesystem paths, not installed dependency versions or model hashes. Specialist group/child and DrumSep conflicts are rejected before starting a job, matching Python validation. Re-separating an existing project requires confirmation because derived results may become stale. Existing stage progress/ETA and cooperative cancellation are retained.

## Phase 6B — error handling and recovery
Project metadata and the separation result index retain one previous snapshot before atomic publication. When an existing primary fails decoding or validation, the previous snapshot is independently validated against the project identity and referenced files before being restored. The damaged index is saved with a unique suffix for inspection. A missing index is not automatically recreated, and invalid backups are never restored. Opening a project loads each independent derived stage separately, preserving usable audio/stems and showing recovery notices for failed stages. Other damaged derived indexes require manual repair; no automatic reset, silent re-render, or deletion of project audio. Worker start failures, nonzero exits, signals, integrity errors, dependency errors and disk-space errors produce actionable hints. A signal is not proof of out-of-memory. Recovery is designed for the single-app local workflow, not concurrent writers; no mid-window inference resume. Regression tests are added but macOS compilation and runtime verification remain pending.
