#!/usr/bin/env python3
"""Download a modest, deterministic set of public-domain Aozora Bunko works and clean them into one-sentence lines.
Only works with 作品著作権フラグ=なし AND 人物著作権フラグ=なし, modern orthography (新字新仮名), author role 著者.
usage: python -I 06_fetch_aozora.py OUT_DIR [N_WORKS=360] [MAX_PER_AUTHOR=4]
Writes OUT_DIR/raw/*.zip, OUT_DIR/works.tsv (id, title, author, url) and OUT_DIR/lines.txt (cleaned lines, one per line)."""
import csv, io, os, random, re, sys, time, unicodedata, urllib.request, zipfile

out = sys.argv[1]; n_works = int(sys.argv[2]) if len(sys.argv) > 2 else 360; per_author = int(sys.argv[3]) if len(sys.argv) > 3 else 4
os.makedirs(out + "/raw", exist_ok=True)
rows = list(csv.DictReader(open(out + "/list_person_all_extended_utf8.csv", encoding="utf-8-sig")))
cand = [r for r in rows if r["文字遣い種別"] == "新字新仮名" and r["作品著作権フラグ"] == "なし" and r["人物著作権フラグ"] == "なし"
        and r["役割フラグ"] == "著者" and r["テキストファイルURL"].startswith("https://www.aozora.gr.jp/") and r["テキストファイルURL"].endswith(".zip")]
seen, uniq = set(), []
for r in cand:
    if r["作品ID"] not in seen:
        seen.add(r["作品ID"]); uniq.append(r)
rng = random.Random(20261202); rng.shuffle(uniq)
cnt, picked = {}, []
for r in uniq:
    a = r["人物ID"]
    if cnt.get(a, 0) >= per_author: continue
    cnt[a] = cnt.get(a, 0) + 1; picked.append(r)
    if len(picked) >= n_works: break
print(len(uniq), "eligible works,", len(picked), "picked,", len(cnt), "authors")

def clean(txt):
    txt = unicodedata.normalize("NFC", txt)
    parts = re.split(r"-{20,}", txt)           # header block between two dashed rules
    if len(parts) >= 3: txt = "-".join(parts[2:])
    txt = re.sub(r"《[^》]*》", "", txt).replace("｜", "")
    txt = re.sub(r"［＃[^］]*］", "", txt)
    txt = txt.split("底本：")[0]
    return txt

lines = []
with open(out + "/works.tsv", "w", encoding="utf-8") as wf:
    for i, r in enumerate(picked):
        url = r["テキストファイルURL"]; fn = out + "/raw/" + r["作品ID"] + ".zip"
        if not os.path.exists(fn):
            try:
                req = urllib.request.Request(url, headers={"User-Agent": "gaten-ocr-train/1.0"})
                open(fn, "wb").write(urllib.request.urlopen(req, timeout=60).read()); time.sleep(0.3)
            except Exception as e:
                print("fail", url, e); continue
        try:
            z = zipfile.ZipFile(fn); name = next(n for n in z.namelist() if n.endswith(".txt"))
            txt = z.read(name).decode("shift_jis", errors="ignore")
        except Exception as e:
            print("bad", fn, e); continue
        wf.write("\t".join([r["作品ID"], r["作品名"], r["姓"] + r["名"], url]) + "\n")
        for para in clean(txt).splitlines():
            para = para.strip().replace("　", "")
            if len(para) < 4: continue
            # split into sentences at 。！？ keeping the mark; long sentences are windowed by the trainer
            for s in re.findall(r"[^。！？]+[。！？]?[」』）]*", para):
                s = s.strip()
                if len(s) >= 4: lines.append(s)
        if i % 40 == 0: print(i, len(lines), flush=True)
open(out + "/lines.txt", "w", encoding="utf-8").write("\n".join(lines) + "\n")
print("lines", len(lines))
