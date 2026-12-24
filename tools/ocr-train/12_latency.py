#!/usr/bin/env python3
"""CPU latency (ms, median of N runs, 4 intra-op threads) at W=320 and W=1280. usage: python 12_latency.py MODEL.onnx [runs=40]"""
import sys, time, json
import numpy as np, onnxruntime as ort
so = ort.SessionOptions(); so.intra_op_num_threads = 4; so.log_severity_level = 3
s = ort.InferenceSession(sys.argv[1], so, providers=["CPUExecutionProvider"]); n = int(sys.argv[2]) if len(sys.argv) > 2 else 40
out = {}
for w in (320, 1280):
    x = np.random.RandomState(0).randn(1, 3, 48, w).astype(np.float32) * 0.3
    for _ in range(5): s.run(None, {"x": x})
    ts = []
    for _ in range(n):
        t = time.perf_counter(); s.run(None, {"x": x}); ts.append((time.perf_counter() - t) * 1000)
    out[f"W{w}_ms"] = round(float(np.median(ts)), 2)
print(json.dumps(out))
