"""Read-only, user-authorized Drive downloads of pinned specialist pairs.
No credentials are bundled, logged, or persisted. Partial files survive cancellation.
"""
import base64, hashlib, http.server, json, os, re, secrets, time, urllib.parse, urllib.request, urllib.error, webbrowser, fcntl
from pathlib import Path
from roformer import require, sha
from specialist_install import install, approved_catalog
from specialist import verify_specialist, TARGETS
from desktop_job import atomic_json

SCOPE="https://www.googleapis.com/auth/drive.readonly"
API="https://www.googleapis.com/drive/v3/files/"
CHUNK=4*1024*1024

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):return None

def request(url,token=None,data=None,headers=None):
    h=dict(headers or {})
    if token:h["Authorization"]="Bearer "+token
    if data is not None:h["Content-Type"]="application/x-www-form-urlencoded"
    try:
        return urllib.request.build_opener(NoRedirect()).open(urllib.request.Request(url,data=data,headers=h),timeout=30)
    except urllib.error.HTTPError as e:
        raise ValueError("Google request failed (HTTP "+str(e.code)+"); reauthorize or check access") from None

def authorize(client_file,cancelled,open_browser=webbrowser.open):
    require(client_file.stat().st_size<=65536,"Invalid Desktop OAuth configuration")
    cfg=json.loads(client_file.read_text()).get("installed")
    require(isinstance(cfg,dict),"Choose a Google Desktop OAuth client JSON, not a service account or web client")
    cid=cfg.get("client_id","")
    require(isinstance(cid,str) and cid.endswith(".apps.googleusercontent.com"),"Invalid Desktop OAuth client ID")
    secret=cfg.get("client_secret","")
    require(isinstance(secret,str),"Invalid Desktop OAuth client")
    state=secrets.token_urlsafe(32);verifier=secrets.token_urlsafe(64)
    challenge=base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
    result={}
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self,*args):pass
        def do_GET(self):
            parsed=urllib.parse.urlsplit(self.path)
            q=urllib.parse.parse_qs(parsed.query)
            if parsed.path!="/callback" or q.get("state")!=[state]:
                self.send_error(400);return
            if q.get("error"):result["error"]="Authorization declined"
            elif len(q.get("code",[]))==1:result["code"]=q["code"][0]
            else:result["error"]="Missing authorization code"
            self.send_response(200);self.send_header("Content-Type","text/plain; charset=utf-8");self.end_headers()
            self.wfile.write(b"Return to Music Studio Pro. You may close this tab.")
    with http.server.HTTPServer(("127.0.0.1",0),Handler) as server:
        server.timeout=.5
        redirect="http://127.0.0.1:"+str(server.server_port)+"/callback"
        params={"client_id":cid,"redirect_uri":redirect,"response_type":"code","scope":SCOPE,"state":state,"code_challenge":challenge,"code_challenge_method":"S256","access_type":"online","prompt":"select_account"}
        require(open_browser("https://accounts.google.com/o/oauth2/v2/auth?"+urllib.parse.urlencode(params)),"Could not open browser")
        deadline=time.monotonic()+300
        while not result and time.monotonic()<deadline:
            if cancelled():raise InterruptedError("Cancelled")
            server.handle_request()
    require("code" in result,"Authorization cancelled, declined or timed out")
    fields={"code":result["code"],"client_id":cid,"redirect_uri":redirect,"grant_type":"authorization_code","code_verifier":verifier}
    if secret:fields["client_secret"]=secret
    with request("https://oauth2.googleapis.com/token",data=urllib.parse.urlencode(fields).encode()) as response:
        obj=json.load(response)
    require(SCOPE in obj.get("scope","").split() and isinstance(obj.get("access_token"),str),"Read-only Drive authorization not granted")
    return obj["access_token"]

def safe_dir(path):
    require(not path.is_symlink(),"Unsafe download directory")
    path.mkdir(exist_ok=True)
    require(path.is_dir() and path.resolve()==path,"Unsafe download directory")
    return path

def metadata(file_id,token):
    require(re.fullmatch(r"[A-Za-z0-9_-]+",file_id),"Invalid pinned file ID")
    query=urllib.parse.urlencode({"fields":"size,sha256Checksum,capabilities(canDownload)","supportsAllDrives":"true"})
    with request(API+file_id+"?"+query,token) as response:return json.load(response)

def fetch_range(file_id,token,start,end,total):
    url=API+file_id+"?alt=media&supportsAllDrives=true"
    with request(url,token,headers={"Range":f"bytes={start}-{end}","Accept-Encoding":"identity"}) as response:
        require(response.status==206 and response.headers.get("Content-Range")==f"bytes {start}-{end}/{total}","Drive returned unexpected byte range")
        data=response.read(end-start+2)
        require(len(data)==end-start+1,"Incomplete Drive range")
        return data

def download(file_id,dest,expected_sha,expected_size,token,cancelled,meta=metadata,fetch=fetch_range,progress=lambda a,b:None):
    require(re.fullmatch(r"[0-9a-f]{64}",expected_sha),"Invalid pinned digest")
    m=meta(file_id,token)
    size=int(m.get("size",0))
    require(m.get("sha256Checksum")==expected_sha and m.get("capabilities",{}).get("canDownload") is True,"Drive file identity or access mismatch")
    require(0<size<=800*1024*1024 and (expected_size is None and size<=65536 or size==expected_size),"Drive file size mismatch")
    part=dest.with_suffix(dest.suffix+".part")
    require(not dest.is_symlink() and not part.is_symlink(),"Unsafe download file")
    if dest.exists():
        require(dest.is_file() and dest.stat().st_size==size and sha(dest)==expected_sha,"Existing downloaded file rejected")
        return
    if part.exists():require(part.is_file() and part.stat().st_size<=size,"Invalid partial file")
    with part.open("ab") as out:
        pos=out.tell()
        while pos<size:
            if cancelled():raise InterruptedError("Cancelled")
            end=min(size-1,pos+CHUNK-1)
            data=fetch(file_id,token,pos,end,size)
            require(len(data)==end-pos+1,"Incomplete download range")
            out.write(data);out.flush();os.fsync(out.fileno());pos=end+1
            progress(pos,size)
    if cancelled():raise InterruptedError("Cancelled")
    if sha(part)!=expected_sha:
        part.unlink()
        raise ValueError("Downloaded checksum mismatch; retry from beginning")
    require(not dest.exists() and not dest.is_symlink(),"Destination changed")
    part.rename(dest)

def run(config,job):
    assets=Path(config["assets"]).resolve(strict=True)
    catalog=approved_catalog(Path(config["apk"]))
    targets=config["targets"]
    require(len(targets)==len(set(targets)) and bool(targets) and set(targets)<=TARGETS,"Invalid selected targets")
    def cancelled():return (job/"cancel").exists()
    def report(stage,done=0,total=0,eta=0):atomic_json(job/"progress.json",{"stage":stage,"done":done,"total":total,"eta_seconds":eta})
    root=safe_dir(assets/".specialist-downloads")
    lock=root/"download.lock"
    require(not lock.is_symlink(),"Unsafe download lock")
    with lock.open("a") as handle:
        try:fcntl.flock(handle,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:raise ValueError("Another download is active") from None
        report("Authorize read-only Google Drive access in browser")
        token=authorize(Path(config["oauth_client"]),cancelled)
        rows=[]
        for target in sorted(targets):
            if cancelled():raise InterruptedError("Cancelled")
            dest=assets/"specialists"/target
            r=next(r for r in catalog["models"] if r["target"]==target)
            try:
                require(not (assets/"specialists").is_symlink() and not dest.is_symlink(),"Unsafe installed model path")
                if not dest.is_dir():
                    folder=safe_dir(safe_dir(root/r["onnx_sha256"])/target)
                    for file_id,name,digest,size in [(r["manifest_file_id"],"model-manifest.json",r["manifest_sha256"],None),(r["model_file_id"],target+"-production.onnx",r["onnx_sha256"],r["onnx_bytes"])]:
                        start=time.monotonic()
                        download(file_id,folder/name,digest,size,token,cancelled,progress=lambda a,b:report("Downloading "+target,a,b,0))
                    install(folder,assets,catalog,target)
                verify_specialist(dest,catalog,target)
                rows.append({"target":target,"status":"verified","detail":"Exact catalog checksums passed"})
            except InterruptedError:raise
            except (OSError,ValueError,KeyError,TypeError) as e:
                rows.append({"target":target,"status":"rejected","detail":str(e)[:300]})
        report("Complete",len(targets),len(targets))
        atomic_json(job/"result.json",{"rows":rows})

if __name__=="__main__":
    import sys
    p=Path(sys.argv[1]).resolve(strict=True)
    run(json.loads(p.read_text()),p.parent)
