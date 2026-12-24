"""Where things live. Everything resolves relative to tools/ocr-eval; heavy assets by env override."""
from __future__ import annotations

import os
import subprocess
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent  # tools/ocr-eval
REPO = HERE.parent.parent
CASES = HERE / "cases"
RUNS = HERE / "runs"

# The primary Gaten checkout holds the gitignored / large inputs.
MAIN_CHECKOUT = Path(os.environ.get("GATEN_MAIN", "/home/Qui/Projects/gaten"))

BASELINE_DICT_LEN = 18708
V1_DICT_LEN = 18957


def _first_existing(*cands: Path) -> Path | None:
    for c in cands:
        if c and c.exists():
            return c
    return None


def _dict_len(path: Path) -> int:
    lines = path.read_text(encoding="utf-8").split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    return len(lines)


def _has_ppocr(d: Path) -> bool:
    return (d / "rec.onnx").is_file() and (d / "dict.txt").is_file()


def ppocr_dir() -> Path | None:
    """Directory holding stock baseline rec.onnx + dict.txt (override with OCR_EVAL_PPOCR_DIR)."""
    env = os.environ.get("OCR_EVAL_PPOCR_DIR")
    if env:
        d = Path(env)
        return d if _has_ppocr(d) else None
    rel = Path("ppocr/src/main/assets/pp-ocr/medium")
    for d in (REPO / rel, MAIN_CHECKOUT / rel):
        if _has_ppocr(d) and _dict_len(d / "dict.txt") == BASELINE_DICT_LEN:
            return d
    return None


def ppocr_v1_dir() -> Path | None:
    """Directory holding ja-v1 rec.onnx + dict.txt (override with OCR_EVAL_PPOCR_V1_DIR)."""
    env = os.environ.get("OCR_EVAL_PPOCR_V1_DIR")
    if env:
        d = Path(env)
        return d if _has_ppocr(d) else None
    rel = Path("ppocr/src/main/assets/pp-ocr/medium")
    for d in (Path.home() / "gaten-ocr-train/release-v1", REPO / rel, MAIN_CHECKOUT / rel):
        if _has_ppocr(d) and _dict_len(d / "dict.txt") == V1_DICT_LEN:
            return d
    return None


def dict_txt() -> Path | None:
    """dict.txt is small and committed, so the worktree copy is enough for the generator."""
    d = ppocr_dir()
    if d:
        return d / "dict.txt"
    rel = Path("ppocr/src/main/assets/pp-ocr/medium/dict.txt")
    return _first_existing(MAIN_CHECKOUT / rel, REPO / rel)


def db(name: str) -> Path | None:
    rel = Path("app/src/main/assets/db") / name
    return _first_existing(REPO / rel, MAIN_CHECKOUT / rel)


def app_commit() -> str:
    try:
        sha = subprocess.run(["git", "-C", str(REPO), "rev-parse", "--short=10", "HEAD"],
                             capture_output=True, text=True, check=True).stdout.strip()
        dirty = subprocess.run(["git", "-C", str(REPO), "status", "--porcelain", "--", "app", "ppocr"],
                               capture_output=True, text=True).stdout.strip()
        return sha + ("+dirty" if dirty else "")
    except Exception:
        return "unknown"
