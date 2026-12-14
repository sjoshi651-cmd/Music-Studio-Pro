import unittest
from coreml_diagnostic_policy import evaluate_candidate


class DiagnosticPolicyTests(unittest.TestCase):
    def setUp(self):
        self.cpu = {"median_seconds": 10.0}
        self.gpu = {"median_seconds": 8.0, "max_reference_relative_l2": .0001,
                    "execution": {"kernel_events": {"CoreMLExecutionProvider": 2}}}
        self.metal = {"device_count": 1}

    def check_rejected(self, cpu=None, gpu=None, metal=None):
        result = evaluate_candidate(self.cpu if cpu is None else cpu,
                                    self.gpu if gpu is None else gpu,
                                    self.metal if metal is None else metal)
        self.assertEqual(result["status"], "rejected")

    def test_candidate_is_not_hardware_certification(self):
        result = evaluate_candidate(self.cpu, self.gpu, self.metal)
        self.assertEqual(result["status"], "candidate_for_physical_device_validation")
        self.assertEqual(result["speedup"], 1.25)
        self.assertFalse(result["physical_hardware_verified"])

    def test_invalid_or_missing_timing(self):
        for value in (None, 0, -1, float("inf"), float("nan"), "8", True):
            with self.subTest(value=value):
                self.check_rejected(gpu=dict(self.gpu, median_seconds=value))
                self.check_rejected(cpu={"median_seconds": value})
        self.check_rejected(cpu={})
        self.check_rejected(gpu={})
        self.check_rejected(cpu=dict(self.cpu, status="rejected"))
        self.check_rejected(cpu={"median_seconds": 1e308}, gpu=dict(self.gpu, median_seconds=1e-308))

    def test_invalid_reference_and_device_evidence(self):
        for value in (-.1, .0011, float("inf"), float("nan"), None, True):
            self.check_rejected(gpu=dict(self.gpu, max_reference_relative_l2=value))
        for value in (None, {}, {"kernel_events": None}, {"kernel_events": {"CoreMLExecutionProvider": True}}):
            self.check_rejected(gpu=dict(self.gpu, execution=value))
        for value in (None, 0, -1, True, "1"):
            self.check_rejected(metal={"device_count": value})
        self.check_rejected(gpu=dict(self.gpu, median_seconds=10.0))

    def test_rejected_worker_evidence_preserved(self):
        result = {"status": "rejected", "reason": "child timeout", "last_stage": "session_initialization"}
        self.assertEqual(evaluate_candidate(self.cpu, result, self.metal), result)


if __name__ == "__main__":
    unittest.main()
