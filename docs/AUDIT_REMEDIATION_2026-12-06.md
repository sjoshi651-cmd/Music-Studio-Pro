# Audit remediation — 2026-12-06

Source-only implementation following SOURCE_AUDIT_2026-12-06.md. No Actions run,
Android compile, native link, model inference or instrumentation test was executed.

| Request | Source changes | Outstanding verification or limitation |
|---|---|---|
| Pending export recovery | Save pending cache WAV identity and source URI in activity saved state; recover only a matching validated generated WAV. | Android picker recreation and process death with saved state need device tests. An interrupted destination write is not automatically resumed. |
| Original overwrite protection | Require a new empty regular document opened without truncation; compare protected URI and descriptor inode/device where readable; retain original URI permission. | Providers that cannot safely expose a regular document or original descriptor may reject export. Provider-level aliases/races require testing. |
| Processing conflicts | Central activity busy checks across inspection, detection, separation, MIDI, replacement, model imports/downloads, group render and startup cleanup. | Test lifecycle/cancellation races and activity recreation; not a formal process-wide concurrency proof. |
| Bandlimited resampling | Generalized rational-clock windowed sinc resampler; connected stereo separation and both classifiers. | Run rate/tone/alias regression and Android inference parity; exact-rate bypass changes Basic Pitch preprocessing. |
| Specialist routing | All 53 catalog targets mapped to six base stem families; block whole-parent/child overlaps and DrumSep conflict. Preserve residual and original stem; same-name targets get _refined suffix. | Parent-stem inference is an engineering routing choice; each specialist needs quality/parity validation. Residual overflow deliberately rejects a refinement. |
| A/B and loop | Shared player switches original/replacement at current position and supports whole-track looping. Full uninterrupted replacement/mix playback is required for a fresh approval. | No adjustable loop region; device seek accuracy and lifecycle behavior need tests. |
| Corrupted model repair | Bundled cache verified against package asset digest and rebuilt. Explicit optional model redownload/reimport quarantines invalid copies; original bytes retained for diagnosis. | No automatic network repair without user request; inaccessible volumes and repair paths need runtime tests. |
| Automatic cache management | Startup-only age/size policy for generated hash-named mix WAVs; 7-day expiry, 1 GiB soft target for older entries; pending export excluded. | Permanent audio, models, checkpoints, and user exports are intentionally not deleted. Not a hard global quota. |
| Model checksum/version pinning | Seven actual project Drive binary SHA-256 values pinned from metadata, four public Git revisions pinned, packaged asset manifest generated and used by bundled model cache. | CNN14 external weights upstream revision/hash and independently trusted public SF2 hash remain unverified. Other CI workflows and supply-chain dependencies need further pin review. |
| Regression preparation | AuditCompletionRegressionTest covers routing, rate/alias tests, cache retention, cache repair and export recovery; existing routing test updated. | Tests are written, not executed. Device-level picker, multi-replacement, and native cancellation coverage still needed. |

The pinned Basic Pitch asset is the existing project Drive version; a public fallback must
match its SHA-256. The generated build-asset manifest is an observed checksum record, not
independent upstream authenticity evidence. Optional additional trusted pins may be supplied
in the MSP_TRUSTED_ASSET_SHA256 Actions repository variable; committed pins cannot be overridden.

Release remains gated by RELEASE_VERIFICATION.md and actual passing build/tests.
The SSCANINDIA legacy checksum issue is separate and remains open until the trusted source is available.
