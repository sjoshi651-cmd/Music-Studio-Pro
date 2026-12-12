# Private offline development DMG — Music Studio Pro 1.1.7

This optional local-only builder starts from the exact xcode-27 CPU regression candidate from run 48890200475, artifact 16585431404. It does not rebuild or alter Android, enable CoreML, or publish private binaries. The original DMG remains unchanged. Only run with lawful private copies of the assets. Do not upload the resulting image to a public repository or artifact.

## Inputs
- Extract the original candidate artifact ZIP; supply the original development DMG (pinned SHA-256 a09a20364c298cd8fc42618fed2c09d0d910efbed11d845dd61684a6f532a48b).
- Exact original release APK and 53 specialist subdirectories, each containing its pinned production ONNX and model manifest.
- If not present in the APK, supply the original pinned SSCANINDIA.sf2 separately. No substitute is accepted.
- Trusted relocatable Apple Silicon CPython 3.11 standalone install-only .tar.gz rooted at python/, with independently trusted published SHA-256. Do not copy a Homebrew venv or an Intel runtime. Keep the upstream license notices. The runtime must include pip.
- Native ARM64 wheelhouse containing the project's pinned dependencies; verify before using.
- A security-patched native Python 3.11 with tarfile data_filter, native macOS command-line tools, sufficient free local disk, and legal access to the above.

## Preparation
Install native Homebrew FluidSynth and pkg-config on the build Mac (`brew install fluidsynth pkg-config`). The packager builds the ARM64 helper and recursively copies and rewrites its non-system dylib dependencies; the target Mac does not need Homebrew for the helper. Preserve the collected dependency notices; redistribution licensing is separate.

Run from repository root on a trusted Mac:
```sh
python3.11 -m venv .private-build-env
source .private-build-env/bin/activate
python -m pip install -r macos/engine/requirements.txt google-api-python-client google-auth
mkdir -p "$HOME/msp-private"
python macos/scripts/offline_runtime.py prepare "$HOME/msp-private/wheels"
```
You can supply the APK and 53 model pairs from your existing private local files. Alternatively, privately configure the authorized GOOGLE_CLIENT_ID, GOOGLE_CLIENT_SECRET and GOOGLE_REFRESH_TOKEN environment variables (never paste into chat, source, or public CI), then run:
```sh
python macos/scripts/prepare-private-offline-inputs.py "$HOME/msp-private/inputs" --confirm-private-use
```
Completed valid model directories are reused on retry; invalid ones are rejected, not silently overwritten.

## Build
Replace the placeholder paths and runtime digest with your actual input values. Omit --sscanindia only if the pinned bank is already present in the APK.
```sh
python macos/scripts/package-private-offline.py \
  --base-dmg "/path/to/Music-Studio-Pro-1.1.7-Mac-ARM64-development.dmg" \
  --apk "$HOME/msp-private/inputs/original-release.apk" \
  --specialists "$HOME/msp-private/inputs/specialists" \
  --runtime-archive "/path/to/trusted-arm64-python-3.11-install_only.tar.gz" \
  --runtime-sha256 "REPLACE_WITH_TRUSTED_SHA256" \
  --wheelhouse "$HOME/msp-private/wheels" \
  --sscanindia "/path/to/SSCANINDIA.sf2" \
  --output "$HOME/msp-private/verified-output" \
  --confirm-private-use
```
The build is fail-closed: original DMG SHA, original APK, specialist model manifests and graph bytes, SF2 formats and reserved identity, runtime architecture and versions, offline wheel installation, ad-hoc signature, read-only mounted image and re-located runtime/imports must pass. A new SHA256.txt and report are written only after these checks. The private package includes the original APK as a verification anchor; the app never executes it. The mounted image check is not a fresh model inference suite.

Copy the resulting app to Applications. In AI Engines choose the four embedded paths shown in Private Offline Setup.txt inside the image. Existing user settings are not overwritten automatically. This bundles Python, verified model files and SoundFonts from the approved APK plus the pinned reserved bank; unrelated user-imported banks are not automatically included. The FluidSynth helper and its native library closure are bundled and checked after relocation and from the read-only mounted image. This is not notarized, does not establish physical M4 execution, and does not enable CoreML acceleration.

The public preflight workflow compiles the tooling and exercises synthetic archive integrity guards only; it never downloads or uploads private models.
