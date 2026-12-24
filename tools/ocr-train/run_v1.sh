#!/usr/bin/env bash
# Reproduce Gaten OCR model v1 end to end (about 1.5 h on an RTX 5070 Ti incl. ~25 min of training).
# Everything lives under $W (default ~/gaten-ocr-train, NOT /tmp: tmpfs). Needs: uv, a CUDA GPU (torch cu128), the Gaten main checkout
# (jmdict.sqlite built, ppocr assets) and the system fonts noto-fonts-cjk + adobe-source-han-serif-jp-fonts (Arch package names).
# Steps already covered by run_smoke.sh (venv, HF weights, missing kanji, dict_ext) are reused from there.
# Training is seeded (--seed 1) but CUDA/bf16 kernels are not bit-deterministic: a re-run reproduces the recipe and the metrics to within
# run-to-run noise, not the exact bytes. The released rec.onnx is identified by its SHA-256 in release-v1/SHA256SUMS.
set -euo pipefail
cd "$(dirname "$0")"
W=${W:-$HOME/gaten-ocr-train}; GATEN=${GATEN:-$(cd ../.. && pwd)}
P=$GATEN/ppocr/src/main/assets/pp-ocr/medium; J=$GATEN/app/src/main/assets/db/jmdict.sqlite
EVALDB=${EVALDB:-$GATEN/tools/ocr-eval}     # read-only eval database (cases + scorer)
RUN=${RUN:-r3}; PY=$W/venv/bin/python
[ -f "$W/dict_ext.txt" ] || { echo "run ./run_smoke.sh first (venv, weights, dict_ext.txt, missing_kanji.json)"; exit 1; }

# 1. fonts (SIL OFL / Apache-2.0 only), pinned google/fonts commit; see fonts_manifest.txt
SHA=38f49ace70adb7c6cfa5953562eba3fd59a01cb7; mkdir -p "$W/fonts"
while read -r f; do b=$(basename "$f"); [ -s "$W/fonts/$b" ] || curl -sfL "https://raw.githubusercontent.com/google/fonts/$SHA/$f" -o "$W/fonts/$b"; done < fonts_manifest.txt
# 2. public-domain Aozora Bunko text: the fixed list of 258 works in aozora_works_used.tsv (modern orthography, both copyright flags "なし")
mkdir -p "$W/aozora/raw"
[ -s "$W/aozora/list_person_all_extended_utf8.csv" ] || { curl -sfL https://www.aozora.gr.jp/index_pages/list_person_all_extended_utf8.zip -o "$W/aozora/list.zip" && (cd "$W/aozora" && unzip -oq list.zip); }
while IFS=$'\t' read -r id title author url; do [ -s "$W/aozora/raw/$id.zip" ] || { curl -sfL "$url" -o "$W/aozora/raw/$id.zip"; sleep 0.3; }; done < aozora_works_used.tsv
cp aozora_works_used.tsv "$W/aozora/works_used.tsv"
$PY -I 07_build_corpus.py "$W/aozora" "$W/dict_ext.txt" "$W/corpus"
# 3. look-alike neighbours of the new kanji, frozen held-out suites
$PY 08_neighbors.py "$W/dict_ext.txt" "$W/missing_kanji.json" "$W/neighbors.json"
$PY 09_make_suites.py "$W/dict_ext.txt" "$W/missing_kanji.json" "$W/neighbors.json" "$J" "$W/evalv1"
# 4. baseline (original app model)
mkdir -p "$W/results"
$PY 10_eval_suites.py "$P/rec.onnx" "$P/dict.txt" "$W/evalv1" "$W/results/baseline_suites.json" --hyps "$W/results/baseline_hyps.jsonl"
PYTHONDONTWRITEBYTECODE=1 $PY 11_eval_db.py "$P/rec.onnx" "$P/dict.txt" "$W/results/baseline_db.json" --tools "$EVALDB"
$PY 12_latency.py "$P/rec.onnx" > "$W/results/baseline_lat.json"
# 5. train (final recipe; 12k steps x batch 64, ~25 min), export, evaluate, gate
$PY 13_train_v1.py --out "$W/runs/$RUN" --steps 14000 --batch 64 --kl 3.0 --seed 1
$PY 04_export_onnx.py "$W/runs/$RUN" "$W/runs/$RUN/rec.onnx" 17
$PY 14_check_contract.py "$P/rec.onnx" "$P/dict.txt" "$W/runs/$RUN/rec.onnx" "$W/runs/$RUN/dict.txt"
$PY 10_eval_suites.py "$W/runs/$RUN/rec.onnx" "$W/runs/$RUN/dict.txt" "$W/evalv1" "$W/results/${RUN}_suites.json" --hyps "$W/results/${RUN}_hyps.jsonl"
PYTHONDONTWRITEBYTECODE=1 $PY 11_eval_db.py "$W/runs/$RUN/rec.onnx" "$W/runs/$RUN/dict.txt" "$W/results/${RUN}_db.json" --tools "$EVALDB"
$PY 12_latency.py "$W/runs/$RUN/rec.onnx" > "$W/results/${RUN}_lat.json"
$PY 15_gates.py "$W/results" baseline "$RUN" "$W/results/${RUN}_metrics.json" "$W/runs/$RUN/rec.onnx" "$P/rec.onnx"
