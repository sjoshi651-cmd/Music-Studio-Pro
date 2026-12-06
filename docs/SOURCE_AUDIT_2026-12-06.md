# Cross-phase source audit — 2026-12-06

Baseline: main at f4ed84b714f979ce98b6e252a86b3aa632f494ad.
Scope: repository tree inventory (100 entries, not truncated), Android Kotlin modules, JNI/CMake,
manifest/Gradle, runtime-test coverage, and CI workflow configuration/diagnostics. This is a
manual source review plus selected safety fixes, not a compiler, full formal line-by-line
verification, security certification, or execution of Android/ONNX/native tests. Binary model
assets and native library dependencies are not audited as source. No workflow was dispatched.

## Review by functional phase

| Area | Findings and status |
|---|---|
| Import, playback, audio decoding | Decoder format/finite sample guards and extractor release fixed. MainActivity still has session-local original audio selection. Audio decoder supports PCM16/float; device codec compatibility must be tested. |
| BPM/key and instrument identification | Streaming analysis, spectral flux, chroma and dual classifiers present. Cancellation and stale-result guards present. Detector uses simple sample averaging/rational phase, not a bandlimited resampler. Confidence/label mapping and long-track resource behavior need validation. |
| Four-/six-stem separation | Window overlap and transactional scratch cleanup present. Added output storage check, frame limit during decode, overlap finite checks, strict WAV validation. Input resampling currently uses sample repetition/selection; quality improvement and reference parity for non-44.1 kHz remain. |
| Advanced DrumSep/BS-RoFormer refinement | Model digest checks, overlap prevention and parent/residual preservation present. Added strict WAV and disk guards plus manifest size bounds. Direct-stem and drum-family specialist models are intentionally not routed into 'other'; catalog count 53 is not 53 active specialist routes. Remaining runtime parity reports and model routing requirements are open. |
| Basic Pitch/MIDI | Window inference, CRC checkpoint resume and structural MIDI validation present. Fixed dropped key metadata for enharmonic names and prepared regression test. Pitch-bend channel overflow falls back to unbent channel 0; polyphonic collision cases need tests. Checkpoint/MIDI recovery is not a full project history. |
| SoundFont and native synthesis | Bounded import, verified download, filename/metadata exclusion and cancellation present. Fixed JNI callback lifetime and native preset bounds. Original SSCANINDIA trusted digest is still needed for identity-free renamed legacy copies. Native synthesis duration, percussion treatment and real instrument sound quality require testing. |
| Replacement and mixing | UI uses ReplacementPanel, ReplacementSession, ReplacementMixEngine and FullTrackRenderer; original stems retained. Confirmation and undo/redo exist. PreviewPlayer and FullMixPreview are alternative, currently unconnected controllers and should not be counted as active A/B or looping UI. Test multi-replacement, normalization, preview cancellation and storage. |
| Export and restart recovery | Last completed MIDI batch and draft choices can be reopened. Reconfirmed preview required; exported bytes compared to rendered WAV. Pending export picker still session-local; different provider URI aliases may point at same original. Export failures may leave a partial provider file. Add stronger lifecycle and destination protection before release. |
| Model downloads and storage | Digest verification, HTTPS, optional Drive authorization, range resume and non-destructive SD copy present. Review manifest trust for manual imports, corrupt installed model repair, cancellation during verification/install and disk capacity across copies. Some metadata/file scans and preference commits occur on UI thread. |
| Android, CI and release | Inspected manifest, Gradle and CMake integration, CI workflow triggers/permissions, runtime test selection and reports fallback. Build depends on CI-provisioned model assets, ONNX AAR and FluidSynth headers/libraries; artifact availability and native ABI must be verified by real build. Workflows are manually dispatched. Most third-party workflow actions use major version tags and some assets use mutable upstream URLs; pinning/digests remain supply-chain hardening items. |

## Changes committed in this audit

- 67ef707: Decoder finite PCM/format and resource cleanup.
- d84e690: Separation frame/space/overlap and WAV validation.
- 58aafe8: Enharmonic MIDI key metadata.
- f67eea3: RoFormer manifest bounds and WAV validation.
- 3267246: DrumSep WAV validation and storage guard.
- bb9a000: Enharmonic MIDI regression test source.
- 0b87174: Native callback lifetime and preset bounds.

## Remaining static work, prioritized

1. Pending export lifecycle recovery and stronger source-destination alias protection.
2. Review operation ownership across the large MainActivity, activity recreation and cancellation;
   ensure analysis/identification/separation/download cannot race for memory or publish stale UI.
3. Generalize the bandlimited resampler for stem separation and detection, with tests for exact
   duration and anti-alias behavior; do not change model input contracts without parity evidence.
4. Decide intended routing for catalog targets not currently applied to the active refinement
   pipeline, and whether A/B switching and looping are required user-facing features.
5. Improve model repair/reinstallation, manifest trust, bounded cache retention and artifact pinning.
6. Add regression coverage for multi-replacement, native cancellation and picker recreation.
7. Obtain a trusted SSCANINDIA source checksum; this cannot be inferred from a filename.

## Runtime release gates (not passed by source review)

See RELEASE_VERIFICATION.md. Compile ARM64 and emulator configurations; run tests including
all pending production-model parity checks; verify actual full workflow and signed APK on device.
The prior failed build is not evidence of a current source compilation failure or success.
No percentage is certified by this audit. Further static review remains appropriate where the
workflow review was configuration-level rather than a complete review of embedded scripts.
