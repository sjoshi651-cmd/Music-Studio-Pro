"""Pinned offline model management. No network or public upload."""
import hashlib,os,shutil,tempfile
from pathlib import Path
from roformer import require
from mdx23c_five import MODEL_BYTES,MODEL_SHA
NAME="mdx23c-5stem-drumsep-fp32.onnx"
def verify_model(path):
    p=Path(path)
    require(p.is_file() and not p.is_symlink() and p.stat().st_size==MODEL_BYTES,"MDX23C model missing or wrong size")
    with p.open("rb") as f:
        require(hashlib.file_digest(f,"sha256").hexdigest()==MODEL_SHA,"MDX23C checksum mismatch")
    return p
def install(source,folder):
    source=verify_model(source)
    folder=Path(folder).resolve(strict=True)
    require(folder.is_dir(),"Choose model storage folder")
    dest=folder/NAME
    if dest.exists() or dest.is_symlink():
        verify_model(dest);return dest
    require(shutil.disk_usage(folder).free>=MODEL_BYTES+16*1024**2,"Insufficient disk space")
    with tempfile.NamedTemporaryFile(dir=folder,prefix=".mdx-",delete=False) as f:
        temp=Path(f.name)
        try:
            with source.open("rb") as src:shutil.copyfileobj(src,f,1024*1024)
            f.flush();os.fsync(f.fileno())
            verify_model(temp)
            os.link(temp,dest)
        finally:temp.unlink(missing_ok=True)
    return dest
