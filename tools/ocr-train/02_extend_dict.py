#!/usr/bin/env python3
"""Append the new kanji to dict.txt. usage: 02_extend_dict.py DICT.txt MISSING.json OUT_DICT.txt
Only BMP kanji in U+3400..U+9FFF (249 of the 279 missing ones; the rest are SMP / compatibility forms).
New classes get indices 18709..18709+K-1; the space class (always last in the app) moves to 18709+K."""
import json, sys
dict_path, missing, out = sys.argv[1:4]
old = open(dict_path, encoding="utf-8").read().splitlines()
new = [x["ch"] for x in json.load(open(missing, encoding="utf-8")) if 0x3400 <= ord(x["ch"]) <= 0x9FFF]
assert not set(new) & set(old)
open(out, "w", encoding="utf-8", newline="\n").write("\n".join(old + new) + "\n")
print(f"{len(old)} + {len(new)} = {len(old) + len(new)} entries -> {out}; classes = {len(old) + len(new) + 2}")
