"""Record exact packaged asset hashes and check independently supplied trusted pins.

MSP_TRUSTED_ASSET_SHA256 is an optional JSON mapping from repository-relative paths
(or @fluid-archive) to independently verified SHA-256 values. An observed digest is
not a trusted upstream pin. Missing pins are reported rather than invented.
"""
import hashlib
import json
import os
from pathlib import Path

assets = Path("app/src/main/assets")
paths = sorted(p for root in (assets / "models", assets / "soundfonts")
               for p in root.rglob("*") if p.is_file() and p.name != ".gitkeep")
paths += [Path("app/libs/onnxruntime-android-1.32.0.aar")]
archive = Path(os.environ["RUNNER_TEMP"]) / "fluidsynth-android.zip"
trusted = json.loads(os.environ.get("TRUSTED_ASSET_SHA256") or "{}")
assert isinstance(trusted, dict)
observed = {}
packaged = {}
for p in paths + [archive]:
    key = "@fluid-archive" if p == archive else p.as_posix()
    with p.open("rb") as stream:
        sha = hashlib.file_digest(stream, "sha256").hexdigest()
    observed[key] = sha
    if p.is_relative_to(assets):
        packaged[p.relative_to(assets).as_posix()] = sha
    if key in trusted:
        expected = trusted[key]
        if not isinstance(expected, str) or sha != expected.lower():
            raise SystemExit("Trusted checksum mismatch: " + key)
    else:
        print("Independent trusted checksum not configured:", key)
unknown = set(trusted) - set(observed)
if unknown:
    raise SystemExit("Unknown trusted asset paths: " + ", ".join(sorted(unknown)))
(assets / "asset-sha256.json").write_text(json.dumps(packaged, indent=2) + "\n")
Path("build-asset-sha256.json").write_text(json.dumps(observed, indent=2) + "\n")
print("Observed build asset hashes:", json.dumps(observed, indent=2))
