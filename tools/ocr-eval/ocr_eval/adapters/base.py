"""Adapter interface. One small file per model; register it in adapters/__init__.py."""
from __future__ import annotations

from dataclasses import dataclass

from PIL import Image


@dataclass
class FullLine:
    text: str
    box: list[int]  # x0,y0,x1,y1 in image px


class Adapter:
    #: registry name, also used in run file names
    name = "base"
    #: modes this adapter supports: "line" (crop -> text) and/or "full" (image -> lines)
    modes: tuple[str, ...] = ("line",)

    def available(self) -> str | None:
        """None when usable, otherwise a human-readable reason it is skipped."""
        return None

    def version(self) -> str:
        return "unknown"

    def load(self) -> None:
        """Load weights. Called once, outside the timed region."""

    def recognize_line(self, img: Image.Image) -> str:
        raise NotImplementedError

    def detect_full(self, img: Image.Image) -> list[FullLine]:
        raise NotImplementedError

    def can_output(self, ch: str) -> bool | None:
        """False when the model structurally cannot emit ch (e.g. not in its vocabulary)."""
        return None
