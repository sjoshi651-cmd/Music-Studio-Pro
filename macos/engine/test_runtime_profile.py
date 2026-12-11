import unittest
from runtime_profile import profile
class RuntimeTests(unittest.TestCase):
    def test_bounds(self):
        self.assertEqual(profile("baseline",10).threads,4)
        self.assertEqual(profile("tuned",10,16*1024**3).threads,6)
        self.assertTrue(profile("tuned",10,16*1024**3).extended)
        self.assertFalse(profile("tuned",10,8*1024**3).extended)
        self.assertEqual(profile("tuned",2,0).threads,2)
        self.assertEqual(profile("coreml-probe",8).provider,"CoreMLExecutionProvider")
        with self.assertRaises(ValueError):profile("unknown")
