# Android SFZ / E-GMD drum replacement development candidate

Based on the existing verified Android cloud-restore branch. No Mac code changes.
This is an Android v1.1.8 signed **test candidate** (versionCode 12), not a production release. The separate feature branch and the previous installed app/release are preserved. The workflow uses the existing personal signing identity, retains every previous verified production asset byte except the additive asset hash manifest, and saves a new candidate to private Drive only after the model, native runtime, old cloud regression, signature and package checks succeed. The first unsigned candidate (run 51034809819) passed E-GMD checkpoint parity, all four x86_64 Android runtime tests and ARM64 compilation.

* The six-kit workflow uses **installed SFZ presets**, not dummy waveforms.
  The source archive and all kit samples must retain their relative hierarchy.
  ZIP or an extracted folder can be installed via Android's document provider;
  7z must be extracted first. Kits are not bundled into the APK.
* E-GMD input: original canonical 44.1 kHz stereo drums stem, mono downmix,
  pinned Apache-2.0 ONNX conversion of the Magenta checkpoint; 10 ms onset
  estimates and estimated MIDI velocities. A 10-second central window with
  2 seconds of context on either side bounds RAM. This is not beat quantization.
* Eight model categories are not a full articulation-level drum transcription.
  A kit that does not play a required GM note is rejected rather than dropping
  hits silently. Advanced SFZ path macros are not supported by this first
  safe validation policy. Round robin and velocity layers are performed by
  sfizz when the installed preset supplies them. Kit-specific acoustic attack
  delay still needs real audio verification.
* Cached MIDI from the original six-stem drum track is reused across kit
  previews. A completed preview must be explicitly applied before mixing.
  Original drum audio is protected. If optional drum refinement has already
  split the drum parent, reset the drum refinement before using this workflow.
* The SFZ override participates in the existing final aligned WAV mixing/export
  for this session only, along with SF2 instrument selections. It is deliberately
  not serialized as an SF2 recipe: local save / cross-platform cloud restore
  currently keep the original drums. This avoids breaking the portable v1
  schema; a future schema-compatible rendered-asset extension is needed.
* SF2 preset hearts are global local preferences, independent from selection
  and audition. Favorite filtering covers installed eligible SF2 presets.
  Renaming/uninstalling a managed SF2 migrates/removes its preference.
* sfizz is built from the checksum-pinned 1.2.3 source release. The supplied
  TensorFlow checkpoint is checked against the pinned converted ONNX model
  in CI before treating the model as verified. No third-party sample libraries
  or private Drive URLs are published to this repository.

Gates: original cloud regressions, checkpoint parity, native MIDI timing and
velocity fixture, missing mapping rejection, zip path rejection, favorite
persistence and unsigned ARM64 compile. A physical Android ARM64 test and
all six actual sample-package audits are still necessary before final release.
