"""Mac project Drive storage. Private immutable blob/revision protocol, same as Android."""
import hashlib,http.client,json,os,re,shutil,tempfile,time,urllib.parse as url,urllib.request as req,urllib.error
from pathlib import Path
API="https://www.googleapis.com/drive/v3/"
UP="https://www.googleapis.com/upload/drive/v3/files"
ROOT="Music Studio Pro Projects v1"
FOLDER="application/vnd.google-apps.folder"
FIELDS="id,name,mimeType,parents,ownedByMe,shared,trashed,size,sha256Checksum,appProperties"
CHUNK=4194304
LIMIT=68719476736
class DriveError(ValueError):pass
class DriveNetworkError(DriveError):pass
def check(x,msg="Invalid Drive response"):
    if not x:raise DriveError(msg)
def sha(b):return hashlib.sha256(b).hexdigest()
def ident(s,pattern=r"[A-Za-z0-9_-]{1,200}"):
    check(isinstance(s,str) and re.fullmatch(pattern,s),"Invalid identifier");return s
def uuid(s):return ident(s,r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
def digest(s):return ident(s,r"[0-9a-f]{64}")
def rev(p,r):return uuid(p)+"_"+uuid(r)+".json"
def prop(k):return "appProperties has { key='msp_kind' and value='"+k+"' }"
def q(**p):return url.urlencode(p)
class NoRedirect(req.HTTPRedirectHandler):
    def redirect_request(self,*a,**k):return None
def endpoint(s,upload=False):
    u=url.urlsplit(s)
    check(u.scheme=="https" and u.hostname=="www.googleapis.com" and u.port in (None,443) and not u.username and not u.password and not u.fragment,"Untrusted Drive endpoint")
    check((u.path=="/upload/drive/v3/files" and "upload_id" in url.parse_qs(u.query)) if upload else (u.path.startswith("/drive/v3/") or u.path=="/upload/drive/v3/files"),"Untrusted Drive endpoint")
def transport(method,uri,token,h,b):
    endpoint(uri)
    try:
        with req.build_opener(NoRedirect()).open(req.Request(uri,data=b,headers={"Authorization":"Bearer "+token,"Accept-Encoding":"identity",**h},method=method),timeout=60) as r:
            data=r.read(CHUNK+1048577);check(len(data)<=CHUNK+1048576)
            return r.status,dict(r.headers.items()),data
    except urllib.error.HTTPError as e:
        with e:return e.code,dict(e.headers.items()),b""
    except (urllib.error.URLError, TimeoutError, ConnectionError, http.client.IncompleteRead):
        raise DriveNetworkError("Cannot reach Google Drive. Check the connection and retry.") from None
class Drive:
    def __init__(self,email,token,fetch=transport,cancel=lambda:False):
        check(isinstance(token,str) and 0<len(token)<=8192 and not any(c.isspace() or ord(c)<32 or ord(c)==127 for c in token))
        self.email=email;self._token=token;self.fetch=fetch;self.cancel=cancel
        self.phase="initialize worker";self.last_http_status=None
    def _check(self):
        if self.cancel():raise InterruptedError("Cancelled")
    def _call(self,m,u,h=None,b=None,*,resume=False):
        self._check();self.last_http_status=None
        s,h,b=self.fetch(m,u,self._token,h or {},b)
        self.last_http_status=s if type(s) is int and 100<=s<=599 else None
        check(s!=401,"Google session expired");check(s!=403,"Drive permission or quota denied")
        if not resume:check(s!=429 and not 500<=s<=599,"Drive temporarily unavailable")
        return s,{k.lower():v for k,v in h.items()},b
    def _json(self,m,u,obj=None):
        s,_,b=self._call(m,u,{"Content-Type":"application/json"} if obj is not None else {},json.dumps(obj).encode() if obj is not None else None)
        check(200<=s<300);return json.loads(b)
    def quota(self):
        self.phase="check account and quota"
        a=self._json("GET",API+"about?"+q(fields="user(emailAddress),storageQuota(limit,usage)"))
        check(a["user"]["emailAddress"].casefold()==self.email.casefold(),"Drive account mismatch")
        v=a["storageQuota"];limit=int(v["limit"]) if "limit" in v else None;usage=int(v["usage"])
        check(usage>=0 and (limit is None or limit>=0));return {"limit":limit,"usage":usage}
    def _list(self,f):
        self.phase="list private Drive objects"
        rows=[];seen=set();page=""
        while True:
            p=dict(q="trashed = false and "+f,spaces="drive",pageSize="100",fields="nextPageToken,incompleteSearch,files("+FIELDS+")")
            if page:p["pageToken"]=page
            r=self._json("GET",API+"files?"+q(**p));check(not r.get("incompleteSearch"));rows.extend(r["files"]);check(len(rows)<=20000)
            page=r.get("nextPageToken","")
            if not page:return rows
            check(page not in seen and len(seen)<300);seen.add(page)
    @staticmethod
    def _identity_complete(o, *, needs_parent=True):
        return (all(k in o for k in ("name", "ownedByMe", "shared", "trashed", "mimeType"))
                and isinstance(o.get("appProperties"), dict) and "msp_kind" in o["appProperties"]
                and (not needs_parent or "parents" in o))

    def _listed(self, o, parent, name, kind):
        # A list result may be incomplete. Only fill gaps by reading that exact ID.
        # Reject conflicts between the two responses, even if the second one is private.
        check(isinstance(o, dict))
        fid = ident(o.get("id"))
        if not self._identity_complete(o, needs_parent=parent is not None):
            row = self._metadata(fid)
            for key in ("name", "ownedByMe", "shared", "trashed", "parents"):
                if key in o:
                    check(type(o[key]) is type(row.get(key)) and o[key] == row[key],
                          "Drive metadata identity mismatch")
            if "appProperties" in o:
                check(isinstance(o["appProperties"], dict))
                check(o["appProperties"].get("msp_kind", kind) == kind, "Non-private or unexpected object")
            o = row
        self._private(o, parent, name if name is not None else o.get("name"), kind)
        return o

    def _private(self,o,parent,name,kind):
        check(self._identity_complete(o, needs_parent=parent is not None) and isinstance(name, str) and o["ownedByMe"] is True
              and o["shared"] is False and o["trashed"] is False and o["name"] == name
              and o["appProperties"]["msp_kind"] == kind
              and (parent is None or o["parents"] == [parent]), "Non-private or unexpected object")
        return ident(o.get("id"))
    def _root(self,create):
        f=prop("root-v1")+f" and mimeType = '{FOLDER}'";rows=self._list(f)
        if not rows and create:
            self.phase="create private project folder"
            self._json("POST",API+"files?"+q(fields=FIELDS),dict(name=ROOT,mimeType=FOLDER,appProperties={"msp_kind":"root-v1"}));rows=self._list(f)
        check(len(rows)<=1,"Duplicate project folders")
        if not rows:return None
        row=self._listed(rows[0],None,ROOT,"root-v1")
        check(row["mimeType"]==FOLDER);return row["id"]
    def _find(self,root,name,kind):
        rows=self._list(f"'{ident(root)}' in parents and name = '{name}' and "+prop(kind));check(len(rows)<=1,"Duplicate immutable object")
        if not rows:return None
        return self._listed(rows[0],root,name,kind)
    @staticmethod
    def _binary_mime(o):
        mime=o.get("mimeType","")
        return isinstance(mime,str) and re.fullmatch(r"[a-z0-9!#^_.+-]+/[a-z0-9!#^_.+-]+",mime.lower()) is not None and not mime.lower().startswith("application/vnd.google-apps.")
    @staticmethod
    def _size(o):
        n=o.get("size")
        return int(n) if isinstance(n,(str,int)) and type(n) is not bool and re.fullmatch(r"[0-9]{1,20}",str(n)) else None
    @staticmethod
    def _hash(o):
        h=o.get("sha256Checksum","")
        return h.lower() if isinstance(h,str) and re.fullmatch(r"[0-9a-fA-F]{64}",h) else None
    def _metadata(self,fid):
        self.phase="verify remote file identity and metadata"
        fid=ident(fid);row=self._json("GET",API+"files/"+fid+"?"+q(fields=FIELDS))
        check(isinstance(row,dict) and row.get("id")==fid,"Drive metadata identity mismatch");return row
    def _fresh(self,fid):
        row=self._metadata(fid)
        for delay in (.25,1,2):
            if self._identity_complete(row) and self._hash(row) is not None and self._size(row) is not None:break
            self._check();time.sleep(delay);self._check();row=self._metadata(fid)
        return row
    def _verified_bytes(self,o,root,name,kind,h,n):
        fid=self._private(o,root,name,kind)
        check(self._binary_mime(o),"Drive object is not a stored binary file")
        actual=self._hash(o);check(actual is not None,"Drive SHA-256 metadata unavailable")
        check(actual==digest(h),"Cloud SHA-256 mismatch")
        size=self._size(o);check(size is not None,"Drive size metadata unavailable")
        check(size==n,"Cloud file size mismatch");return fid
    def _verify(self,o,root,name,kind,h,n):
        fid=self._private(o,root,name,kind)
        row=o if self._binary_mime(o) and self._hash(o)==digest(h) and self._size(o)==n else self._fresh(fid)
        return self._verified_bytes(row,root,name,kind,h,n)
    def _revision_metadata(self, o, root, name):
        if not self._binary_mime(o) or self._hash(o) is None or self._size(o) is None:
            o = self._fresh(o["id"])
        fid = self._private(o, root, name, "revision-v1")
        check(self._binary_mime(o), "Drive object is not a stored binary file")
        h, n = self._hash(o), self._size(o)
        check(h is not None, "Drive SHA-256 metadata unavailable")
        check(n is not None, "Drive size metadata unavailable")
        check(0 < n <= 4194304)
        return fid, h, n
    @staticmethod
    def _acknowledged(headers,n,previous,sent):
        # Drive may have received only a prefix of the previous request.
        # Missing Range means no bytes have been stored in the session yet.
        value=headers.get("range")
        m=re.fullmatch(r"bytes=0-([0-9]{1,20})",value.strip(),re.I) if isinstance(value,str) else None
        check(value is None or m is not None,"Incomplete upload acknowledgement")
        offset=int(m[1])+1 if m else 0
        check(previous<=offset<=min(n,sent),"Incomplete upload acknowledgement")
        return offset

    def _find_completed(self,root,name,kind,h,n):
        # A completion response can be lost or contain no file ID. Only accept
        # the exact private immutable object with independently verified bytes.
        for delay in (0,.25,1,2):
            self._check()
            if delay:time.sleep(delay)
            existing=self._find(root,name,kind)
            if existing is not None:
                self._verify(existing,root,name,kind,h,n)
                return True
        return False

    def _finish_upload(self,data,root,name,kind,h,n):
        self.phase="verify completed upload"
        try:row=json.loads(data)
        except (ValueError,UnicodeError):row={}
        if isinstance(row,dict) and row.get("id") is not None:
            self._verified_bytes(self._fresh(ident(row["id"])),root,name,kind,h,n)
        else:
            check(self._find_completed(root,name,kind,h,n),"Drive temporarily unavailable")

    def _upload(self,root,name,kind,file,h,n):
        existing=self._find(root,name,kind)
        if existing is not None:self._verify(existing,root,name,kind,h,n);return
        meta=dict(name=name,mimeType="application/octet-stream",parents=[root],appProperties={"msp_kind":kind})
        label="revision" if kind=="revision-v1" else "asset"
        for attempt in range(2):
            self.phase="start "+label+" upload"
            s,headers,_=self._call("POST",UP+"?"+q(uploadType="resumable",fields=FIELDS),{"Content-Type":"application/json","X-Upload-Content-Type":"application/octet-stream","X-Upload-Content-Length":str(n)},json.dumps(meta).encode())
            check(s in (200,201));location=headers.get("location")
            check(isinstance(location,str),"Invalid Drive response");endpoint(location,True)
            with file.open("rb") as f:
                check(file.stat().st_size==n,"Local checksum mismatch")
                pos=sent=stalls=0;probe=False
                while True:
                    self._check()
                    probing=probe or pos==n
                    if probing:
                        self.phase="check "+label+" upload status"
                        body=b"";content_range=f"bytes */{n}"
                    else:
                        self.phase="send "+label+" upload bytes"
                        f.seek(pos);count=min(CHUNK,n-pos);body=f.read(count)
                        check(len(body)==count,"Local checksum mismatch")
                        sent=max(sent,pos+count);content_range=f"bytes {pos}-{pos+count-1}/{n}"
                    try:
                        s,headers,data=self._call("PUT",location,{"Content-Type":"application/octet-stream","Content-Range":content_range},body,resume=True)
                    except DriveNetworkError:
                        s,headers,data=503,{},b""
                    if s in (200,201):
                        check(sent==n,"Incomplete upload acknowledgement")
                        self._finish_upload(data,root,name,kind,h,n)
                        return
                    if s==308:
                        following=self._acknowledged(headers,n,pos,sent)
                        stalls=0 if following>pos else stalls+1
                        pos=following;probe=pos==n
                    elif s in (404,410):
                        # Never restart an ambiguous final upload blindly; an
                        # already committed object could otherwise be duplicated.
                        if sent==n:
                            if self._find_completed(root,name,kind,h,n):return
                            self.phase="final upload session unavailable"
                            self.last_http_status=s
                            raise DriveError("Drive temporarily unavailable")
                        # No full file has been sent; safely restart once.
                        break
                    elif s==429 or 500<=s<=599:
                        stalls+=1;probe=True
                    else:
                        raise DriveError("Invalid Drive response")
                    check(stalls<=3,"Incomplete upload acknowledgement")
                    if stalls:
                        self._check();time.sleep((.25,1,2)[stalls-1])
            self._check()
        raise DriveError("Drive temporarily unavailable")
    def _manifest(self,raw):
        # Full schema is validated by the Swift caller; independently constrain file paths and sizes.
        check(0<len(raw)<=4194304);p=json.loads(raw);check(p["format"]=="music-studio-project" and type(p["version"]) is int and p["version"]==1)
        uuid(p["projectId"]);uuid(p["revisionId"]);assets=p["assets"];check(isinstance(assets,dict) and len(assets)<=4096)
        total=0
        for h,n in assets.items():digest(h);check(type(n) is int and 0<n<=LIMIT-total);total+=n
        return p,total
    def publish(self,snapshot):
        quota=self.quota()
        self.phase="validate local snapshot";self.last_http_status=None
        # macOS temporary directories can be reached through system aliases.
        # Canonicalize the parent once, but still reject linked snapshot assets.
        check(snapshot.is_dir() and not snapshot.is_symlink())
        snapshot=snapshot.resolve(strict=True)
        f=snapshot/"manifest.json";check(f.is_file() and not f.is_symlink() and 0<f.stat().st_size<=4194304)
        blobs=snapshot/"blobs";check(blobs.is_dir() and not blobs.is_symlink() and blobs.resolve()==blobs)
        raw=f.read_bytes();p,_=self._manifest(raw);assets=p["assets"]
        for h,n in assets.items():
            path=snapshot/"blobs"/h;check(path.is_file() and path.resolve()==path.absolute() and path.stat().st_size==n)
            md=hashlib.sha256()
            with path.open("rb") as b:
                while chunk:=b.read(CHUNK):self._check();md.update(chunk)
            check(md.hexdigest()==h,"Local checksum mismatch")
        root=self._root(True);check(root is not None);name=rev(p["projectId"],p["revisionId"]);h=sha(raw)
        result=dict(projectId=p["projectId"],revisionId=p["revisionId"])
        existing=self._find(root,name,"revision-v1")
        if existing is not None:self._verify(existing,root,name,"revision-v1",h,len(raw))
        missing=len(raw) if existing is None else 0
        for key,n in assets.items():
            o=self._find(root,"blob-"+key,"blob-v1")
            if o is None:missing+=n
            else:self._verify(o,root,"blob-"+key,"blob-v1",key,n)
        check(quota["limit"] is None or missing<=quota["limit"]-quota["usage"],"Not enough Drive storage")
        for key,n in sorted(assets.items()):self._upload(root,"blob-"+key,"blob-v1",snapshot/"blobs"/key,key,n)
        self.quota();self.phase="recheck private project folder"
        check(self._root(False)==root and f.read_bytes()==raw)
        self._upload(root,name,"revision-v1",f,h,len(raw));return result
    def revisions(self):
        self.quota();root=self._root(False)
        if root is None:return []
        rows=[]
        for entry in self._list(f"'{root}' in parents and "+prop("revision-v1")):
            o=self._listed(entry,root,None,"revision-v1")
            name=o["name"];p,_,r=name.removesuffix(".json").partition("_");check(rev(p,r)==name)
            self._revision_metadata(o,root,name);rows.append(dict(projectId=p,revisionId=r))
        check(len({(r["projectId"],r["revisionId"]) for r in rows})==len(rows));return rows
    def catalog(self):
        revisions=self.revisions();check(len(revisions)<=200,"Cloud catalog exceeds 200 revisions")
        root=self._root(False)
        if root is None:return []
        rows=[]
        for r in revisions:
            name=rev(r["projectId"],r["revisionId"]);o=self._find(root,name,"revision-v1");check(o is not None)
            fid,h,n=self._revision_metadata(o,root,name)
            s,headers,b=self._call("GET",API+"files/"+fid+"?alt=media",{"Range":f"bytes=0-{n-1}"})
            check((s==200 or s==206 and headers.get("content-range")==f"bytes 0-{n-1}/{n}") and len(b)==n and sha(b)==h)
            p,_=self._manifest(b)
            check(p["projectId"]==r["projectId"] and p["revisionId"]==r["revisionId"])
            # Full schema checked by native Swift import. Display metadata is bounded and sanitized.
            title=p["name"];modified=p["modifiedMs"]
            check(isinstance(title,str) and 0<len(title.encode())<=400 and not any(ord(c)<32 or ord(c)==127 for c in title))
            check(type(modified) is int and 0<=modified<=9007199254740991)
            rows.append(dict(**r,name=title,modifiedMs=modified))
        self.quota();check(self._root(False)==root)
        return sorted(rows,key=lambda r:(-r["modifiedMs"],r["revisionId"]))
    def _download(self,fid,file,n,h):
        md=hashlib.sha256();pos=0
        with file.open("xb") as out:
            while pos<n:
                end=min(n-1,pos+CHUNK-1)
                s,headers,b=self._call("GET",API+"files/"+ident(fid)+"?alt=media",{"Range":f"bytes={pos}-{end}"})
                check((s==206 and headers.get("content-range")==f"bytes {pos}-{end}/{n}" or s==200 and pos==0 and end==n-1) and len(b)==end-pos+1,"Invalid download range")
                md.update(b);out.write(b);pos=end+1
            out.flush();os.fsync(out.fileno())
        check(md.hexdigest()==h,"Downloaded checksum mismatch")
    def download(self,project,revision,dest):
        self.quota();root=self._root(False);check(root is not None)
        name=rev(project,revision);o=self._find(root,name,"revision-v1");check(o is not None)
        fid,h,n=self._revision_metadata(o,root,name)
        check(not dest.exists() and not dest.is_symlink() and dest.parent.is_dir())
        stage=Path(tempfile.mkdtemp(prefix=".drive-import-",dir=dest.parent))
        try:
            mf=stage/"manifest.json";self._download(fid,mf,n,h);p,total=self._manifest(mf.read_bytes())
            check(p["projectId"]==project and p["revisionId"]==revision and shutil.disk_usage(stage).free>=total)
            (stage/"blobs").mkdir()
            for key,size in sorted(p["assets"].items()):
                o=self._find(root,"blob-"+key,"blob-v1");check(o is not None,"Missing cloud asset")
                self._download(self._verify(o,root,"blob-"+key,"blob-v1",key,size),stage/"blobs"/key,size,key)
            self.quota();check(self._root(False)==root);self._check();check(not dest.exists() and not dest.is_symlink())
            stage.rename(dest);return dict(projectId=project,revisionId=revision)
        finally:
            if stage.exists():shutil.rmtree(stage)
def write_backup_diagnostic(directory,drive,success):
    """Local, fixed-field diagnostic. Never include credentials, filenames or URLs."""
    try:
        if not directory.is_dir() or directory.is_symlink():return
        phase=drive.phase if drive is not None else "initialize worker"
        status=drive.last_http_status if drive is not None else None
        text="Music Studio Pro Cloud Backup\nResult: "+("complete" if success else "failed")+"\nStage: "+phase+"\nHTTP status: "+(str(status) if status is not None else "none")+"\n"
        with tempfile.NamedTemporaryFile(mode="w",encoding="utf-8",dir=directory,prefix=".drive-diagnostic-",delete=False) as f:
            path=Path(f.name);f.write(text)
        try:os.replace(path,directory/"DriveBackupDiagnostic.txt")
        finally:
            if path.exists():path.unlink()
    except OSError:
        pass

if __name__=="__main__":
    import sys
    mode=None;d=None;success=False
    try:
        c=json.loads(sys.stdin.read(65537));d=Drive(c["email"],c["token"],cancel=lambda:Path(c["cancel"]).exists())
        mode=c["mode"]
        if mode=="quota":r=d.quota()
        elif mode=="list":r=d.revisions()
        elif mode=="catalog":r=d.catalog()
        elif mode=="publish":r=d.publish(Path(c["snapshot"]))
        elif mode=="download":r=d.download(c["project"],c["revision"],Path(c["snapshot"]))
        else:raise ValueError("Invalid operation")
        success=True
        print(json.dumps({"ok":True,"result":r}))
    except DriveError as e:
        # Only fixed messages produced by check(); never request bodies, URLs or tokens.
        print(json.dumps({"ok":False,"error":str(e)}));sys.exit(1)
    except Exception:
        print(json.dumps({"ok":False,"error":"Drive request failed; check account, quota, network and integrity"}));sys.exit(1)
    finally:
        if mode=="publish" and sys.platform=="darwin":
            write_backup_diagnostic(Path.home()/"Library/Application Support/Music Studio Pro Mac",d,success)
