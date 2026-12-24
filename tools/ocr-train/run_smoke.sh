#!/usr/bin/env bash
# End-to-end feasibility smoke test. Everything lives under $W (default ~/gaten-ocr-train, NOT /tmp: tmpfs).
# Needs the Gaten main checkout's generated dictionaries (jmdict.sqlite / examples.sqlite) and PpOcr assets.
set -euo pipefail
cd "$(dirname "$0")"
W=${W:-$HOME/gaten-ocr-train}
GATEN=${GATEN:-$HOME/Projects/gaten}                      # checkout that has built the dictionaries
A=$GATEN/app/src/main/assets/db; P=$GATEN/ppocr/src/main/assets/pp-ocr/medium
HF=https://huggingface.co/PaddlePaddle/PP-OCRv6_medium_rec_safetensors/resolve/024cad6a831de75c2c3c26e711ba8c4a82ccd24b
STEPS=${STEPS:-800}

mkdir -p "$W/hf_medium"
[ -d "$W/venv" ] || { uv venv --python 3.12 "$W/venv"
  uv pip install --python "$W/venv/bin/python" torch==2.11.0 --index-url https://download.pytorch.org/whl/cu128   # cu128 wheels carry sm_120 (Blackwell)
  uv pip install --python "$W/venv/bin/python" -r requirements.txt; }
source "$W/venv/bin/activate"
# trainable weights: pinned safetensors export of PP-OCRv6 medium rec (CTC-only head, Apache-2.0)
for f in config.json model.safetensors preprocessor_config.json; do [ -f "$W/hf_medium/$f" ] || curl -sL "$HF/$f" -o "$W/hf_medium/$f"; done

python -I 01_missing_kanji.py "$P/dict.txt" "$A/jmdict.sqlite" "$A/examples.sqlite" "$W/missing_kanji.json"
python 02_extend_dict.py "$P/dict.txt" "$W/missing_kanji.json" "$W/dict_ext.txt"
python 02_make_eval.py "$W/dict_ext.txt" "$A/jmdict.sqlite" "$A/examples.sqlite" "$W/missing_kanji.json" "$W/eval" 300 498 400

echo "== BEFORE (original app model)"; python 05_eval_ort.py "$P/rec.onnx" "$P/dict.txt" "$W/eval" --show 躾凧鯵
python 03_train.py --hf-dir "$W/hf_medium" --dict "$P/dict.txt" --dict-ext "$W/dict_ext.txt" \
  --jmdict "$A/jmdict.sqlite" --examples "$A/examples.sqlite" --missing "$W/missing_kanji.json" \
  --out "$W/run_smoke" --steps "$STEPS" --batch 32
python 04_export_onnx.py "$W/run_smoke" "$W/run_smoke/rec_ext.onnx" 17
echo "== AFTER (fine-tuned, 18959 classes)"; python 05_eval_ort.py "$W/run_smoke/rec_ext.onnx" "$W/run_smoke/dict.txt" "$W/eval" --show 躾凧鯵
