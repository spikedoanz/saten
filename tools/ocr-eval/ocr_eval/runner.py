"""Run adapters over the cases and write runs/<UTC>__<model>__<version>.jsonl."""
from __future__ import annotations

import json
import platform
import re
import time
from datetime import datetime, timezone
from pathlib import Path

from PIL import Image

from . import paths
from .adapters import REGISTRY
from .cases import Case, case_set_hash


def pad_crop(img: Image.Image, box: list[int]) -> Image.Image:
    """Same geometry as the app's LineCrop: 10% of box height (min 1px), clamped to the image."""
    x0, y0, x1, y1 = box
    pad = max(1, round((y1 - y0) * 0.1))
    w, h = img.size
    l = min(max(x0 - pad, 0), w - 1)
    t = min(max(y0 - pad, 0), h - 1)
    r = min(max(x1 + pad, l + 1), w)
    b = min(max(y1 + pad, t + 1), h)
    return img.crop((l, t, r, b))


def assign_full(case: Case, pred_lines: list[dict]) -> list[str]:
    """Hand each predicted line to the truth line its box overlaps most; join per truth line."""
    buckets: list[list[dict]] = [[] for _ in case.lines]
    for p in pred_lines:
        px0, py0, px1, py1 = p["box"]
        best, best_area = None, 0
        for i, ln in enumerate(case.lines):
            if not ln.box:
                continue
            x0, y0, x1, y1 = ln.box
            area = max(0, min(px1, x1) - max(px0, x0)) * max(0, min(py1, y1) - max(py0, y0))
            if area > best_area:
                best, best_area = i, area
        if best is not None:
            buckets[best].append(p)
    return ["".join(p["text"] for p in sorted(b, key=lambda p: p["box"][0])) for b in buckets]


def full_records(case: Case, pred_lines: list[dict], ms: float) -> list[dict]:
    preds = assign_full(case, pred_lines)
    recs = [{"type": "line", "case": case.id, "mode": "full", "i": i, "pred": preds[i],
             "ms": ms / max(len(case.lines), 1)} for i in range(len(case.lines))]
    recs.append({"type": "full_case", "case": case.id, "pred_lines": len(pred_lines), "ms": ms})
    return recs


def write_run(model: str, version: str, header_extra: dict, records: list[dict], cases: list[Case]) -> Path:
    now = datetime.now(timezone.utc)
    safe = re.sub(r"[^A-Za-z0-9._+-]+", "-", version)
    path = paths.RUNS / f"{now.strftime('%Y%m%dT%H%M%SZ')}__{model}__{safe}.jsonl"
    paths.RUNS.mkdir(exist_ok=True)
    header = {"type": "header", "model": model, "version": version,
              "started_utc": now.isoformat(timespec="seconds"), "app_commit": paths.app_commit(),
              "case_set_hash": case_set_hash(cases), "n_cases": len(cases),
              "host": platform.node() or "host", **header_extra}
    with path.open("w", encoding="utf-8") as f:
        f.write(json.dumps(header, ensure_ascii=False) + "\n")
        for r in records:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    return path


def hard_chars(cases: list[Case]) -> list[str]:
    return sorted({ch for c in cases for ln in c.lines for ch in ln.hard})


def run_model(name: str, cases: list[Case], modes: set[str]) -> Path | None:
    cls = REGISTRY[name]
    ad = cls()
    why = ad.available()
    if why:
        print(f"[skip] {name}: {why}")
        return None
    print(f"[{name}] loading…")
    ad.load()
    version = ad.version()
    records: list[dict] = []
    do_line = "line" in modes and "line" in ad.modes
    do_full = "full" in modes and "full" in ad.modes
    # warm-up so first-call setup is not billed to the first case
    first = next((c for c in cases if c.lines and c.lines[0].box), None)
    if first and do_line:
        ad.recognize_line(pad_crop(Image.open(first.image).convert("RGB"), first.lines[0].box))
    for n, c in enumerate(cases, 1):
        img = Image.open(c.image).convert("RGB")
        if do_line:
            for i, ln in enumerate(c.lines):
                crop = pad_crop(img, ln.box) if ln.box else img
                t0 = time.perf_counter()
                try:
                    pred = ad.recognize_line(crop)
                except Exception as e:  # keep the run going, record the failure
                    pred = ""
                    print(f"  ! {c.id}[{i}]: {e}")
                records.append({"type": "line", "case": c.id, "mode": "line", "i": i, "pred": pred,
                                "ms": round((time.perf_counter() - t0) * 1000, 2)})
        if do_full and c.multiline and all(ln.box for ln in c.lines):
            t0 = time.perf_counter()
            try:
                found = ad.detect_full(img)
            except Exception as e:
                found = []
                print(f"  ! {c.id} full: {e}")
            ms = round((time.perf_counter() - t0) * 1000, 2)
            records += full_records(c, [{"text": f.text, "box": f.box} for f in found], ms)
        if n % 50 == 0:
            print(f"  {n}/{len(cases)}")
    cannot = [ch for ch in hard_chars(cases) if ad.can_output(ch) is False]
    path = write_run(name, version, {"modes": sorted(m for m in ("line", "full") if (m == "line" and do_line) or (m == "full" and do_full)),
                                     "cannot_output": cannot}, records, cases)
    print(f"[{name}] wrote {path.relative_to(paths.HERE)}")
    return path
