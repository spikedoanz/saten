"""CLI: python -m ocr_eval {run,phone,report,generate,list}"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

from . import paths
from .adapters import REGISTRY
from .cases import case_set_hash, load_cases


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(prog="python -m ocr_eval")
    sub = ap.add_subparsers(dest="cmd", required=True)

    r = sub.add_parser("run", help="run host models over the cases")
    r.add_argument("--models", default="ppocr_v6_medium,manga_ocr,tesseract_jpn",
                   help=f"comma list from: {', '.join(REGISTRY)}")
    r.add_argument("--cases", type=Path, default=None, help="cases directory (default tools/ocr-eval/cases)")
    r.add_argument("--tags", default="", help="only cases with any of these tags (comma list)")
    r.add_argument("--modes", default="line,full", help="line,full")
    r.add_argument("--limit", type=int, default=0, help="only the first N cases (smoke test)")

    p = sub.add_parser("phone", help="import the phone runner's results JSON as a run")
    p.add_argument("result", type=Path)

    rp = sub.add_parser("report", help="scoreboard (Markdown to stdout, HTML outside the repo)")
    rp.add_argument("--html", type=Path, default=None)
    rp.add_argument("--runs", type=Path, default=None)

    st = sub.add_parser("stage", help="write the manifest + image copies the phone runner reads")
    st.add_argument("dir", type=Path)

    sub.add_parser("list", help="list cases and the case-set hash")
    args = ap.parse_args(argv)

    if args.cmd == "run":
        from .runner import run_model
        cases = load_cases(args.cases, set(filter(None, args.tags.split(","))) or None)
        if args.limit:
            cases = cases[:args.limit]
        modes = set(args.modes.split(","))
        for name in filter(None, args.models.split(",")):
            if name not in REGISTRY:
                print(f"unknown model {name}; known: {', '.join(REGISTRY)}", file=sys.stderr)
                return 2
            run_model(name, cases, modes)
    elif args.cmd == "phone":
        from .phone import import_phone
        print(import_phone(args.result))
    elif args.cmd == "report":
        from .report import main as report_main
        report_main(args.html, args.runs)
    elif args.cmd == "stage":
        from .phone import stage
        print(stage(args.dir))
    elif args.cmd == "list":
        cases = load_cases()
        print(f"{len(cases)} cases, {sum(len(c.lines) for c in cases)} lines, hash {case_set_hash(cases)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
