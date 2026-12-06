# Release verification gate

This checklist separates implemented source code from actual verification. No Android build,
emulator test, AI inference, native runtime test or signed APK inspection was executed as part
of the source-only review on 2026-12-06. Do not mark any runtime gate passed on the strength
of a commit or a test source file.

## Required build and test gates

- Compile the full Android app, including JNI/FluidSynth, for the intended ARM64 APK and
  the x86_64 emulator configuration. Resolve compilation and link errors before proceeding.
- Execute the existing instrumentation suite, including SourceSafetyRegressionTest and RecoveryAndWavRegressionTest, MIDI
  transcription/resume tests, resampling, stem reconstruction, model parity, and mixer tests.
- Recheck the missing Android production-model parity reports; inventory all 53 models and
  distinguish converted/installed models from models with successful Android runtime evidence.
- Exercise the numbered UI workflow with a real local track: import, inspect, identify,
  separate, select, convert MIDI, replace, confirm, listen to complete mix and export.
- Compare replacement output duration/sample count against the original aligned stems.
  Confirm the unselected stems remain present, MIDI timing/key are preserved and clipping
  is bounded by the existing mixer. Exercise multiple simultaneous replacements.
- Cancel during transcription, synthesis and mixing; resume transcription after restarting
  the app; verify no incomplete MIDI or WAV is presented as a completed result.
- Test local and remote SoundFont imports, internal/SD copies and bundled assets. Check that
  SSCANINDIA is excluded from standard selection and synthesis while remaining installed.
  Test an already-renamed byte-identical copy with no identifying metadata against the
  permanently pinned SHA-256 from the original owner's Drive file, including clean app preferences.
- Verify preview completion gates, undo/redo, source selection invalidation, backgrounding
  and activity recreation. Reopen the last completed MIDI session and verify restored draft
  SoundFont choices require fresh preview/confirmation. A pending Android document-picker
  export is saved in activity state and a persistent approved-source journal; recreate the activity during the picker and test safe retry after process death.
- Test final WAV export through the Android document picker on supported devices/providers;
  reopen and decode the resulting file. The app now compares the reopened bytes with its
  rendered WAV; verify that failure to reopen is not reported as success. A provider write failure may leave a partial
  destination; retry requires a newly created empty document and a matching approved mix checksum.
- Verify startup cleanup removes only old abandoned render scratch data; preserve original
  audio, stems, checkpoint data, models, pending approved mixes, and user exports. Derived hash-named caches have a seven-day expiry and soft size target.
- Verify private Drive downloads, pause/resume, checksum validation and removable storage.
- Verify the final signed APK on a physical ARM64 device, including offline operation
  without Google Drive authorization, installation/upgrade, signing identity, and audio playback.

## Evidence to record

For each gate record commit SHA, device/ABI, model and asset versions or SHA-256 when
applicable, workflow run URL, result, relevant logs, and any remaining failure. The
release gate stays open until actual execution succeeds. Source-only checks and newly
written tests are not equivalent to passing runtime tests.

## Additional source-only review

- Completed MIDI batch metadata and draft replacement choices are persisted. Only the last
  completed session is retained in the recovery index; source stems and MIDI files remain on disk.
- Strict RIFF/PCM validation guards cached stems. Generated mix cache also has SHA-256 sidecars, and approved export content is verified before writing. Stem payload integrity is not independently certified.
- Cancellation controls cover identification, stem separation and replacement rendering; ONNX
  and native operations must reach their cooperative cancellation boundaries before stopping.
- Test same-file preview controls, stale UI results after reimporting an identical URI, and
  cancellation during bundled SoundFont extraction. Verify resumed source URI export protection.
- Named reserved SF2 imports and installed named banks now learn a local SHA-256 identity, excluding byte-identical renamed copies. The supplied original SSCANINDIA identity is now pinned; runtime checks of the original and renamed copies remain pending.
- No successful Android compilation or runtime test is asserted by these source-only commits.
