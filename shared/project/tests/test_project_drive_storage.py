import json,sys,tempfile,re,urllib.parse as url
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[3]/"macos"/"engine"))
import project_drive_storage as d
class Fake:
    def __init__(self):
        self.rows={};self.blobs={};self.commits=[];self.uploads=0;self.email="fixture@example.com";self.limit=10**9
        self.reject=None;self.tamper=False;self.bad_ack=False;self.untrusted=False
    def add(self,o,b=None):
        fid="id"+str(len(self.rows)+1);o.update(id=fid,ownedByMe=True,shared=False,trashed=False)
        if b is not None:
            o.update(size=str(len(b)),sha256Checksum=d.sha(b));self.blobs[fid]=b;self.commits.append(o["appProperties"]["msp_kind"])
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
            return response(self.add(self.meta,bytes(self.buffer)))
        if m=="GET" and q.get("alt")==["media"]:
            data=self.blobs[p.path.rsplit("/",1)[1]];start,end=map(int,re.fullmatch(r"bytes=(\d+)-(\d+)",h["Range"]).groups())
            b=bytearray(data[start:end+1])
            if self.tamper:b[0]^=1
            return 206,{"Content-Range":f"bytes {start}-{end}/{len(data)}"},bytes(b)
        raise AssertionError("Unexpected request")
def reject(f):
    try:f()
    except (ValueError,InterruptedError):return
    raise AssertionError("Invalid operation accepted")
def test(snapshot,workspace):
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
    print("MAC_MANUAL_CLOUD_CATALOG PASS; verified catalog")
    print("MAC_PRIVATE_DRIVE_STORAGE PASS; account, quota, chunk acknowledgement, immutable reuse, manifest-last, integrity, no overwrite")
if __name__=="__main__":test(Path(sys.argv[1]),Path(sys.argv[2]))
