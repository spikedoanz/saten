"""Scoreboard: Markdown to stdout, HTML to a file outside the repo (default ~/.cache/ocr-eval)."""
from __future__ import annotations

import html
import json
from collections import Counter, defaultdict
from pathlib import Path

from . import paths
from .cases import case_set_hash, load_cases
from .score import by_tag, rows_from_records, summarize

DEFAULT_HTML = Path.home() / ".cache" / "ocr-eval" / "report.html"


def load_runs(runs_dir: Path | None = None) -> list[dict]:
    out = []
    for p in sorted((runs_dir or paths.RUNS).glob("*.jsonl")):
        lines = [json.loads(x) for x in p.read_text(encoding="utf-8").splitlines() if x.strip()]
        if not lines or lines[0].get("type") != "header":
            continue
        out.append({"file": p.name, "header": lines[0], "records": lines[1:]})
    return out


def pct(x):
    return f"{x * 100:.1f}%"


def frac(t):
    return f"{t[0]}/{t[1]} ({pct(t[0] / t[1])})" if t[1] else "–"


def table(head, rows):
    return {"head": head, "rows": rows}


def md_table(t):
    out = ["| " + " | ".join(t["head"]) + " |", "|" + "|".join(["---"] * len(t["head"])) + "|"]
    for r in t["rows"]:
        out.append("| " + " | ".join(str(c).replace("|", "\\|").replace("\n", " ") for c in r) + " |")
    return "\n".join(out)


def html_table(t):
    h = "".join(f"<th>{html.escape(c)}</th>" for c in t["head"])
    b = "".join("<tr>" + "".join(f"<td>{html.escape(str(c))}</td>" for c in r) + "</tr>" for r in t["rows"])
    return f"<table><thead><tr>{h}</tr></thead><tbody>{b}</tbody></table>"


def build(runs_dir: Path | None = None, max_diff: int | None = 60):
    cases = load_cases()
    by_id = {c.id: c for c in cases}
    current = case_set_hash(cases)
    runs = load_runs(runs_dir)
    # Latest run per model@version.
    latest: dict[str, dict] = {}
    for r in runs:
        h = r["header"]
        latest[f"{h['model']}@{h['version']}"] = r
    sections: list[tuple[str, object]] = []  # (title, table | paragraph str)

    # --- runs included
    rt = []
    series: dict[tuple, dict] = {}  # (label) -> {"line": (rows, fulls), "full": ...}
    for key, r in sorted(latest.items()):
        h = r["header"]
        rows, fulls = rows_from_records(r["records"], by_id)
        for mode in ("line", "full"):
            mr = [x for x in rows if x["mode"] == mode]
            if mr:
                label = h["model"] if mode == "line" else f"{h['model']} (full image)"
                series[label] = {"rows": mr, "fulls": fulls if mode == "full" else [], "header": h}
        stale = "" if h["case_set_hash"] == current else " (case set changed since)"
        rt.append([h["model"], h["version"], r["file"].split("__")[0], h["app_commit"],
                   h["case_set_hash"] + stale, len(rows)])
    sections.append(("Runs included (latest per model)",
                     table(["model", "version", "run (UTC)", "app commit", "case-set hash", "scored lines"], rt)))
    sections.append(("History", table(["run file", "model", "version", "records", "line-mode CER"], [
        [r["file"], r["header"]["model"], r["header"]["version"], len(r["records"]),
         (lambda s: pct(s["cer"]) if s.get("n") else "–")(summarize(
             [x for x in rows_from_records(r["records"], by_id)[0] if x["mode"] == "line"]))]
        for r in runs])))

    # --- overall
    ot = []
    for label, s in series.items():
        m = summarize(s["rows"], s["fulls"])
        ot.append([label, m["n"], pct(m["cer"]), pct(m["micro_cer"]), pct(m["exact"]),
                   frac(m["hard_hit"]), frac(m["target_hit"]),
                   frac(m["lines_detected"]) if "lines_detected" in m else "n/a", f"{m['ms']:.1f}"])
    sections.append(("Overall", table(
        ["model", "lines", "mean CER ↓", "micro CER ↓", "exact line ↑", "rare-kanji hit ↑", "target word ↑",
         "lines detected", "ms/line"], ot)))

    # --- per tag
    labels = list(series)
    tag_stats = {l: by_tag(series[l]["rows"], series[l]["fulls"]) for l in labels}
    tags = sorted({t for l in labels for t in tag_stats[l]})
    tt = []
    for t in tags:
        row = [t]
        for l in labels:
            m = tag_stats[l].get(t)
            if not m:
                row.append("–")
                continue
            hh = f", hard {m['hard_hit'][0]}/{m['hard_hit'][1]}" if m["hard_hit"][1] else ""
            row.append(f"CER {pct(m['cer'])}, exact {pct(m['exact'])}{hh} (n={m['n']})")
        tt.append(row)
    sections.append(("Per tag (mean CER, exact-line rate, rare-kanji hits)", table(["tag"] + labels, tt)))

    # --- hard chars
    per: dict[str, dict[str, list]] = defaultdict(lambda: defaultdict(lambda: [0, 0]))
    mis: dict[tuple, Counter] = defaultdict(Counter)
    for l in labels:
        for r in series[l]["rows"]:
            for h in r["hard"]:
                per[h["ch"]][l][1] += 1
                per[h["ch"]][l][0] += h["hit"]
                if not h["hit"]:
                    mis[(h["ch"], l)][h["got"] or "∅"] += 1
    cannot = {l: set(series[l]["header"].get("cannot_output", [])) for l in labels}
    worst = sorted(per, key=lambda ch: (-sum(v[1] - v[0] for v in per[ch].values()), ch))
    ht = []
    for ch in worst:
        misses = sum(v[1] - v[0] for v in per[ch].values())
        if misses == 0 and ch != "躾":
            continue
        row = [ch]
        for l in labels:
            v = per[ch].get(l)
            if not v:
                row.append("–")
                continue
            note = " — cannot output (not in vocab)" if ch in cannot[l] else ""
            reads = ", ".join(f"{g}×{n}" for g, n in mis[(ch, l)].most_common(3))
            row.append(f"{v[0]}/{v[1]}" + (f" reads {reads}" if reads else "") + note)
        ht.append(row)
    sections.append(("Hard characters that any model missed (躾 always shown)", table(["char"] + labels, ht[:60])))
    cot = [[l, " ".join(sorted(cannot[l])) or "none", len(cannot[l])] for l in labels]
    sections.append(("Hard characters a model cannot output at all (structural: not in its vocabulary)",
                     table(["model", "characters", "count"], cot)))

    # --- diff table (line mode, plus full as its own column)
    cells: dict[tuple, dict] = defaultdict(dict)
    truth = {}
    for l in labels:
        for r in series[l]["rows"]:
            k = (r["case"], r["i"])
            truth[k] = r["truth"]
            cells[k][l] = r
    bad = [(k, v) for k, v in cells.items() if any(not r["exact"] for r in v.values())]
    bad.sort(key=lambda kv: ("real" not in next(iter(kv[1].values()))["tags"],
                             -max(r["cer"] for r in kv[1].values()), kv[0]))
    dt = []
    for (cid, i), v in (bad if max_diff is None else bad[:max_diff]):
        dt.append([f"{cid}#{i}", truth[(cid, i)]] +
                  [("✓" if v[l]["exact"] else v[l]["pred"] or "∅") if l in v else "–" for l in labels])
    note = f"{len(bad)} lines where any model was wrong" + ("" if max_diff is None or len(bad) <= max_diff
                                                          else f"; showing real cases first, then the worst {max_diff} (HTML has all)")
    sections.append((f"Per-line diff — {note}", table(["case#line", "truth"] + labels, dt)))
    return sections


def to_markdown(sections) -> str:
    out = ["# OCR scoreboard", ""]
    for title, body in sections:
        out += [f"## {title}", "", md_table(body) if isinstance(body, dict) else str(body), ""]
    return "\n".join(out)


def to_html(sections) -> str:
    css = ("body{font:14px system-ui;margin:2rem;max-width:1400px}table{border-collapse:collapse;margin:1rem 0}"
           "td,th{border:1px solid #8886;padding:4px 8px;vertical-align:top}th{background:#8882}")
    body = "".join(f"<h2>{html.escape(t)}</h2>" + (html_table(b) if isinstance(b, dict) else f"<p>{html.escape(str(b))}</p>")
                   for t, b in sections)
    return f"<!doctype html><meta charset=utf-8><title>OCR scoreboard</title><style>{css}</style><h1>OCR scoreboard</h1>{body}"


def main(html_path: Path | None = None, runs_dir: Path | None = None):
    md = to_markdown(build(runs_dir))
    print(md)
    out = html_path or DEFAULT_HTML
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(to_html(build(runs_dir, max_diff=None)), encoding="utf-8")
    print(f"\n(HTML report: {out})")
