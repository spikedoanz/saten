"""Scoring: turn raw run records (truth + prediction per line) into metrics.

Run files hold only raw predictions, so scoring rules can change and old runs re-score.

Per line: CER (edit distance / truth length), exact match, hard-char hits (each tagged hard kanji
read correctly, found through the edit alignment), target checks (the aligned span equals the
expected surface form, so the dictionary would resolve the expected headword), ms.
Per full-image case: lines detected vs expected.
"""
from __future__ import annotations

from collections import defaultdict

from .cases import Case
from .textutil import align, norm


def score_line(case: Case, idx: int, mode: str, pred: str, ms: float) -> dict:
    line = case.lines[idx]
    truth = norm(line.text)
    pred_n = norm(pred)
    edits, got = align(truth, pred_n)
    hard = []
    for pos, ch in enumerate(truth):
        if ch in line.hard:
            hard.append({"ch": ch, "hit": got[pos][1], "got": got[pos][0]})
    targets = []
    for t in line.targets:
        # Offsets index the original text; recompute on the normalised text by prefix length.
        s = len(norm(line.text[:t.start]))
        e = len(norm(line.text[:t.end]))
        hit = all(got[p][1] for p in range(s, e))
        targets.append({"surface": t.surface, "headword": t.headword, "hit": hit,
                        "got": "".join(g for g, _ in got[s:e])})
    return {"case": case.id, "tags": case.tags, "mode": mode, "i": idx, "truth": line.text,
            "pred": pred, "edits": edits, "len": max(len(truth), 1),
            "cer": edits / max(len(truth), 1), "exact": pred_n == truth, "hard": hard,
            "targets": targets, "ms": ms}


def rows_from_records(records: list[dict], cases: dict[str, Case]) -> tuple[list[dict], list[dict]]:
    """Returns (line rows, full-case rows) for records whose case still exists."""
    rows, fulls = [], []
    for r in records:
        c = cases.get(r.get("case"))
        if c is None:
            continue
        if r["type"] == "line" and r["i"] < len(c.lines):
            rows.append(score_line(c, r["i"], r["mode"], r.get("pred") or "", r.get("ms", 0.0)))
        elif r["type"] == "full_case":
            fulls.append({"case": c.id, "tags": c.tags, "truth_lines": len(c.lines),
                          "pred_lines": r["pred_lines"], "ms": r.get("ms", 0.0)})
    return rows, fulls


def summarize(rows: list[dict], fulls: list[dict] | None = None) -> dict:
    n = len(rows)
    if not n:
        return {"n": 0}
    hard = [h for r in rows for h in r["hard"]]
    tgt = [t for r in rows for t in r["targets"]]
    out = {
        "n": n,
        "cer": sum(r["cer"] for r in rows) / n,
        "micro_cer": sum(r["edits"] for r in rows) / sum(r["len"] for r in rows),
        "exact": sum(r["exact"] for r in rows) / n,
        "hard_hit": (sum(h["hit"] for h in hard), len(hard)),
        "target_hit": (sum(t["hit"] for t in tgt), len(tgt)),
        "ms": sum(r["ms"] for r in rows) / n,
    }
    if fulls:
        out["lines_detected"] = (sum(f["pred_lines"] for f in fulls), sum(f["truth_lines"] for f in fulls))
    return out


def by_tag(rows: list[dict], fulls: list[dict] | None = None) -> dict[str, dict]:
    buckets: dict[str, list[dict]] = defaultdict(list)
    fb: dict[str, list[dict]] = defaultdict(list)
    for r in rows:
        for t in r["tags"]:
            buckets[t].append(r)
    for f in fulls or []:
        for t in f["tags"]:
            fb[t].append(f)
    return {t: summarize(v, fb.get(t)) for t, v in sorted(buckets.items())}
