import unittest
from specialist import TARGETS,parent_for,output_name,validate_targets,validate_catalog,EVIDENCE_RUN

class SpecialistTests(unittest.TestCase):
    def test_routes(self):
        self.assertEqual(len(TARGETS),53)
        self.assertEqual(parent_for("wind"),"other")
        self.assertEqual(parent_for("acoustic-guitar"),"guitar")
        self.assertEqual(parent_for("back-vocal"),"vocals")
        self.assertEqual(parent_for("kick"),"drums")
        self.assertEqual(output_name("bass"),"bass_refined")
        with self.assertRaises(ValueError):parent_for("../invalid")
    def test_overlap(self):
        validate_targets(["wind","acoustic-guitar","bass"])
        for names in (["wind","flute"],["strings","violin"],["guitar","electric-guitar"],["vocal","back-vocal"],["bass","bass"]):
            with self.assertRaises(ValueError):validate_targets(names)
        with self.assertRaises(ValueError):validate_targets(["kick"],True)
    def test_catalog(self):
        catalog={"source_run":EVIDENCE_RUN,"android_verified":True,"models":[
            {"target":t,"android_verified":True,"android_evidence_run":EVIDENCE_RUN,"onnx_sha256":"a"*64,"manifest_sha256":"b"*64,"onnx_bytes":123}
            for t in sorted(TARGETS)]}
        validate_catalog(catalog)
        catalog["models"][0]["manifest_sha256"]="broken"
        with self.assertRaises(ValueError):validate_catalog(catalog)
