"""Case loading. One folder per case: image.(png|jpg) + case.json.

case.json:
  {"id": "...", "tags": [...], "source": "...", "notes": "...",
   "lines": [{"text": "...", "box": [x0,y0,x1,y1],          # box optional, image px
              "hard": ["躾"],                                # optional: hard chars to score
              "targets": [{"start": 6, "end": 11, "surface": "躾けられて", "headword": "躾ける"}]}]}
"""
from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass, field
from pathlib import Path

from . import paths


@dataclass
class Target:
    start: int
    end: int
    surface: str
    headword: str


@dataclass
class Line:
    text: str
    box: list[int] | None = None
    hard: list[str] = field(default_factory=list)
    targets: list[Target] = field(default_factory=list)


@dataclass
class Case:
    id: str
    dir: Path
    image: Path
    tags: list[str]
    lines: list[Line]
    source: str = ""
    notes: str = ""

    @property
    def multiline(self) -> bool:
        return len(self.lines) > 1 or "screenshot" in self.tags


def load_case(d: Path) -> Case:
    meta = json.loads((d / "case.json").read_text(encoding="utf-8"))
    image = next((d / n for n in ("image.png", "image.jpg", "image.jpeg") if (d / n).is_file()), None)
    if image is None:
        raise FileNotFoundError(f"{d}: no image.png/image.jpg")
    lines = []
    for ln in meta["lines"]:
        text = ln["text"]
        targets = [Target(t["start"], t["end"], t.get("surface") or text[t["start"]:t["end"]], t["headword"])
                   for t in ln.get("targets", [])]
        for t in targets:
            if text[t.start:t.end] != t.surface:
                raise ValueError(f"{d.name}: target {t} does not match line text {text!r}")
        lines.append(Line(text, ln.get("box"), ln.get("hard", []), targets))
    return Case(meta.get("id", d.name), d, image, meta.get("tags", []), lines,
                meta.get("source", ""), meta.get("notes", ""))


def load_cases(root: Path | None = None, tags: set[str] | None = None) -> list[Case]:
    root = root or paths.CASES
    out = []
    for d in sorted(p for p in root.iterdir() if (p / "case.json").is_file()):
        c = load_case(d)
        if tags and not tags & set(c.tags):
            continue
        out.append(c)
    return out


def case_set_hash(cases: list[Case]) -> str:
    """Stable hash over every case's metadata and image bytes."""
    h = hashlib.sha256()
    for c in sorted(cases, key=lambda c: c.id):
        h.update(c.id.encode())
        h.update((c.dir / "case.json").read_bytes())
        h.update(c.image.read_bytes())
    return h.hexdigest()[:16]
