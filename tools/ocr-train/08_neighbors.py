#!/usr/bin/env python3
"""For each new kanji find the visually nearest OLD dictionary ideographs (glyph-bitmap cosine similarity in Noto Sans + Serif CJK JP).
usage: python 08_neighbors.py DICT_EXT.txt MISSING.json OUT.json [topk=3]"""
import json, sys
import numpy as np, torch
from PIL import Image, ImageDraw
import vlib
dict_ext, missing, out = sys.argv[1:4]; topk = int(sys.argv[4]) if len(sys.argv) > 4 else 3
vocab = [l.rstrip("\n") for l in open(dict_ext, encoding="utf-8")]
new = [x["ch"] for x in json.load(open(missing, encoding="utf-8")) if 0x3400 <= ord(x["ch"]) <= 0x9FFF]
old = [c for c in vocab[:18708] if 0x3400 <= ord(c) <= 0x9FFF or 0xF900 <= ord(c) <= 0xFAFF]
tab = vlib.build_font_table()
faces = [next(f for f in tab if f["family"] == "NotoSansCJKjp" and f["weight"] == "Regular"), next(f for f in tab if f["family"] == "NotoSerifCJKjp" and f["weight"] == "Regular")]
def feats(chars):
    out = np.zeros((len(chars), 2 * 32 * 32), np.float32)
    for fi, f in enumerate(faces):
        ft = vlib.get_font(f["path"], f["idx"], 48)
        for i, c in enumerate(chars):
            if ord(c) not in f["cps"]: continue
            im = Image.new("L", (56, 56), 0); ImageDraw.Draw(im).text((4, 2), c, font=ft, fill=255)
            out[i, fi * 1024:(fi + 1) * 1024] = np.asarray(im.resize((32, 32), Image.BILINEAR), dtype=np.float32).ravel() / 255
    return out
A, B = feats(new), feats(old)
A = torch.tensor(A); B = torch.tensor(B)
A = torch.nn.functional.normalize(A - A.mean(1, keepdim=True), dim=1); B = torch.nn.functional.normalize(B - B.mean(1, keepdim=True), dim=1)
sim = A @ B.T
res = {}
for i, k in enumerate(new):
    v, idx = sim[i].topk(topk + 4)
    res[k] = [old[j] for j in idx.tolist() if old[j] != k][:topk]
MANUAL = {"鯵": "鰺", "欝": "鬱", "迍": "迚", "簑": "簔"}
for k, o in MANUAL.items():
    if k in res and o not in res[k]: res[k] = [o] + res[k][:topk - 1]
json.dump(res, open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=0)
print(len(res), "kanji;", " ".join(f"{k}:{''.join(v)}" for k, v in list(res.items())[:30]))
