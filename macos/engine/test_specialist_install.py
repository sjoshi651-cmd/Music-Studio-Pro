import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from specialist import TARGETS,EVIDENCE_RUN
from specialist_install import install,inventory
from roformer import Spec

def sha(data):return hashlib.sha256(data).hexdigest()

class InstallerTests(unittest.TestCase):
    def test_verified_install_and_reject_corruption(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);source=root/"source";source.mkdir()
            assets=root/"assets";assets.mkdir()
            target="wind";graph=source/"wind-production.onnx"
            # Fixture bytes test the installer integrity protocol, not ONNX inference.
            raw=b"fixture graph bytes"
            graph.write_bytes(raw)
            checkpoint="c"*64
            spec=Spec(176400)
            profile="mobile-fp32-q32-4s-v1"
            manifest={"target":target,"diagnostic_only":False,"source_revision":"0677941f9cdfd891a6bc3336229244e197035327",
                 "sample_rate":44100,"channels":2,"stft":{"n_fft":2048,"hop_length":512,"win_length":2048,"normalized":False},
                 "zero_dc":True,"runtime_profile":profile,"checkpoint_sha256":checkpoint,"audio_samples":176400,
                 "attention_relative_l2":0.0,"onnx_sha256":sha(raw),"onnx_bytes":len(raw),"mask_error":0.0,"waveform_error":0.0,
                 "input_shape":spec.shape,"output_shape":spec.shape}
            data=json.dumps(manifest).encode()
            (source/"model-manifest.json").write_bytes(data)
            catalog={"source_run":EVIDENCE_RUN,"android_verified":True,"runtime_profile":profile,"models":[
                {"target":t,"android_verified":True,"android_evidence_run":EVIDENCE_RUN,"runtime_profile":profile,
                 "checkpoint_sha256":checkpoint,"onnx_sha256":sha(raw),"manifest_sha256":sha(data),"onnx_bytes":len(raw),
                 "model_file_id":t+"-graph","manifest_file_id":t+"-manifest"} for t in sorted(TARGETS)]}
            self.assertEqual(inventory(assets,catalog,[target])[0]["status"],"missing")
            with self.assertRaises(InterruptedError):inventory(assets,catalog,[target],cancelled=lambda:True)
            with self.assertRaises(ValueError):inventory(assets,catalog,[target,target])
            self.assertEqual(install(source,assets,catalog,target),"installed_verified")
            self.assertEqual(inventory(assets,catalog,[target])[0]["status"],"verified")
            self.assertEqual(inventory(assets,catalog,[target,"violin"])[0]["status"],"missing")
            dest=assets/"specialists"/target
            self.assertEqual((dest/graph.name).read_bytes(),raw)
            self.assertEqual(install(source,assets,catalog,target),"already_verified")
            (dest/graph.name).write_bytes(b"corrupt")
            self.assertEqual(inventory(assets,catalog,[target])[0]["status"],"rejected")
            with self.assertRaises(ValueError):install(source,assets,catalog,target)
            self.assertEqual((dest/graph.name).read_bytes(),b"corrupt")
            graph.write_bytes(b"bad source")
            with self.assertRaises(ValueError):install(source,assets,catalog,target)
    def test_unknown_target(self):
        with self.assertRaises(ValueError):install(Path("."),Path("."),{},"../escape")
