#!/usr/bin/env python3
"""Export a fine-tuned HF dir (config.json + model.safetensors) to ONNX with the app's contract:
input `x` float32 [N,3,48,W], output `fetch_name_0` float32 [N,T,C] (softmax probabilities, like the original).
usage: python 04_export_onnx.py HF_DIR OUT.onnx [opset=17]"""
import sys, warnings
import numpy as np, torch
import ocrlib

class Wrapper(torch.nn.Module):
    def __init__(self, m):
        super().__init__(); self.m = m
    def forward(self, x):
        return torch.softmax(ocrlib.logits_of(self.m, x), dim=-1)   # == HF forward (softmax in head)

def main(hf_dir, out, opset="17"):
    warnings.filterwarnings("ignore")
    m = ocrlib.load_hf_model(hf_dir, "cpu").eval()
    w = Wrapper(m).eval()
    x = torch.randn(2, 3, 48, 320)
    torch.onnx.export(w, (x,), out, input_names=["x"], output_names=["fetch_name_0"], opset_version=int(opset), dynamo=False,
                      dynamic_axes={"x": {0: "N", 3: "W"}, "fetch_name_0": {0: "N", 1: "T"}}, do_constant_folding=True)
    import onnxruntime as ort
    s = ort.InferenceSession(out, providers=["CPUExecutionProvider"])
    for shape in [(1, 3, 48, 320), (1, 3, 48, 1280), (3, 3, 48, 640)]:
        xx = np.random.RandomState(0).randn(*shape).astype(np.float32) * 0.3
        o = s.run(None, {"x": xx})[0]
        with torch.no_grad(): ref = w(torch.from_numpy(xx)).numpy()
        print(shape, "->", o.shape, "max|onnx-torch|", float(np.abs(o - ref).max()))

if __name__ == "__main__":
    main(*sys.argv[1:])
