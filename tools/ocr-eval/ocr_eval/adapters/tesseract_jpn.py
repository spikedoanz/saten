"""Tesseract with the jpn traineddata. Line mode (psm 7) and full mode (psm 6, per text line)."""
from __future__ import annotations

import shutil
import subprocess

from PIL import Image

from .base import Adapter, FullLine


class TesseractJpn(Adapter):
    name = "tesseract_jpn"
    modes = ("line", "full")

    def available(self):
        if not shutil.which("tesseract"):
            return "tesseract binary not installed"
        langs = subprocess.run(["tesseract", "--list-langs"], capture_output=True, text=True).stdout
        if "jpn" not in langs.split():
            return "tesseract jpn traineddata not installed"
        try:
            import pytesseract  # noqa: F401
        except ImportError:
            return "pytesseract not installed"
        return None

    def version(self):
        out = subprocess.run(["tesseract", "--version"], capture_output=True, text=True)
        first = (out.stdout or out.stderr).splitlines()[0].strip()
        return first.replace(" ", "-")

    def recognize_line(self, img):
        import pytesseract
        # Pad: tesseract is poor on crops touching the border.
        w, h = img.size
        canvas = Image.new("RGB", (w + 20, h + 20), img.convert("RGB").getpixel((0, 0)))
        canvas.paste(img.convert("RGB"), (10, 10))
        return pytesseract.image_to_string(canvas, lang="jpn", config="--psm 7").strip()

    def detect_full(self, img):
        import pytesseract
        d = pytesseract.image_to_data(img.convert("RGB"), lang="jpn", config="--psm 6",
                                      output_type=pytesseract.Output.DICT)
        lines: dict[tuple, list] = {}
        for i, t in enumerate(d["text"]):
            if not t.strip() or float(d["conf"][i]) < 0:
                continue
            key = (d["block_num"][i], d["par_num"][i], d["line_num"][i])
            lines.setdefault(key, []).append(i)
        out = []
        for idx in lines.values():
            x0 = min(d["left"][i] for i in idx)
            y0 = min(d["top"][i] for i in idx)
            x1 = max(d["left"][i] + d["width"][i] for i in idx)
            y1 = max(d["top"][i] + d["height"][i] for i in idx)
            out.append(FullLine("".join(d["text"][i] for i in idx), [x0, y0, x1, y1]))
        return sorted(out, key=lambda f: f.box[1])
