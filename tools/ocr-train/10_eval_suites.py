#!/usr/bin/env python3
"""Evaluate an ONNX recogniser on the frozen suites with the app's exact preprocessing + greedy CTC (ocrlib).
usage: python 10_eval_suites.py MODEL.onnx DICT.txt SUITES_DIR OUT.json [--procs 24] [--hyps hyps.jsonl]"""
import argparse, collections, json, os, sys
from multiprocessing import Pool
import numpy as np
from PIL import Image
import ocrlib

def align(truth, pred):
    n, m = len(truth), len(pred)
    d = [[0] * (m + 1) for _ in range(n + 1)]
    for i in range(n + 1): d[i][0] = i
    for j in range(m + 1): d[0][j] = j
    for i in range(1, n + 1):
        for j in range(1, m + 1):
            d[i][j] = min(d[i-1][j] + 1, d[i][j-1] + 1, d[i-1][j-1] + (truth[i-1] != pred[j-1]))
    got = [("", False)] * n; i, j = n, m
    while i > 0 or j > 0:
        if i > 0 and j > 0:
            same = truth[i-1] == pred[j-1]
            if d[i][j] == d[i-1][j-1] + (0 if same else 1):
                got[i-1] = (pred[j-1], same); i, j = i-1, j-1; continue
        if i > 0 and d[i][j] == d[i-1][j] + 1:
            got[i-1] = ("", False); i -= 1; continue
        j -= 1
    return d[n][m], got

_S = {}
def _init(model, dct):
    import onnxruntime as ort
    so = ort.SessionOptions(); so.intra_op_num_threads = 1; so.inter_op_num_threads = 1; so.log_severity_level = 3
    _S["s"] = ort.InferenceSession(model, so, providers=["CPUExecutionProvider"]); _S["v"] = ocrlib.load_vocab(dct)
def _run(path):
    x = ocrlib.preprocess(Image.open(path))[None]
    return ocrlib.ctc_decode(_S["s"].run(None, {"x": x})[0][0], _S["v"])

def main():
    ap = argparse.ArgumentParser(); ap.add_argument("model"); ap.add_argument("dict"); ap.add_argument("suites"); ap.add_argument("out")
    ap.add_argument("--procs", type=int, default=24); ap.add_argument("--hyps")
    a = ap.parse_args()
    rows = [json.loads(l) for l in open(a.suites + "/manifest.jsonl", encoding="utf-8")]
    with Pool(a.procs, _init, (a.model, a.dict)) as p:
        hyps = p.map(_run, [f"{a.suites}/{r['suite']}/{r['id']}.png" for r in rows], chunksize=16)
    for r, h in zip(rows, hyps): r["hyp"] = h
    if a.hyps:
        with open(a.hyps, "w", encoding="utf-8") as f:
            for r in rows: f.write(json.dumps(r, ensure_ascii=False) + "\n")
    res = {}
    by = collections.defaultdict(list)
    for r in rows: by[r["suite"]].append(r)
    def cer(rs): return sum(ocrlib.edit_distance(r["text"], r["hyp"]) for r in rs) / max(1, sum(len(r["text"]) for r in rs))
    def target_hit(rs, key):
        hit = pres = 0
        for r in rs:
            t = r[key]; k = r["text"].index(t) if t in r["text"] else -1
            if k < 0: continue
            _, got = align(r["text"], r["hyp"]); hit += got[k][1]; pres += t in r["hyp"]
        return hit, pres, len(rs)
    for s, rs in by.items():
        d = dict(n=len(rs), cer=cer(rs), exact=sum(r["text"] == r["hyp"] for r in rs) / len(rs))
        if s in ("a_new", "a_fallback", "e_phone_new"):
            h, pr, n = target_hit(rs, "kanji"); d.update(recall=h / n, recall_present=pr / n)
            per = collections.defaultdict(lambda: [0, 0])
            for r in rs:
                _, got = align(r["text"], r["hyp"]); k = r["text"].index(r["kanji"]); per[r["kanji"]][1] += 1; per[r["kanji"]][0] += got[k][1]
            d["kanji_with_zero_hits"] = sorted(k for k, v in per.items() if v[0] == 0)
            d["per_kanji_recall"] = {k: v[0] / v[1] for k, v in sorted(per.items())}
        if s == "d_pairs":
            for role in ("old", "new"):
                sub = [r for r in rs if r["role"] == role]
                if sub:
                    h, pr, n = target_hit(sub, "target"); d[f"acc_{role}"] = h / n; d[f"n_{role}"] = n
            h, pr, n = target_hit(rs, "target"); d["acc_all"] = h / n
        if s.startswith("e_phone"):
            d["by_cond"] = {c: cer([r for r in rs if r["cond"] == c]) for c in vlib_conds}
            if s == "e_phone_new":
                d["recall_by_cond"] = {c: target_hit([r for r in rs if r["cond"] == c], "kanji")[0] / max(1, len([r for r in rs if r["cond"] == c])) for c in vlib_conds}
        res[s] = d
    json.dump(res, open(a.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    for s, d in sorted(res.items()):
        print(s, {k: (round(v * 100, 2) if isinstance(v, float) else v) for k, v in d.items() if not isinstance(v, (dict, list))})

vlib_conds = ["dim", "small", "jpeg", "lowres", "combo"]
if __name__ == "__main__":
    main()
