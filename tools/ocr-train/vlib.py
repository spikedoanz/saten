"""v1 library: font table (train / held-out split), text sources, phone-screen renderer, datasets, eval-suite builder.

Everything heavy lives under ~/gaten-ocr-train (never /tmp). Deterministic: item i of a dataset depends only on (seed, i).
"""
import glob, io, json, math, os, pickle, random, re, sqlite3, subprocess, zlib
import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont
import ocrlib

HOME = os.path.expanduser(os.environ.get("GATEN_OCR_TRAIN_DIR", os.environ.get("W", "~/gaten-ocr-train")))
FONT_DIR = HOME + "/fonts"
CORPUS_DIR = HOME + "/corpus"
NEW_LO, NEW_HI = 18709, 18959          # class ids of the K=249 appended kanji (space is 18958 => new = 18709..18957)

# Families that are NEVER used for training; every test line is rendered only in these (>=3 families, 2 plain sans).
HELD_OUT = {"BIZUDGothic", "BIZUDPGothic", "IBMPlexSansJP", "KleeOne", "KaiseiOpti"}
EXCLUDE_WEIGHTS = ("Thin", "Black", "Heavy", "ExtraLight")
SANS = {"NotoSansCJKjp", "BIZUDGothic", "BIZUDPGothic", "IBMPlexSansJP", "Kosugi", "KosugiMaru", "MPLUS1p", "KiwiMaru", "KleeOne"}

FONT_INFO = {   # family -> (display name, licence, version/source)
    "NotoSansCJKjp": ("Noto Sans CJK JP", "SIL OFL 1.1", "Arch noto-fonts-cjk 20240730-1"),
    "NotoSerifCJKjp": ("Noto Serif CJK JP", "SIL OFL 1.1", "Arch noto-fonts-cjk 20240730-1"),
    "SourceHanSerifJP": ("Source Han Serif JP", "SIL OFL 1.1", "Arch adobe-source-han-serif-jp-fonts 2.003-2"),
}


def family_of(path):
    stem = os.path.basename(path).rsplit(".", 1)[0]
    return stem.split("-")[0]


def build_font_table(cache=HOME + "/fontcache.pkl"):
    """[dict(path, idx, family, weight, cps)] for local OFL/Apache faces + the system Noto/Source Han JP faces."""
    if os.path.exists(cache):
        return pickle.load(open(cache, "rb"))
    from fontTools.ttLib import TTCollection, TTFont
    out = []
    for f in sorted(glob.glob(FONT_DIR + "/*.ttf")):
        try:
            t = TTFont(f, lazy=True); cps = frozenset(t.getBestCmap()); t["post"]
        except Exception as e:
            print("skip broken font", f, str(e)[:60]); continue
        out.append(dict(path=f, idx=0, family=family_of(f), weight=os.path.basename(f).rsplit(".", 1)[0].split("-")[-1], cps=cps))
    sysf = sorted({l.split(":")[0] for l in subprocess.run(["fc-list", ":lang=ja", "file"], capture_output=True, text=True).stdout.splitlines()})
    for f in sysf:
        base = os.path.basename(f)
        if not (base.startswith("NotoSansCJK") or base.startswith("NotoSerifCJK") or base.startswith("SourceHanSerifJP")):
            continue
        if f.endswith(".ttc"):
            for i, t in enumerate(TTCollection(f, lazy=True).fonts):
                if (t["name"].getDebugName(1) or "").split(" Black")[0].endswith(" JP") or " JP" in (t["name"].getDebugName(1) or ""):
                    out.append(dict(path=f, idx=i, family=base.split("-")[0] + "jp", weight=base.rsplit(".", 1)[0].split("-")[-1], cps=frozenset(t.getBestCmap())))
                    break
        else:
            t = TTFont(f, lazy=True)
            out.append(dict(path=f, idx=0, family=family_of(f), weight=base.rsplit(".", 1)[0].split("-")[-1], cps=frozenset(t.getBestCmap())))
    pickle.dump(out, open(cache, "wb"))
    return out


def split_fonts(table):
    train = [f for f in table if f["family"] not in HELD_OUT and f["weight"] not in EXCLUDE_WEIGHTS]
    test = [f for f in table if f["family"] in HELD_OUT]
    return train, test


# ---------------------------------------------------------------- text
class Text:
    def __init__(self, vocab, new_kanji, neighbors, jmdict_path, corpus_dir=CORPUS_DIR):
        self.vocab_set = set(vocab[1:]) - {" "}
        self.vocab = vocab
        self.new = list(new_kanji); nk = set(self.new)
        self.neighbors = {k: [c for c in v if c in self.vocab_set] for k, v in neighbors.items()}
        rd = lambda p: [l.rstrip("\n") for l in open(p, encoding="utf-8")] if os.path.exists(p) else []
        self.train = rd(corpus_dir + "/train.txt"); self.test = rd(corpus_dir + "/test.txt")
        self.new_sent_train = [s for s in self.train if nk & set(s)]
        self.new_sent_test = [s for s in self.test if nk & set(s)]
        self.punct_train = [s for s in self.train if any(c in s for c in "！？（）〜…")] or self.train
        self.old_pool = [c for c in vocab[1:18709] if c != " "]
        # JMdict kanji terms containing a new kanji (words) and containing a neighbour (look-alike replay)
        want = nk | {c for v in self.neighbors.values() for c in v}
        self.terms = {c: [] for c in want}
        ro = sqlite3.connect(f"file:{jmdict_path}?mode=ro", uri=True)
        for term, common in ro.execute("select term, common from terms where is_kanji=1"):
            if len(term) > 8 or any(c not in self.vocab_set and c not in nk for c in term):
                continue
            for c in set(term) & want:
                self.terms[c].append((term, common))
        for c in self.terms:                      # deterministic order, then train/test word split for the NEW kanji
            self.terms[c] = sorted(set(self.terms[c]))
        self.terms_train, self.terms_test = {}, {}
        for c in want:
            ts = self.terms[c]
            if c in nk and len(ts) >= 4:
                ts = sorted(ts, key=lambda t: zlib.crc32(t[0].encode()))
                n_test = max(1, len(ts) // 4)
                self.terms_test[c], self.terms_train[c] = ts[:n_test], ts[n_test:]
            else:
                self.terms_test[c] = self.terms_train[c] = ts
        self.has_word_holdout = {c for c in nk if len(self.terms[c]) >= 4}

    def window(self, rng, pool, lo=6, hi=26):
        s = rng.choice(pool); n = rng.randint(lo, hi)
        if len(s) <= n: return s
        i = rng.randint(0, len(s) - n); return s[i:i + n]

    def pool(self, split):
        return self.train if split == "train" else self.test

    def insert_line(self, rng, ch, split, lo=3, hi=22):
        """A corpus window with `ch` (a single glyph) dropped at a random place: word-independent context."""
        w = self.window(rng, self.pool(split), lo, hi)
        i = rng.randint(0, len(w))
        line = w[:i] + ch + w[i:]
        return line[:28] if i < 28 else line[-28:]

    def word_line(self, rng, ch, split):
        ts = (self.terms_train if split == "train" else self.terms_test).get(ch) or [(ch, 0)]
        term = rng.choice(ts)[0]
        pool = self.pool(split)
        r = rng.random()
        if r < 0.15: line = term
        elif r < 0.5:
            line = term + rng.choice(["を", "の", "は", "が", "に", "で", "と", "も", "です", "する", "した", "な", "だ", "から"]) + (self.window(rng, pool, 2, 10) if rng.random() < 0.7 else "")
        else:
            line = (self.window(rng, pool, 1, 12) if rng.random() < 0.8 else "") + term + (self.window(rng, pool, 1, 14) if rng.random() < 0.8 else "")
        return line[:28]

    MODERN_TOKENS = [".", "..", "...", "....", ".....", "…", "……", "‥", "。。。", "、、、", "!!", "!!!", "!?", "?!", "???", "??", "!", "?",
                     "！！", "！？", "？！", "？", "！", "~", "〜", "～", "♪", "♡", "☆", "★", "※", "→", "・", "ー", "-", "_", "^",
                     "w", "ww", "wwww", "(笑)", "（笑）", "(^^)", "(^_^)", "(汗)", "(泣)", "[1]", "orz", "ｗ", "ｗｗ", "m(__)m", "m(_ _)m"]
    FULLWIDTH = ["Ｘ線", "ＮＨＫ", "ＡＢＣ", "１２３", "Ｘ", "Ｚ", "ＴＶ", "Ｑ＆Ａ", "ＡＩ", "ＰＣ", "２０２４年", "ＣＤ", "Ｅメール", "Ｔシャツ", "３Ｄ"]
    HALFWIDTH_UI = ["X線", "NHK", "ABC", "123", "TV", "Q&A", "AI", "PC", "3D", "2024年", "100%", "OK", "NG", "SNS", "URL", "4y ago", "563", "(笑)", "(1)", "(!)", "(?)"]

    def aozora_modern_line(self, rng):
        """Aozora training sentences with modern web/chat punctuation variants (halfwidth !?()~..., dropped/replaced trailing 。)."""
        src = self.punct_train if rng.random() < 0.8 else self.train
        s = self.window(rng, src, 5, 26)
        out = []
        for c in s:
            if c == "！": out.append(rng.choices(["!", "!!", "！"], [75, 10, 15])[0])
            elif c == "？": out.append(rng.choices(["?", "??", "？"], [75, 10, 15])[0])
            elif c == "（": out.append("(" if rng.random() < 0.85 else "（")
            elif c == "）": out.append(")" if rng.random() < 0.85 else "）")
            elif c == "〜": out.append(rng.choice(["~", "～", "〜"]))
            elif c == "…": out.append(rng.choices(["...", "..", "…"], [55, 10, 35])[0])
            else: out.append(c)
        res = "".join(out)
        if res.endswith("。") and rng.random() < 0.5:
            res = res[:-1] + rng.choice(["...", "…", "!", "?", "!!", "!?", "~", "～", "〜", "(笑)", "w", "ww", ""])
        elif rng.random() < 0.35:
            res += rng.choice(["...", "…", "!", "?", "!!", "!?", "(笑)", "w", "〜", "～"])
        return "".join(c for c in res if c in self.vocab_set or c == " ")[:28].strip() or "…"

    def modern_line(self, rng, split="train"):
        """Phone/comment-style text: ASCII/full-width punctuation runs, ellipses, emoticons, full/half-width Latin, mixed into corpus windows."""
        pool = self.pool(split); parts = []
        for _ in range(rng.randint(1, 3)):
            if rng.random() < 0.8: parts.append(self.window(rng, pool, 2, 12))
            q = rng.random()
            if q < 0.22: parts.append(rng.choice(self.FULLWIDTH))
            elif q < 0.35 and split == "train": parts.append(rng.choice(self.HALFWIDTH_UI))
            else: parts.append(rng.choice(self.MODERN_TOKENS))
        s = "".join(parts)
        if rng.random() < 0.5: s += rng.choice(self.MODERN_TOKENS)
        return "".join(c for c in s if c in self.vocab_set or c == " ")[:28].strip() or "…"

    def misc_line(self, rng):
        r = rng.random()
        if r < 0.22: s = "".join(rng.choice("0123456789.,:-") for _ in range(rng.randint(2, 12)))
        elif r < 0.45:
            s = " ".join("".join(rng.choice("abcdefghijklmnopqrstuvwxyz") if j else rng.choice("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz")
                                  for j in range(rng.randint(2, 9))) for _ in range(rng.randint(1, 4)))
            if rng.random() < 0.5: s += rng.choice(["!", "?", "...", ".", "!!", "(1)"])
        elif r < 0.72:
            s = self.window(rng, self.train, 2, 8) + "".join(rng.choice("0123456789") for _ in range(rng.randint(1, 5))) + rng.choice(["年", "月", "日", "円", "%", "人", "回", ""]) + self.window(rng, self.train, 1, 8)
        else:
            s = "".join(rng.choice("あいうえおかきくけこさしすせそたちつてとなにぬねのはひふへほまみむめもやゆよらりるれろわをんアイウエオカキクケコサシスセソタチツテトナニヌネノハヒフヘホマミムメモヤユヨラリルレロワン、。！？!?()・…ー〜～") for _ in range(rng.randint(4, 16)))
        return "".join(c for c in s if c in self.vocab_set or c == " ")[:28].strip() or "の"


# ---------------------------------------------------------------- rendering
_FONT_CACHE = {}


def get_font(path, idx, size):
    k = (path, idx, size)
    f = _FONT_CACHE.get(k)
    if f is None:
        if len(_FONT_CACHE) > 200: _FONT_CACHE.clear()
        f = _FONT_CACHE[k] = ImageFont.truetype(path, size, index=idx)
    return f


def rand_colors(rng, dim=False):
    if dim:   # dim grey text on (near) black, e.g. a dark-mode comment
        b = rng.randint(0, 24); g = rng.randint(95, 175)
        return (b, b, b + rng.randint(0, 4)), (g, g, g + rng.randint(-6, 6))
    if rng.random() < 0.3:
        bg = [rng.randint(0, 70)] * 3; fg = [rng.randint(185, 255)] * 3
    else:
        bg = [rng.randint(200, 255)] * 3 if rng.random() < 0.8 else [rng.randint(150, 255) for _ in range(3)]
        fg = [rng.randint(0, 70)] * 3 if rng.random() < 0.8 else [rng.randint(0, 110) for _ in range(3)]
    if rng.random() < 0.3:
        tint = [rng.randint(-25, 25) for _ in range(3)]
        bg = [min(255, max(0, c + t)) for c, t in zip(bg, tint)]
    return tuple(bg), tuple(fg)


PHONE_CONDS = ["dim", "small", "jpeg", "lowres", "combo"]


def sample_flags(rng, cond):
    """Which phone-screen degradations apply. cond: 'train' (random mix), 'screen' (spike-like), or one of PHONE_CONDS."""
    if cond == "train":
        if rng.random() < 0.4: return sample_flags(rng, "screen")
        return dict(dim=rng.random() < 0.5, small=rng.random() < 0.4, jpeg=rng.random() < 0.5, lowres=rng.random() < 0.35, screen=rng.random() < 0.2,
                    aa=rng.random() < 0.95, blur=rng.random() < 0.3, noise=rng.random() < 0.3)
    base = dict(dim=False, small=False, jpeg=False, lowres=False, screen=False, aa=True, blur=False, noise=False)
    if cond == "screen":
        base.update(screen=rng.random() < 0.35, blur=rng.random() < 0.25, noise=rng.random() < 0.3)
    elif cond == "combo":
        base.update(dim=True, small=True, jpeg=True, lowres=rng.random() < 0.5)
    elif cond in PHONE_CONDS:
        base[cond] = True
    elif cond != "clean":
        raise ValueError(cond)
    return base


def render_line(text, font, rng, cond="train"):
    fl = sample_flags(rng, cond)
    size = rng.randint(13, 22) if fl["small"] else rng.randint(26, 60)
    ft = get_font(font["path"], font["idx"], size)
    w = int(ft.getlength(text)) + 2
    padx, pady = rng.randint(2, 16), max(2, int(size * rng.uniform(0.08, 0.3)))
    bg, fg = rand_colors(rng, fl["dim"])
    im = Image.new("RGB", (w + 2 * padx, int(size * 1.25) + 2 * pady), bg)
    d = ImageDraw.Draw(im)
    if not fl["aa"]: d.fontmode = "1"
    d.text((padx, pady), text, font=ft, fill=fg)
    if fl["screen"]:
        f = rng.uniform(0.45, 0.9)
        im = im.resize((max(8, int(im.width * f)), max(8, int(im.height * f))), Image.BILINEAR)
    if fl["lowres"]:
        f = rng.uniform(0.3, 0.55); W0, H0 = im.size
        im = im.resize((max(8, int(W0 * f)), max(8, int(H0 * f))), Image.BILINEAR).resize((W0, H0), rng.choice([Image.BILINEAR, Image.BICUBIC]))
    if fl["blur"]:
        im = im.filter(ImageFilter.GaussianBlur(rng.uniform(0.3, 1.1)))
    if fl["noise"]:
        a = np.asarray(im, dtype=np.float32) + np.random.RandomState(rng.randint(0, 2**31)).normal(0, rng.uniform(1, 7), (im.height, im.width, 3))
        im = Image.fromarray(np.clip(a, 0, 255).astype(np.uint8))
    if fl["jpeg"]:
        b = io.BytesIO(); im.save(b, "JPEG", quality=rng.randint(25, 75)); b.seek(0); im = Image.open(b).convert("RGB")
    return im


# ---------------------------------------------------------------- training dataset
MIX = [("general", 0.25), ("aozora_modern", 0.10), ("modern", 0.12), ("new_word", 0.16), ("new_insert", 0.12), ("new_sent", 0.04), ("look_old", 0.09), ("soup", 0.07), ("misc", 0.05)]


DISTILL_ONLY = set()


class V1Dataset:
    def __init__(self, text, fonts, vocab, n, seed=0, mix=MIX, split="train"):
        self.t, self.fonts, self.n, self.seed, self.mix, self.split = text, fonts, n, seed, mix, split
        self.index = {}
        for i, ch in enumerate(vocab):
            if i > 0 and ch not in self.index: self.index[ch] = i
        self.cum = np.cumsum([w for _, w in mix]) / sum(w for _, w in mix)
        self.old_by_font = {}

    def __len__(self): return self.n

    def pick_font(self, rng, need):
        ok = [f for f in self.fonts if need <= f["cps"]]
        return rng.choice(ok) if ok else None

    def soup(self, rng, font):
        key = id(font)
        if key not in self.old_by_font:
            self.old_by_font[key] = [c for c in self.t.old_pool if ord(c) in font["cps"] and ord(c) > 0x2e80]
        pool = self.old_by_font[key]
        return "".join(rng.choice(pool) for _ in range(rng.randint(6, 12)))

    def make(self, rng):
        r = rng.random(); kind = self.mix[int(np.searchsorted(self.cum, r))][0]
        t, sp = self.t, self.split
        if kind == "general": s = t.window(rng, t.pool(sp), 5, 28)
        elif kind == "new_word": s = t.word_line(rng, rng.choice(t.new), sp)
        elif kind == "new_insert":
            s = t.insert_line(rng, rng.choice(t.new), sp)
            if rng.random() < 0.15: s = t.insert_line(rng, rng.choice(t.new), sp, 1, 8) + s[:12]  # two different new kanji
        elif kind == "new_sent": s = t.window(rng, t.new_sent_train if sp == "train" else t.new_sent_test, 6, 28)
        elif kind == "look_old":
            k = rng.choice(t.new); nb = t.neighbors.get(k) or [k]; o = rng.choice(nb)
            q = rng.random()
            if q < 0.35 and t.terms.get(o): s = t.word_line(rng, o, "train") if o in t.terms_train else rng.choice(t.terms[o])[0]
            elif q < 0.7: s = t.insert_line(rng, o, sp)
            else:   # contrast: the new kanji and its old look-alike in one line
                a, b = (k, o) if rng.random() < 0.5 else (o, k)
                s = t.window(rng, t.pool(sp), 1, 8) + a + t.window(rng, t.pool(sp), 1, 6) + b + t.window(rng, t.pool(sp), 1, 8)
        elif kind == "soup": s = None
        elif kind == "aozora_modern": s = t.aozora_modern_line(rng)
        elif kind == "modern": s = t.modern_line(rng, sp)
        else: s = t.misc_line(rng)
        if kind == "soup":
            font = rng.choice(self.fonts); s = self.soup(rng, font)
        else:
            need = {ord(c) for c in s if c != " "}
            font = self.pick_font(rng, need)
        return s, font, kind

    def __getitem__(self, i):
        rng = random.Random(self.seed * 1_000_003 + i)
        for _ in range(20):
            s, font, kind = self.make(rng)
            if font is not None and s.strip(): break
        else:
            s, font, kind = "の", self.fonts[0], "general"
        s = s.strip()
        img = render_line(s, font, rng, "train")
        label = np.array([self.index[c] for c in s if c in self.index], np.int64)
        isnew = bool(((label >= NEW_LO) & (label < NEW_HI - 1 + 1) & (label != 18958)).any())
        return ocrlib.preprocess(img), label, isnew, kind in DISTILL_ONLY


def collate(batch):
    import torch
    W = max(b[0].shape[2] for b in batch)
    xs = torch.zeros(len(batch), 3, 48, W)
    for i, b in enumerate(batch): xs[i, :, :, :b[0].shape[2]] = torch.from_numpy(b[0])
    labels = torch.cat([torch.from_numpy(b[1]) for b in batch])
    lens = torch.tensor([len(b[1]) for b in batch])
    isnew = torch.tensor([b[2] for b in batch]); dist_only = torch.tensor([b[3] for b in batch])
    return xs, labels, lens, isnew, dist_only
