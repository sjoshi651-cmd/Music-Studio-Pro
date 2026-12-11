import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

spec=importlib.util.spec_from_file_location("offline_runtime",Path(__file__).resolve().parents[1]/"scripts/offline_runtime.py")
runtime=importlib.util.module_from_spec(spec)
spec.loader.exec_module(runtime)

class OfflineWheelhouseTests(unittest.TestCase):
    def test_inventory_and_corruption(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td)
            wheel=root/"example-1.0-py3-none-any.whl"
            wheel.write_bytes(b"fixture, not an installable wheel")
            inventory=runtime.inventory(root)
            (root/runtime.MANIFEST).write_text(json.dumps({"schema":1,"python":"3.11","architecture":"arm64","requirements":list(runtime.REQUIREMENTS),"wheels":inventory}))
            self.assertEqual(runtime.verify(root),[wheel.resolve()])
            wheel.write_bytes(b"corrupt")
            with self.assertRaises(ValueError):runtime.verify(root)
            wheel.write_bytes(b"fixture, not an installable wheel")
            extra=root/"unexpected.txt";extra.write_text("unexpected")
            with self.assertRaises(ValueError):runtime.verify(root)
    def test_symlink_wheel_rejected(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);outside=root/"outside"
            outside.write_bytes(b"test")
            folder=root/"wheels";folder.mkdir()
            (folder/"example.whl").symlink_to(outside)
            with self.assertRaises(ValueError):runtime.inventory(folder)

if __name__=="__main__":unittest.main()
