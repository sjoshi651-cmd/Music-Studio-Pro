#!/bin/bash
# Build only on a trusted Apple Silicon Mac. No Google credentials or automatic upload.
set -euo pipefail
if [[ $# -ne 3 ]]; then
  echo "Usage: bash macos/scripts/build11-local.sh <Build10.dmg> <verified-MDX23C-candidate.zip-or-model.onnx> <new-output-directory>" >&2
  exit 2
fi
test "$(uname -s)" = Darwin
test "$(uname -m)" = arm64
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
BASE="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
CANDIDATE="$(cd "$(dirname "$2")" && pwd)/$(basename "$2")"
OUT="$(cd "$(dirname "$3")" && pwd)/$(basename "$3")"
test ! -e "$OUT"
test -f "$BASE"
test -f "$CANDIDATE"
xcodebuild -version
swift --version
test "$(shasum -a 256 "$BASE" | awk '{print $1}')" = 7118831f3b0227b7bd6cffffc134006a75137dfd251824a2948b03247dae26a3
CANDIDATE_SHA="$(shasum -a 256 "$CANDIDATE" | awk '{print $1}')"
case "$CANDIDATE_SHA" in
  6cfd871a6f2d542f8fe76556032413f7488ef409e9ec17e6845e7531dab7effa|05b3c473f5d2fcf25da1ab871b6edf1443bd02fe845bb0dcd543860b66810034) ;;
  *) echo "Not the verified FP32 archive or ONNX model" >&2; exit 1 ;;
esac
# Prevent an unrecorded source modification from being labeled as a verified revision.
test -z "$(git -C "$ROOT" status --porcelain --untracked-files=no)" || {
  echo "Tracked source files are modified. Use a clean Build 11 checkout." >&2; exit 1;
}
FREE_KIB="$(df -Pk "$(dirname "$OUT")" | awk 'END {print $4}')"
test "$FREE_KIB" -ge 41943040 || { echo "At least 40 GiB free working space required" >&2; exit 1; }
git -C "$ROOT" rev-parse HEAD
WORK="$(mktemp -d "$(dirname "$OUT")/.msp-build11-local-XXXXXX")"
MOUNT="$WORK/mount"
ATTACHED=0
GENERATED_TEST=""
cleanup() {
  local result=$?
  if [[ -n "$GENERATED_TEST" ]]; then rm -f -- "$GENERATED_TEST"; fi
  if [[ "$ATTACHED" = 1 ]]; then
    if ! hdiutil detach "$MOUNT"; then echo "Cannot detach $MOUNT; work directory retained" >&2; return; fi
  fi
  if [[ "$result" = 0 ]]; then
    rm -rf -- "$WORK"
  else
    echo "Build failed; private working files and diagnostic logs retained at $WORK" >&2
  fi
}
trap cleanup EXIT
mkdir "$MOUNT" "$WORK/inputs"
hdiutil attach "$BASE" -readonly -nobrowse -mountpoint "$MOUNT"
ATTACHED=1
APP="$MOUNT/Music Studio Pro.app"
codesign --verify --deep --strict "$APP"
test "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$APP/Contents/Info.plist")" = 10
BUNDLE="$APP/Contents/Resources/OfflineBundle"
ditto "$BUNDLE/Runtime/python" "$WORK/python"
cp "$BUNDLE/original-release.apk" "$WORK/inputs/original.apk"
hdiutil detach "$MOUNT"
ATTACHED=0
PY="$WORK/python/bin/python3.11"
cd "$ROOT"
"$PY" -E -s -B - "$WORK/inputs" "$CANDIDATE" <<'PY'
import sys,zipfile,shutil,platform
from pathlib import Path
import numpy,onnxruntime
assert sys.platform=="darwin" and platform.machine()=="arm64" and sys.version_info[:2]==(3,11)
assert numpy.__version__=="2.2.6" and onnxruntime.__version__=="1.32.0"
sys.path.insert(0,"macos/engine")
from transcription import MODELS,verify_assets
from mdx_model_store import NAME,verify_model,MODEL_SHA
from roformer import sha
from desktop_job import APK_SHA
root=Path(sys.argv[1]);archive=Path(sys.argv[2])
digest=sha(archive)
if digest==MODEL_SHA:
    verify_model(archive)
    shutil.copyfile(archive,root/NAME)
else:
    assert digest=="6cfd871a6f2d542f8fe76556032413f7488ef409e9ec17e6845e7531dab7effa"
    with zipfile.ZipFile(archive) as z:
        with z.open(NAME) as src,(root/NAME).open("xb") as dst:shutil.copyfileobj(src,dst)
verify_model(root/NAME)
apk=root/"original.apk";assert sha(apk)==APK_SHA
assets=root/"assets/models";assets.mkdir(parents=True)
with zipfile.ZipFile(apk) as z:
    for name in MODELS:
        with z.open("assets/models/"+name) as src,(assets/name).open("xb") as dst:shutil.copyfileobj(src,dst)
verify_assets(assets,apk)
PY
# Native production inference, Swift tests, and ARM64 executable are mandatory.
RUNNER_TEMP="$WORK" "$PY" -E -s -B .github/scripts/mac-build11-stage3.py "$WORK/inputs" | tee "$WORK/stage3.txt"
export STUDIO_TEST_PYTHON="$PY"
TEST_PATH="$ROOT/macos/Tests/StudioCoreTests/CrossPlatformNativeMigrationTests.swift"
"$PY" -E -s -B macos/scripts/prepare-native-cross-platform-test.py "$TEST_PATH"
GENERATED_TEST="$TEST_PATH"
swift test --package-path macos 2>&1 | tee "$WORK/swift-native.txt"
grep -q "BUILD11_APPLE_ACCEPTANCE" "$WORK/swift-native.txt"
grep -q "MAC_LEGACY_SNAPSHOT PASS" "$WORK/swift-native.txt"
grep -q "MAC_PORTABLE_MATERIALIZATION PASS" "$WORK/swift-native.txt"
rm -f -- "$GENERATED_TEST"
GENERATED_TEST=""
swift build --package-path macos -c release 2>&1 | tee "$WORK/swift-release.txt"
BIN="$(swift build --package-path macos -c release --show-bin-path)/MusicStudioPro"
test "$(lipo -archs "$BIN")" = arm64
cat "$WORK/stage3.txt" "$WORK/swift-native.txt" > "$WORK/native-gates.txt"
"$PY" -E -s -B macos/scripts/update-private-build11-dmg.py --base-dmg "$BASE" --model "$WORK/inputs/mdx23c-5stem-drumsep-fp32.onnx" --executable "$BIN" --native-report "$WORK/native-gates.txt" --output "$OUT" 2>&1 | tee "$WORK/package.txt"
cp "$WORK/swift-release.txt" "$WORK/package.txt" "$OUT/"
cp "$WORK/native-gates.txt" "$OUT/native-gates.txt"
echo "Private Build 11 output: $OUT"
