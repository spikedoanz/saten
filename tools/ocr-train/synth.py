"""Synthetic Japanese screen-line renderer + text sources (on-the-fly torch Dataset).

Text sources (all read from the app's own dictionary builds, read-only):
  general : Tanaka Corpus sentences (examples.sqlite), windows of 6-24 chars, held-out split by id.
  new     : JMdict kanji terms that contain one of the NEW kanji, bare or embedded in Tanaka context
            / kana particles. (Tanaka itself has only 4 of the 249, JMdict words carry the rest.)
Fonts: every JP face found by `fc-list :lang=ja` whose cmap covers the line (OFL Noto CJK / Source Han).
"""
import json, random, sqlite3, subprocess, zlib
import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont
from fontTools.ttLib import TTCollection, TTFont
import ocrlib

PARTICLES = ["を", "の", "は", "が", "に", "で", "と", "も", "です", "する", "した", "な", "だ", "から", "まで", "って"]


def discover_fonts():
    """[(path, ttc_index, codepoint set)] for JP faces from fc-list."""
    files = sorted({l.split(":")[0] for l in subprocess.run(["fc-list", ":lang=ja", "file"], capture_output=True, text=True).stdout.splitlines()})
    out = []
    for f in files:
        try:
            if f.endswith(".ttc"):
                for i, t in enumerate(TTCollection(f, lazy=True).fonts):
                    fam = t["name"].getDebugName(1) or ""
                    if " JP" in fam + " " and "Mono" not in fam:
                        out.append((f, i, set(t.getBestCmap())))
            else:
                t = TTFont(f, lazy=True)
                out.append((f, 0, set(t.getBestCmap())))
        except Exception as e:
            print("skip font", f, e)
    return out


class TextSources:
    def __init__(self, vocab, jm_path, ex_path, new_kanji, val_mod=20):
        self.vocab_set = set(vocab) - {"blank"}
        ro = lambda p: sqlite3.connect(f"file:{p}?mode=ro", uri=True)
        self.train_sent, self.val_sent = [], []
        for sid, s in ro(ex_path).execute("select id, japanese from sentences"):
            s = s.strip()
            if not s or any(c not in self.vocab_set for c in s):
                continue
            (self.val_sent if zlib.crc32(str(sid).encode()) % val_mod == 0 else self.train_sent).append(s)
        self.new_kanji = list(new_kanji)
        nk = set(self.new_kanji)
        self.terms = {k: [] for k in self.new_kanji}
        for term, common in ro(jm_path).execute("select term, common from terms where is_kanji=1"):
            if any(c not in self.vocab_set for c in term):
                continue
            for k in set(term) & nk:
                self.terms[k].append((term, common))
        self.new_sent = [s for s in self.train_sent if nk & set(s)]
        self.words = [t for k in self.terms for t, _ in self.terms[k]]

    def window(self, rng, pool, lo=6, hi=24):
        s = rng.choice(pool)
        n = rng.randint(lo, hi)
        if len(s) <= n:
            return s
        i = rng.randint(0, len(s) - n)
        return s[i:i + n]

    def general(self, rng, split="train"):
        return self.window(rng, self.train_sent if split == "train" else self.val_sent)

    def new_line(self, rng, kanji=None, split="train"):
        k = kanji or rng.choice(self.new_kanji)
        cands = self.terms[k]
        if not cands:
            return k, k
        term = rng.choice(cands)[0] if rng.random() < 0.7 else max(cands, key=lambda t: t[1])[0]
        pool = self.train_sent if split == "train" else self.val_sent
        r = rng.random()
        if r < 0.15:
            line = term
        elif r < 0.5:
            line = term + rng.choice(PARTICLES) + (self.window(rng, pool, 2, 10) if rng.random() < 0.7 else "")
        else:
            line = (self.window(rng, pool, 1, 10) if rng.random() < 0.8 else "") + term + (self.window(rng, pool, 1, 12) if rng.random() < 0.8 else "")
        if rng.random() < 0.1:
            line = self.rand_words(rng, 2, 3) + " " + line
        return line[:26], k

    def rand_words(self, rng, lo, hi):
        return " ".join(rng.choice(self.words) for _ in range(rng.randint(lo, hi)))


def rand_colors(rng):
    if rng.random() < 0.3:  # dark mode / light-on-dark
        bg = [rng.randint(0, 70)] * 3; fg = [rng.randint(185, 255)] * 3
    else:
        bg = [rng.randint(200, 255)] * 3 if rng.random() < 0.8 else [rng.randint(150, 255) for _ in range(3)]
        fg = [rng.randint(0, 70)] * 3 if rng.random() < 0.8 else [rng.randint(0, 110) for _ in range(3)]
    if rng.random() < 0.3:
        tint = [rng.randint(-25, 25) for _ in range(3)]
        bg = [min(255, max(0, c + t)) for c, t in zip(bg, tint)]
    return tuple(bg), tuple(fg)


def render_line(text, fonts, rng):
    """Render one line; picks a font that covers the whole text. Returns a PIL RGB image."""
    cps = {ord(c) for c in text if c != " "}
    ok = [f for f in fonts if cps <= f[2]] or fonts
    path, idx, _ = rng.choice(ok)
    size = rng.randint(26, 60)
    font = ImageFont.truetype(path, size, index=idx)
    w = int(font.getlength(text)) + 2
    padx, pady = rng.randint(2, 16), rng.randint(3, 12)
    bg, fg = rand_colors(rng)
    im = Image.new("RGB", (w + 2 * padx, int(size * 1.25) + 2 * pady), bg)
    ImageDraw.Draw(im).text((padx, pady), text, font=font, fill=fg)
    if rng.random() < 0.35:  # screenshot downscale / low-res
        f = rng.uniform(0.45, 0.9)
        im = im.resize((max(8, int(im.width * f)), max(8, int(im.height * f))), Image.BILINEAR)
    if rng.random() < 0.25:
        im = im.filter(ImageFilter.GaussianBlur(rng.uniform(0.3, 1.1)))
    if rng.random() < 0.3:
        a = np.asarray(im, dtype=np.float32) + np.random.RandomState(rng.randint(0, 2**31)).normal(0, rng.uniform(1, 7), (im.height, im.width, 3))
        im = Image.fromarray(np.clip(a, 0, 255).astype(np.uint8))
    return im


class SynthDataset:
    """Map-style torch dataset; item idx is deterministic in (seed, idx)."""
    def __init__(self, sources, fonts, vocab, n, seed=0, new_frac=0.5, split="train"):
        self.s, self.fonts, self.n, self.seed, self.new_frac, self.split = sources, fonts, n, seed, new_frac, split
        self.index = {}
        for i, ch in enumerate(vocab):
            if i > 0 and ch not in self.index:
                self.index[ch] = i

    def __len__(self):
        return self.n

    def __getitem__(self, i):
        rng = random.Random(self.seed * 1_000_003 + i)
        is_new = rng.random() < self.new_frac
        text = self.s.new_line(rng, split=self.split)[0] if is_new else self.s.general(rng, self.split)
        text = text.strip() or "の"
        img = render_line(text, self.fonts, rng)
        label = [self.index[c] for c in text if c in self.index]
        return ocrlib.preprocess(img), np.array(label, np.int64), is_new


def collate(batch):
    import torch
    W = max(x.shape[2] for x, _, _ in batch)
    xs = torch.zeros(len(batch), 3, 48, W)
    for i, (x, _, _) in enumerate(batch):
        xs[i, :, :, :x.shape[2]] = torch.from_numpy(x)
    labels = torch.cat([torch.from_numpy(l) for _, l, _ in batch])
    lens = torch.tensor([len(l) for _, l, _ in batch])
    isnew = torch.tensor([n for _, _, n in batch])
    return xs, labels, lens, isnew


def dump_eval(sources, fonts, vocab, out_dir, n_general, n_new, seed=777, n_rare=0):
    """Held-out eval set: PNGs + labels.tsv (name<TAB>kind<TAB>kanji<TAB>text). Uses the val sentence split."""
    import os
    os.makedirs(out_dir, exist_ok=True)
    rng = random.Random(seed)
    rows = []
    for i in range(n_general):
        t = sources.general(rng, "val").strip()
        rows.append((f"g{i:04d}", "general", "", t, render_line(t, fonts, rng)))
    for i in range(n_new):
        k = sources.new_kanji[i % len(sources.new_kanji)]
        t, k = sources.new_line(rng, kanji=k, split="val")
        rows.append((f"n{i:04d}", "new", k, t, render_line(t, fonts, rng)))
    # rare: random symbols from across the ORIGINAL dictionary (old classes only), covered by Noto Sans CJK JP;
    # probes that old rows far from Tanaka's vocabulary still decode (regression guard).
    cov = set.intersection(*[f[2] for f in fonts[:1]]) if fonts else set()
    pool = [c for c in vocab[1:18709] if ord(c) in cov and c != " "]
    for i in range(n_rare):
        t = "".join(rng.choice(pool) for _ in range(rng.randint(6, 12)))
        rows.append((f"r{i:04d}", "rare", "", t, render_line(t, fonts, rng)))
    with open(os.path.join(out_dir, "labels.tsv"), "w", encoding="utf-8") as f:
        for name, kind, k, t, im in rows:
            im.save(os.path.join(out_dir, name + ".png"))
            f.write(f"{name}\t{kind}\t{k}\t{t}\n")
    return len(rows)
