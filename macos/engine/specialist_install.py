"""Install a specialist pair from local files using only the exact pinned APK catalog."""
import argparse
from pathlib import Path
import shutil
import tempfile
import zipfile
from desktop_job import APK_SHA
from roformer import require,sha
from specialist import TARGETS,read_catalog_from_verified_zip,verify_specialist

def approved_catalog(apk):
    require(apk.is_file() and sha(apk)==APK_SHA,"Original pinned APK required")
    with zipfile.ZipFile(apk) as z:
        return read_catalog_from_verified_zip(z)

def install(source,assets,catalog,target):
    require(target in TARGETS,"Unknown target")
    source=source.resolve(strict=True)
    assets=assets.resolve(strict=True)
    require(assets.is_dir(),"Choose an existing assets directory")
    graph,spec=verify_specialist(source,catalog,target)
    root=assets/"specialists"
    require(not root.is_symlink(),"Specialist library must not be a symlink")
    root.mkdir(exist_ok=True)
    dest=root/target
    require(not dest.is_symlink(),"Unsafe destination")
    if dest.exists():
        verify_specialist(dest,catalog,target)
        return "already_verified"
    record=next(r for r in catalog["models"] if r["target"]==target)
    require(shutil.disk_usage(root).free>=record["onnx_bytes"]+1024*1024,"Insufficient disk space")
    with tempfile.TemporaryDirectory(prefix=".install-",dir=root) as tmp:
        stage=Path(tmp)/target
        stage.mkdir()
        shutil.copyfile(graph,stage/graph.name)
        shutil.copyfile(source/"model-manifest.json",stage/"model-manifest.json")
        verify_specialist(stage,catalog,target)
        require(not dest.exists() and not dest.is_symlink(),"Destination changed during install")
        stage.rename(dest)
    return "installed_verified"

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--apk",type=Path,required=True)
    p.add_argument("--source",type=Path,required=True,help="Directory containing one subdirectory per target")
    p.add_argument("--assets",type=Path,required=True)
    p.add_argument("--target",choices=sorted(TARGETS),action="append")
    a=p.parse_args()
    catalog=approved_catalog(a.apk)
    failed=[]
    for target in a.target or sorted(TARGETS):
        try:
            print(target,install(a.source/target,a.assets,catalog,target),flush=True)
        except (OSError,ValueError,KeyError,TypeError) as e:
            failed.append(target)
            print(target,"rejected:",str(e),flush=True)
    if failed:raise SystemExit(1)
if __name__=="__main__":main()
