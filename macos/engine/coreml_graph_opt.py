"""Experimental, conservative removal of statically empty Concat inputs.
Never edit the pinned original graph. Derived graphs must pass independent reference parity.
"""
import argparse
from collections import Counter
import json
from pathlib import Path
import re
import time
from roformer import verify_sw,sha,require

def tensor_shapes(model):
    result={}
    for vi in (*model.graph.input,*model.graph.value_info,*model.graph.output):
        if not vi.type.HasField("tensor_type"):continue
        t=vi.type.tensor_type
        if not t.HasField("shape") or not t.elem_type:continue
        dims=t.shape.dim
        if all(d.HasField("dim_value") and d.dim_value>=0 for d in dims):
            result[vi.name]=(t.elem_type,tuple(d.dim_value for d in dims))
    for t in model.graph.initializer:
        result[t.name]=(t.data_type,tuple(t.dims))
    return result

def rewrite(model,shapes):
    import onnx
    from onnx import helper
    g=model.graph
    # No nested graphs, sparse initializers or nonstandard operator side effects.
    require(not g.sparse_initializer and all(n.domain in ("","ai.onnx") and not any(a.type in (onnx.AttributeProto.GRAPH,onnx.AttributeProto.GRAPHS) for a in n.attribute) for n in g.node),"Unsupported graph structure")
    before=len(g.node)
    zero_before={n for n,(_,s) in shapes.items() if 0 in s}
    removed_inputs=0;rewritten=0
    for n in g.node:
        if n.op_type!="Concat" or len(n.output)!=1 or n.output[0] not in shapes or not n.input or any(x not in shapes for x in n.input):continue
        axis=next((a.i for a in n.attribute if a.name=="axis"),None)
        dtype,out=shapes[n.output[0]]
        if axis is None or not out or not -len(out)<=axis<len(out):continue
        axis%=len(out)
        if not all(t==dtype and len(s)==len(out) and all(s[i]==out[i] for i in range(len(out)) if i!=axis) for t,s in (shapes[x] for x in n.input)):continue
        if sum(shapes[x][1][axis] for x in n.input)!=out[axis]:continue
        keep=[x for x in n.input if shapes[x][1][axis]!=0]
        if not keep or len(keep)==len(n.input):continue
        removed_inputs+=len(n.input)-len(keep);rewritten+=1
        if len(keep)==1:
            n.CopyFrom(helper.make_node("Identity",keep,list(n.output),name=n.name))
        else:
            del n.input[:];n.input.extend(keep)
    # Pure feed-forward ONNX graph: remove nodes no longer reachable from graph outputs.
    # Keep graph inputs/initializers unchanged to avoid changing the model signature/weights.
    needed={o.name for o in g.output};live=[]
    for n in reversed(g.node):
        if any(o in needed for o in n.output):
            needed.update(x for x in n.input if x);live.append(n)
    live.reverse()
    del g.node[:];g.node.extend(live)
    retained={x for n in g.node for x in (*n.input,*n.output)}|{x.name for x in g.input}|{x.name for x in g.output}
    info=[v for v in g.value_info if v.name in retained]
    del g.value_info[:];g.value_info.extend(info)
    return {"nodes_before":before,"nodes_after":len(g.node),"concat_nodes_rewritten":rewritten,"empty_concat_inputs_removed":removed_inputs,
            "known_zero_shape_values_before":len(zero_before),"known_zero_shape_values_still_live":len(zero_before&retained),
            "op_counts_after":dict(Counter(n.op_type for n in g.node))}

def build(root,output):
    import onnx
    start=time.monotonic()
    original,_=verify_sw(root)
    require(not output.exists(),"Use new candidate directory")
    output.mkdir()
    # Shape inference from original metadata without loading external weights into the inferred copy.
    metadata=onnx.load(str(original),load_external_data=False)
    inferred=onnx.shape_inference.infer_shapes(metadata,strict_mode=False,data_prop=False)
    shapes=tensor_shapes(inferred)
    del inferred,metadata
    model=onnx.load(str(original),load_external_data=True)
    report=rewrite(model,shapes)
    require(report["empty_concat_inputs_removed"]>0,"No provably safe empty Concat input found")
    candidate=output/"candidate.onnx"
    # Preserve tensor bytes. Store large tensors externally in a private directory.
    onnx.save_model(model,str(candidate),save_as_external_data=True,all_tensors_to_one_file=True,location="weights.data",size_threshold=1024,convert_attribute=False)
    del model
    onnx.checker.check_model(str(candidate))
    members={p.name:{"sha256":sha(p),"bytes":p.stat().st_size} for p in output.iterdir() if p.is_file()}
    report.update({"original_graph_sha256":sha(original),"candidate_members":members,"build_seconds":time.monotonic()-start,"scope":"Only statically proven empty Concat inputs and unreachable pure ONNX nodes; parity pending"})
    (output/"candidate-manifest.json").write_text(json.dumps(report,indent=2))
    print(json.dumps(report),flush=True)
    return report

def verified_candidate(root,output):
    original,spec=verify_sw(root)
    m=json.loads((output/"candidate-manifest.json").read_text())
    require(m["original_graph_sha256"]==sha(original),"Candidate source mismatch")
    files=m["candidate_members"]
    require("candidate.onnx" in files and set(files)<={"candidate.onnx","weights.data"},"Unexpected candidate members")
    for name,v in files.items():
        p=output/name
        require(p.is_file() and not p.is_symlink() and p.stat().st_size==v["bytes"] and sha(p)==v["sha256"],"Candidate integrity failure")
    return output/"candidate.onnx",spec

if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("root",type=Path);p.add_argument("output",type=Path)
    args=p.parse_args();build(args.root,args.output)
