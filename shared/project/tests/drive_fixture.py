import json,sys,hashlib
from pathlib import Path
src=Path(sys.argv[1]);dest=Path(sys.argv[2]);dest.mkdir();(dest/"blobs").mkdir()
p=json.loads((src/"valid-imported.json").read_text())
data=b"test audio bytes"*300000
h=hashlib.sha256(data).hexdigest()
(dest/"blobs"/h).write_bytes(data)
p["source"]["blob"]=h;p["assets"]={h:len(data)}
(dest/"manifest.json").write_text(json.dumps(p))
