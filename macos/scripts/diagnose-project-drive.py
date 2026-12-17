"""Read-only, account-local Project Drive diagnostic. No uploads, deletions or token logs."""
import argparse,hashlib,json,re,sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"engine"))
from project_google_login import authorize
from project_drive_storage import Drive,API,CHUNK,ident,prop,digest

def report(client,email,verify_bytes,max_bytes):
    session=authorize(client,email,lambda:False)
    drive=Drive(session["email"],session["accessToken"])
    result={"scope":"Read-only project-account Drive diagnostic; never modifies files","quota":drive.quota(),"root_found":False,"objects":[]}
    root=drive._root(False)
    if root is None:return result
    result["root_found"]=True
    remaining=max_bytes
    for kind in ("blob-v1","revision-v1"):
        for listed in drive._list(f"'{ident(root)}' in parents and "+prop(kind)):
            fid=ident(listed["id"])
            row=drive._metadata(fid)
            name=row.get("name","")
            drive._private(row,root,name,kind)
            expected=name[5:] if kind=="blob-v1" and re.fullmatch(r"blob-[0-9a-f]{64}",name) else None
            actual=drive._hash(row);n=drive._size(row)
            record={"kind":kind,"mime_type":row.get("mimeType"),"expected_sha256_from_blob_name":expected,"drive_sha256":actual,"drive_size_bytes":n,"metadata_hash_matches_name":actual==expected if expected and actual else None,"binary_mime_valid":drive._binary_mime(row)}
            if verify_bytes and n is not None and 0<n<=remaining and drive._binary_mime(row):
                remaining-=n
                md=hashlib.sha256();pos=0
                try:
                    while pos<n:
                        end=min(n-1,pos+CHUNK-1)
                        code,headers,data=drive._call("GET",API+"files/"+fid+"?alt=media",{"Range":f"bytes={pos}-{end}"})
                        if not ((code==206 and headers.get("content-range")==f"bytes {pos}-{end}/{n}" or code==200 and pos==0 and end==n-1) and len(data)==end-pos+1):
                            raise ValueError("Invalid download range")
                        md.update(data);pos=end+1
                    observed=md.hexdigest()
                    record.update(readback_sha256=observed,readback_bytes=pos,readback_matches_drive_sha256=observed==actual if actual else None,readback_matches_blob_name=observed==expected if expected else None)
                except Exception:
                    record.update(readback_status="failed",readback_bytes=pos)
            elif verify_bytes:record["readback_status"]="not_checked_budget_or_metadata"
            result["objects"].append(record)
    return result

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--client",type=Path,required=True)
    p.add_argument("--email",required=True)
    p.add_argument("--verify-bytes",action="store_true",help="Read and hash stored bytes; up to 512 MiB total by default.")
    p.add_argument("--max-mib",type=int,default=512)
    a=p.parse_args()
    if not 1<=a.max_mib<=4096:p.error("--max-mib must be between 1 and 4096")
    try:
        print(json.dumps(report(a.client,a.email,a.verify_bytes,a.max_mib*1024*1024),indent=2))
    except Exception:
        print(json.dumps({"status":"failed","reason":"Account authorization, network, private folder or Drive metadata check failed; no files modified"}))
        raise SystemExit(1)
if __name__=="__main__":main()
