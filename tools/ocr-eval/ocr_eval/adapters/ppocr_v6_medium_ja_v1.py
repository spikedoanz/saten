"""Fine-tuned Gaten PP-OCRv6 medium ja-v1 recogniser (18,959 classes, +249 Japanese kanji)."""
from __future__ import annotations

from pathlib import Path

from .. import paths
from .ppocr_v6_medium import PpOcrV6Medium


class PpOcrV6MediumJaV1(PpOcrV6Medium):
    name = "ppocr_v6_medium_ja_v1"

    def _model_dir(self) -> Path | None:
        return paths.ppocr_v1_dir()

    def available(self):
        try:
            import onnxruntime  # noqa: F401
        except ImportError:
            return "onnxruntime not installed"
        if self._model_dir() is None:
            return "ja-v1 rec.onnx/dict.txt not found (set OCR_EVAL_PPOCR_V1_DIR)"
        return None

    def version(self):
        return "ppocrv6-medium-ja-v1" if self._model_dir() else "missing"
