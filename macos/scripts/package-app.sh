#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
test "$(uname -m)" = arm64
swift build -c release
BIN="$(swift build -c release --show-bin-path)/MusicStudioPro"
test "$(lipo -archs "$BIN")" = arm64
OUT="$PWD/dist"
mkdir -p "$OUT"
WORK="$(mktemp -d "$OUT/.package-XXXXXX")"
MOUNT="$WORK/mount"
attached=0
cleanup() {
  if [ "$attached" = 1 ]; then
    if ! hdiutil detach "$MOUNT" >/dev/null; then
      echo "Could not detach test image; inspect $WORK" >&2
      return
    fi
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
STAGE="$WORK/stage"
APP="$STAGE/Music Studio Pro.app"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources/Engine" "$MOUNT"
cp "$BIN" "$APP/Contents/MacOS/MusicStudioPro"
for f in roformer.py specialist.py specialist_install.py specialist_drive.py project_google_login.py project_drive_storage.py drumsep.py mdx23c_five.py mdx_model_store.py midi_window_cache.py refinement.py refinement_ownership.py desktop_job.py transcription.py desktop_transcription.py transcribe_cli.py soundfont.py desktop_replacement.py best_instrument.py runtime_profile.py benchmark_profiles.py coreml_evaluation.py coreml_diagnostic_policy.py coreml_cache_policy.py offline_readiness.py requirements.txt; do
  cp "engine/$f" "$APP/Contents/Resources/Engine/$f"
done
cp scripts/restore_verified_assets.py scripts/offline_runtime.py "$APP/Contents/Resources/Engine/"
cp engine/README.md "$APP/Contents/Resources/Engine/README.md"
cp README.md "$STAGE/Setup and README.md"
ln -s /Applications "$STAGE/Applications"
cat > "$APP/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleExecutable</key><string>MusicStudioPro</string>
<key>CFBundleIdentifier</key><string>com.musicstudiopro.mac</string>
<key>CFBundleName</key><string>Music Studio Pro</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleShortVersionString</key><string>1.1.7</string>
<key>CFBundleVersion</key><string>9</string>
<key>LSMinimumSystemVersion</key><string>14.0</string>
<key>NSHighResolutionCapable</key><true/>
</dict></plist>
PLIST
plutil -lint "$APP/Contents/Info.plist"
MODE="development"
if [ -n "${MSP_SIGN_IDENTITY:-}" ]; then
  test -n "${MSP_NOTARY_PROFILE:-}"
  case "$MSP_SIGN_IDENTITY" in "Developer ID Application:"*) ;; *) echo "Developer ID Application identity required" >&2; exit 1;; esac
  MODE="notarized"
  codesign --force --timestamp --options runtime --sign "$MSP_SIGN_IDENTITY" "$APP"
else
  codesign --force --sign - "$APP"
fi
codesign --verify --strict --verbose=2 "$APP"
NAME="Music-Studio-Pro-1.1.7-Mac-ARM64-$MODE.dmg"
DMG="$WORK/$NAME"
hdiutil create -volname "Music Studio Pro" -srcfolder "$STAGE" -format UDZO "$DMG"
if [ "$MODE" = notarized ]; then
  codesign --force --timestamp --sign "$MSP_SIGN_IDENTITY" "$DMG"
  xcrun notarytool submit "$DMG" --keychain-profile "$MSP_NOTARY_PROFILE" --wait
  xcrun stapler staple "$DMG"
  xcrun stapler validate "$DMG"
fi
hdiutil verify "$DMG"
hdiutil attach "$DMG" -readonly -nobrowse -mountpoint "$MOUNT"
attached=1
MAPP="$MOUNT/Music Studio Pro.app"
codesign --verify --strict --verbose=2 "$MAPP"
test "$(lipo -archs "$MAPP/Contents/MacOS/MusicStudioPro")" = arm64
test "$(readlink "$MOUNT/Applications")" = /Applications
test -f "$MAPP/Contents/Resources/Engine/offline_runtime.py"
test -f "$MAPP/Contents/Resources/Engine/specialist_install.py"
test -f "$MAPP/Contents/Resources/Engine/project_google_login.py"
test -f "$MAPP/Contents/Resources/Engine/project_drive_storage.py"
test -f "$MAPP/Contents/Resources/Engine/offline_readiness.py"
if [ "$MODE" = notarized ]; then
  spctl --assess --type execute --verbose=2 "$MAPP"
fi
hdiutil detach "$MOUNT"
attached=0
(cd "$WORK"; shasum -a 256 "$NAME" > SHA256.txt; shasum -a 256 -c SHA256.txt)
mv -f "$DMG" "$OUT/$NAME"
mv -f "$WORK/SHA256.txt" "$OUT/SHA256.txt"
echo "Verified disk image: $OUT/$NAME"
