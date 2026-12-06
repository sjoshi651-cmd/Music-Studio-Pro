# Release verification gate

This checklist separates implemented source code from actual verification. No Android build,
emulator test, AI inference, native runtime test or signed APK inspection was executed as part
of the source-only review on 2026-12-06. Do not mark any runtime gate passed on the strength
of a commit or a test source file.

## Required build and test gates

- Compile the full Android app, including JNI/FluidSynth, for the intended ARM64 APK and
  the x86_64 emulator configuration. Resolve compilation and link errors before proceeding.
- Execute the existing instrumentation suite, including SourceSafetyRegressionTest, MIDI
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
  An already-renamed legacy copy with no identifying SF2 metadata cannot be identified by
  the name/metadata rule alone; establish its trusted SHA-256 using the original file.
- Verify preview completion gates, undo/redo, source selection invalidation, backgrounding
  and activity recreation. In particular, final export selection is currently session-local.
- Test final WAV export through the Android document picker on supported devices/providers;
  reopen and decode the resulting file. A provider write failure may leave a partial
  destination, which is reported by the app.
- Verify startup cleanup removes only old abandoned render scratch data; preserve original
  audio, stems, checkpoint data, models, complete mixes, and user exports.
- Verify private Drive downloads, pause/resume, checksum validation and removable storage.
- Verify the final signed APK on a physical ARM64 device, including offline operation
  without Google Drive authorization, installation/upgrade, signing identity, and audio playback.

## Evidence to record

For each gate record commit SHA, device/ABI, model and asset versions or SHA-256 when
applicable, workflow run URL, result, relevant logs, and any remaining failure. The
release gate stays open until actual execution succeeds. Source-only checks and newly
written tests are not equivalent to passing runtime tests.
