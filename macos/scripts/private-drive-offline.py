#!/usr/bin/env python3
"""Private Drive upload and capacity gates. Never publish or change sharing."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import sys

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"engine"))
from specialist_runtime_suite import drive
from roformer import require,sha

FOLDER_NAME="Music Studio Pro 1.1.7 - Private Mac ARM64 Offline DMG - Mac Runner"
PREFERRED_ID="1ryBQEZ6EPn_umq0uS9-NQlMPPAhGH0kQ"
FOLDER_FIELDS="id,name,mimeType,trashed,ownedByMe,shared,capabilities(canAddChildren)"
def validate_folder(api,f):
    require(f.get("mimeType")=="application/vnd.google-apps.folder" and f.get("trashed") is False and f.get("ownedByMe") is True and f.get("shared") is False and f.get("capabilities",{}).get("canAddChildren") is True,"Destination not private and writable")
    perms=api.permissions().list(fileId=f["id"],fields="nextPageToken,permissions(type,role)",pageSize=100).execute()
    require(not perms.get("nextPageToken") and len(perms.get("permissions",[]))==1 and all(p.get("type")=="user" and p.get("role")=="owner" for p in perms["permissions"]),"Destination permissions not owner-only")
    return f["id"]

def private_folder(api):
    from googleapiclient.errors import HttpError
    # The Mac OAuth app has drive.file scope. A folder made by another app
    # may not be visible. Never broaden scope or change sharing to work around it.
    try:
        preferred=api.files().get(fileId=PREFERRED_ID,fields=FOLDER_FIELDS).execute()
    except HttpError as e:
        if e.resp.status!=404: raise
    else:
        return validate_folder(api,preferred)
    q="trashed = false and mimeType = 'application/vnd.google-apps.folder' and name = '"+FOLDER_NAME+"' and 'me' in owners"
    rows=api.files().list(q=q,fields="nextPageToken,files("+FOLDER_FIELDS+")",pageSize=100).execute()
    matches=rows.get("files",[])
    require(not rows.get("nextPageToken") and len(matches)<=1,"Ambiguous Mac Runner destination")
    if not matches:
        # Confirm that the authenticated account owns the exact input APK before
        # creating a new owner-only root folder in that same account.
        anchor=api.files().get(fileId="1TBoQfbHX52eO9V9gfY-qQE8jFNgLBdwi",fields="ownedByMe,sha256Checksum").execute()
        require(anchor.get("ownedByMe") is True and anchor.get("sha256Checksum")=="4434a4de433ca86117aa16ef1645b2d4d800c4a0a1beed4eecf39cb7083735e3","Mac OAuth account does not own the pinned APK")
        row=api.files().create(body={"name":FOLDER_NAME,"mimeType":"application/vnd.google-apps.folder","parents":["root"]},fields="id").execute()
        f=api.files().get(fileId=row["id"],fields=FOLDER_FIELDS).execute()
        folder=validate_folder(api,f)
        print("Created owner-only Mac OAuth destination",flush=True)
        return folder
    return validate_folder(api,matches[0])

def capacity(api):
    q=api.about().get(fields="storageQuota(limit,usage,usageInDrive,usageInDriveTrash)").execute().get("storageQuota",{})
    require("limit" in q and "usage" in q,"Drive quota not verifiable")
    return max(0,int(q["limit"])-int(q["usage"]))

def upload(api,folder,path):
    from googleapiclient.http import MediaFileUpload
    require(path.is_file() and not path.is_symlink(),"Invalid local file")
    digest=sha(path);size=path.stat().st_size
    require("'" not in path.name and "\\" not in path.name,"Unexpected output name")
    q="'"+folder+"' in parents and trashed = false and name = '"+path.name+"'"
    found=api.files().list(q=q,fields="nextPageToken,files(id,name,size,sha256Checksum,shared,ownedByMe)",pageSize=100).execute()
    require(not found.get("nextPageToken"),"Ambiguous existing output")
    files=found.get("files",[])
    if files:
        require(len(files)==1 and files[0].get("sha256Checksum")==digest and int(files[0].get("size",-1))==size and files[0].get("shared") is False and files[0].get("ownedByMe") is True,"Existing output differs; no overwrite")
        print(path.name,"already_verified",flush=True)
        return
    require(capacity(api)>=size,"Insufficient Drive capacity")
    media=MediaFileUpload(str(path),mimetype="application/octet-stream",chunksize=32*1024*1024,resumable=True)
    request=api.files().create(body={"name":path.name,"parents":[folder]},media_body=media,fields="id")
    response=None
    while response is None:
        _,response=request.next_chunk(num_retries=5)
    row=api.files().get(fileId=response["id"],fields="id,size,sha256Checksum,shared,ownedByMe,parents").execute(num_retries=3)
    require(row.get("sha256Checksum")==digest and int(row.get("size",-1))==size and row.get("shared") is False and row.get("ownedByMe") is True and folder in row.get("parents",[]),"Drive upload integrity or privacy check failed")
    print(path.name,"uploaded_and_sha256_verified",flush=True)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("mode",choices=("upload","capacity"))
    p.add_argument("paths",nargs="*",type=Path)
    p.add_argument("--local-root",type=Path)
    p.add_argument("--model-bytes",type=int,default=0)
    p.add_argument("--apk-bytes",type=int,default=0)
    p.add_argument("--font-bytes",type=int,default=0)
    a=p.parse_args()
    api=drive();folder=private_folder(api)
    if a.mode=="upload":
        require(a.paths,"No files supplied")
        for path in a.paths:
            require(private_folder(api)==folder,"Destination changed")
            upload(api,folder,path)
    else:
        require(a.local_root is not None and min(a.model_bytes,a.apk_bytes,a.font_bytes)>0,"Capacity inputs missing")
        # Full-size conservative upper bounds; never buy extra space automatically.
        payload=a.model_bytes+2*a.apk_bytes+a.font_bytes+2*1024**3
        local_required=a.model_bytes+a.apk_bytes+a.font_bytes+2*payload+4*1024**3
        drive_required=payload+64*1024**2
        available=shutil.disk_usage(a.local_root).free
        free=capacity(api)
        print(json.dumps({"runner_free_bytes":available,"runner_required_bytes":local_required,"drive_free_bytes":free,"drive_required_bytes":drive_required},indent=2),flush=True)
        require(available>=local_required,"Standard Mac runner disk capacity insufficient")
        require(free>=drive_required,"Drive free quota insufficient")

if __name__=="__main__": main()
