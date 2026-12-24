#!/usr/bin/env python3
"""Dump a fixed held-out eval set (PNG + labels.tsv) built from the val split.
usage: python 02_make_eval.py DICT_EXT.txt JMDICT.sqlite EXAMPLES.sqlite MISSING.json OUT_DIR [n_general n_new n_rare]"""
import json, sys
import ocrlib, synth

def main(dict_ext, jm, ex, missing, out, ng="300", nn="300", nr="300"):
    vocab = ocrlib.load_vocab(dict_ext)
    new = [x["ch"] for x in json.load(open(missing, encoding="utf-8")) if 0x3400 <= ord(x["ch"]) <= 0x9FFF]
    src = synth.TextSources(vocab, jm, ex, new)
    fonts = synth.discover_fonts()
    print(len(fonts), "fonts;", len(src.train_sent), "train /", len(src.val_sent), "val sentences;",
          sum(1 for k in new if src.terms[k]), "of", len(new), "new kanji have JMdict terms;", len(src.new_sent), "train sentences with a new kanji")
    print("wrote", synth.dump_eval(src, fonts, vocab, out, int(ng), int(nn), n_rare=int(nr)), "images to", out)

if __name__ == "__main__":
    main(*sys.argv[1:])
