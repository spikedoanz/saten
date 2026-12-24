"""Adapter registry. Add a model: write adapters/<name>.py and list the class here."""
from __future__ import annotations

from .base import Adapter, FullLine  # noqa: F401
from .manga_ocr import MangaOcr
from .mlkit import MlKit
from .ppocr_v6_medium import PpOcrV6Medium
from .ppocr_v6_medium_ja_v1 import PpOcrV6MediumJaV1
from .tesseract_jpn import TesseractJpn

REGISTRY: dict[str, type[Adapter]] = {
    c.name: c for c in (PpOcrV6Medium, PpOcrV6MediumJaV1, MangaOcr, TesseractJpn, MlKit)
}
