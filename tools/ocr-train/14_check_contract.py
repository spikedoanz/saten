#!/usr/bin/env python3
"""Verify the ONNX contract against the original:
- 1 float32 input named `x` with rank 4: [dyn, 3, 48, dyn]
- 1 float32 output named `fetch_name_0` with rank 3: [dyn, dyn, vocab_size]
- dict.txt = original lines unchanged and in order + appended; class count == len(dict) + 2 (blank + space) == orig + 249.
usage: python 14_check_contract.py ORIG.onnx ORIG_dict NEW.onnx NEW_dict"""
import sys
import onnxruntime as ort

oo, od, no, nd = sys.argv[1:5]

def io(p):
    s = ort.InferenceSession(p, providers=["CPUExecutionProvider"])
    return [(i.name, i.type, i.shape) for i in s.get_inputs()], [(o.name, o.type, o.shape) for o in s.get_outputs()]

def is_dyn(d):
    return d is None or isinstance(d, str)

(oi, oout), (ni, nout) = io(oo), io(no)
print("orig:", oi, oout)
print("new :", ni, nout)

assert len(oi) == 1 and len(ni) == 1, f"expected 1 input: {oi} vs {ni}"
assert len(oout) == 1 and len(nout) == 1, f"expected 1 output: {oout} vs {nout}"

in_name, in_type, in_shape = ni[0]
assert in_name == oi[0][0] == "x", f"input name mismatch: {in_name}"
assert in_type == oi[0][1] == "tensor(float)", f"input dtype mismatch: {in_type}"
assert len(in_shape) == len(oi[0][2]) == 4, f"input rank mismatch: {in_shape}"
assert is_dyn(in_shape[0]) and is_dyn(in_shape[3]), f"input batch/width must be dynamic: {in_shape}"
assert in_shape[1] == oi[0][2][1] == 3 and in_shape[2] == oi[0][2][2] == 48, f"input CH mismatch: {in_shape}"

out_name, out_type, out_shape = nout[0]
assert out_name == oout[0][0] == "fetch_name_0", f"output name mismatch: {out_name}"
assert out_type == oout[0][1] == "tensor(float)", f"output dtype mismatch: {out_type}"
assert len(out_shape) == len(oout[0][2]) == 3, f"output rank mismatch: {out_shape}"
assert is_dyn(out_shape[0]) and is_dyn(out_shape[1]), f"output N/T must be dynamic: {out_shape}"
assert isinstance(out_shape[2], int) and isinstance(oout[0][2][2], int), f"output class dim must be static int: {out_shape}"

a = open(od, encoding="utf-8").read().splitlines()
b = open(nd, encoding="utf-8").read().splitlines()
assert b[:len(a)] == a, "original dict lines changed"
orig_cls = len(a) + 2
new_cls = len(b) + 2
assert oout[0][2][2] == orig_cls, f"orig model class dim {oout[0][2][2]} != orig vocab {orig_cls}"
assert out_shape[2] == new_cls, f"new model class dim {out_shape[2]} != new vocab {new_cls}"
assert new_cls == orig_cls + 249, f"expected +249 classes: {orig_cls} -> {new_cls}"
print("contract ok:", len(a), "original lines unchanged; total", len(b), "entries; classes", new_cls, "vs output", out_shape[2])
