"""Import the phone runner's JSON (written by OcrEvalTest) into a run file.

Device JSON: {"model": "mlkit", "version": "...", "device": "...", "results": [
   {"type":"line","case":id,"mode":"line","i":0,"pred":"...","ms":12.3},
   {"type":"full","case":id,"lines":[{"text":"...","box":[x0,y0,x1,y1]}],"ms":80.1}, ...]}
"""
from __future__ import annotations

import json
from pathlib import Path

from .cases import load_cases
from .runner import full_records, write_run, hard_chars


def import_phone(result_json: Path) -> Path:
    data = json.loads(result_json.read_text(encoding="utf-8"))
    cases = load_cases()
    by_id = {c.id: c for c in cases}
    records = []
    for r in data["results"]:
        c = by_id.get(r["case"])
        if c is None:
            continue
        if r["type"] == "line":
            records.append({"type": "line", "case": c.id, "mode": r["mode"], "i": r["i"],
                            "pred": r.get("pred", ""), "ms": r.get("ms", 0.0)})
        elif r["type"] == "full":
            records += full_records(c, r["lines"], r.get("ms", 0.0))
    modes = sorted({x["mode"] for x in records if x["type"] == "line"})
    return write_run(data.get("model", "mlkit"), data.get("version", "mlkit"),
                     {"modes": modes, "device": data.get("device", ""), "cannot_output": []},
                     records, cases)


def stage(dest: Path) -> str:
    """Copy case images flat into dest/images and write dest/manifest.json for OcrEvalTest."""
    import shutil
    cases = load_cases()
    (dest / "images").mkdir(parents=True, exist_ok=True)
    manifest = []
    for c in cases:
        rel = f"images/{c.id}{c.image.suffix}"
        shutil.copyfile(c.image, dest / rel)
        manifest.append({"id": c.id, "image": rel, "full": bool(c.multiline and all(l.box for l in c.lines)),
                         "lines": [{"box": l.box} for l in c.lines]})
    (dest / "manifest.json").write_text(json.dumps({"cases": manifest}), encoding="utf-8")
    return f"staged {len(cases)} cases in {dest}"
