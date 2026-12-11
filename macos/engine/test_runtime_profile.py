import unittest
from runtime_profile import profile
class RuntimeTests(unittest.TestCase):
    def test_bounds(self):
        self.assertEqual(profile("baseline",10).threads,4)
        self.assertEqual(profile("tuned",10,16*1024**3).threads,6)
        self.assertTrue(profile("tuned",10,16*1024**3).extended)
        self.assertFalse(profile("tuned",10,8*1024**3).extended)
        self.assertEqual(profile("tuned",2,0).threads,2)
        self.assertEqual(profile("tuned",10,0).threads,2)
        self.assertEqual(profile("tuned",10,8*1024**3).threads,3)
        self.assertEqual(profile("tuned",10,8*1024**3).fft_batch_frames,64)
        self.assertEqual(profile("baseline",10).fft_batch_frames,0)
        self.assertEqual(profile("coreml-probe",8).provider,"CoreMLExecutionProvider")
        with self.assertRaises(ValueError):profile("unknown")

    def test_coreml_provider_options(self):
        from runtime_profile import providers
        class Runtime:
            @staticmethod
            def get_available_providers():return ["CPUExecutionProvider","CoreMLExecutionProvider"]
        p=providers(Runtime,profile("coreml-probe"))
        self.assertEqual(p[0][0],"CoreMLExecutionProvider")
        self.assertEqual(p[0][1]["MLComputeUnits"],"CPUAndGPU")
        self.assertEqual(p[-1],"CPUExecutionProvider")
        class CPUOnly:
            @staticmethod
            def get_available_providers():return ["CPUExecutionProvider"]
        with self.assertRaises(RuntimeError):providers(CPUOnly,profile("coreml-probe"))
