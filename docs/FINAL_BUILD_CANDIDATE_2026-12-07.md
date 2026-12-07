# Final build candidate static review — 2026-12-07

Baseline reviewed: 139630fd24a7ce8cd44dac6824f04948ba2174ec.
Scope: targeted cross-module integration, signing and regression evidence preparation,
not a full compiler or runtime review.

## Primary assets — OPEN
The previously recorded seven of ten primary full-byte matches remain unchanged.
HTDemucs and PANNs CNN14 3s have matching provider SHA-256 metadata but both exceed
the 268435456-byte Drive transfer limit. Direct container retrieval of those files
and the pinned CNN14 external weights URL failed because network access is unavailable.
Checksum-only Actions run 47738343764 failed; job 146363554693 has no recorded steps
and the log retrieval returned 404. Failure cause is not established. No additional
independent binary match is claimed. Run the existing checksum-only workflow on
the final candidate or hash the exact complete binary files locally.

## Regression evidence — local validator checks passed
The exact regression-evidence.py Git blob c9406e8e0803c677c38d9f2b742dad08c345a843
was reconstructed locally and matched with git hash-object; Python compilation passed.
Nine unittest methods passed locally against synthetic XML/Kotlin inputs: exact pass,
missing, skipped/failed/error, duplicate, unexpected, absent XML, malformed XML,
group partition and inventory parsing/rejection. Committed self-test blob
189c4991040f3db5bf157c57c5724a15ced67c6e matches the locally executed bytes.
The previous inventory of 14 classes and 40 methods remains the Android test plan.
The build now runs these host checks, actual source inventory and bash syntax check
before expensive dependency provisioning. Android instrumentation has NOT run.

## Targeted source integration review
Reviewed MainActivity's links to AudioDecoder, MusicAnalysis, InstrumentDetector,
StemSeparator, AdvancedStemPipeline, BasicPitchEngine, model store, replacement
panel, and approved export recovery/safety. Reviewed ReplacementPanel calls into
ReplacementMixEngine, which preserves unselected PCM and invokes InstrumentSynthesis
and FullTrackRenderer. InstrumentSynthesis checks ReservedSoundFonts and delegates to
FluidSynthEngine; the latter loads musicstudio_synth and uses a temporary PCM with
cancellation checks. Reviewed catalog manifest checks, specialist routing, JNI/CMake
ABI configuration and Gradle SDK/NDK configuration. This is a targeted static call-path
review; no new full semantic or concurrency proof is claimed.

## Signing and release candidate
Previously the build produced a personally signed debug variant. It now runs
gradle -PfinalRelease assembleRelease, uses the existing personal keystore and alias
musicstudio, rejects missing signing inputs and emulator ABI in finalRelease mode,
checks the existing pinned certificate SHA-1 fingerprint and single APK signer, and
records APK SHA-256, source commit and signature output. Existing native packaging and
16 KiB zip alignment checks remain. The temporary signing key is removed.
No key was created, retrieved, decrypted or replaced during this review. Actual
secret validity, keystore/certificate verification and APK signing remain runtime gates.
The APK is labeled a release candidate, not a verified production release.
The required wind reference run input must identify a successful matching fixture run.

## Execution after compute availability
Use the exact candidate commit recorded in the final-build-candidate-2026-12-07
branch at creation, rather than rerunning older APK jobs. The branch is a named
snapshot, not a protected immutable tag. If fixes are required, record a new candidate
commit. Complete all primary checksums, execute the release build and diagnostics,
all 53 parity targets and the physical-device checklist from REGRESSION_EXECUTION_PLAN.
Do not declare 100% release verification before actual passing evidence.

No Android APK build, Actions dispatch, model inference or Android runtime test was
performed in this review.
