"""ML Kit runs on the phone (instrumented test), not on the host.

This class exists so `mlkit` is a known model name: its run files are produced by
`python -m ocr_eval phone` which imports the device's JSON results (see phone.py). The host
runner skips it with a pointer to that command.
"""
from __future__ import annotations

from .base import Adapter


class MlKit(Adapter):
    name = "mlkit"
    modes = ("line", "full")

    def available(self):
        return "runs on the phone: use `python -m ocr_eval phone` (or tools/ocr-eval/phone_run.sh)"

    def version(self):
        return "mlkit-text-recognition-japanese"
