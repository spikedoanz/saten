#!/usr/bin/env python3
"""Clean the fetched Aozora Bunko zips into train/test sentence files. The split is BY WORK (crc32 of the work id), so test
text never shares a work with training text. Only characters in the (extended) dictionary survive; lines with any other char are dropped.
usage: python -I 07_build_corpus.py AOZORA_DIR DICT_EXT.txt OUT_DIR"""
import os, re, sys, unicodedata, zipfile, zlib
aoz, dict_ext, out = sys.argv[1:4]
os.makedirs(out, exist_ok=True)
vocab = set(l.rstrip("\n") for l in open(dict_ext, encoding="utf-8"))
def clean(txt):
    txt = unicodedata.normalize("NFC", txt)
    parts = re.split(r"-{20,}", txt)
    if len(parts) >= 3: txt = "-".join(parts[2:])
    txt = re.sub(r"《[^》]*》", "", txt).replace("｜", "")
    txt = re.sub(r"［＃[^］]*］", "", txt)
    return txt.split("底本：")[0]
tr, te, seen = [], [], set()
works = [l.split("\t")[0] for l in open(aoz + "/works_used.tsv", encoding="utf-8")]
for wid in works:
    fn = f"{aoz}/raw/{wid}.zip"
    try:
        z = zipfile.ZipFile(fn); name = next(n for n in z.namelist() if n.endswith(".txt")); txt = z.read(name).decode("shift_jis", errors="ignore")
    except Exception as e:
        print("bad", fn, e); continue
    dest = te if zlib.crc32(wid.encode()) % 10 == 0 else tr
    for para in clean(txt).splitlines():
        para = para.strip().replace("　", "")
        for s in re.findall(r"[^。！？]+[。！？]?[」』）]*", para):
            s = s.strip()
            if len(s) < 4 or any(c not in vocab for c in s) or s in seen: continue
            seen.add(s); dest.append(s)
open(out + "/train.txt", "w", encoding="utf-8").write("\n".join(tr) + "\n")
open(out + "/test.txt", "w", encoding="utf-8").write("\n".join(te) + "\n")
print("works", len(works), "train lines", len(tr), "test lines", len(te), "chars", sum(map(len, tr)), sum(map(len, te)))
