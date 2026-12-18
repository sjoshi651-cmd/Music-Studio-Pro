import json,sys,tempfile,re,urllib.parse as url
from pathlib import Path
from unittest.mock import patch
sys.path.insert(0,str(Path(__file__).resolve().parents[3]/"macos"/"engine"))
import project_drive_storage as d
class Fake:
    def __init__(self):
        self.rows={};self.blobs={};self.commits=[];self.uploads=0;self.email="fixture@example.com";self.limit=10**9
        self.reject=None;self.tamper=False;self.bad_ack=False;self.untrusted=False
        self.partial=False;self.classified=False;self.wrong_sha=False;self.wrong_size=False;self.native=False;self.delay_sha=False;self.metadata_reads=0;self.seen_metadata=set()
    def add(self,o,b=None):
        fid="id"+str(len(self.rows)+1);o.update(id=fid,ownedByMe=True,shared=False,trashed=False)
        if b is not None:
            kind=o["appProperties"]["msp_kind"]
            o.update(size=str(len(b)+int(self.wrong_size)),sha256Checksum="0"*64 if self.wrong_sha else d.sha(b))
            if self.classified:o["mimeType"]="application/json" if kind=="revision-v1" else "audio/wav"
            if self.native:o["mimeType"]="application/vnd.google-apps.document"
            self.blobs[fid]=b;self.commits.append(kind)
        self.rows[fid]=o;return o
    def __call__(self,m,u,t,h,b):
        assert t=="fixture-token"
        p=url.urlsplit(u);q=url.parse_qs(p.query)
        def response(obj=None,s=200,headers=None):return s,headers or {},json.dumps(obj or {}).encode()
        if p.path.endswith("/about"):return response(dict(user={"emailAddress":self.email},storageQuota={"limit":str(self.limit),"usage":"0"}))
        if m=="GET" and p.path=="/drive/v3/files":
            f=q["q"][0];kind=re.search("value='([^']+)'",f)[1];n=re.search("name = '([^']+)'",f);parent=re.search("'([^']+)' in parents",f)
            return response({"files":[o for o in self.rows.values() if o["appProperties"]["msp_kind"]==kind and (not n or o["name"]==n[1]) and (not parent or o.get("parents")==[parent[1]])]})
        if m=="POST" and p.path=="/drive/v3/files":return response(self.add(json.loads(b)))
        if m=="POST" and p.path=="/upload/drive/v3/files":
            self.meta=json.loads(b);self.buffer=bytearray();self.uploads+=1
            if self.meta["appProperties"]["msp_kind"]==self.reject:return response(s=503)
            return response(headers={"Location":"https://evil.invalid/upload" if self.untrusted else d.UP+"?upload_id=fixture"})
        if m=="PUT":
            start,end,total=map(int,re.fullmatch(r"bytes (\d+)-(\d+)/(\d+)",h["Content-Range"]).groups());assert len(self.buffer)==start and len(b)==end-start+1
            self.buffer.extend(b)
            if end+1<total:return response(s=308,headers={"Range":"bytes=0-0" if self.bad_ack else f"bytes=0-{end}"})
            row=self.add(self.meta,bytes(self.buffer))
            return response({"id":row["id"],"sha256Checksum":"0"*64} if self.partial else row)
        if m=="GET" and q.get("alt")==["media"]:
            data=self.blobs[p.path.rsplit("/",1)[1]];start,end=map(int,re.fullmatch(r"bytes=(\d+)-(\d+)",h["Range"]).groups())
            b=bytearray(data[start:end+1])
            if self.tamper:b[0]^=1
            return 206,{"Content-Range":f"bytes {start}-{end}/{len(data)}"},bytes(b)
        if m=="GET" and p.path.startswith("/drive/v3/files/"):
            self.metadata_reads+=1;fid=p.path.rsplit("/",1)[1];row=dict(self.rows[fid])
            if self.delay_sha and fid not in self.seen_metadata:self.seen_metadata.add(fid);row.pop("sha256Checksum",None)
            return response(row)
        raise AssertionError("Unexpected request")
def reject(f):
    try:f()
    except (ValueError,InterruptedError):return
    raise AssertionError("Invalid operation accepted")

def partial_listing_test(snapshot, workspace):
    # Previously a missing parent on a list entry raised KeyError before the
    # metadata refresh. Exercise reuse, catalog and download, not just new PUTs.
    class PartialList(Fake):
        conflict = False
        def __call__(self, method, uri, token, headers, body):
            code, response, data = super().__call__(method, uri, token, headers, body)
            if method == "GET" and url.urlsplit(uri).path == "/drive/v3/files":
                result = json.loads(data)
                for entry in result["files"]:
                    if "parents" in entry:
                        del entry["parents"]
                        if self.conflict:
                            entry["shared"] = True
                    else:
                        del entry["appProperties"]
                data = json.dumps(result).encode()
            return code, response, data

    fake = PartialList()
    fake.classified = fake.partial = True
    drive = d.Drive(fake.email, "fixture-token", fake)
    rev = drive.publish(snapshot)
    count = fake.uploads
    assert drive.publish(snapshot) == rev and fake.uploads == count
    assert drive.catalog()[0]["revisionId"] == rev["revisionId"]
    dest = workspace / "mac-partial-list"
    drive.download(rev["projectId"], rev["revisionId"], dest)
    for blob in (snapshot / "blobs").iterdir():
        assert (dest / "blobs" / blob.name).read_bytes() == blob.read_bytes()
    fake.conflict = True
    reject(drive.catalog)
    reject(lambda: drive.publish(snapshot))
    fake.conflict = False
    manifest = next(x for x in fake.rows.values() if x["name"].endswith(".json"))
    manifest["shared"] = True
    reject(drive.catalog)
    manifest["shared"] = False
    del manifest["size"]
    with patch.object(d.time, "sleep") as sleep:
        try:
            drive.catalog()
        except d.DriveError as error:
            assert str(error) == "Drive size metadata unavailable"
        else:
            raise AssertionError("Missing manifest size accepted")
        assert sleep.call_count == 3
    assert fake.uploads == count
    print("MAC_DRIVE_PARTIAL_LIST PASS")

def test(snapshot,workspace):
    partial_listing_test(snapshot,workspace)
    f=Fake();drive=d.Drive("fixture@example.com","fixture-token",f)
    assert drive.revisions()==[]
    f.email="wrong@example.com";reject(lambda:drive.publish(snapshot));assert not f.rows;f.email="fixture@example.com"
    f.limit=1;reject(lambda:drive.publish(snapshot));assert not f.commits;f.limit=10**9
    f.reject="revision-v1";reject(lambda:drive.publish(snapshot));assert not drive.revisions() and all(k=="blob-v1" for k in f.commits);f.reject=None
    r=drive.publish(snapshot);assert f.commits[-1]=="revision-v1" and drive.revisions()==[r]
    catalog=drive.catalog();assert len(catalog)==1 and catalog[0]["name"]==json.loads((snapshot/"manifest.json").read_text())["name"] and catalog[0]["revisionId"]==r["revisionId"]
    n=f.uploads;assert drive.publish(snapshot)==r and f.uploads==n
    dest=workspace/"drive-python-download";drive.download(r["projectId"],r["revisionId"],dest);assert (dest/"manifest.json").read_bytes()==(snapshot/"manifest.json").read_bytes()
    f.tamper=True;reject(drive.catalog);bad=workspace/"drive-python-corrupt";reject(lambda:drive.download(r["projectId"],r["revisionId"],bad));assert not bad.exists();f.tamper=False
    reject(lambda:drive.download(r["projectId"],r["revisionId"],dest))
    root=next(iter(f.rows.values()));root["shared"]=True;reject(drive.revisions);root["shared"]=False
    evil=Fake();evil.untrusted=True;reject(lambda:d.Drive("fixture@example.com","fixture-token",evil).publish(snapshot))
    reject(lambda:d.Drive("fixture@example.com","fixture-token",Fake(),lambda:True).publish(snapshot))
    b=Fake();b.bad_ack=True;reject(lambda:d.Drive("fixture@example.com","fixture-token",b).publish(snapshot));assert "revision-v1" not in b.commits
    classified=Fake();classified.partial=True;classified.classified=True;classified.delay_sha=True
    corrected=d.Drive("fixture@example.com","fixture-token",classified)
    cr=corrected.publish(snapshot);assert classified.metadata_reads>=len(classified.commits)*2
    assert corrected.catalog()[0]["revisionId"]==cr["revisionId"]
    corrected.download(cr["projectId"],cr["revisionId"],workspace/"drive-python-classified")
    for flag in ("wrong_sha","wrong_size","native"):
        bad=Fake();setattr(bad,flag,True)
        reject(lambda:d.Drive("fixture@example.com","fixture-token",bad).publish(snapshot));assert "revision-v1" not in bad.commits
    print("MAC_DRIVE_FRESH_METADATA PASS; partial completion, delayed SHA, MIME classification, strict hash/size/native-type rejection")
    print("MAC_MANUAL_CLOUD_CATALOG PASS; verified catalog")
    print("MAC_PRIVATE_DRIVE_STORAGE PASS; account, quota, chunk acknowledgement, immutable reuse, manifest-last, integrity, no overwrite")
if __name__=="__main__":test(Path(sys.argv[1]),Path(sys.argv[2]))
