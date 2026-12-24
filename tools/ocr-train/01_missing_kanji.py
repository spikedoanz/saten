#!/usr/bin/env python3
"""List kanji used by JMdict (and the Tanaka sentences) that the PP-OCRv6 dictionary lacks.

usage: python -I 01_missing_kanji.py DICT.txt JMDICT.sqlite EXAMPLES.sqlite OUT.json
Reads the app's own dictionary builds (read-only). Output: ordered list of missing kanji,
most useful first (common-word membership, then Tanaka frequency, then JMdict frequency).
"""
import collections, json, sqlite3, sys

def is_kanji(ch):
    o = ord(ch)
    return (0x4E00 <= o <= 0x9FFF) or (0x3400 <= o <= 0x4DBF) or (0x20000 <= o <= 0x2FA1F) or (0xF900 <= o <= 0xFAFF)

def main(dict_path, jm_path, ex_path, out_path):
    have = set(l.rstrip("\n") for l in open(dict_path, encoding="utf-8"))
    ro = lambda p: sqlite3.connect(f"file:{p}?mode=ro", uri=True)
    jm = ro(jm_path)
    in_jm, in_common = collections.Counter(), collections.Counter()
    for kanji, common in jm.execute("select kanji, common from entries where kanji != ''"):
        for term in kanji.split("、") if "、" in kanji else [kanji]:
            for ch in term:
                if is_kanji(ch) and ch not in have:
                    in_jm[ch] += 1
                    if common: in_common[ch] += 1
    # also scan the 'terms' table: entries.kanji may be joined text
    for term, common in jm.execute("select term, common from terms where is_kanji=1"):
        for ch in set(term):
            if is_kanji(ch) and ch not in have:
                in_jm[ch] = max(in_jm[ch], 1)
                if common: in_common[ch] = max(in_common[ch], 1)
    tanaka = collections.Counter()
    for (s,) in ro(ex_path).execute("select japanese from sentences"):
        for ch in s:
            if is_kanji(ch) and ch not in have: tanaka[ch] += 1
    allk = set(in_jm) | set(tanaka)
    rows = sorted(allk, key=lambda c: (-(in_common[c] > 0), -tanaka[c], -in_jm[c], c))
    out = [{"ch": c, "cp": f"U+{ord(c):04X}", "jmdict_entries": in_jm[c], "common_entries": in_common[c], "tanaka": tanaka[c]} for c in rows]
    json.dump(out, open(out_path, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(f"dict symbols: {len(have)}; missing kanji: {len(rows)}; with a common-word entry: {sum(1 for c in rows if in_common[c])}; in Tanaka: {sum(1 for c in rows if tanaka[c])}")
    print("top 40:", "".join(rows[:40]))

if __name__ == "__main__":
    main(*sys.argv[1:5])
