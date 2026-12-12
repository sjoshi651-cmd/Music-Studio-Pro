#!/usr/bin/env python3
"""Private offline bundle builder for the exact verified xcode-27 CPU candidate.
Run on a trusted Apple Silicon Mac. No uploads, no network, no credential access.
Only use inputs you are entitled to copy. Output is development-signed, not notarized.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tarfile
import tempfile

SCRIPTS = Path(__file__).resolve().parent
ENGINE = SCRIPTS.parent / "engine"
sys.path[:0] = [str(SCRIPTS), str(ENGINE)]
BASE_SHA = "a09a20364c298cd8fc42618fed2c09d0d910efbed11d845dd61684a6f532a48b"
BASE_REVISION = "62f922176f403f50bfa05c0512517984f932ac69"
APP_NAME = "Music Studio Pro.app"
DMG_NAME = "Music-Studio-Pro-1.1.7-Mac-ARM64-private-offline-development.dmg"

def require(ok, message):
    if not ok:
        raise ValueError(message)

def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()

def run(*args, **kwargs):
    return subprocess.run([str(a) for a in args], check=True, **kwargs)

def runtime_check(python, runtime):
    # Run with ignored environment and user packages, and verify interpreter
    # and pinned modules actually resolve within the copied runtime.
    code = """import pathlib,platform,sys,numpy,onnxruntime
root=pathlib.Path(sys.argv[1]).resolve()
assert sys.platform=='darwin' and platform.machine()=='arm64'
assert sys.version_info[:2]==(3,11)
assert numpy.__version__=='2.2.6' and onnxruntime.__version__=='1.32.0'
assert 'CPUExecutionProvider' in onnxruntime.get_available_providers()
for p in (sys.executable,sys.prefix,numpy.__file__,onnxruntime.__file__):
    assert pathlib.Path(p).resolve().is_relative_to(root), p
print('Verified embedded ARM64 Python and ONNX CPU runtime')
"""
    run(python, "-E", "-s", "-B", "-c", code, runtime)

def unpack_runtime(archive, expected, dest):
    require(len(expected) == 64 and all(c in "0123456789abcdef" for c in expected),
            "Provide the trusted published SHA-256 for the runtime archive")
    require(digest(archive) == expected, "Runtime archive checksum mismatch")
    require(not dest.exists(), "Runtime destination exists")
    dest.mkdir()
    # CPython standalone install_only tar.gz; data filter rejects unsafe links,
    # absolute paths and special files. No archive is fetched by this script.
    with tarfile.open(archive, "r:gz") as tar:
        require(hasattr(tarfile, "data_filter"), "Use a security-patched Python 3.11 with tar data_filter")
        members = tar.getmembers()
        require(members and all(Path(m.name).parts[:1] == ("python",) for m in members),
                "Expected standalone archive rooted at python/")
        require(len({m.name for m in members}) == len(members), "Duplicate archive paths")
        tar.extractall(dest, members=members, filter="data")
    runtime = dest / "python"
    python = runtime / "bin/python3.11"
    require(python.is_file(), "Standalone Python executable missing")
    return runtime, python

def verify_fonts(assets, extra=None, allow_missing_reserved=False):
    from soundfont import inspect, RESERVED
    folder = assets / "soundfonts"
    folder.mkdir(exist_ok=True)
    if extra is not None:
        require(digest(extra) == RESERVED, "SSCANINDIA SHA-256 mismatch")
        dst = folder / "SSCANINDIA.sf2"
        if dst.exists():
            require(digest(dst) == RESERVED, "Conflicting SSCANINDIA file")
        else:
            shutil.copyfile(extra, dst)
    fonts = sorted(p for p in folder.iterdir() if p.suffix.lower() == ".sf2")
    require(fonts, "No bundled SF2 banks")
    records = {}
    for f in fonts:
        require(f.is_file() and not f.is_symlink(), "Unsafe SF2 path")
        inspect(f)
        checksum = digest(f)
        if f.name.casefold() == "sscanindia.sf2":
            require(checksum == RESERVED, "SSCANINDIA SHA-256 mismatch")
        records[f.name] = {"sha256": checksum, "bytes": f.stat().st_size}
    require(allow_missing_reserved or any(v["sha256"] == RESERVED for v in records.values()),
            "Pinned SSCANINDIA.sf2 missing; provide --sscanindia")
    return records

def mount(image, folder):
    run("hdiutil", "attach", image, "-readonly", "-nobrowse", "-mountpoint", folder)

def verify_payload(app):
    resource = app / "Contents/Resources"
    bundle = resource / "OfflineBundle"
    runtime = bundle / "Runtime/python"
    python = runtime / "bin/python3.11"
    runtime_check(python, runtime)
    run(python, "-E", "-s", "-B", resource / "Engine/offline_readiness.py",
        "--apk", bundle / "original-release.apk", "--assets", bundle / "VerifiedAssets",
        "--all-specialists", "--helper", bundle/"Native/studio-synth")
    native_script = resource / "Engine/bundle-native-synth.py"
    run(python, "-E", "-s", "-B", native_script, "verify", bundle/"Native")
    expected = json.loads((bundle / "bundle-report.json").read_text())
    require(verify_fonts(bundle / "VerifiedAssets", allow_missing_reserved=expected.get("allow_missing_sscanindia", False)) == expected["soundfonts"],
            "SoundFont inventory changed")

def setup_text(reserved_present):
    lines = [
        "Copy Music Studio Pro.app to Applications. In AI Engines select these paths inside the app:",
        "/Applications/Music Studio Pro.app/Contents/Resources/OfflineBundle/Runtime/python/bin/python3.11",
        "/Applications/Music Studio Pro.app/Contents/Resources/OfflineBundle/VerifiedAssets",
        "/Applications/Music Studio Pro.app/Contents/Resources/OfflineBundle/original-release.apk",
        "/Applications/Music Studio Pro.app/Contents/Resources/OfflineBundle/Native/studio-synth",
        "SSCANINDIA bundled and verified." if reserved_present else "SSCANINDIA omitted by request; import separately if needed.",
        "SSCANINDIA remains excluded from standard replacement. CPU default; not notarized or M4-tested.",
        "Private use only; do not redistribute these model and SoundFont binaries.",
    ]
    return "\n".join(lines) + "\n"

def build(a):
    from restore_verified_assets import restore
    from specialist_install import approved_catalog, install
    from specialist import TARGETS
    from offline_runtime import verify as verify_wheels
    require(sys.platform == "darwin" and platform.machine() == "arm64" and sys.version_info[:2] == (3,11),
            "Run on Apple Silicon with native Python 3.11")
    require(a.confirm_private_use, "Confirm lawful private use; this package contains private model weights")
    require(digest(a.base_dmg) == BASE_SHA, "Not the exact SHA-256 verified xcode-27 candidate")
    catalog = approved_catalog(a.apk)
    require(set(r["target"] for r in catalog["models"]) == set(TARGETS), "Wrong specialist catalog")
    wheels = verify_wheels(a.wheelhouse)
    out = a.output
    require(not out.exists() and out.parent.is_dir(), "Choose a new output directory")
    model_bytes = sum(r["onnx_bytes"] for r in catalog["models"])
    # Conservative space reservation for staging and compressed output.
    min_free = 2 * (model_bytes + 2*a.apk.stat().st_size + (a.sscanindia.stat().st_size if a.sscanindia else 0)) + 4*1024**3
    require(shutil.disk_usage(out.parent).free >= min_free, "Insufficient free space for private bundle staging and DMG")
    with tempfile.TemporaryDirectory(prefix=".msp-private-", dir=out.parent) as td:
        work = Path(td)
        source_mount = work / "source"
        source_mount.mkdir()
        stage = work / "stage"
        stage.mkdir()
        app = stage / APP_NAME
        mount(a.base_dmg, source_mount)
        try:
            original = source_mount / APP_NAME
            run("codesign", "--verify", "--strict", original)
            run("ditto", original, app)
        finally:
            run("hdiutil", "detach", source_mount)
        require(run("lipo", "-archs", app/"Contents/MacOS/MusicStudioPro", capture_output=True, text=True).stdout.strip() == "arm64",
                "Base app is not native ARM64")
        bundle = app / "Contents/Resources/OfflineBundle"
        bundle.mkdir()
        shutil.copyfile(a.apk, bundle / "original-release.apk")
        assets = bundle / "VerifiedAssets"
        restore(bundle / "original-release.apk", assets)
        for target in sorted(TARGETS):
            print(target, install(a.specialists/target, assets, catalog, target), flush=True)
        fonts = verify_fonts(assets, a.sscanindia, a.allow_missing_sscanindia)
        from soundfont import RESERVED
        reserved_present = any(v["sha256"] == RESERVED for v in fonts.values())
        runtime, python = unpack_runtime(a.runtime_archive, a.runtime_sha256, bundle/"Runtime")
        run(python, "-E", "-s", "-m", "pip", "--isolated", "--disable-pip-version-check",
            "install", "--no-index", "--no-deps", *wheels)
        run(python, "-E", "-s", "-m", "pip", "--isolated", "--disable-pip-version-check", "check")
        runtime_check(python, runtime)
        # Build and relocate the native helper with its complete dependency closure.
        run("bash", SCRIPTS.parent/"native/build-synth.sh")
        run(sys.executable, SCRIPTS/"bundle-native-synth.py", "build", SCRIPTS.parent/"native/bin/studio-synth", bundle/"Native")
        shutil.copyfile(SCRIPTS/"bundle-native-synth.py", app/"Contents/Resources/Engine/bundle-native-synth.py")
        report = {"status":"private_bundle_staged", "base_revision":BASE_REVISION, "base_sha256":BASE_SHA,
                  "runtime_archive_sha256":a.runtime_sha256, "specialist_binaries":len(TARGETS),
                  "soundfonts":fonts, "allow_missing_sscanindia":a.allow_missing_sscanindia,
                  "sscanindia_status":"verified_present" if reserved_present else "omitted_by_request", "production_backend":"CPU", "notarized":False,
                  "physical_m4_verified":False, "fluidsynth_helper_bundled":True}
        (bundle/"bundle-report.json").write_text(json.dumps(report, indent=2)+"\n")
        # Keep worker files and model checksum rules from the verified base app.
        # Deep ad-hoc signing is development-only; no Developer ID claim.
        run("codesign", "--force", "--deep", "--sign", "-", app)
        run("codesign", "--verify", "--deep", "--strict", app)
        verify_payload(app)
        (stage/"Applications").symlink_to("/Applications")
        (stage/"Private Offline Setup.txt").write_text(setup_text(reserved_present), encoding="utf-8")
        image = work / DMG_NAME
        run("hdiutil", "create", "-volname", "Music Studio Pro Private Offline", "-srcfolder", stage, "-format", "UDZO", image)
        run("hdiutil", "verify", image)
        mounted = work / "mounted"
        mounted.mkdir()
        mount(image, mounted)
        try:
            mounted_app = mounted / APP_NAME
            run("codesign", "--verify", "--deep", "--strict", mounted_app)
            # Proves relocated runtime and all pinned model/SF2 files are readable
            # from the finished read-only disk image, not just the staging path.
            verify_payload(mounted_app)
        finally:
            run("hdiutil", "detach", mounted)
        publish = work / "publish"
        publish.mkdir()
        sha = digest(image)
        shutil.move(image, publish/DMG_NAME)
        (publish/"SHA256.txt").write_text(f"{sha}  {DMG_NAME}\n")
        report.update(status="private_development_bundle_verified", dmg_sha256=sha)
        (publish/"bundle-report.json").write_text(json.dumps(report, indent=2)+"\n")
        require(not out.exists(), "Output path changed")
        publish.rename(out)
    print("Private development bundle:", out/DMG_NAME)

def main():
    p = argparse.ArgumentParser(description=__doc__)
    for name in ("base-dmg","apk","specialists","runtime-archive","wheelhouse","output"):
        p.add_argument("--"+name, type=lambda s: Path(s).expanduser().absolute(), required=True)
    p.add_argument("--runtime-sha256", required=True)
    p.add_argument("--sscanindia", type=lambda s: Path(s).expanduser().absolute())
    p.add_argument("--allow-missing-sscanindia", action="store_true", help="Allow absence only; never accept an invalid reserved bank")
    p.add_argument("--confirm-private-use", action="store_true")
    build(p.parse_args())

if __name__ == "__main__":
    main()
