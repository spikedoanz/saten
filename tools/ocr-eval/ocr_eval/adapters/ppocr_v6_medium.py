"""PP-OCRv6 medium recogniser on the host (onnxruntime).

Mirrors app/.../ocr/PpOcrEngine.kt: crop -> (quarter turn CCW if taller than wide) -> resize to height
48 keeping aspect (width = ceil(48*w/h)) -> left-aligned on a zero canvas whose width is that clamped to
[320,1280] -> planar BGR, x/255*2-1 -> CTC greedy decode with blank=0, dup collapse, vocab =
["blank"] + dict.txt lines + [" "]. Only the bilinear resampler differs (PIL vs Android).
"""
from __future__ import annotations

import math
from pathlib import Path

import numpy as np
from PIL import Image

from .. import paths
from .base import Adapter

H = 48
MIN_W, MAX_W = 320, 1280


class PpOcrV6Medium(Adapter):
    name = "ppocr_v6_medium"
    modes = ("line",)

    def __init__(self):
        self.sess = None
        self.vocab: list[str] = []

    def _model_dir(self) -> Path | None:
        return paths.ppocr_dir()

    def available(self):
        try:
            import onnxruntime  # noqa: F401
        except ImportError:
            return "onnxruntime not installed"
        if self._model_dir() is None:
            return "rec.onnx/dict.txt not found (set OCR_EVAL_PPOCR_DIR or GATEN_MAIN)"
        return None

    def version(self):
        d = self._model_dir()
        return "ppocrv6-medium-onnx-50c7eaca" if d else "missing"

    def _vocab_only(self) -> list[str]:
        d = self._model_dir()
        if d is None:
            raise FileNotFoundError("PP-OCR model directory not found")
        txt = (d / "dict.txt").read_text(encoding="utf-8")
        lines = txt.split("\n")
        if lines and lines[-1] == "":
            lines.pop()
        return ["blank"] + [ln.rstrip("\r") for ln in lines] + [" "]

    def load(self):
        import onnxruntime as ort
        d = self._model_dir()
        if d is None:
            raise FileNotFoundError("PP-OCR model directory not found")
        self.vocab = self._vocab_only()
        so = ort.SessionOptions()
        so.log_severity_level = 3
        self.sess = ort.InferenceSession(str(d / "rec.onnx"), so,
                                         providers=["CPUExecutionProvider"])

    def can_output(self, ch):
        if not self.vocab:
            self.vocab = self._vocab_only()
        return ch in set(self.vocab[1:])

    @staticmethod
    def _input(img: Image.Image):
        img = img.convert("RGB")
        w, h = img.size
        if h > w:  # quarter turn CCW
            img = img.transpose(Image.Transpose.ROTATE_90)
            w, h = img.size
        natural = max(1, math.ceil(H * w / h))
        width = min(max(natural, MIN_W), MAX_W)
        resized_w = min(natural, MAX_W)
        arr = np.asarray(img.resize((resized_w, H), Image.Resampling.BILINEAR), dtype=np.float32)
        bgr = arr[:, :, ::-1] * (2.0 / 255.0) - 1.0
        out = np.zeros((1, 3, H, width), dtype=np.float32)
        out[0, :, :, :resized_w] = bgr.transpose(2, 0, 1)
        return out

    def recognize_line(self, img):
        logits = self.sess.run(["fetch_name_0"], {"x": self._input(img)})[0][0]  # [T,C]
        best = logits.argmax(axis=1)
        text, prev = [], -1
        for b in best.tolist():
            if b != 0 and b != prev and b < len(self.vocab):
                text.append(self.vocab[b])
            prev = b
        return "".join(text)
