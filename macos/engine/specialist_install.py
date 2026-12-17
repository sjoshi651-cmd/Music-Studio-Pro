"""Install a specialist pair from local files using only the exact pinned APK catalog."""
import argparse
from pathlib import Path
import shutil
import tempfile
import zipfile
from desktop_job import APK_SHA,atomic_json
import json,sys,time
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

def inventory(assets,catalog,targets,source=None,cancelled=lambda:False,progress=lambda *args:None):
    """Check/import selected verified pairs; never trust mere file presence."""
    require(len(targets)==len(set(targets)) and set(targets)<=TARGETS and bool(targets),"Invalid target selection")
    assets=assets.resolve(strict=True)
    root=assets/"specialists"
    require(not root.is_symlink(),"Specialist library must not be a symlink")
    rows=[]
    for i,target in enumerate(sorted(targets)):
        if cancelled():raise InterruptedError("Cancelled")
        progress(i,len(targets),target)
        try:
            folder=root/target
            require(not folder.is_symlink(),"Unsafe specialist directory")
            if source is not None and not folder.is_dir() and (source/target).is_dir():
                install(source/target,assets,catalog,target)
            if not folder.is_dir():
                rows.append({"target":target,"status":"missing","detail":"No installed model pair"});continue
            verify_specialist(folder,catalog,target)
            rows.append({"target":target,"status":"verified","detail":"Exact catalog checksums passed"})
        except (OSError,ValueError,KeyError,TypeError) as e:
            rows.append({"target":target,"status":"rejected","detail":str(e)[:300]})
    if cancelled():raise InterruptedError("Cancelled")
    progress(len(targets),len(targets),"Complete")
    return rows

def worker(config_path):
    job=config_path.resolve(strict=True).parent
    config=json.loads(config_path.read_text())
    require(config["mode"] in ("verify","import"),"Invalid model manager mode")
    def cancelled():return (job/"cancel").exists()
    require(not cancelled(),"Cancelled")
    catalog=approved_catalog(Path(config["apk"]))
    source=Path(config["source"]).resolve(strict=True) if config["mode"]=="import" else None
    start=time.monotonic()
    def progress(done,total,target):
        atomic_json(job/"progress.json",{"stage":"Specialist "+target,"done":done,"total":total,"eta_seconds":(time.monotonic()-start)*max(0,total-done)/max(1,done)})
    rows=inventory(Path(config["assets"]),catalog,config["targets"],source,cancelled,progress)
    atomic_json(job/"result.json",{"rows":rows})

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
if __name__=="__main__":
    if len(sys.argv)==2 and sys.argv[1].endswith(".json"):worker(Path(sys.argv[1]))
    else:main()
