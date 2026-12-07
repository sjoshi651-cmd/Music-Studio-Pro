# Regression execution preparation — 2026-12-07

## Automated inventory and evidence

Current source inventory: 14 instrumentation classes, 40 unique @Test methods.
- Core regression: 33 methods, including AdvancedPipelineRuntimeTest#rejectOverlappingTargets.
- Isolated memory-heavy groups: 5 methods across DrumSep, StemSeparator and ModelManager.
- Reference-dependent groups: 2 methods (RoFormer production parity and combined inference).

The diagnostics script derives an inventory from current Kotlin test sources, removes old
result XML before each group, and requires exactly the expected executed methods in fresh
JUnit XML. Missing, skipped, failed, duplicate or unexpected cases fail the group.
Each group writes coverage.json; test-inventory.json and test-groups.tsv are retained.
All six nonempty wind fixture files must be present for the reference-dependent groups.
Missing fixtures are recorded as skipped and make the full regression run fail.
The 53-target parity workflow also requires fresh XML for productionParity on each target.
Passing the wind pilot alone does not certify the remaining targets.

## Before execution

1. Obtain successful independent checksums for the three remaining primary binaries.
2. Record source commit, actual primary asset digests, catalog hash, production fixture run ID,
   Android SDK/NDK and device ABI. Confirm reference artifacts were produced by a trusted run.
3. Run Music Studio Pro APK Build with the successful wind reference artifact run ID.
4. Confirm the ARM64 build and x86_64 emulator native link; inspect all six diagnostic groups
   and their coverage.json, test-groups.tsv, logcat, crash and memory reports.
5. Run All 53 Android production parity with test_scope=all and the matching production
   reference run ID. Require all 53 targets, with actual Android parity logs and XML;
   a failed or missing target remains open. If using remaining scope, merge only matching
   model/manifest/version evidence, not unrelated historical passes.

## Physical-device / manual regression checklist (all NOT RUN)

Record commit, APK SHA-256, signing identity, device model, Android version, ABI,
test input identity, actual result, evidence location and any defect for every case.

| ID | Scenario | Expected result |
|---|---|---|
| M01 | Install and upgrade signed ARM64 APK; launch offline | Correct signing identity, launch and playback without network |
| M02 | Import real local stereo audio; inspect, identify, separate and convert MIDI | Correct ordering; source intact; durations, timing and key consistent |
| M03 | Replace two instruments at once; listen A/B and full mix | Aligned sample count, unselected stems retained, bounded clipping |
| M04 | Cancel identification, separation, MIDI, native synthesis and mix; restart and resume | No partial result published; checkpoint resume works |
| M05 | Import standard SF2 and original/renamed SSCANINDIA in clean app state | Standard bank usable; reserved bank never selectable or synthesized |
| M06 | Background/recreate activity; change source, undo/redo, seek/loop, restore draft | Stale previews rejected; fresh confirmation required |
| M07 | Recreate document picker and process; attempt original/alias overwrite; simulate write failure | Original preserved; only approved WAV exported; safe retry |
| M08 | Export WAV to internal/SD/provider, reopen and decode | Exact verified output; reopen failure never reported as success |
| M09 | Corrupt cached models/mixes; test repair and startup cleanup | Only known stale derived data removed; pending exports and originals preserved |
| M10 | Private Drive model download, pause/resume, checksum mismatch and removable storage | Verified model installation; invalid or partial downloads rejected |

Any failure requires an issue, fix, targeted rerun and final regression rerun on the release
candidate. Follow RELEASE_VERIFICATION.md for additional release gates. This document
does not record any new successful Android compilation, model inference or instrumentation
execution. The source inventory is not a runtime pass count.
