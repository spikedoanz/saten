# Gaten Japanese OCR v1 Training Results

## Summary

Gaten OCR v1 extends `PaddlePaddle/PP-OCRv6_medium_rec_safetensors` (`024cad6a831de75c2c3c26e711ba8c4a82ccd24b`) from 18,710 to 18,959 classes by appending 249 missing BMP JMdict kanji (`U+3400..U+9FFF`, IDs `18709..18957`, space class moved to `18958`) and fine-tuning the new head rows (`lr=3e-3`) + SVTR encoder (`lr=1e-4`, backbone and old head rows frozen, 1.24M trainable params) with CTC + KL distillation (`batch=64`, `seed=1`).

- **Run `r1`** (12,000 steps, `kl=1.0`, Aozora + JMdict without modern/ASCII punctuation variants) hit 99.58% new-kanji recall on held-out fonts, but regressed on `f_modern` (CER `8.712% -> 10.096%`) and the real dark-mode YouTube comment screenshot (`3/4 -> 2/4` normalised exact), dropping/collapsing `.` (`265 -> 349` errors), `(` (`1 -> 92`), `)` (`4 -> 80`), `!` (`17 -> 108`), `?` (`12 -> 78`), `m` (`3 -> 27`), `～` (`14 -> 35`), and `_` (`46 -> 61`) toward fullwidth Aozora punctuation (`（`, `）`, `！`, `？`, `…`, `〜`, `ｍ`) or `blank`. In `r1`'s training stream, `.`, `!`, `?`, `(`, `)`, `~`, `_`, `^` all had `0.000%` frequency while Aozora supplied thousands of `！`, `？`, `（`, `）`, `…`.
- **Run `r3`** (14,000 steps from base weights, `kl=3.0` on all `~isnew` lines, updated `vlib.py` mix with 10% `aozora_modern` + 12% `modern` trained with CTC + KL, rendering ellipses both as U+2026 `…` and baseline dots `...`/`..`/`.....`) passed **all 12 gates**.

## Gate & Suite Comparison (`baseline` vs `r1` vs `r3`)

| Gate / Suite | Baseline (18,710) | `r1` | `r3` (final) | Gate | `r3` Status |
| --- | ---: | ---: | ---: | --- | --- |
| `a_new` recall (946, held-out fonts) | 0.00% | 99.58% | **99.37%** | >= 95% | PASS |
| `a_new` CER / zero-hit kanji | 10.85% / 237 | 0.35% / 0 | **0.49% / 0** | — | — |
| `a_fallback` recall (48, Noto Sans) | 0.00% | 100.00% | **100.00%** | — | — |
| `e_phone_new` recall / CER (572) | 0.00% / 11.30% | 97.03% / 1.19% | **96.85% / 1.37%** | — | — |
| `b_general` CER (2,500) | 0.917% | 0.167% | **0.419%** | <= base + 0.05 pp | PASS |
| `e_phone_gen` CER (1,500) | 1.966% | 0.853% | **1.043%** | <= base + 0.05 pp | PASS |
| `f_modern` CER (800) | 8.712% | 10.096% (FAIL) | **5.465%** | <= base + 0.05 pp | PASS |
| `c_rare` old rare CER (1,000) | 10.394% | 7.238% | **7.974%** | <= base + 0.30 pp | PASS |
| `d_pairs` acc all / old / new (917) | 40.5% / 84.5% / 0.0% | 95.1% / 90.0% / 99.8% | **94.5% / 88.8% / 99.8%** | >= base (all & old) | PASS |
| Real screenshot `躾` line | FAIL (`けられて`) | PASS | **PASS** | exact | PASS |
| Real screenshot 4/4 (normalised) | 3/4 | 2/4 (FAIL) | **4/4** | >= max(base, 4) | PASS |
| Eval-DB micro CER (453 lines) | 9.71% | 0.27% | **0.24%** | < base | PASS |
| Eval-DB rare-kanji hit | 17 / 295 | 291 / 295 | **289 / 295** | > base | PASS |
| `rec.onnx` size (bytes) | 76,554,979 | 76,757,745 | **76,757,745** | <= +1 MiB | PASS |
| CPU latency W=320 / W=1280 (ms) | 11.73 / 45.78 | 11.58 / 45.22 | **11.67 / 45.52** | <= +10% | PASS |

### Real Comment Screenshot (`real-youtube-dark-001`)

| Line | Truth | Baseline | `r1` | `r3` |
| --- | --- | --- | --- | --- |
| 0 | `たおちゃんは本当に育ちが良いんだろうな…` | `...` (norm exact) | dropped (FAIL) | `..` (norm exact) |
| 1 | `子供の頃から躾けられてないとこうはならな` | `けられて` (FAIL) | exact | exact |
| 2 | `い気がする…親御さんも素敵な方なんだろう` | `...` (norm exact) | `.` (FAIL) | `...` (norm exact) |
| 3 | `な` | exact | exact | exact |

### ONNX Contract (`14_check_contract.py`)

- Input `x`: `tensor(float)`, rank 4 `[N, 3, 48, W]` (static `3`, `48`; dynamic batch/width).
- Output `fetch_name_0`: `tensor(float)`, rank 3 `[N, T, 18959]` (18,708 unchanged original dict lines + 249 appended BMP kanji + blank + space).

### Contamination Note

In `tools/ocr-eval/cases`, 414 of 415 cases are synthetic renderings using training font families (`Noto Sans CJK JP`, `Noto Serif CJK JP`, `Source Han Serif JP`), and 244 of 268 (`91.0%`) `rare-word` lines appear in the JMdict training term pool (`T.terms_train`). Thus the eval-DB metrics (`0.24%` micro CER, `289/295` rare kanji hit) are weak, in-distribution evidence; the held-out-font `evalv1` suites (5 unseen font families + held-out Aozora works + 1/4 held-out JMdict words) and the real YouTube comment screenshot are the primary generalization evidence.
