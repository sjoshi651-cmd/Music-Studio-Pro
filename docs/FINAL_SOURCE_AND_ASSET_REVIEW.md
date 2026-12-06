# Final source and asset follow-up — 2026-12-06

Source-only follow-up to AUDIT_REMEDIATION_2026-12-06.md. No GitHub Actions build,
Android compile, native link, model inference or instrumentation test was run.

## Asset pins

The seven Drive-supplied binary pins from the prior round remain in
.github/scripts/asset-integrity.py. Three additional expected digests are committed:

- Cnn14_16k.onnx.data:
  d95f724232bb60b78c8e9ef3e031a599e00be33e8347fbbd6472f6e1348e6a8b.
  Upstream file pointer: https://huggingface.co/Vaytl/PANNs_CNN14_ONNX/commit/7516fd3e0bde9323c0e4d6a49f777a76b1403e4c
  The matching upstream ONNX header SHA-256 agrees with the existing Drive pin.
  Download URL now uses that immutable revision.
- GeneralUser-GS.sf2:
  9575028c7a1f589f5770fccc8cff2734566af40cd26ed836944e9a5152688cfe.
  Published checksum for the exact already-pinned upstream revision:
  https://git.tankantswebhosting.com/Seth/OrbisDesk/src/commit/f45d388e627cbc595d0944456784fd2ea28cecfb/product-assets.lock.json
  Independently corroborated by the soundfont mirror: https://github.com/HKT0131/audio-assets
- LICENSE-GeneralUser-GS.txt:
  7b32efefdf95ce38a043799f0659853ddc00fbaa14d8c50f0aca16b9b8b405be.
  Published by the same revision-specific third-party lockfile.

These are expected checksum pins from accessible metadata/published records, not claims
that this session downloaded and hashed the exact build binaries. Direct retrieval of
the public SF2 binary was unsuccessful. The build script must actually compare the
downloaded bytes when compilation is next run. Four public Git revisions previously
pinned remain in use, and the HF weights revision is now pinned too.

The independently trusted original SSCANINDIA.sf2 was not found in connected Drive
search or conversation files. No digest was invented. Named imported/installed
reserved banks now register their SHA-256 locally and byte-identical renamed copies
are excluded in future standard replacement selection and synthesis. Legacy copies
with no identifying name or metadata remain unrecognized until the original is
registered. This local registry is not independent upstream verification.

## Additional source improvements

- Persistent approved WAV journal survives process restart; explicit retry chooses a
  fresh empty document, not a partial destination. Content hash is checked before
  opening the destination, then exported bytes are checked after writing.
- Generated mix cache SHA-256 sidecars detect same-length PCM corruption; invalid
  or pre-sidecar caches are rebuilt. Eviction removes associated sidecars.
- Editable loop region, whole-track option, A/B label reset, and full-preview
  approval gating. Region timing is approximate (MediaPlayer seek and 100 ms poll).
- Fixed full-mix playback callback arity after A/B API change.
- Group rendering checks canonical WAV structure. Cancelled group job is retained
  until complete; late preset dialog callbacks use the busy gate.
- Existing paused MIDI batch is not silently replaced by a new conversion.
  Basic Pitch journal and batch version bumped after the resampling change.
- Retry source URI is isolated from active replacement source identity.
- Regression source added for same-length mix corruption, persistent export journal,
  and locally learned reserved sound bank identity.
- Release checklist updated to distinguish these changes from runtime evidence.

## Remaining gates

Actual compilation (ARM64 and x86_64), native/ONNX execution, all specialist model
quality/parity tests, document provider compatibility, real picker/kill recovery,
loop accuracy, native cancellation, full regression, physical-device signed APK.
The original reserved bank's independently trusted checksum is still missing.
Other workflows and third-party dependency supply-chain pinning are not comprehensively
certified. A safe retry requires the approved local mix to remain in the cache;
Android cache eviction can make rerendering necessary. No overall percentage or
release readiness is certified by this report.
