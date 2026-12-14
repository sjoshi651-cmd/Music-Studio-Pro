import unittest
from coreml_cache_policy import cache_comparison
class CacheTests(unittest.TestCase):
    def test_valid(self):
        c={"session_initialization_seconds":20}
        w={"session_initialization_seconds":10,"max_reference_relative_l2":.0001,"execution":{"kernel_events":{"CoreMLExecutionProvider":1}}}
        self.assertEqual(cache_comparison(c,w,{"files":2})["initialization_speedup"],2)
        self.assertFalse(cache_comparison(c,w,{"files":2})["cache_hit_proven"])
        self.assertEqual(cache_comparison({"first_reference_parity":c},w,{"files":2})["status"],"measured")
    def test_invalid(self):
        c={"session_initialization_seconds":20}
        w={"session_initialization_seconds":10,"max_reference_relative_l2":.0001,"execution":{"kernel_events":{"CoreMLExecutionProvider":1}}}
        for v in (None,0,-1,float("inf"),float("nan"),True,"10"):
            self.assertIsNone(cache_comparison(c,dict(w,session_initialization_seconds=v),{"files":1})["initialization_speedup"])
        for bad in (dict(w,status="rejected"),dict(w,max_reference_relative_l2=.1),dict(w,execution={}),dict(w,max_reference_relative_l2=-1)):
            self.assertEqual(cache_comparison(c,bad,{"files":1})["status"],"insufficient_evidence")
        self.assertIsNone(cache_comparison(c,w,{"files":0})["initialization_speedup"])
