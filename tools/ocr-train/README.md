# ocr-train: extend PP-OCRv6 medium rec with the missing Japanese kanji (phase 0 spike)

Feasibility spike. Not a quality result, not wired into the app. Datasets, checkpoints and models are
**not** committed; everything lives outside the repo under `~/gaten-ocr-train` (not `/tmp`, which is tmpfs).

## Findings

**Trainable weights exist.** `PaddlePaddle/PP-OCRv6_medium_rec_safetensors` @
`024cad6a831de75c2c3c26e711ba8c4a82ccd24b` (Apache-2.0, 76,741,720 B `model.safetensors`, `config.json` with
`head_out_channels: 18710`) is the CTC-only network (backbone `model.*`, SVTR encoder + `head.head` Linear 192→18710),
loadable by `transformers>=5.25` (`PPOCRV6SmallRecForTextRecognition`). Its output equals the app's ONNX to 2.3e-5
(max abs diff, probabilities). Also published: official Paddle training checkpoint
`https://paddle-model-ecology.bj.bcebos.com/paddlex/official_pretrained_model/PP-OCRv6_medium_rec_pretrained.pdparams`
(232,651,336 B, includes the NRTR aux head; a pickle, so not loaded here) and the training config
`PaddleOCR@dab3fe35379033fdcb2d0e9572fac0b36c9a9ebf: configs/rec/PP-OCRv6/PP-OCRv6_medium_rec.yml`
(MultiHead CTC+NRTR, `character_dict_path: ppocrv6_dict.txt`, `use_space_char: true`, Adam lr 5e-4 cosine, `MultiScaleDataSet`
48x320, `RecConAug`/`RecAug`).

**Recommended path: (b′) PyTorch from the safetensors weights** (no onnx2torch needed, no Paddle). Reasons: the
weights load natively, torch 2.11+cu128 runs sm_120 out of the box, the ONNX re-export keeps the exact input/output
contract, the NRTR aux head is not needed (the app is CTC only). Path (a) Paddle is possible (`paddlepaddle-gpu` 3.4.0
cu129/cu130 cp312 wheels exist on paddlepaddle.org.cn; Blackwell support not verified here) but adds a second framework and
a pickle checkpoint, with no benefit for a CTC-only fine-tune. onnx2torch was not tried: unnecessary.

## What the smoke test does

1. `01_missing_kanji.py`: kanji in JMdict/Tanaka absent from `dict.txt` → 279 (65 in common words). `02_extend_dict.py` keeps the
   **249 BMP CJK ones (U+3400..U+9FFF)**, the brief's number (the other 30 are astral/compat forms).
2. `exthead.py`: classifier 18710 → 18959. **Layout: 0 blank | 1..18708 dict | 18709..18957 NEW | 18958 space.** The app builds
   its vocab as `blank + dict.txt lines + " "`, so the new symbols must be *appended to dict.txt* and the old space row moves
   from class 18709 to 18958 (done in `ExtHead.full_weight_bias`). Old rows copied exactly; new rows = mean of dictionary
   rows + noise, bias = min(old bias) − 1 so they cannot steal probability before training.
3. `synth.py`: on-the-fly line renderer (all `fc-list :lang=ja` faces: 21 faces of Noto Sans/Serif CJK JP + Source Han Serif JP, colours, dark mode, downscale, blur, noise).
   Text: Tanaka sentence windows (held-out 1/20 by id) and JMdict kanji terms containing a new kanji, bare or in context.
   Tanaka itself contains only 4 of the 249, so JMdict words are the only text source for the rest.
4. `03_train.py`: backbone frozen; trainable = new head rows (lr 3e-3), SVTR encoder (lr 1e-4), old head rows frozen; CTC loss
   (blank 0, bf16 autocast, T = W/8) + KL distillation from the frozen original model on general lines (old classes only).
   Saves a transformers dir (config + safetensors + `dict.txt`).
5. `04_export_onnx.py`: `x` float32 [N,3,48,W] → `fetch_name_0` float32 [N,T,18959] (softmax, like the original), dynamic N/W/T.
6. `05_eval_ort.py`: onnxruntime with `ocrlib.preprocess`/`ctc_decode`, a literal port of `PpOcrEngine.kt` (bilinear resize to
   48 x ceil(48w/h) clamped to 320..1280, planar BGR, px*2/255-1, zero right padding; greedy CTC, drop 0, collapse repeats).
   Caveat: PIL bilinear ≠ Android `createScaledBitmap` bit for bit.

Reproduce (about 5 min incl. env install; needs the main checkout's generated `jmdict.sqlite`/`examples.sqlite`):

```
cd tools/ocr-train && GATEN=~/Projects/gaten W=~/gaten-ocr-train ./run_smoke.sh
```
Scripts that read downloaded/untrusted data and need no local imports run under `python -I`; the others import siblings
(`ocrlib`, `synth`, `exthead`) so they run without `-I`.

## Smoke results (RTX 5070 Ti, torch 2.11.0+cu128, 800 steps, batch 32, 61 s, GPU 96–99 % util, peak torch alloc 2.3 GB)

Loss (CTC): step 1 **1.578** → step 160 0.032 → step 800 **0.004**. Held-out synthetic eval, app preprocessing, ORT CPU:

| set (n) | original (18710 cls) | fine-tuned (18959 cls) | head-only ablation (encoder frozen) |
| --- | --- | --- | --- |
| general Tanaka val lines (300) CER | 0.10 % | **0.00 %** | 0.10 % |
| rare: random dict symbols (400) CER | 21.47 % | 24.00 % | 24.44 % |
| new-kanji lines (498) CER | 15.58 % | **0.32 %** | 1.92 % |
| new-kanji recall (target kanji in output) | 0 / 498 | **494 / 498**, 249/249 kanji hit | 498 / 498 |

`躾です` → before `りです`, after `躾です`; `…追っていた凧ないこ`: before drops 凧, after correct; `鯵`: before `鰺`, after `鯵`.
Exported graph: input `x` `['N',3,48,'W']` float32, output `fetch_name_0` `['N','T',18959]` float32 (original: `…,18710`), ONNX vs torch
max diff 4.2e-5, ir 8 / opset 17 (original ir 6 / opset 11; ORT Android 1.31 is fine with that), 76,757,745 B (+0.2 MB), CPU
latency identical to the original (12 ms @ W=320, 44 ms @ W=1280, 4 threads).

Honest reading: this is in-distribution (same fonts and text sources as training) so 99 % is optimistic. The one real warning is
the *rare* set: +2.5 pt CER, and the head-only ablation shows it comes from the new classes competing with look-alike rare
chars (迍→迚, 簑→簔, 潛→濳 …), not from encoder drift. The real run must include rare-symbol and non-Japanese replay.

## Estimate for the real run

* Throughput (this box): 0.09 s/step at batch 32 with the backbone frozen (~350 lines/s, dataloader 12 workers),
  0.14 s/step with the backbone unfrozen (7.7 GB). Rendering is CPU-bound only above ~1000 lines/s.
* Data (rendered on the fly; no stored images): ~150 k new-kanji lines (≥600 per kanji, ≥1000 for the 65 common-word ones;
  varied fonts/sizes/contexts), ~600 k general Japanese lines, ~150 k replay lines (random dict symbols, Chinese, Latin,
  digits, kana runs) ⇒ ~0.9 M lines/epoch, ~4 epochs = 3.6 M samples ⇒ **~3–4 GPU-hours**; with two or three reruns/ablations
  budget **8–12 GPU-hours**. Stage A (head + encoder, backbone frozen) then optionally stage B (unfreeze backbone, lr 2e-5).
* Regression guards: keep old rows frozen or ≤1e-5 lr; KL distillation to the original model on non-new lines (also on replay lines);
  mixed batches (≈25 % new-kanji lines); evaluate the original and the new model on a fixed held-out set per release: general
  (Tanaka val + a second corpus), rare/Chinese/Latin, real Android screenshots (not available yet), per-new-kanji recall, and
  new-class false-positive rate on general text; gate on "general CER not worse than +0.05 pt".
* Better new-row init (not done): average the teacher's old-class rows weighted by its softmax on frames of the new kanji.
* Needs: more fonts (only two families locally; the real target is Android system Noto Sans CJK JP, which we have, plus a few OFL
  faces: M PLUS, BIZ UD, Zen, Kosugi), held-out fonts for evaluation, a larger text corpus than Tanaka, a handful of real
  screenshots with the new kanji.
* Final size: 76.76 MB ONNX (+0.2 MB), `dict.txt` 75,943 B (+996 B); pack +~0.2 MB.

## App-side changes (when shipped)

* `dict.txt`: **append** the 249 lines (order is the class id). Space stays last automatically (`PpOcrVocabulary`).
* GitHub release assets for `rec.onnx` and `dict.txt` (the dict is no longer the upstream PaddleOCR file).
* `ppocr/build.gradle.kts`: new `url`, `sha256`, `size` for `rec.onnx` and `dict.txt` (the `det.onnx` entry is unchanged).
* `app/.../ocr/PpOcrModel.kt`: `PackFile` sizes for `rec.onnx` and `dict.txt` (+ KDoc 18710 → 18959); `PpOcrEngine.kt` comment only
  (its graph check compares output classes with `vocab.size`, which already matches); `PpOcrTest.kt` hard-codes 18710 and needs updating.
* `docs/ocr-engines.md` (pinned sources, graph contract: 18959 = blank + 18,957 symbols + space) and `NOTICE` (modified-work notice per Apache-2.0 §4(b)).
* Logits per step grow 1.3 % (18959 vs 18710); latency unchanged.

## Licences

* PP-OCRv6 weights and PaddleOCR: Apache-2.0 (HF model cards `license:apache-2.0`; PaddleOCR repo Apache-2.0 per GitHub). A fine-tuned
  derivative may be redistributed with the licence, attribution and a statement of changes.
* Fonts: Noto Sans/Serif CJK (`noto-fonts-cjk` 20240730-1) and Source Han Serif JP (`adobe-source-han-serif-jp-fonts` 2.003-2) are SIL OFL 1.1
  (licence files shipped in the Arch packages); OFL allows use and embedding, rendered images carry no licence obligation, and the fonts are never
  redistributed. Any additional faces must be checked individually (avoid proprietary Yu/Hiragino/MS fonts).
* Corpora: the app's own builds of JMdict/JMnedict (EDRDG) and the Tanaka Corpus are listed in `NOTICE` as CC BY-SA 4.0. Training only renders
  their text into images; whether weights trained on CC BY-SA text are an "adaptation" is legally unsettled. Low practical risk (Gaten is GPL-3.0-or-later and
  already attributes both), but record it and attribute in `NOTICE`; this is not legal advice. Public-domain text (Aozora Bunko) is the clean option for the bulk of general lines.

## Risks / unknowns

* Synthetic-only evidence; real screenshots (anti-aliasing, UI chrome, vertical text, manga fonts) untested. ML Kit remains the fallback.
* Rare-symbol drift (see above) and look-alike confusions between new kanji and existing variants (鯵/鰺, 欝/鬱, 﨑/崎) are the main accuracy risk.
* Only 249 kanji and ~3 words each for the rarest; context diversity is limited by JMdict. Heavier font/size variety mitigates glyph overfitting, not word-context overfitting.
* The unfrozen-backbone path was only timed (200 steps), not evaluated; the batch-128 timing was not obtained.
* Export uses opset 17/IR 8: confirm on-device with ORT 1.31 (not done here; no Android run).
* Paddle (path a) was not installed or run.

## v1 training & release (`run_v1.sh`)

The full v1 pipeline extends the Phase 0 spike with 258 public-domain Aozora Bunko works (`aozora_works_used.tsv`), 29 training / 12 held-out OFL & Apache-2.0 fonts (`fonts_manifest.txt` + system Noto/Source Han CJK), modern web/chat punctuation and Aozora punctuation-normalisation variants (`vlib.py`), stronger KL distillation (`--kl 3.0` on `~isnew` lines, 14,000 steps, batch 64), frozen held-out evaluation suites (`evalv1`), eval-DB + real-screenshot checks, and gate verification (`15_gates.py`).

Configure paths via environment variables (never store data, checkpoints, or models inside the repo):

```bash
cd tools/ocr-train
GATEN=/path/to/gaten W=~/gaten-ocr-train EVALDB=/path/to/ocr-eval REAL_SCREENSHOT=/path/to/comment.jpg RUN=r3 ./run_v1.sh
```

See [RESULTS-v1.md](RESULTS-v1.md) for baseline vs `r1` vs `r3` metrics and contamination notes.
