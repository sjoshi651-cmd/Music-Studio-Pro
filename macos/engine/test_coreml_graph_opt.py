import unittest
import importlib.util
@unittest.skipUnless(importlib.util.find_spec("onnx"),"Diagnostic ONNX dependency not installed")
class GraphTests(unittest.TestCase):
    def test_empty_concat_and_dead_slice(self):
        import numpy as np
        import onnx
        from onnx import helper,TensorProto,numpy_helper
        from coreml_graph_opt import rewrite,tensor_shapes
        def constant(name,a):
            return numpy_helper.from_array(np.array(a,dtype=np.int64),name)
        nodes=[helper.make_node("Slice",["x","starts","ends","axes"],["empty"]),
               helper.make_node("Concat",["x","empty"],["y"],axis=1)]
        g=helper.make_graph(nodes,"test",[helper.make_tensor_value_info("x",TensorProto.FLOAT,[2,3])],
            [helper.make_tensor_value_info("y",TensorProto.FLOAT,[2,3])],
            [constant("starts",[0]),constant("ends",[0]),constant("axes",[1])],
            value_info=[helper.make_tensor_value_info("empty",TensorProto.FLOAT,[2,0])])
        m=helper.make_model(g,opset_imports=[helper.make_opsetid("",17)],ir_version=9)
        r=rewrite(m,tensor_shapes(m))
        self.assertEqual(r["empty_concat_inputs_removed"],1)
        self.assertEqual(r["nodes_after"],1)
        self.assertEqual(r["concat_review"]["safe_rewrite"],1)
        self.assertEqual(m.graph.node[0].op_type,"Identity")
        onnx.checker.check_model(m)
        import onnxruntime as ort
        sess=ort.InferenceSession(m.SerializeToString(),providers=["CPUExecutionProvider"])
        x=np.arange(6,dtype=np.float32).reshape(2,3)
        np.testing.assert_array_equal(sess.run(["y"],{"x":x})[0],x)
    def test_unknown_shape_not_rewritten(self):
        from onnx import helper,TensorProto
        from coreml_graph_opt import rewrite,tensor_shapes
        g=helper.make_graph([helper.make_node("Concat",["x","z"],["y"],axis=1)],"unknown",
            [helper.make_tensor_value_info("x",TensorProto.FLOAT,[2,3]),helper.make_tensor_value_info("z",TensorProto.FLOAT,[2,None])],
            [helper.make_tensor_value_info("y",TensorProto.FLOAT,[2,None])])
        m=helper.make_model(g)
        r=rewrite(m,tensor_shapes(m))
        self.assertEqual(r["concat_nodes_rewritten"],0)
        self.assertEqual(r["concat_review"]["missing_static_shape"],1)
        self.assertEqual(m.graph.node[0].op_type,"Concat")
