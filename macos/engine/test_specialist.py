import unittest
from specialist import TARGETS,parent_for,output_name,validate_targets,validate_catalog,validate_metadata,EVIDENCE_RUN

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
        for names in (["wind","flute"],["strings","violin"],["guitar","electric-guitar"],["vocal","back-vocal"],["bass","bass"],["strings","bowed_strings"],["wind","woodwind"]):
            with self.assertRaises(ValueError):validate_targets(names)
        with self.assertRaises(ValueError):validate_targets(["kick"],True)
    def test_catalog(self):
        catalog={"source_run":EVIDENCE_RUN,"android_verified":True,"runtime_profile":"mobile-fp32-q32-4s-v1","models":[
            {"target":t,"android_verified":True,"android_evidence_run":EVIDENCE_RUN,"onnx_sha256":"a"*64,"manifest_sha256":"b"*64,"onnx_bytes":123,
             "model_file_id":t+"-graph","manifest_file_id":t+"-manifest","runtime_profile":"mobile-fp32-q32-4s-v1","checkpoint_sha256":"c"*64}
            for t in sorted(TARGETS)]}
        validate_catalog(catalog)
        for t in TARGETS:
            validate_targets([t])
            self.assertIn(parent_for(t),("bass","drums","other","vocals","guitar","piano"))
        raw={**catalog,"source_run":1,"android_verified":False}
        validate_metadata(raw)
        with self.assertRaises(ValueError):validate_catalog(raw)
        record=catalog["models"][0]
        old=record["model_file_id"]
        record["model_file_id"]=catalog["models"][1]["model_file_id"]
        with self.assertRaises(ValueError):validate_catalog(catalog)
        record["model_file_id"]=old
        record["runtime_profile"]="wrong"
        with self.assertRaises(ValueError):validate_catalog(catalog)
        record["runtime_profile"]=catalog["runtime_profile"]
        catalog["models"][0]["manifest_sha256"]="broken"
        with self.assertRaises(ValueError):validate_catalog(catalog)
