# Apple notarization of private Build 10

The existing Build 10 disk image is ad-hoc signed, not notarized. This local helper signs the **exact previously verified Build 10** (SHA-256 pinned in the script), not the unbuilt later source changes. It does not rebuild AI models, alter Android, overwrite the previous DMG, or claim physical M4 application testing. Run on your own trusted Apple Silicon Mac; no hosted runner required.

## Prerequisites

- Active Apple Developer Program membership with valid Developer ID Application certificate and its private key installed in your Mac Keychain. Apple Development / Mac App Store certificates do not qualify.
- Xcode with notarytool and stapler; Python 3.11+ ARM64; at least 36 GiB free space.
- Your original Build 10 DMG downloaded from your private Drive.
- Rights and explicit consent to send the **entire** private offline bundle (including private model weights, original APK and SoundFont files) to Apple's notarization service. It is not a public App Store release, but Apple receives a copy. If not permitted, do not submit this full DMG.

## Setup (never put passwords or private keys in chat or repository)

Use Xcode Settings > Accounts > Manage Certificates to create or import Developer ID Application where your account role permits. In Terminal:

```sh
security find-identity -v -p codesigning
xcrun notarytool store-credentials "MSP-NOTARY" --apple-id "YOUR_APPLE_ID" --team-id "YOUR_TEAM_ID"
```

Enter your Apple app-specific password at the prompt. Keep it in Keychain. Generate an app-specific password at https://account.apple.com/ if required. Copy the 40-hex identity fingerprint corresponding to Developer ID Application. If no valid identity exists, stop; notarization cannot be completed.

From the macos-m4-native branch of this repository:

```sh
python3.11 macos/scripts/notarize-private-build10.py \
  --input "$HOME/Downloads/Music-Studio-Pro-1.1.7-Mac-ARM64-private-offline-group-playback-development.dmg" \
  --output "$HOME/Downloads/MSP-Build10-Notarized" \
  --identity YOUR_40_HEX_DEVELOPER_ID_FINGERPRINT \
  --notary-profile MSP-NOTARY \
  --confirm-private-upload
```

The script signs Mach-O code and nested containers inside-out with hardened runtime and secure timestamps, verifies the offline payload using bundled Python, creates and signs a new DMG, submits to Apple's notary service, requires Accepted, staples, validates the ticket, assesses DMG and mounted app with Gatekeeper, and rechecks the bundled runtime and assets. It does not weaken library validation or automatically add permissive entitlements. If hardened runtime breaks a dependency, inspect the failure and test a narrowly scoped fix; do not mark the release notarized.

Only a final external notarization-report.json with status accepted_stapled_gatekeeper_verified and notarized true, together with the stapled DMG and SHA256.txt, counts as complete. The embedded manifest is deliberately a pre-submission snapshot. Keep notary logs private. The helper does not upload to Drive automatically. If approved, upload the new DMG and final report to the existing owner-only folder, leaving Build 10 development untouched.

References: https://developer.apple.com/documentation/security/notarizing-macos-software-before-distribution/ and https://developer.apple.com/documentation/security/customizing-the-notarization-workflow

This helper is prepared but has not been executed on macOS with a real certificate. Apple acceptance and post-signing runtime checks are pending.
