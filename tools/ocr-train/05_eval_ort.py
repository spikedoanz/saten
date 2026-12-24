#!/usr/bin/env python3
"""Evaluate an ONNX recogniser with the app's exact preprocessing + CTC decoding on an eval dir
(PNGs + labels.tsv from 02_make_eval.py). Prints the graph contract, CER and new-kanji recall.
usage: python 05_eval_ort.py MODEL.onnx DICT.txt EVAL_DIR [--show 躾,凧]  [--dump hyps.tsv]"""
import argparse, os, sys, collections
import numpy as np, onnxruntime as ort
from PIL import Image
import ocrlib

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("model"); ap.add_argument("dict"); ap.add_argument("evaldir")
    ap.add_argument("--show", default="躾"); ap.add_argument("--dump"); ap.add_argument("--new-from", type=int, default=18709, help="first new class id (to tell new from old chars)")
    ap.add_argument("--providers", default="CPUExecutionProvider")
    a = ap.parse_args()
    vocab = ocrlib.load_vocab(a.dict)
    s = ort.InferenceSession(a.model, providers=a.providers.split(","))
    i, o = s.get_inputs()[0], s.get_outputs()[0]
    print("contract: input", i.name, i.type, i.shape, "| output", o.name, o.type, o.shape, "| dict classes", len(vocab))
    rows = [l.rstrip("\n").split("\t") for l in open(os.path.join(a.evaldir, "labels.tsv"), encoding="utf-8")]
    hyps = {}
    for name, kind, k, text in rows:
        x = ocrlib.preprocess(Image.open(os.path.join(a.evaldir, name + ".png")))[None]
        p = s.run(None, {"x": x})[0][0]
        hyps[name] = ocrlib.ctc_decode(p, vocab)
    old = set(vocab[1:18709])
    res = {}
    for kind in ("general", "rare", "new"):
        if not any(kd == kind for _, kd, _, _ in rows): continue
        sel = [(n, t) for n, kd, k, t in rows if kd == kind]
        res[kind] = ocrlib.cer([t for _, t in sel], [hyps[n] for n, _ in sel])
        print(f"{kind:8s} n={len(sel):4d} CER={res[kind]*100:6.2f}%  exact={sum(hyps[n]==t for n,t in sel)/len(sel)*100:5.1f}%")
    # new-kanji recall: the target kanji appears in the hypothesis
    per = collections.defaultdict(lambda: [0, 0])
    for name, kd, k, text in rows:
        if kd == "new":
            per[k][1] += 1; per[k][0] += k in hyps[name]
    hit = sum(v[0] for v in per.values()); tot = sum(v[1] for v in per.values())
    print(f"new-kanji recall (target kanji present in output): {hit}/{tot} = {hit/tot*100:.1f}%;  kanji with >=1 hit: {sum(v[0]>0 for v in per.values())}/{len(per)}")
    for ch in a.show:
        for name, kd, k, text in rows:
            if kd == "new" and k == ch:
                print(f"  [{ch}] ref={text!r}\n       hyp={hyps[name]!r}"); break
    if a.dump:
        open(a.dump, "w", encoding="utf-8").write("\n".join(f"{n}\t{hyps[n]}" for n, *_ in rows))

if __name__ == "__main__":
    main()
