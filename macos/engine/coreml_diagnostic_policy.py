"""Fail-closed evaluation of experimental Core ML evidence; never promotes production."""
import math


def finite_number(value):
    return type(value) in (int, float) and math.isfinite(value)


def evaluate_candidate(baseline, candidate, metal):
    if candidate.get("status") == "rejected":
        return candidate
    cpu = baseline.get("median_seconds")
    accelerator = candidate.get("median_seconds")
    error = candidate.get("max_reference_relative_l2")
    execution = candidate.get("execution")
    kernels = execution.get("kernel_events") if isinstance(execution, dict) else None
    events = kernels.get("CoreMLExecutionProvider", 0) if isinstance(kernels, dict) else 0
    devices = metal.get("device_count", 0)
    valid_times = finite_number(cpu) and finite_number(accelerator) and cpu > 0 and accelerator > 0
    speed = cpu / accelerator if valid_times else None
    if not finite_number(speed):
        speed = None
    gates = {
        "reference_parity": finite_number(error) and 0 <= error <= .001,
        "coreml_execution_observed": type(events) is int and events > 0,
        "speedup_at_least_10_percent": speed is not None and speed >= 1.10,
        "metal_device_visible": type(devices) is int and devices > 0,
        "valid_timing_evidence": valid_times and speed is not None and baseline.get("status") != "rejected",
    }
    accepted = all(gates.values())
    return dict(candidate, speedup=speed, gates=gates,
                status="candidate_for_physical_device_validation" if accepted else "rejected",
                physical_hardware_verified=False)
