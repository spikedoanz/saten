"""Deterministic synthetic case generator.

    python -m ocr_eval.generate                       # the committed seed set into cases/
    python -m ocr_eval.generate --scale large --out cases_large --seed 7

Sources: Tanaka sentences (examples.sqlite) and JMdict words (jmdict.sqlite) read from the app's
asset databases (read-only). Coverage of the rare-kanji list is guaranteed: every JMdict kanji that
the PP-OCRv6 dict.txt lacks (plus a hand list) gets at least one line, rendered in a font that has
the glyph. Only `syn-*` case folders are (re)written; hand-made and real cases are never touched.
"""
from __future__ import annotations

import argparse
import json
import random
import shutil
import sqlite3
from pathlib import Path

import numpy as np
from fontTools.ttLib import TTCollection, TTFont
from PIL import Image, ImageDraw, ImageFont

from . import paths

EXTRA_HARD = "躾呟凧燵鯵縺鬱薔齟麒顰"
# Japan-made kanji (kokuji) worth tagging when they are in the rare set.
KOKUJI = set("躾凧燵鯵辷椛畑峠榊匂込枠杢麿鰯鱈鮃笹凪凩凬鴫鵺鮑鯱鱚鰰鯒鮗躱枠俣裃糀杣")
NOTO = "/usr/share/fonts/noto-cjk"
HAN = "/usr/share/fonts/adobe-source-han-serif"
FONTS = [  # (id, tag, path, ttc index)
    ("notosans-regular", "sans", f"{NOTO}/NotoSansCJK-Regular.ttc", 0),
    ("notosans-light", "sans", f"{NOTO}/NotoSansCJK-Light.ttc", 0),
    ("notosans-medium", "sans", f"{NOTO}/NotoSansCJK-Medium.ttc", 0),
    ("notosans-bold", "sans", f"{NOTO}/NotoSansCJK-Bold.ttc", 0),
    ("notoserif-regular", "serif", f"{NOTO}/NotoSerifCJK-Regular.ttc", 0),
    ("sourcehanserif-regular", "serif", f"{HAN}/SourceHanSerifJP-Regular.otf", None),
]
DARK = [("#000000", ["#ffffff", "#e8eaed", "#aaaaaa", "#8a8a8a", "#6e6e6e"]),
        ("#0f0f0f", ["#f1f1f1", "#b0b0b0", "#909090"]),
        ("#1e1e1e", ["#e0e0e0", "#9aa0a6", "#7c7c7c"]),
        ("#121212", ["#dddddd", "#a0a0a0"])]
LIGHT = [("#ffffff", ["#000000", "#202124", "#555555", "#777777", "#999999"]),
         ("#f8f8f8", ["#111111", "#333333", "#666666"]),
         ("#fafafa", ["#222222", "#5f6368"])]
NO_LINE_START = set("、。，．）」』】…ー！？!?,.:;ぁぃぅぇぉっゃゅょ")


def is_kanji(ch: str) -> bool:
    o = ord(ch)
    return 0x4E00 <= o <= 0x9FFF or 0x3400 <= o <= 0x4DBF or 0xF900 <= o <= 0xFAFF


class FontBank:
    def __init__(self):
        self.fonts = []
        for fid, tag, path, idx in FONTS:
            if not Path(path).is_file():
                continue
            tt = TTCollection(path).fonts[idx] if idx is not None else TTFont(path)
            self.fonts.append({"id": fid, "tag": tag, "path": path, "idx": idx or 0,
                               "cmap": set(tt.getBestCmap())})

    def covering(self, text: str):
        return [f for f in self.fonts if all(ord(c) in f["cmap"] or c.isspace() for c in text)]

    def load(self, f, size):
        return ImageFont.truetype(f["path"], size, index=f["idx"])


def load_sources():
    ex, jm = paths.db("examples.sqlite"), paths.db("jmdict.sqlite")
    dct = paths.dict_txt()
    if not (ex and jm and dct):
        raise SystemExit("need examples.sqlite, jmdict.sqlite (app/src/main/assets/db or GATEN_MAIN) and dict.txt")
    dict_chars = {ln.rstrip("\r") for ln in dct.read_text(encoding="utf-8").split("\n") if ln}
    jc = sqlite3.connect(f"file:{jm}?mode=ro", uri=True)
    ec = sqlite3.connect(f"file:{ex}?mode=ro", uri=True)
    return jc, ec, dict_chars


def rare_set(jc, dict_chars, bank: FontBank) -> list[str]:
    seen = set()
    for (k,) in jc.execute("select kanji from entries where kanji != ''"):
        seen.update(ch for ch in k if is_kanji(ch))
    missing = {c for c in seen if c not in dict_chars}
    rare = sorted(missing | set(EXTRA_HARD))
    return [c for c in rare if bank.covering(c)]


def words_with(jc, ch, limit=3):
    rows = jc.execute("select id,kanji,common from entries where kanji like ?", (f"%{ch}%",)).fetchall()
    forms = []
    for _id, kanji, common in rows:
        for form in kanji.split():
            if ch in form and len(form) <= 8:
                forms.append((-common, len(form), form, _id))
    forms.sort()
    seen, out = set(), []
    for _c, _l, form, _id in forms:
        if form not in seen:
            seen.add(form)
            out.append(form)
        if len(out) >= limit:
            break
    return out


def sentences_with(ec, ch, limit=3, max_len=30):
    rows = ec.execute("select id, japanese from sentences where japanese like ? and length(japanese) <= ? "
                      "order by length(japanese) limit ?", (f"%{ch}%", max_len, limit * 4)).fetchall()
    return [(i, j) for i, j in rows][:limit]


def terms_for(ec, sid, text, ch=None):
    out = []
    for (term,) in ec.execute("select term from sentence_terms where sentence_id=?", (sid,)):
        if term in text and (ch is None or ch in term) and len(term) > 1:
            out.append(term)
    return sorted(set(out), key=lambda t: -len(t))[:2]


# ---------------------------------------------------------------- rendering

def wrap(text: str, font, max_w: int) -> list[str]:
    lines, cur = [], ""
    for ch in text:
        if cur and font.getlength(cur + ch) > max_w and ch not in NO_LINE_START:
            lines.append(cur)
            cur = ""
        cur += ch
    if cur:
        lines.append(cur)
    return lines


def render(rng: random.Random, lines: list[str], font_def, bank, *, multiline: bool, size: int | None = None):
    """Render text lines. Returns (PIL image, boxes in px, meta dict)."""
    dark = rng.random() < 0.6
    bg, fgs = rng.choice(DARK if dark else LIGHT)
    fg = rng.choice(fgs)
    size = size or (rng.choice([26, 30, 34, 38, 44, 52]) if multiline else rng.choice([28, 32, 36, 42, 48, 56]))
    font = bank.load(font_def, size)
    lh = int(size * rng.uniform(1.45, 1.9))
    mx, my = rng.randint(24, 60), rng.randint(20, 50)
    widths = [font.getlength(t) for t in lines]
    W = int(max(widths) + 2 * mx)
    deco_top = multiline and rng.random() < 0.5
    top = my + (int(size * 1.6) if deco_top else 0)
    H = int(top + lh * len(lines) + my)
    img = Image.new("RGB", (W, H), bg)
    d = ImageDraw.Draw(img)
    boxes = []
    if deco_top:  # latin chrome the OCR must ignore, as on a real screen
        d.text((mx, my), rng.choice(["Top", "Newest", "Translate to English", "@user • 2y ago", "Reply"]),
               font=bank.load(bank.fonts[0], int(size * 0.8)), fill=fg)
    for i, t in enumerate(lines):
        y = top + i * lh
        d.text((mx, y), t, font=font, fill=fg)
        mask = Image.new("L", (W, H), 0)
        ImageDraw.Draw(mask).text((mx, y), t, font=font, fill=255)
        bb = mask.point(lambda v: 255 if v > 60 else 0).getbbox()
        boxes.append(list(bb))
    # slight scaling
    s = rng.uniform(0.85, 1.15) if rng.random() < 0.7 else 1.0
    if s != 1.0:
        img = img.resize((max(8, round(W * s)), max(8, round(H * s))), Image.Resampling.LANCZOS)
        boxes = [[round(v * s) for v in b] for b in boxes]
    jpeg = rng.random() < 0.5
    meta = {"theme": "dark" if dark else "light", "dim": dark and fg in ("#8a8a8a", "#6e6e6e", "#909090", "#7c7c7c", "#9aa0a6")
            or (not dark and fg in ("#777777", "#999999", "#666666")),
            "font": font_def["id"], "font_tag": font_def["tag"], "size": size, "scale": round(s, 2),
            "jpeg": jpeg, "fg": fg, "bg": bg}
    return img, boxes, meta, (rng.randint(45, 90) if jpeg else None)


def save_case(root: Path, cid: str, img, quality, lines, boxes, tags, hard_set, targets, notes):
    d = root / cid
    d.mkdir(parents=True, exist_ok=True)
    name = "image.jpg" if quality else "image.png"
    if quality:
        img.save(d / name, quality=quality)
    else:
        img.save(d / name, optimize=True)
    hs = set(hard_set)
    out_lines = []
    for i, (t, b) in enumerate(zip(lines, boxes)):
        ln = {"text": t, "box": b}
        h = [c for c in dict.fromkeys(t) if c in hs]
        if h:
            ln["hard"] = h
        if targets.get(i):
            ln["targets"] = targets[i]
        out_lines.append(ln)
    (d / "case.json").write_text(json.dumps(
        {"id": cid, "tags": tags, "source": "ocr_eval.generate (synthetic)", "notes": notes, "lines": out_lines},
        ensure_ascii=False, indent=1) + "\n", encoding="utf-8")


def make_targets(text, terms, headword_of=None):
    out = []
    for t in terms:
        i = text.find(t)
        if i >= 0:
            out.append({"start": i, "end": i + len(t), "surface": t, "headword": (headword_of or {}).get(t, t)})
    return out


def generate(out: Path, seed: int, per_rare: int, n_sent: int, n_words: int, n_screens: int):
    bank = FontBank()
    jc, ec, dict_chars = load_sources()
    rare = rare_set(jc, dict_chars, bank)
    rare_set_ = set(rare)
    for old in out.glob("syn-*"):
        shutil.rmtree(old)
    out.mkdir(parents=True, exist_ok=True)
    master = random.Random(seed)
    counter = 0
    made = {"rare": 0, "sentence": 0, "word": 0, "screen": 0}

    def tags_for(meta, text, extra):
        t = ["synthetic", f"{meta['theme']}-mode", meta["font_tag"], *extra]
        if meta["dim"]:
            t.append("dim")
        if meta["jpeg"]:
            t.append("jpeg")
        if meta["scale"] != 1.0:
            t.append("scaled")
        present = {c for c in text if c in rare_set_}
        if present:
            t.append("rare-kanji")
        if present & KOKUJI:
            t.append("kokuji")
        return t

    def emit(kind, lines, targets, extra, multiline=False, force_font=None, note="", size=None):
        nonlocal counter
        counter += 1
        cid = f"syn-{counter:04d}-{kind}"
        rng = random.Random(f"{seed}:{cid}")
        text = "".join(lines)
        fonts = bank.covering(text)
        if not fonts:
            counter -= 1
            return False
        fdef = force_font if force_font in fonts else rng.choice(fonts)
        img, boxes, meta, q = render(rng, lines, fdef, bank, multiline=multiline, size=size)
        save_case(out, cid, img, q, lines, boxes, tags_for(meta, text, [kind, *extra]), rare, targets,
                  f"{note} font={meta['font']} size={meta['size']} fg={meta['fg']} bg={meta['bg']} scale={meta['scale']}".strip())
        made[kind if kind in made else "rare"] += 1
        return True

    headline = set(EXTRA_HARD) | set("辷椛")
    used_sentences: set[int] = set()
    for ch in rare:
        n = per_rare + (2 if ch in headline else 0)
        cand: list = [("sentence", s) for s in sentences_with(ec, ch, limit=n)] + \
                     [("word", w) for w in words_with(jc, ch, limit=n)]
        master.shuffle(cand)
        # make sure there is at least one of each kind when available
        cand.sort(key=lambda c: c[0] == "word")  # sentences first keeps the harder context
        done = 0
        for kind, item in cand:
            if done >= n:
                break
            if kind == "sentence":
                sid, text = item
                terms = terms_for(ec, sid, text, ch) or []
                used_sentences.add(sid)
                ok = emit("rare-sentence", [text], {0: make_targets(text, terms)}, [], note=f"rare {ch}")
            else:
                ok = emit("rare-word", [item], {0: [{"start": 0, "end": len(item), "surface": item, "headword": item}]},
                          [], note=f"rare {ch}")
            done += ok
        if done == 0:  # no source line: the bare character, still covered
            emit("rare-char", [ch], {}, [], note="no sentence or word available")

    # plain (non-rare) sentences and common words
    sids = [r[0] for r in ec.execute("select id from sentences where length(japanese) between 8 and 36")]
    master.shuffle(sids)
    pool = []
    for sid in sids:
        (jp,) = ec.execute("select japanese from sentences where id=?", (sid,)).fetchone()
        if not any(c in rare_set_ for c in jp):
            pool.append((sid, jp))
        if len(pool) >= n_sent + n_screens * 3:
            break
    for sid, jp in pool[:n_sent]:
        emit("sentence", [jp], {0: make_targets(jp, terms_for(ec, sid, jp))}, [])
    words = [k.split()[0] for (k,) in jc.execute(
        "select kanji from entries where common=1 and kanji != '' order by random() limit ?", (n_words * 3,))]
    words = [w for w in dict.fromkeys(words) if 2 <= len(w) <= 6 and not any(c in rare_set_ for c in w)]
    for w in words[:n_words]:
        emit("word", [w], {0: [{"start": 0, "end": len(w), "surface": w, "headword": w}]}, [])

    # multi-line screens (a third carry a rare-kanji sentence)
    rare_sents = [(i, j) for ch in rare for i, j in sentences_with(ec, ch, limit=1, max_len=40)]
    master.shuffle(rare_sents)
    cursor = n_sent
    for k in range(n_screens):
        rng = random.Random(f"{seed}:screen:{k}")
        parts = [pool[cursor + j][1] for j in range(2)]
        cursor += 2
        if k % 3 == 0 and rare_sents:
            parts.insert(rng.randrange(len(parts) + 1), rare_sents[k // 3 % len(rare_sents)][1])
        text = "".join(parts)
        fonts = bank.covering(text)
        if not fonts:
            continue
        fdef = rng.choice(fonts)
        size = rng.choice([30, 34, 38, 44, 50])
        wrapped = wrap(text, bank.load(fdef, size), rng.choice([700, 820, 940]))
        emit("screen", wrapped[:8], {}, [], multiline=True, force_font=fdef, note="wrapped paragraph", size=size)
    print(f"rare kanji covered: {len(rare)}; cases: {counter} {made}")
    return counter


def main(argv=None):
    ap = argparse.ArgumentParser(prog="python -m ocr_eval.generate")
    ap.add_argument("--out", type=Path, default=paths.CASES)
    ap.add_argument("--seed", type=int, default=20261202)
    ap.add_argument("--scale", choices=["seed", "large"], default="seed")
    a = ap.parse_args(argv)
    cfg = dict(seed=dict(per_rare=1, n_sent=70, n_words=40, n_screens=24),
               large=dict(per_rare=4, n_sent=1500, n_words=800, n_screens=250))[a.scale]
    generate(a.out, a.seed, **cfg)


if __name__ == "__main__":
    main()
