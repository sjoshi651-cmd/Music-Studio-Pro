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

## Phase 6C — offline setup and asset readiness
The DMG packages the native Swift application and local Python worker scripts. It does not embed a Python interpreter, Python wheel binaries, private AI weights, SoundFonts, or FluidSynth shared libraries. Obtain these from trusted sources with applicable distribution rights. On a network-connected Apple Silicon Mac with native Python 3.11, prepare a local wheelhouse:
```sh
python3.11 scripts/offline_runtime.py prepare /path/to/new/wheelhouse
```
Transfer the entire wheelhouse to the offline Mac using trusted storage. Preserve the generated wheelhouse.json inventory; its hashes detect corruption but do not authenticate a substituted inventory. With a separately installed native ARM64 Python 3.11 and an existing destination parent, run:
```sh
python3.11 scripts/offline_runtime.py verify /path/to/wheelhouse
python3.11 scripts/offline_runtime.py install /path/to/wheelhouse /path/to/new/venv
```
Installation uses local wheels only, no package index, checks dependencies and verifies the pinned NumPy/ONNX Runtime versions and CPU provider. It will not replace an existing environment. The Python interpreter itself must be installed separately. Restore the exact pinned APK assets using restore_verified_assets.py and install separately obtained specialist pairs using specialist_install.py. Build studio-synth on Apple Silicon with the required FluidSynth installation using native/build-synth.sh. The helper remains dependent on its native shared libraries; it is not a self-contained binary.
Use the bundled Engine/offline_readiness.py with the configured venv:
```sh
/path/to/venv/bin/python offline_readiness.py --apk /path/to/pinned.apk --assets /path/to/VerifiedAssets --helper /path/to/studio-synth --all-specialists
```
The report checks runtime versions, pinned asset hashes, specialist manifests and model files, and native helper initialization. Optional checks not requested are explicitly reported as such. The helper self-test renders 64 silent samples without a SoundFont and does not establish real synthesis parity. Readiness does not certify inference accuracy or performance.

## Phase 6D — disk image packaging
The packager builds an ARM64 release executable with clean temporary staging, bundles offline setup scripts and a README, creates an Applications shortcut and a compressed read-only DMG, verifies the image, mounts it read-only, checks the mounted signature and required files, then publishes the DMG and SHA256.txt. The default is a development ad-hoc signature. An optional local Apple Developer ID Application identity and existing notarytool Keychain profile can be supplied with MSP_SIGN_IDENTITY and MSP_NOTARY_PROFILE. The release path uses hardened runtime, timestamped signatures, Apple notarization, stapling and Gatekeeper assessment; it must succeed before publishing a notarized-labeled image. No Apple credentials are embedded or assumed available. Do not ship a development image as a fully signed/notarized release. The final Mac build, actual offline installation, all model binaries, runtime/FluidSynth availability, notarization and physical M4 regression remain to be verified.

## Phase 6E — serial CPU release-candidate regression
The dedicated macos-final-regression workflow uses one macos-15 ARM64 hosted runner. It runs Python and Swift regression tests (including recovery and final mix), verifies local wheelhouse installation, compiles and tests the FluidSynth helper, restores the pinned APK, checks offline readiness, runs SW and wind independent parity, DrumSep and desktop separation smoke, CPU profile parity, Basic Pitch/classifier and replacement smoke, and serial synthetic inference for all 53 pinned specialist models. The specialist step has a 240-minute limit; an incomplete run is a failed gate, not a pass. Tests are fail-fast. Partial aggregate reports are uploaded when the runner reaches the upload step; runner allocation failure may produce no reports.
The release gate requires every current-run report, exact target coverage, verified model binary status, finite relative L2 <= 0.001 where measured, and success of the required worker protocols before building the DMG. After the mounted-image and checksum checks, the candidate report binds the DMG checksum to the exact tested Git revision. Only then is a CPU development DMG uploaded. This is not a final notarized, self-contained application. The separate Core ML graph/cache experiment remains unresolved and is not a CPU release gate. Physical M4 testing, independent reference sets for the other 52 specialists, real-song acceptance, fully bundled/licensed runtime and model assets, and Apple Developer ID/notarization are still separate release requirements. No Android files, Android secrets or Android workflows are changed.

## Linux comprehensive CPU diagnostic (not a Mac release gate)
The dedicated linux-mac-regression workflow uses one Ubuntu 24.04 x86_64 hosted runner. It checks Mac OAuth token refresh and read-only file metadata, all original portable Python tests, the 53-target source catalog, pinned APK asset hashes, actual Linux offline wheel installation, and the original FluidSynth C++ helper built on Linux. With valid Mac Drive access it also attempts real SW reference parity and both CPU profiles, desktop separation, DrumSep, wind reference parity, derived ONNX graph CPU parity, MIDI and instrument classification, SF2 replacement and serial real-model inference for all 53 specialists. The disposable diagnostic copy changes only platform guards and Linux wheelhouse architecture metadata; production ARM64 worker guards and checksums remain unchanged. The Linux tuned profile uses the existing conservative unknown-Mac-memory fallback, not a physical M4 tuning decision. Linux peak RSS is converted from KiB to bytes. Reports and unit-test text only are uploaded, no model/audio files or credentials. Missing inputs, timeouts, rejected graphs, failed or skipped tests are not a pass. This diagnostic does not certify CoreML graph/cache execution, native macOS performance, SwiftUI/AVFoundation tests, native ARM64 FluidSynth linkage, Mac offline wheels, physical M4 installation or DMG signing/notarization. It must not be used to publish a Mac release.
