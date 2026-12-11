import json
import tempfile
import unittest
from pathlib import Path
from coreml_evaluation import summarize_trace,compare,Stages,failure_details

class CoreMLTests(unittest.TestCase):
    def test_trace_evidence_and_gates(self):
        with tempfile.TemporaryDirectory() as td:
            p=Path(td)/"trace.json"
            p.write_text(json.dumps([
                {"cat":"Node","ph":"X","name":"op_kernel_time","dur":12,"args":{"provider":"CoreMLExecutionProvider"}},
                {"cat":"Node","ph":"X","name":"other_kernel_time","dur":20,"args":{"provider":"CPUExecutionProvider"}},
                {"cat":"Session","ph":"X","name":"run","dur":30,"args":{"provider":"CoreMLExecutionProvider"}}
            ]))
            evidence=summarize_trace(p)
        self.assertEqual(evidence["kernel_events"],{"CoreMLExecutionProvider":1,"CPUExecutionProvider":1})
        cpu={"median_seconds":10}
        gpu={"median_seconds":8,"max_reference_relative_l2":.0002,"execution":evidence}
        self.assertEqual(compare(cpu,gpu,{"device_count":1})["status"],"candidate_for_physical_device_validation")
        self.assertEqual(compare(cpu,gpu,{"device_count":0})["status"],"rejected")
        self.assertEqual(compare(cpu,dict(gpu,median_seconds=12),{"device_count":1})["status"],"rejected")
        self.assertEqual(compare(cpu,dict(gpu,max_reference_relative_l2=.002),{"device_count":1})["status"],"rejected")
        self.assertEqual(compare(cpu,dict(gpu,execution={"kernel_events":{}}),{"device_count":1})["status"],"rejected")
        self.assertEqual(compare(cpu,{"status":"rejected","reason":"timeout"},{"device_count":1})["reason"],"timeout")

    def test_stage_retained_after_timeout(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td)
            stages=Stages(root/"stages.json")
            stages.mark("model_checksum_verification")
            stages.mark("session_initialization")
            (root/"worker.log").write_text("ORT partition diagnostic")
            failure=failure_details(root,"child timeout",timeout_seconds=900)
            self.assertEqual(failure["last_stage"],"session_initialization")
            self.assertEqual(failure["stage_timings"]["completed"][0]["stage"],"model_checksum_verification")
            self.assertIn("partition",failure["diagnostic_tail"])
            self.assertEqual(failure["timeout_seconds"],900)

    def test_alternative_format(self):
        from runtime_profile import profile,providers
        class ORT:
            @staticmethod
            def get_available_providers():return ["CoreMLExecutionProvider","CPUExecutionProvider"]
        options=providers(ORT,profile("coreml-neuralnetwork"))[0][1]
        self.assertEqual(options["ModelFormat"],"NeuralNetwork")
        self.assertEqual(options["MLComputeUnits"],"CPUAndGPU")
