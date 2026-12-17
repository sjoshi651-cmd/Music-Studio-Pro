import base64,hashlib,json,tempfile,threading,unittest
import urllib.parse,urllib.request,urllib.error
from pathlib import Path
import sys
sys.path.insert(0,str(Path(__file__).resolve().parents[3]/"macos"/"engine"))
import project_google_login as g

class Tests(unittest.TestCase):
    def setUp(self):
        self.identity={"sub":"fixture-account","email":"fixture@example.com","email_verified":True}
        self.token={"access_token":"synthetic-token","token_type":"Bearer","scope":" ".join(g.SCOPES),"expires_in":3600}
    def test_identity(self):
        s=g.validate_identity(self.identity,"FIXTURE@example.com",self.token,1700000000)
        self.assertEqual(s["subject"],"fixture-account")
        self.assertEqual(s["expiresAtMs"],1700002700000)
    def test_wrong_account(self):
        with self.assertRaises(ValueError):g.validate_identity(self.identity,"other@example.com",self.token)
    def test_unverified_email(self):
        with self.assertRaises(ValueError):g.validate_identity(dict(self.identity,email_verified=False),"fixture@example.com",self.token)
    def test_missing_scope(self):
        with self.assertRaises(ValueError):g.validate_identity(self.identity,"fixture@example.com",dict(self.token,scope="openid"))
    def test_invalid_token(self):
        with self.assertRaises(ValueError):g.validate_identity(self.identity,"fixture@example.com",dict(self.token,access_token="x\nbad"))
    def test_pkce_callback(self):
        params={};seen=[];errors=[]
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/"client.json"
            path.write_text(json.dumps({"installed":{"client_id":"fixture.apps.googleusercontent.com","client_secret":"fixture-only","auth_uri":"https://evil.invalid"}}))
            def browser(url):
                self.assertTrue(url.startswith(g.AUTH+"?"))
                params.update({k:v[0] for k,v in urllib.parse.parse_qs(urllib.parse.urlsplit(url).query).items()})
                self.assertEqual(params["prompt"],"select_account")
                self.assertEqual(params["code_challenge_method"],"S256")
                self.assertEqual(set(params["scope"].split()),set(g.SCOPES))
                def callback():
                    try:
                        try: urllib.request.urlopen(params["redirect_uri"]+"?state=wrong&code=bad",timeout=5)
                        except urllib.error.HTTPError as e:self.assertEqual(e.code,400)
                        else:raise AssertionError("Accepted wrong state")
                        with urllib.request.urlopen(params["redirect_uri"]+"?"+urllib.parse.urlencode({"state":params["state"],"code":"fixture-code"}),timeout=5) as r:
                            self.assertEqual(r.status,200)
                    except Exception as e:errors.append(e)
                threading.Thread(target=callback,daemon=True).start()
                return True
            def fetch(url,token=None,fields=None):
                seen.append(url)
                if url==g.TOKEN:
                    self.assertEqual(fields["code"],"fixture-code")
                    actual=base64.urlsafe_b64encode(hashlib.sha256(fields["code_verifier"].encode()).digest()).decode().rstrip("=")
                    self.assertEqual(actual,params["code_challenge"])
                    self.assertEqual(fields["redirect_uri"],params["redirect_uri"])
                    return self.token
                self.assertEqual(url,g.USERINFO);self.assertEqual(token,"synthetic-token")
                return self.identity
            s=g.authorize(path,"fixture@example.com",lambda:False,open_browser=browser,fetch=fetch)
            self.assertFalse(errors)
            self.assertEqual(s["email"],"fixture@example.com")
            self.assertEqual(seen,[g.TOKEN,g.USERINFO])
    def test_cancelled(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/"client.json";path.write_text(json.dumps({"installed":{"client_id":"fixture.apps.googleusercontent.com"}}))
            with self.assertRaises(InterruptedError):g.authorize(path,"fixture@example.com",lambda:True,open_browser=lambda _:True,fetch=lambda *a,**k:self.fail("Network exchange after cancellation"))
    def test_non_desktop(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/"client.json";path.write_text(json.dumps({"web":{"client_id":"fixture.apps.googleusercontent.com"}}))
            with self.assertRaises(ValueError):g.read_client(path)

if __name__=="__main__":unittest.main(verbosity=2)
