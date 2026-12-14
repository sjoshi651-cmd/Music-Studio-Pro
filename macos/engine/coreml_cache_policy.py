"""Portable cache evidence policy, not a hardware or cache-hit certification."""
import math

def positive(v):
    return type(v) in (int,float) and math.isfinite(v) and v>0

def cache_comparison(cold,warm,stats):
    # A rejected cold worker may have completed reference parity before a later timeout.
    partial=cold.get("first_reference_parity")
    c=cold.get("session_initialization_seconds")
    if not positive(c) and isinstance(partial,dict): c=partial.get("session_initialization_seconds")
    w=warm.get("session_initialization_seconds")
    e=warm.get("max_reference_relative_l2")
    files=stats.get("files")
    events=warm.get("execution")
    events=events.get("kernel_events") if isinstance(events,dict) else None
    events=events.get("CoreMLExecutionProvider") if isinstance(events,dict) else None
    ok=(type(files) is int and files>0 and warm.get("status")!="rejected"
        and type(e) in (int,float) and math.isfinite(e) and 0<=e<=.001
        and type(events) is int and events>0 and positive(c) and positive(w))
    speed=c/w if ok else None
    if speed is not None and not positive(speed):speed=None
    return {"status":"measured" if speed is not None else "insufficient_evidence",
            "initialization_speedup":speed,"cache_hit_proven":False,"physical_gpu_verified":False}
