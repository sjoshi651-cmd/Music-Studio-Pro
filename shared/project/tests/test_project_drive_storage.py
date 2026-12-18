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
            if end+1<total:return response(s=308,headers={"Range":f"bytes=0-{end+1}" if self.bad_ack else f"bytes=0-{end}"})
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

def resumable_upload_test(snapshot,workspace):
    class Interrupted(Fake):
        def __init__(self):
            super().__init__();self.probes=0;self.partial_ack=False;self.interrupted=False;self.lost_final=False
            self.last_row=None;self.retry_status=0
        def __call__(self,m,u,t,h,b):
            if m=="POST" and url.urlsplit(u).path=="/upload/drive/v3/files":
                self.last_row=None
            if m=="PUT":
                if h["Content-Range"].startswith("bytes */"):
                    self.probes+=1;assert b==b""
                    if self.last_row:return 200,{},json.dumps({"id":self.last_row["id"]}).encode()
                    if self.retry_status==0:
                        self.retry_status+=1;return 503,{},b""
                    return 308,{"Range":f"bytes=0-{len(self.buffer)-1}"} if self.buffer else {},b""
                start,end,total=map(int,re.fullmatch(r"bytes (\d+)-(\d+)/(\d+)",h["Content-Range"]).groups())
                kind=self.meta["appProperties"]["msp_kind"]
                if kind=="blob-v1" and not self.partial_ack:
                    # Google accepted only part of a chunk. Continue from the ACK.
                    self.partial_ack=True;count=262144
                    self.buffer.extend(b[:count])
                    return 308,{"Range":f"bytes=0-{count-1}"},b""
                if kind=="blob-v1" and not self.interrupted:
                    self.interrupted=True
                    # Connection interrupted after bytes reached Drive.
                    count=262144;assert len(self.buffer)==start
                    self.buffer.extend(b[:count])
                    raise d.DriveNetworkError("Cannot reach Google Drive. Check the connection and retry.")
                if kind=="revision-v1" and not self.lost_final:
                    self.lost_final=True
                    response=super().__call__(m,u,t,h,b)
                    self.last_row=json.loads(response[2])
                    # Server committed the revision, but client missed its response.
                    raise d.DriveNetworkError("Cannot reach Google Drive. Check the connection and retry.")
            return super().__call__(m,u,t,h,b)
    with patch.object(d.time,"sleep"):
        fake=Interrupted()
        drive=d.Drive(fake.email,"fixture-token",fake)
        revision=drive.publish(snapshot)
        assert fake.partial_ack and fake.interrupted and fake.lost_final and fake.probes>=3
        assert fake.uploads==2 and fake.commits==["blob-v1","revision-v1"]
        assert drive.publish(snapshot)==revision and fake.uploads==2
        restored=workspace/"mac-resumable-restored"
        drive.download(revision["projectId"],revision["revisionId"],restored)
        assert (restored/"manifest.json").read_bytes()==(snapshot/"manifest.json").read_bytes()
        for blob in (snapshot/"blobs").iterdir():
            assert (restored/"blobs"/blob.name).read_bytes()==blob.read_bytes()

        class FinalIncomplete(Fake):
            def __init__(self):
                super().__init__();self.final_pending=False
            def __call__(self,m,u,t,h,b):
                if m=="PUT" and self.meta["appProperties"]["msp_kind"]=="revision-v1":
                    if h["Content-Range"].startswith("bytes */"):
                        assert self.final_pending
                        row=self.add(self.meta,bytes(self.buffer));return 201,{},json.dumps({"id":row["id"]}).encode()
                    self.buffer.extend(b);self.final_pending=True
                    return 308,{"Range":f"bytes=0-{len(self.buffer)-1}"},b""
                return super().__call__(m,u,t,h,b)
        pending=FinalIncomplete()
        assert d.Drive(pending.email,"fixture-token",pending).publish(snapshot)==revision
        assert pending.commits==["blob-v1","revision-v1"] and pending.uploads==2

        class Expired(Fake):
            def __init__(self):
                super().__init__();self.expired=False
            def __call__(self,m,u,t,h,b):
                if m=="PUT" and not self.expired:
                    self.expired=True;return 404,{},b""
                return super().__call__(m,u,t,h,b)
        expired=Expired()
        assert d.Drive(expired.email,"fixture-token",expired).publish(snapshot)==revision
        assert expired.uploads==3 and expired.commits==["blob-v1","revision-v1"]

        class MissingCompletionID(Fake):
            def __call__(self,m,u,t,h,b):
                code,headers,data=super().__call__(m,u,t,h,b)
                return (code,headers,b"{}") if m=="PUT" and code in (200,201) else (code,headers,data)
        missing=MissingCompletionID()
        assert d.Drive(missing.email,"fixture-token",missing).publish(snapshot)==revision
        assert missing.commits==["blob-v1","revision-v1"]

        class FinalExpired(Fake):
            def __call__(self,m,u,t,h,b):
                if m=="PUT" and self.meta["appProperties"]["msp_kind"]=="revision-v1":
                    return 404,{},b""
                return super().__call__(m,u,t,h,b)
        ambiguous=FinalExpired()
        client=d.Drive(ambiguous.email,"fixture-token",ambiguous)
        reject(lambda:client.publish(snapshot))
        assert ambiguous.uploads==2 and ambiguous.commits==["blob-v1"]
        assert client.last_http_status==404 and client.phase=="final upload session unavailable"
        d.write_backup_diagnostic(workspace,client,False)
        report=(workspace/"DriveBackupDiagnostic.txt").read_text()
        assert "HTTP status: 404" in report and "final upload session unavailable" in report
        assert "fixture-token" not in report and "fixture@example.com" not in report and "upload_id" not in report
        assert (workspace/"DriveBackupDiagnostic.txt").stat().st_mode & 0o777==0o600

        class BadStart(Fake):
            def __call__(self,m,u,t,h,b):
                if m=="POST" and "/upload/" in u:return 400,{},b""
                return super().__call__(m,u,t,h,b)
        rejected=BadStart()
        denied=d.Drive(rejected.email,"fixture-token",rejected)
        reject(lambda:denied.publish(snapshot))
        assert not rejected.commits and denied.phase=="start asset upload" and denied.last_http_status==400
        d.write_backup_diagnostic(workspace,denied,False)
        assert "Stage: start asset upload\nHTTP status: 400" in (workspace/"DriveBackupDiagnostic.txt").read_text()

        class NoProgress(Fake):
            def __call__(self,m,u,t,h,b):
                if m=="PUT":return 308,{},b""
                return super().__call__(m,u,t,h,b)
        stuck=NoProgress()
        reject(lambda:d.Drive(stuck.email,"fixture-token",stuck).publish(snapshot))
        assert stuck.uploads==1 and not stuck.commits

        # A system parent alias must not prevent a valid backup, but an asset
        # or snapshot that is itself a symlink must still be rejected.
        alias=workspace/"snapshot-parent-alias";alias.symlink_to(snapshot.resolve().parent,target_is_directory=True)
        alias_snapshot=alias/snapshot.name
        valid=Fake()
        assert d.Drive(valid.email,"fixture-token",valid).publish(alias_snapshot)==revision
        linked=workspace/"linked-snapshot";linked.symlink_to(snapshot.resolve(),target_is_directory=True)
        reject(lambda:d.Drive(valid.email,"fixture-token",valid).publish(linked))
        damaged=workspace/"linked-blob-snapshot";damaged.mkdir()
        (damaged/"manifest.json").write_bytes((snapshot/"manifest.json").read_bytes())
        (damaged/"blobs").symlink_to((snapshot/"blobs").resolve(),target_is_directory=True)
        reject(lambda:d.Drive(valid.email,"fixture-token",valid).publish(damaged))
        tiny=workspace/"tiny-snapshot";tiny.mkdir();(tiny/"blobs").mkdir()
        data=b"small test audio"*512;key=d.sha(data)
        (tiny/"blobs"/key).write_bytes(data)
        manifest=json.loads((snapshot/"manifest.json").read_text())
        manifest["assets"]={key:len(data)};manifest["source"]["blob"]=key
        (tiny/"manifest.json").write_text(json.dumps(manifest))
        tiny_parent=workspace/"tiny-parent-alias";tiny_parent.symlink_to(workspace.resolve(),target_is_directory=True)
        small=Fake()
        assert d.Drive(small.email,"fixture-token",small).publish(tiny_parent/tiny.name)==revision
        assert small.commits==["blob-v1","revision-v1"]
    print("MAC_DRIVE_RESUME_UPLOAD PASS; partial acknowledgement, interrupted PUT, delayed final acknowledgement, expired session, exact completion recovery and safe diagnostics")
    print("MAC_DRIVE_SNAPSHOT_ALIAS PASS; canonical parent paths allowed, linked snapshots/blobs rejected")

def test(snapshot,workspace):
    partial_listing_test(snapshot,workspace)
    resumable_upload_test(snapshot,workspace)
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
