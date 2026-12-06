# Binary and static verification — 2026-12-06

Baseline: main at 5a46283ccbf9d5dcb8afb442129e854e8b78aa6a.
No GitHub Actions job, Android APK compilation, Android native link, ONNX inference,
instrumentation execution or signed APK installation was performed in this review.

## Actual binary evidence

All 53 specialist ONNX files were obtained from their existing Drive file IDs and
independently hashed locally using SHA-256 over the complete file bytes. All 53
matched the corresponding catalog SHA-256 and exact size (161,904,704 bytes each,
8,580,949,312 bytes total). Drive metadata name/size/hash comparison also matched
53/53. The 53 complete manifest JSON files were obtained and hashed separately;
all matched manifest_sha256 and agreed with catalog target, onnx_sha256 and size.
The Drive catalog's actual bytes match the repository Git blob
587ada364f2adf0bfc896b51da07811d3bd24772, and the complete catalog SHA-256 is
dadf2dcbd09f0dac50341bfae7ec0890382c839131f9bb22820cb7b37c05a803.
Targets, 106 Drive file IDs and model digests are unique.

All 53 binary ONNX ModelProto/GraphProto wire structures were statically inspected
with a bounded protobuf-field reader, not an ONNX runtime or full semantic checker.
They have IR 8, one float spectral input and one float mask output of shape
[1,862,4100], 8946 graph nodes, 675 initializers and no external initializer data
references. All 53 manifests declare source revision
0677941f9cdfd891a6bc3336229244e197035327, stereo 44.1 kHz, 441000 samples,
FFT/window 2048, hop 512, normalized=false, zero_dc=true, diagnostic_only=false.
Maximum reported historical mask and waveform error: 1.9543967937352136e-06
and 1.8878207583838957e-06. These manifest values are not newly executed parity tests.

| Asset | Independent full-byte SHA-256 result | Other checks |
|---|---|---|
| FluidSynth Android ZIP | MATCH | CRC, headers, dual-ABI ELF/dependencies/symbols |
| ONNX Runtime Android AAR | MATCH | CRC, classes.jar, dual-ABI ELF/dependencies |
| CNN14 16k ONNX header | MATCH | IR 10, graph I/O, 29 external initializer references to Cnn14_16k.onnx.data |
| Basic Pitch nmp.onnx | MATCH | IR 8, input length 43844, 172x88 / 172x264 outputs |
| YAMNet | MATCH | IR 8, waveform input 15600, probs output 521 |
| GeneralUser-GS.sf2 | MATCH | Actual pinned upstream GitHub binary; RIFF/sfbk size |
| GeneralUser GS license | MATCH | Actual pinned upstream GitHub file |
| SSCANINDIA.sf2 | MATCH | Actual original Drive bytes; 256616602 bytes; RIFF/sfbk declared length |
| HTDemucs | Metadata MATCH only | Drive raw-file transfer rejected: 316446953 bytes exceeds 268435456-byte transfer limit |
| PANNs CNN14 3s | Metadata MATCH only | Drive raw-file transfer rejected: 327327994 bytes exceeds 268435456-byte transfer limit |
| CNN14 external weights | Expected upstream pin only | Full bytes not obtained in this session |

Seven of ten primary build asset pins have independent full-byte comparisons in
this session; the separate SSCANINDIA reserved identity and all 53 specialist
binaries also have full-byte matches. Optional six-stem/DrumSep test binaries,
generated classifier label maps and remaining supply-chain dependencies were not
independently downloaded and hashed in this review. ONNX semantic validation of
the three unavailable primary assets remains open, and CNN14's external weights
must be checked together with its header. No binary weights or SoundFont files
were committed to the repository.

## Actual native static evidence

Read actual archive bytes and inspected 10 FluidSynth and 2 ONNX Runtime shared
objects per ABI (ARM64 and x86_64): 24 libraries total. ZIP/AAR CRC passed.
All ELF64 architectures match, SONAMEs when present match filenames, LOAD segment
alignments are at least 0x4000, and DT_NEEDED closure is satisfied by archive
libraries plus public Android system libraries and the NDK-provided libc++_shared.so.
The 19 FluidSynth functions referenced by synth.cpp are exported by both
libfluidsynth.so binaries. javap confirmed required ORT Java classes, session options,
input/output metadata and tensor methods (getInfo inherited from OnnxTensorLike).
Exact synth.cpp Git blob d7c1098cf826c6832c5a436c93a00198371ee6fb passed a host
clang++ -std=c++17 -fsyntax-only check against the actual FluidSynth archive headers
and host JDK JNI headers. This is not an Android NDK cross-link or runtime test.

## Source/build/test changes

- Added native-preflight.py for both ABI input archives; build invokes it after
  checksum verification. Final APK packaging must also include ORT JNI libraries
  and libc++_shared.so, pass archive CRC and 16 KiB zipalign verification.
- Enabled NDK r27 flexible page sizes, uncompressed external model data and f32
  fixtures; CMake rejects missing headers or unsupported ABI early.
- Reviewed Gradle/AGP/Kotlin/JDK, SDK/NDK/CMake versions, ABI filter, manifest,
  signing configuration and primary build workflow statically. Full Android build
  is not certified.
- Catalog parser enforces exact targets, unique model/manifest IDs and hashes;
  known specialist manifests are verified when installed or reused. Model manifest
  tensor shape and bounded STFT contract checked before creating sessions.
- The catalog itself is now pinned in build asset integrity script.
- Read all 14 instrumentation test source files and primary diagnostics shell
  script. New regressions cover native cancellation cleanup and multi-track mix
  preservation. Diagnostic groups require fresh nonempty executed XML evidence;
  missing optional parity fixtures are explicitly recorded as skipped, not passed.
  Full Android instrumentation suite has not been executed.
- Remaining work: real Android compile and link, three primary asset byte
  comparisons, optional test asset and dependency verification, ONNX semantic and
  runtime tests, per-model Android parity, full regression and signed device APK.
