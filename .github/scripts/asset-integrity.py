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
paths += [assets / "private-model-catalog.json", Path("app/libs/onnxruntime-android-1.32.0.aar")]
archive = Path(os.environ["RUNNER_TEMP"]) / "fluidsynth-android.zip"
# SHA-256 from metadata of the exact Drive files provisioned by the project.
trusted = {
    "app/src/main/assets/private-model-catalog.json": "dadf2dcbd09f0dac50341bfae7ec0890382c839131f9bb22820cb7b37c05a803",
    "app/src/main/assets/models/Cnn14_16k.onnx.data": "d95f724232bb60b78c8e9ef3e031a599e00be33e8347fbbd6472f6e1348e6a8b",
    "app/src/main/assets/soundfonts/GeneralUser-GS.sf2": "9575028c7a1f589f5770fccc8cff2734566af40cd26ed836944e9a5152688cfe",
    "app/src/main/assets/soundfonts/LICENSE-GeneralUser-GS.txt": "7b32efefdf95ce38a043799f0659853ddc00fbaa14d8c50f0aca16b9b8b405be",
    "@fluid-archive": "bd857239cceb9ac22e1b3702910b2639f77159be8262ea922a25fd34e66c8141",
    "app/src/main/assets/models/drumsep_v2.onnx": "b05779ea756870f3fe359c63ac501dd12caf3b24d66237b1404bb4dd5b32839a",
    "app/src/main/assets/models/Cnn14_16k.onnx": "ad56b79861aaecc29a27e3e47923954de81418a181135f4d94de8d1a15e0fa9c",
    "app/src/main/assets/models/panns-cnn14-3s.onnx": "f8d75f78a2d3884e8e1f8976d9e63d8c80752dc242b377e6fa0282988d94cb0e",
    "app/src/main/assets/models/yamnet.onnx": "98936f40391a8817375cc430d83060b2f63063410d1d8b6ca39658234a2a2bef",
    "app/src/main/assets/models/nmp.onnx": "2c3c1d144bfa61ad236e92e169c13535c880469a12a047d4e73451f2c059a0ec",
    "app/libs/onnxruntime-android-1.32.0.aar": "8e8dbb412ed4939675a157702f0c1e3621b436a645af7f7244536ac20bfad628"
}
catalog_key="app/src/main/assets/private-model-catalog.json"
legacy_pin=trusted[catalog_key]
mobile_pin=os.environ.get("MOBILE_CATALOG_SHA256")
if mobile_pin:
    catalog=json.loads(Path(catalog_key).read_text())
    assert catalog["runtime_profile"]=="mobile-fp32-q32-4s-v1" and catalog["android_verified"] is True
    assert catalog["source_run"]==int(os.environ["GITHUB_RUN_ID"])
    assert len(catalog["models"])==53 and all(m["android_verified"] is True and m["android_evidence_run"]==catalog["source_run"] for m in catalog["models"])
    assert len(mobile_pin)==64 and all(x in "0123456789abcdef" for x in mobile_pin)
    trusted[catalog_key]=mobile_pin
additional = json.loads(os.environ.get("TRUSTED_ASSET_SHA256") or "{}")
assert isinstance(additional, dict)
for key, value in additional.items():
    if mobile_pin and key==catalog_key and value.lower()==legacy_pin: continue
    if key in trusted and value.lower() != trusted[key]:
        raise SystemExit("Refusing to override committed pin: " + key)
    if "demucs" not in key.lower():
        trusted[key] = value
assert not any('demucs' in p.name.lower() for p in paths), 'Obsolete separator asset present'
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
