#!/usr/bin/env python3
"""Sign and notarize the exact private Build 10 DMG on a trusted Apple Silicon Mac.
Requires a Developer ID Application identity and a preconfigured notarytool
Keychain profile. Never requests, prints or stores Apple login secrets.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile

SCRIPTS = Path(__file__).resolve().parent
BASE_SHA = "7118831f3b0227b7bd6cffffc134006a75137dfd251824a2948b03247dae26a3"
APP = "Music Studio Pro.app"
NAME = "Music-Studio-Pro-1.1.7-Mac-ARM64-Build10-private-offline-notarized.dmg"
MACH_MAGICS = {bytes.fromhex(x) for x in (
    "feedface", "cefaedfe", "feedfacf", "cffaedfe",
    "cafebabe", "bebafeca", "cafebabf", "bfbafeca",
)}


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def run(*args, **kwargs):
    return subprocess.run([str(x) for x in args], check=True, **kwargs)


def capture(*args):
    return run(*args, capture_output=True, text=True).stdout


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(8 * 1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def identity_check(identity):
    require(re.fullmatch(r"[0-9A-Fa-f]{40}", identity), "Use the 40-hex Developer ID identity fingerprint")
    ids = capture("security", "find-identity", "-v", "-p", "codesigning")
    matches = [line for line in ids.splitlines()
               if re.search(r"\b" + re.escape(identity) + r"\b", line, re.I)
               and '"Developer ID Application:' in line]
    require(len(matches) == 1, "Valid Developer ID Application certificate/private key not found in Keychain")


def mount(image, path):
    run("hdiutil", "attach", image, "-readonly", "-nobrowse", "-mountpoint", path)


def macho_files(app):
    result = []
    root = app.resolve(strict=True)
    for p in sorted(app.rglob("*")):
        if p.is_symlink():
            require(p.resolve(strict=True).is_relative_to(root), "External or broken app symlink: " + str(p.relative_to(app)))
            continue
        if not p.is_file():
            continue
        with p.open("rb") as f:
            magic = f.read(4)
        if magic in MACH_MAGICS and "Mach-O" in capture("/usr/bin/file", "-b", p):
            result.append(p)
    require(app / "Contents/MacOS/MusicStudioPro" in result, "Missing main Mach-O")
    return result


def sign_app(app, identity):
    files = macho_files(app)
    for p in files:
        require("arm64" in capture("lipo", "-archs", p).split(), "Non-ARM64 native member: " + str(p.relative_to(app)))
        run("codesign", "--force", "--timestamp", "--options", "runtime", "--sign", identity, p)
    # Sign nested code containers from the inside out, without using --deep to sign.
    containers = [p for p in app.rglob("*") if not p.is_symlink() and p.is_dir()
                  and p.suffix in (".framework", ".app", ".xpc", ".appex", ".bundle")
                  and any(f.is_relative_to(p) for f in files)]
    for p in sorted(containers, key=lambda x: len(x.parts), reverse=True):
        run("codesign", "--force", "--timestamp", "--options", "runtime", "--sign", identity, p)
    run("codesign", "--force", "--timestamp", "--options", "runtime", "--sign", identity, app)
    run("codesign", "--verify", "--deep", "--strict", "--verbose=2", app)
    for p in files:
        run("codesign", "--verify", "--strict", p)
    return len(files)


def verify_payload(app):
    # Use the shipped Python and its pinned dependencies; do not install
    # extra packages or modify the signed resources.
    python = app / "Contents/Resources/OfflineBundle/Runtime/python/bin/python3.11"
    code = ("import runpy,sys; from pathlib import Path; "
            "m=runpy.run_path(sys.argv[1]); m['verify_payload'](Path(sys.argv[2]))")
    run(python, "-E", "-s", "-B", "-c", code, SCRIPTS/"package-private-offline.py", app)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--input", type=Path, required=True)
    p.add_argument("--output", type=Path, required=True)
    p.add_argument("--identity", required=True, help="40-hex Developer ID Application certificate fingerprint")
    p.add_argument("--notary-profile", required=True, help="Existing notarytool Keychain profile")
    p.add_argument("--confirm-private-upload", action="store_true",
                   help="Confirm rights and consent to submit the entire private DMG to Apple")
    a = p.parse_args()
    require(sys.platform == "darwin" and platform.machine() == "arm64" and sys.version_info >= (3, 11),
            "Use native Apple Silicon macOS Python 3.11 or newer")
    require(a.confirm_private_upload, "Explicit consent to send private bundle contents to Apple required")
    source = a.input.expanduser().resolve(strict=True)
    out = a.output.expanduser().absolute()
    require(source.is_file() and source.suffix == ".dmg" and digest(source) == BASE_SHA, "Not the exact verified Build 10 DMG")
    require(not out.exists() and out.parent.is_dir(), "Choose a new output directory")
    require(shutil.disk_usage(out.parent).free >= 36*1024**3, "Reserve at least 36 GiB free disk space")
    identity_check(a.identity)
    run("xcrun", "--find", "notarytool")
    run("xcrun", "--find", "stapler")
    # Validate credentials without displaying account history.
    run("xcrun", "notarytool", "history", "--keychain-profile", a.notary_profile,
        "--output-format", "json", stdout=subprocess.DEVNULL)
    out.mkdir()
    report = {"status": "not_completed", "source_dmg_sha256": BASE_SHA,
              "build": 10, "notarized": False, "production_backend": "CPU",
              "physical_m4_verified": False, "source_update_included": False}
    def save():
        temp = out/"notarization-report.part"
        temp.write_text(json.dumps(report, indent=2)+"\n")
        temp.replace(out/"notarization-report.json")
    save()
    try:
        with tempfile.TemporaryDirectory(prefix=".msp-notary-", dir=out.parent) as td:
            work = Path(td)
            stage = work/"stage"; stage.mkdir()
            mounted = work/"source"; mounted.mkdir()
            mount(source, mounted)
            try:
                old = mounted/APP
                run("codesign", "--verify", "--deep", "--strict", old)
                require(capture("/usr/libexec/PlistBuddy", "-c", "Print :CFBundleVersion", old/"Contents/Info.plist").strip()=="10",
                        "Wrong app build")
                run("ditto", old, stage/APP)
                shutil.copyfile(mounted/"Private Offline Setup.txt", stage/"Private Offline Setup.txt")
            finally:
                run("hdiutil", "detach", mounted)
            app = stage/APP
            bundle = app/"Contents/Resources/OfflineBundle"
            bp = bundle/"bundle-report.json"
            data = json.loads(bp.read_text())
            require(data.get("specialist_binaries")==53 and data.get("group_playback") is True,
                    "Unexpected offline bundle")
            data.update(notarization_requested=True, notarized=False,
                        notarization_status="pre-submission manifest; see external notarization-report.json")
            bp.write_text(json.dumps(data, indent=2)+"\n")
            setup = stage/"Private Offline Setup.txt"
            text = setup.read_text().replace("not notarized or M4-tested", "physical M4 testing pending")
            setup.write_text(text+"\nDeveloper ID signing and notarization are verified in the external delivery report.\n")
            (stage/"Applications").symlink_to("/Applications")
            report["signed_macho_files"] = sign_app(app, a.identity)
            verify_payload(app)
            report["signed_payload_verified"] = True; save()
            image = work/NAME
            run("hdiutil", "create", "-volname", "Music Studio Pro Private Offline",
                "-srcfolder", stage, "-format", "UDZO", image)
            run("codesign", "--force", "--timestamp", "--sign", a.identity, image)
            run("hdiutil", "verify", image)
            # Keep exact response even for rejected submissions; do not publish a DMG
            # under the notarized filename until all final gates pass.
            result = subprocess.run(["xcrun","notarytool","submit",str(image),
                                     "--keychain-profile",a.notary_profile,"--wait",
                                     "--output-format","json"],capture_output=True,text=True)
            (out/"notary-submission.json").write_text(result.stdout)
            if result.stderr:
                (out/"notary-diagnostics.txt").write_text(result.stderr)
            try:
                submission = json.loads(result.stdout)
            except json.JSONDecodeError:
                raise RuntimeError("Notary service did not return a submission result")
            report["submission_id"] = submission.get("id")
            report["apple_status"] = submission.get("status")
            save()
            if submission.get("id"):
                subprocess.run(["xcrun","notarytool","log",submission["id"],
                                "--keychain-profile",a.notary_profile,str(out/"notary-log.json")],check=False)
            require(result.returncode==0 and submission.get("status")=="Accepted",
                    "Apple did not accept notarization; inspect local diagnostic files")
            run("xcrun", "stapler", "staple", image)
            run("xcrun", "stapler", "validate", image)
            run("codesign", "--verify", "--strict", image)
            run("hdiutil", "verify", image)
            run("spctl", "--assess", "--type", "open", "--context", "context:primary-signature", "--verbose=2", image)
            check = work/"check"; check.mkdir()
            mount(image, check)
            try:
                installed = check/APP
                run("codesign", "--verify", "--deep", "--strict", installed)
                run("spctl", "--assess", "--type", "execute", "--verbose=2", installed)
                verify_payload(installed)
            finally:
                run("hdiutil", "detach", check)
            final_sha = digest(image)
            shutil.move(image, out/NAME)
            (out/"SHA256.txt").write_text(final_sha+"  "+NAME+"\n")
            report.update(status="accepted_stapled_gatekeeper_verified", notarized=True,
                          dmg_sha256=final_sha, mounted_offline_payload_verified=True)
            save()
            print("Apple notarization accepted, stapled and Gatekeeper verified:", out/NAME)
    except Exception as exc:
        report.update(status="not_completed", error_type=type(exc).__name__)
        save()
        raise


if __name__ == "__main__":
    main()
