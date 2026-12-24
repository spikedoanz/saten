"""manga-ocr (kha-white/manga-ocr-base, a ViT encoder-decoder). Line mode only."""
from __future__ import annotations

from .base import Adapter


class MangaOcr(Adapter):
    name = "manga_ocr"
    modes = ("line",)

    def __init__(self):
        self.mocr = None

    def available(self):
        try:
            import manga_ocr  # noqa: F401
        except ImportError:
            return "manga-ocr not installed (pip install manga-ocr in the venv)"
        return None

    def version(self):
        try:
            from importlib.metadata import version
            return f"manga-ocr-{version('manga-ocr')}+manga-ocr-base"
        except Exception:
            return "manga-ocr-base"

    def load(self):
        from manga_ocr import MangaOcr as M
        self.mocr = M()  # downloads the HF model on first use

    def recognize_line(self, img):
        return self.mocr(img.convert("RGB"))
