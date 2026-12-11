#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
swift build -c release
BIN="$(swift build -c release --show-bin-path)/MusicStudioPro"
test "$(lipo -archs "$BIN")" = arm64
OUT="$PWD/dist"
APP="$OUT/Music Studio Pro.app"
mkdir -p "$APP/Contents/MacOS"
cp "$BIN" "$APP/Contents/MacOS/MusicStudioPro"
mkdir -p "$APP/Contents/Resources/Engine"
for f in roformer.py specialist.py specialist_install.py drumsep.py refinement.py desktop_job.py transcription.py desktop_transcription.py transcribe_cli.py soundfont.py desktop_replacement.py best_instrument.py runtime_profile.py benchmark_profiles.py coreml_evaluation.py requirements.txt; do
  cp "engine/$f" "$APP/Contents/Resources/Engine/$f"
done
cp scripts/restore_verified_assets.py "$APP/Contents/Resources/Engine/"
cp engine/README.md "$APP/Contents/Resources/Engine/README.md"
cat > "$APP/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleExecutable</key><string>MusicStudioPro</string>
<key>CFBundleIdentifier</key><string>com.musicstudiopro.mac</string>
<key>CFBundleName</key><string>Music Studio Pro</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleShortVersionString</key><string>1.1.7</string>
<key>CFBundleVersion</key><string>8</string>
<key>LSMinimumSystemVersion</key><string>14.0</string>
<key>NSHighResolutionCapable</key><true/>
</dict></plist>
PLIST
plutil -lint "$APP/Contents/Info.plist"
codesign --force --sign - "$APP"
codesign --verify --strict --verbose=2 "$APP"
DMG="$OUT/Music-Studio-Pro-1.1.7-Mac-ARM64-development.dmg"
hdiutil create -volname "Music Studio Pro Development" -srcfolder "$APP" -format UDZO -ov "$DMG"
hdiutil verify "$DMG"
shasum -a 256 "$DMG" > "$OUT/SHA256.txt"
