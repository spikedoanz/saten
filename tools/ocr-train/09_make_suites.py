#!/usr/bin/env python3
"""Freeze the v1 evaluation suites (never trained on). Every test line is rendered ONLY in held-out font families
(vlib.HELD_OUT), from held-out Aozora works (+ held-out JMdict words where a kanji has >=4 words), fixed seed.
Suites: a_new (new kanji), a_fallback (new kanji no held-out font covers; rendered in Noto Sans, a train font -> reported apart),
b_general, c_rare (random OLD dictionary symbols), d_pairs (confusable pairs), e_phone_new / e_phone_gen (phone-screen conditions), f_modern (punctuation / ellipsis / full-width Latin; added after run 1).
usage: python 09_make_suites.py DICT_EXT.txt MISSING.json NEIGHBORS.json JMDICT.sqlite OUT_DIR [seed=20261203]"""
import json, os, random, sys
import vlib, ocrlib

dict_ext, missing, neigh, jm, out = sys.argv[1:6]; seed = int(sys.argv[6]) if len(sys.argv) > 6 else 20261203
vocab = ocrlib.load_vocab(dict_ext)
new = [x["ch"] for x in json.load(open(missing, encoding="utf-8")) if 0x3400 <= ord(x["ch"]) <= 0x9FFF]
nb = json.load(open(neigh, encoding="utf-8"))
T = vlib.Text(vocab, new, nb, jm)
tab = vlib.build_font_table(); train_f, test_f = vlib.split_fonts(tab)
noto = next(f for f in train_f if f["family"] == "NotoSansCJKjp" and f["weight"] == "Regular")
print("test lines", len(T.test), "test lines with a new kanji", len(T.new_sent_test), "kanji with held-out words", len(T.has_word_holdout))
rows = []; os.makedirs(out, exist_ok=True)

def add(suite, text, fonts, rng, cond, **meta):
    need = {ord(c) for c in text if c != " "}
    ok = [f for f in fonts if need <= f["cps"]]
    if not ok: return False
    f = ok[len(rows) % len(ok)] if len(ok) > 1 and rng.random() < 0.5 else rng.choice(ok)
    img = vlib.render_line(text, f, random.Random(rng.randint(0, 2**31)), cond)
    name = f"{suite}_{len([r for r in rows if r['suite'] == suite]):05d}"
    os.makedirs(f"{out}/{suite}", exist_ok=True)
    img.save(f"{out}/{suite}/{name}.png")
    rows.append(dict(id=name, suite=suite, text=text, font=f"{f['family']}-{f['weight']}", cond=cond, **meta))
    return True

rng = random.Random(seed)
# (a) new kanji: 4 lines each (2 word-in-context with held-out words where possible, 2 random-context inserts)
for k in new:
    fs = [f for f in test_f if ord(k) in f["cps"]]
    suite, fonts = ("a_new", fs) if fs else ("a_fallback", [noto])
    for j in range(4):
        text = T.word_line(rng, k, "test") if j < 2 else T.insert_line(rng, k, "test")
        add(suite, text, fonts, rng, "screen", kanji=k, kind="word" if j < 2 else "insert", held_out_word=k in T.has_word_holdout)
# (b) general
n = 0
while n < 2500:
    n += add("b_general", T.window(rng, T.test, 5, 26), test_f, rng, "screen")
# (c) rare: random OLD symbols (CJK) drawn from what the chosen held-out font covers
n = 0
while n < 1000:
    f = rng.choice(test_f); pool = [c for c in T.old_pool if ord(c) in f["cps"] and ord(c) > 0x2e80]
    text = "".join(rng.choice(pool) for _ in range(rng.randint(6, 12)))
    img = vlib.render_line(text, f, random.Random(rng.randint(0, 2**31)), "screen")
    name = f"c_rare_{n:05d}"; os.makedirs(f"{out}/c_rare", exist_ok=True); img.save(f"{out}/c_rare/{name}.png")
    rows.append(dict(id=name, suite="c_rare", text=text, font=f"{f['family']}-{f['weight']}", cond="screen")); n += 1
# (d) confusable pairs: new<->old look-alike (top-1 neighbour + manual), plus old<->old classics
pairs = [(k, v[0]) for k, v in nb.items() if v]
pairs += [("簑", "簔"), ("欝", "鬱"), ("鯵", "鰺"), ("迍", "迚")]
pairs += [("未", "末"), ("土", "士"), ("己", "巳"), ("大", "太"), ("日", "曰"), ("干", "千"), ("刀", "刃"), ("白", "臼"), ("休", "体"), ("間", "問"), ("末", "未"), ("玉", "王"), ("矢", "失"), ("戊", "戌"), ("人", "入"), ("貝", "見")]
seen = set(); vs = set(vocab)
for a, b in pairs:
    if (a, b) in seen or (b, a) in seen: continue
    seen.add((a, b))
    for c, other in ((a, b), (b, a)):
        if c not in vs: continue
        role = "new" if c in set(new) else "old"
        fs = [f for f in test_f if ord(c) in f["cps"]]
        for j in range(2):
            text = T.insert_line(rng, c, "test", 3, 14)
            if other in text: continue
            if fs: add("d_pairs", text, fs, rng, "screen", target=c, partner=other, role=role)
# (e) phone-screen conditions
for k_i in range(600):
    k = new[k_i % len(new)]; fs = [f for f in test_f if ord(k) in f["cps"]]
    if not fs: continue
    cond = vlib.PHONE_CONDS[k_i % 5]
    add("e_phone_new", T.word_line(rng, k, "test") if k_i % 2 else T.insert_line(rng, k, "test"), fs, rng, cond, kanji=k)
for i in range(1500):
    add("e_phone_gen", T.window(rng, T.test, 5, 26), test_f, rng, vlib.PHONE_CONDS[i % 5])
# (f) modern/comment-style punctuation, ellipses, full-width Latin (added AFTER run 1, which regressed on the real screenshot's ellipsis; own rng, a-e unchanged)
rng2 = random.Random(seed + 1); n = 0
while n < 800:
    n += add("f_modern", T.modern_line(rng2, "test"), test_f, rng2, ["screen", "dim", "small", "clean"][n % 4])
with open(out + "/manifest.jsonl", "w", encoding="utf-8") as f:
    for r in rows: f.write(json.dumps(r, ensure_ascii=False) + "\n")
import collections
print(dict(collections.Counter(r["suite"] for r in rows)))
print("fonts used:", dict(collections.Counter(r["font"].split("-")[0] for r in rows)))
