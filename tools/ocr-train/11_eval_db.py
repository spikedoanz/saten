#!/usr/bin/env python3
"""Run an ONNX recogniser over the Gaten eval-database cases (tools/ocr-eval/cases, READ-ONLY, line mode like the ppocr_v6_medium
adapter: ground-truth box padded 10 %, quarter-turn if taller than wide, app preprocessing, greedy CTC) and score with that
package's own scorer (imported, nothing written there). Also reads the 4 real comment lines of the supplied screenshot.
usage: PYTHONDONTWRITEBYTECODE=1 python 11_eval_db.py MODEL.onnx DICT.txt OUT.json [--cases DIR] [--ocr-eval-tools DIR]"""
import argparse, json, math, os, sys, time
import numpy as np
from PIL import Image
import ocrlib

ap = argparse.ArgumentParser(); ap.add_argument("model"); ap.add_argument("dict"); ap.add_argument("out")
ap.add_argument("--tools", default=os.environ.get("EVALDB", os.path.abspath(os.path.join(os.path.dirname(__file__), "../ocr-eval"))))
ap.add_argument("--screenshot", default=os.environ.get("REAL_SCREENSHOT", ""))
a = ap.parse_args()
sys.dont_write_bytecode = True
sys.path.insert(0, a.tools)
from ocr_eval.cases import load_cases
from ocr_eval.score import score_line, summarize, by_tag
import onnxruntime as ort
so = ort.SessionOptions(); so.log_severity_level = 3
sess = ort.InferenceSession(a.model, so, providers=["CPUExecutionProvider"]); vocab = ocrlib.load_vocab(a.dict)

def pad_crop(img, box):
    x0, y0, x1, y1 = box; pad = max(1, round((y1 - y0) * 0.1)); w, h = img.size
    l = min(max(x0 - pad, 0), w - 1); t = min(max(y0 - pad, 0), h - 1); r = min(max(x1 + pad, l + 1), w); b = min(max(y1 + pad, t + 1), h)
    return img.crop((l, t, r, b))

def read(img):
    img = img.convert("RGB"); w, h = img.size
    if h > w: img = img.transpose(Image.Transpose.ROTATE_90)
    return ocrlib.ctc_decode(sess.run(None, {"x": ocrlib.preprocess(img)[None]})[0][0], vocab)

cases = load_cases(__import__("pathlib").Path(a.tools) / "cases"); rows = []
read(Image.new("RGB", (320, 48)))
for c in cases:
    img = Image.open(c.image).convert("RGB")
    for i, ln in enumerate(c.lines):
        crop = pad_crop(img, ln.box) if ln.box else img
        t0 = time.perf_counter(); pred = read(crop); ms = (time.perf_counter() - t0) * 1000
        rows.append(score_line(c, i, "line", pred, ms))
res = dict(all=summarize(rows), by_tag=by_tag(rows))
res["wrong"] = [dict(case=r["case"], truth=r["truth"], pred=r["pred"], hard=[h for h in r["hard"] if not h["hit"]]) for r in rows if not r["exact"]]
# the supplied screenshot, case.json boxes
real = next(c for c in cases if c.id == "real-youtube-dark-001")
img = Image.open(a.screenshot if a.screenshot else real.image).convert("RGB")
res["real_screenshot_size_matches_case"] = img.size == Image.open(real.image).size
res["real_lines"] = [dict(truth=ln.text, pred=read(pad_crop(img, ln.box)), exact=read(pad_crop(img, ln.box)) == ln.text) for ln in real.lines]
json.dump(res, open(a.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
s = res["all"]; print("DB lines", s["n"], "micro CER %.2f%%" % (s["micro_cer"] * 100), "mean CER %.2f%%" % (s["cer"] * 100), "exact %.1f%%" % (s["exact"] * 100), "hard hit", s["hard_hit"], "target hit", s["target_hit"])
for r in res["real_lines"]: print(" real:", r["exact"], r["truth"], "->", r["pred"])
