# Physical device acceptance — signed release candidate

APK: Music-Studio-Pro-signed-47751984301-1.apk
APK SHA-256: ff999eccb9cb475c3f883032a31f7ead08d694af7a0fa68b8645f3b4717cf479
Signer certificate SHA-256: 46d9b1f4f01e91123fb0ac1cf4ef8dd1398f4d35953df8a9fea90e58c10dd6ab
Release source: dff8b2c3243b564deffbb5112d05f74ba2920ffc
Build run: 47751984301. Signed compilation, native packaging, alignment and private Drive upload passed.
Regression: 38 passing methods in build run, two corrected test-only methods passed in run 47754959517.
Parity: all-target run 47755835881; outcome pending at preparation.
48 production and Gradle configuration blobs match between release source and parity source 1ea65a890a9a7abc99f0f734d33d18135f2becfc.

## Device procedure
Obtain APK from the private Drive account used by the build. Do not expose signing credentials.
On a trusted computer with Android SDK build-tools:
sha256sum Music-Studio-Pro-signed-47751984301-1.apk
apksigner verify --print-certs Music-Studio-Pro-signed-47751984301-1.apk
Compare both SHA-256 values above. Confirm Android 10 or newer and arm64-v8a support.
Back up existing user data; do not uninstall an existing app just to bypass a signature mismatch.
Install or upgrade, then disconnect network for offline tests.
Optional specialist models must be downloaded and verified before disconnecting; download itself is not offline.

Run all M01–M10 scenarios in REGRESSION_EXECUTION_PLAN_2026-12-07.md.
Record device model, Android version, ABI, available storage, sample identity, result and evidence for each.
No physical device connected to this session; every device case is NOT RUN.
Do not classify emulator parity or release packaging as physical-device evidence.
