"""Project Google OAuth: Desktop PKCE loopback; no token persistence or log output."""
import base64, hashlib, http.server, json, re, secrets, sys, time
import urllib.parse, urllib.request, urllib.error, webbrowser
from pathlib import Path

DRIVE="https://www.googleapis.com/auth/drive.file"
EMAIL="https://www.googleapis.com/auth/userinfo.email"
SCOPES=(DRIVE,"openid",EMAIL)
AUTH="https://accounts.google.com/o/oauth2/v2/auth"
TOKEN="https://oauth2.googleapis.com/token"
USERINFO="https://openidconnect.googleapis.com/v1/userinfo"

def require(condition,message):
    if not condition: raise ValueError(message)

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs): return None

def request(url,token=None,fields=None):
    require(url in (TOKEN,USERINFO),"Untrusted Google endpoint")
    headers={"Accept":"application/json"}
    data=None
    if token is not None: headers["Authorization"]="Bearer "+token
    if fields is not None:
        data=urllib.parse.urlencode(fields).encode()
        headers["Content-Type"]="application/x-www-form-urlencoded"
    try:
        with urllib.request.build_opener(NoRedirect()).open(urllib.request.Request(url,data=data,headers=headers),timeout=20) as r:
            raw=r.read(65537);require(len(raw)<=65536,"Google response too large")
            return json.loads(raw)
    except urllib.error.HTTPError as e:
        raise ValueError("Google request failed (HTTP "+str(e.code)+")") from None

def validate_identity(obj,expected,token_response,now=None):
    require(isinstance(obj,dict) and isinstance(token_response,dict),"Invalid Google response")
    token=token_response.get("access_token")
    require(isinstance(token,str) and 0<len(token)<=8192 and not any(c.isspace() or ord(c)<32 or ord(c)==127 for c in token),"Missing Google access token")
    require(token_response.get("token_type","").lower()=="bearer" and DRIVE in token_response.get("scope","").split(),"Project Drive permission not granted")
    sub,email=obj.get("sub"),obj.get("email")
    require(isinstance(sub,str) and re.fullmatch(r"[A-Za-z0-9_-]{1,255}",sub) and isinstance(email,str) and 3<=len(email)<=320 and "@" in email and not any(c.isspace() or ord(c)<32 for c in email) and obj.get("email_verified") is True,"Google identity could not be verified")
    require(email.casefold()==expected.strip().casefold(),"Wrong Google account; choose the intended project account")
    expires=token_response.get("expires_in")
    require(type(expires) is int and 60<expires<=86400,"Invalid token lifetime")
    return {"subject":sub,"email":email,"accessToken":token,"expiresAtMs":int((time.time() if now is None else now)*1000)+min(expires-30,2700)*1000}

def read_client(path):
    require(path.is_file() and path.stat().st_size<=65536,"Invalid Desktop OAuth configuration")
    c=json.loads(path.read_text()).get("installed")
    require(isinstance(c,dict),"Choose a Google Desktop OAuth client JSON")
    cid=c.get("client_id");secret=c.get("client_secret","")
    require(isinstance(cid,str) and re.fullmatch(r"[A-Za-z0-9_-]+\.apps\.googleusercontent\.com",cid) and isinstance(secret,str),"Invalid Desktop OAuth client")
    return cid,secret

def authorize(client_file,expected,cancelled,open_browser=webbrowser.open,fetch=request):
    cid,secret=read_client(client_file)
    require(isinstance(expected,str) and 3<=len(expected)<=320 and "@" in expected and not any(c.isspace() for c in expected),"Enter the intended project account email")
    state=secrets.token_urlsafe(32);verifier=secrets.token_urlsafe(64)
    challenge=base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
    result={}
    class Handler(http.server.BaseHTTPRequestHandler):
        def setup(self):
            super().setup();self.connection.settimeout(2)
        def log_message(self,*args): pass
        def do_GET(self):
            parsed=urllib.parse.urlsplit(self.path);q=urllib.parse.parse_qs(parsed.query)
            if parsed.path!="/callback" or q.get("state")!=[state] or result:
                self.send_error(400);return
            if q.get("error"):result["declined"]=True
            elif len(q.get("code",[]))==1 and 0<len(q["code"][0])<=8192:result["code"]=q["code"][0]
            else:result["declined"]=True
            self.send_response(200);self.send_header("Content-Type","text/plain; charset=utf-8");self.send_header("Cache-Control","no-store");self.end_headers()
            self.wfile.write(b"Return to Music Studio Pro. You may close this tab.")
    with http.server.HTTPServer(("127.0.0.1",0),Handler) as server:
        server.timeout=.5
        redirect="http://127.0.0.1:"+str(server.server_port)+"/callback"
        params={"client_id":cid,"redirect_uri":redirect,"response_type":"code","scope":" ".join(SCOPES),"state":state,"code_challenge":challenge,"code_challenge_method":"S256","access_type":"online","prompt":"select_account","login_hint":expected}
        require(open_browser(AUTH+"?"+urllib.parse.urlencode(params)),"Could not open browser")
        deadline=time.monotonic()+300
        while not result and time.monotonic()<deadline:
            if cancelled():raise InterruptedError("Cancelled")
            server.handle_request()
    require("code" in result and not cancelled(),"Authorization cancelled, declined or timed out")
    fields={"code":result["code"],"client_id":cid,"redirect_uri":redirect,"grant_type":"authorization_code","code_verifier":verifier}
    if secret:fields["client_secret"]=secret
    response=fetch(TOKEN,fields=fields)
    token=response.get("access_token")
    require(isinstance(token,str) and 0<len(token)<=8192 and not any(c.isspace() or ord(c)<32 for c in token) and DRIVE in response.get("scope","").split(),"Project authorization not granted")
    if cancelled():raise InterruptedError("Cancelled")
    identity=fetch(USERINFO,token=token)
    return validate_identity(identity,expected,response)

if __name__=="__main__":
    try:
        cfg=json.loads(sys.stdin.read(65537))
        # stdout is a private parent-process pipe, not a log or result file.
        value=authorize(Path(cfg["client"]),cfg["expected"],lambda:Path(cfg["cancel"]).exists())
        sys.stdout.write(json.dumps(value));sys.stdout.flush()
    except Exception:
        # Never print request objects, authorization codes, email or tokens on errors.
        sys.exit(1)
