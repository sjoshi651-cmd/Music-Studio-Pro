# Android SFZ / E-GMD drum replacement development candidate

Based on the existing verified Android cloud-restore branch. No Mac code changes.
The preceding Android v1.1.8 signed **test candidate** (versionCode 12) is the base for the v1.1.9 update (versionCode 13); neither is a production release. The separate feature branch and the previous installed app/release are preserved. The workflow uses the existing personal signing identity, retains every previous verified production asset byte except the additive asset hash manifest, and saves a new candidate to private Drive only after the model, native runtime, old cloud regression, signature and package checks succeed. The first unsigned candidate (run 51034809819) passed E-GMD checkpoint parity, all four x86_64 Android runtime tests and ARM64 compilation.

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
  hits silently. Bounded ARIA-style macros and ordered nested includes are expanded
  into a checked temporary definition; unsupported syntax and path escapes are rejected. Round robin and velocity layers are performed by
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

## Audited kit-native MIDI mapping

The uploaded Muldjord and SynthesizerPercussion archives have factory keys 48–66, not the GM drum keyboard. The exact definition checksums identify the reviewed layouts, and only render events are remapped. The cached GM MIDI, frame timestamps and velocities remain unchanged. Gogodze's full kit has kick, snare, three toms and hats only (the closed hi-hat is key 46 using the default CC4 value). Muldjord has no claves region. SynthesizerPercussion provides two synthesized cymbal sounds, not separate ride and bell articulations. Missing categories cause an explicit error, not a dropped hit. An editable persistent per-definition note mapping is available for other factory or user kits; an intentional substitute is the user's choice. Native rendering still rejects silent target notes. Three other large sample archives have not been audited and must be validated with actual samples before calling the six-kit workflow fully verified.

## Larger factory kits and macro support

The upstream DRSKit, Naked Drums and Virtuosity source repositories show macro-based and nested include definitions. The compiler expands a bounded subset of sfizz 1.2.3-compatible directives, validates sample/image paths within the installed package, repeats includes in order, and passes only the flattened checked file to the native sampler. No original preset is modified. Factory note-map selection checks the main definition and external keymap digests together; use Jazz Basic for fixed closed-hat notes and Naked Drums GM where available. Supported source structures do not imply full runtime compatibility with all ARIA-specific features. The three large user archives still require actual asset and runtime audits; upstream text was reviewed but their binary archives were not fetched.

Public source references: https://github.com/sfzinstruments/DrumGizmo.DRSKit ; https://github.com/sfzinstruments/WilkinsonAudio.NakedDrums ; https://github.com/sfzinstruments/virtuosity_drums .


## v1.1.9 Drum Rhythm Alignment candidate

* Original stereo drums are analyzed at 5 ms intervals with actual peak sample
  offsets, and AI onset predictions can move at most 35 ms to a nearby source
  transient. Same-class predictions sharing a source anchor within 40 ms are
  reduced to one highest-confidence hit. Different classes or distinct
  transient anchors remain. No beat grid, tempo stretching, or arbitrary
  addition of unlabeled notes. The model still estimates drum types/velocity.
* Rebuilds the old v1 transcription cache to v2 without deleting projects or
  kits; the aligned MIDI is cached for all kit previews. The detected/reference
  BPM can label the MIDI while the matching tick conversion preserves absolute
  seconds, including tempo variations. This is not an inferred MIDI tempo map.
* The native sampler probes the attack onset for each used key/velocity band,
  compensates up to 100 ms with offline preroll and retains exact song frames.
  Layer/round-robin variability is not assumed to be perfectly corrected.
* Original and candidate WAVs are independently analyzed; display estimated
  BPM (song Inspect BPM when available), paired 12-second tempo windows, matched
  salient transients in both directions, and 90th-percentile timing difference.
  Allow apply only with >=90% matched onsets in both directions, P90 <=20 ms,
  exact length, no incompatible reliable tempo windows (allow half/double
  ambiguity), and a reviewed or user-confirmed MIDI note mapping. The gate is
  intentionally conservative; some musical recordings may fail. A/B remains
  available, and the original drums remain protected. BPM is an estimate, not
  a guarantee of correct articulation or every hit; no forced tempo correction.
* A/B uses existing synchronized seek controls; audition mapped drum notes in
  sequence and confirm manual mappings for unknown SFZ layouts. The source
  analysis currently supports tracks up to 60 minutes. The previous SFZ macro
  parser limitations, session-only replacement, and portable cloud format are
  unchanged.
* Tests include shifted AI hits, duplicates, independent simultaneous classes,
  expressive timing at two tempos, reference-tempo MIDI conversion, rejection
  of a shifted waveform, two velocity layers with leading sample silence,
  preroll at time zero, and exact rendered duration. Real phone, songs and
  all six kit packages remain necessary for production acceptance.


## v1.2.0 Whole Drums and DrumSep candidate

* Keeps the preceding signed v1.1.9 whole-drum workflow and v2 cached MIDI.
  Adds an explicit exclusive session-only routing mode when DrumSep is ready.
  Mode 1 uses the preserved BS-RoFormer drum parent; Mode 2 uses active drum
  children plus drums_residual. The parent never appears in the same preview
  or final mix as children. The original project topology and archive/cloud
  format remain unchanged. A MIDI-only recovery without the parent can still
  use the child mode; load the saved separated project to retrieve the parent.
* Each Kick, Snare, Toms, Hi-Hat (hh), Cymbals and Residual row accepts a
  separate SFZ choice, timing checked, with mapping audition, A/B and undo.
  Older ride/crash separate-head projects also retain distinct class policies.
  E-GMD probabilities are masked to the target family on each stem, not
  reclassified to fake a match. The model currently has one tom and one
  closed-hat pitch, plus ride/bell/crash estimates; it cannot guarantee
  detailed articulation or classification. Children use separately keyed v3
  MIDI caches; switching kits and modes reuses transcription.
* Residual is an exact difference signal, not a distinct drum instrument.
  Require confidence >0.80, a matching residual transient, no other nearby
  candidate/transient or any sibling transient in a bounded neighborhood,
  and quiet boundaries. Only those isolated events can be rendered. The
  composite copies every byte outside approved 220 ms windows unchanged,
  crossfades inside, ignores sample tails outside each window and checks
  detected attacks plus the combined waveform. If no eligible hit, keep
  original residual; this is intentionally conservative and cannot guarantee
  separating any unidentified content *inside* a selected window. Parent,
  children and original residual are never rewritten.
* Whole and individual applied WAVs stay separate and move to the next panel
  only when their immutable source is retained through refinement/reset.
  Switch modes without discarding the other choices. Resetting DrumSep drops
  obsolete child renders but retains the parent render if still valid.
  Group A/B and final mix use the same route. For multiple included individual
  drums with SFZ replacements, validate the combined original/replaced drum
  group before rendering the final mix. If the group timing check fails,
  listen in A/B and correct or undo the relevant choices.
* Selected kits, mode and residual edits are session-only; portable saves
  contain original active stems and compatible selection IDs, not virtual
  parent IDs or SFZ recipes. Export the confirmed final WAV separately.
  Favorites, installed kits, existing SF2 and cloud workflows are unchanged.
  The previous SFZ macro limitations remain, and physical Android testing
  with actual recordings and all sample kits is still required.
* Fresh JVM and Android fixtures cover exclusive routing, per-family note
  policy, independent replacements, no parent/child overlap, residual overlap
  rejection, retained unknown regions and cancellation, in addition to the
  preceding timing, sample attack, model, favorites and cloud regressions.

