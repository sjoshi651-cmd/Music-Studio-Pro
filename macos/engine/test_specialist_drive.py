import hashlib,tempfile,unittest
from pathlib import Path
from specialist_drive import download

class DriveTests(unittest.TestCase):
    def test_resume_and_verify(self):
        payload=b"abcdefghijk"
        digest=hashlib.sha256(payload).hexdigest()
        meta=lambda *a:{"size":str(len(payload)),"sha256Checksum":digest,"capabilities":{"canDownload":True}}
        ranges=[]
        def fetch(fid,token,start,end,total):
            ranges.append((start,end));return payload[start:end+1]
        with tempfile.TemporaryDirectory() as td:
            dest=Path(td)/"model.onnx";part=dest.with_suffix(".onnx.part")
            part.write_bytes(payload[:4])
            with self.assertRaises(InterruptedError):download("id",dest,digest,len(payload),"test",lambda:True,meta,fetch)
            self.assertEqual(part.read_bytes(),payload[:4])
            download("id",dest,digest,len(payload),"test",lambda:False,meta,fetch)
            self.assertEqual(ranges,[(4,10)]);self.assertEqual(dest.read_bytes(),payload)
            self.assertFalse(part.exists())
    def test_wrong_identity_and_corrupt_bytes(self):
        payload=b"abc";digest=hashlib.sha256(payload).hexdigest()
        meta=lambda *a:{"size":"3","sha256Checksum":digest,"capabilities":{"canDownload":True}}
        with tempfile.TemporaryDirectory() as td:
            dest=Path(td)/"model.onnx"
            with self.assertRaises(ValueError):download("id",dest,"a"*64,3,"test",lambda:False,meta)
            with self.assertRaises(ValueError):download("id",dest,digest,3,"test",lambda:False,meta,lambda *a:b"bad")
            self.assertFalse(dest.exists());self.assertFalse(dest.with_suffix(".onnx.part").exists())
    def test_symlink_rejected(self):
        payload=b"abc";digest=hashlib.sha256(payload).hexdigest()
        meta=lambda *a:{"size":"3","sha256Checksum":digest,"capabilities":{"canDownload":True}}
        with tempfile.TemporaryDirectory() as td:
            dest=Path(td)/"model.onnx";original=Path(td)/"original";original.write_bytes(payload)
            dest.with_suffix(".onnx.part").symlink_to(original)
            with self.assertRaises(ValueError):download("id",dest,digest,3,"test",lambda:False,meta)
            self.assertEqual(original.read_bytes(),payload)
