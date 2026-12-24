# ocr-eval — score OCR models on the same Japanese screen images

Every run is kept (`runs/*.jsonl`), so the folder grows into a database that says which model is
best overall and per category (tag). Scoring happens at report time from raw predictions, so scoring
rules can change and old runs re-score.

```
tools/ocr-eval/
  cases/<case-id>/image.(png|jpg) + case.json   one folder per case
  ocr_eval/                                     the package (python -m ocr_eval ...)
    adapters/                                   one small file per model
    generate.py  score.py  report.py  runner.py  phone.py
  runs/<UTC>__<model>__<version>.jsonl          every run: header (app commit, case-set hash) + raw predictions
  phone_run.sh                                  ML Kit on the phone (install + instrument + pull + score + report)
  ../../app/src/androidTest/.../OcrEvalTest.kt  the instrumented ML Kit runner
```

## Setup (once)

```
cd tools/ocr-eval
python3 -m venv .venv && .venv/bin/pip install torch --index-url https://download.pytorch.org/whl/cpu
.venv/bin/pip install -r requirements.txt
```
`.venv` is gitignored. manga-ocr downloads its Hugging Face model (~450 MB, to `~/.cache/huggingface`)
on first use. PP-OCR needs `rec.onnx` + `dict.txt`: the worktree copy if present, else
`$GATEN_MAIN` (default `/home/Qui/Projects/gaten`), or point `OCR_EVAL_PPOCR_DIR` at a folder.
Tesseract is used if the `tesseract` binary and `jpn` traineddata are installed, otherwise skipped
with a note. All commands below run from `tools/ocr-eval`.

## Run

```
.venv/bin/python -m ocr_eval run --models ppocr_v6_medium,manga_ocr,tesseract_jpn   # host models
tools/ocr-eval/phone_run.sh                                                         # ML Kit on the phone
.venv/bin/python -m ocr_eval report                                                 # scoreboard
```
Useful flags: `--tags rare-kanji`, `--limit 20`, `--modes line` (line crops only) / `full`,
`--cases DIR` (e.g. a larger local set). `python -m ocr_eval list` prints the case count and the
case-set hash.

**Modes.** `line`: the image is cropped by the ground-truth box (padded 10% of its height like the
app's `LineCrop`) and the model reads that crop. `full`: the model gets the whole image and finds
lines itself (tesseract, ML Kit); predicted lines are handed to the truth line they overlap most.
PP-OCR and manga-ocr are recognisers only, so they run `line` mode.

### Phone run
`phone_run.sh` installs with `./gradlew :app:installDebug :app:installDebugAndroidTest`, pushes the
cases to `/sdcard/Android/data/com.gaten/files/ocr_eval`, runs
`adb shell am instrument -w -e class com.gaten.app.ocr.OcrEvalTest`, pulls `results.json`, imports it
as an `mlkit` run and prints the scoreboard. Serial: `ADB_SERIAL` (default `ZA222WGJPP`). It never
uses `connectedAndroidTest` (uninstalls the app, wiping its data) and never calls `adb uninstall`
or `pm clear`. The instrumented test is skipped when no manifest was pushed, so a normal
instrumented run ignores it.

## Add a case
Make `cases/<id>/image.png` (or `.jpg`) and `case.json`:
```json
{"id": "my-case", "tags": ["real", "screenshot", "dark-mode", "rare-kanji"],
 "source": "where it came from", "notes": "anything useful",
 "lines": [
  {"text": "子供の頃から躾けられてないと", "box": [167, 323, 1150, 382], "hard": ["躾"],
   "targets": [{"start": 6, "end": 11, "surface": "躾けられて", "headword": "躾ける"}]}
 ]}
```
- `lines[].text` is the correct text; `box` is `[x0,y0,x1,y1]` in image pixels (needed for `line`
  mode and for assigning full-image output; without it the whole image is one line).
- `hard`: kanji in that line scored as "rare-kanji hit rate" (each occurrence must be read correctly).
- `targets`: `[start,end)` character span in the line. Hit = the recognised span equals `surface`, so
  the dictionary would resolve `headword`.
- Tags drive the per-tag breakdowns; use `rare-kanji`, `kokuji`, `dark-mode`, `light-mode`,
  `screenshot`, `synthetic`, `youtube`, `real`, `dim`, `jpeg`, `scaled`, `sans`, `serif`, ...
- Bump nothing: the case-set hash changes by itself, and the report flags runs made on an older set.

### The synthetic set
`python -m ocr_eval.generate` (re)writes only `syn-*` folders in `cases/`, deterministically from
`--seed`. Lines are Tanaka sentences and JMdict words rendered with the Noto Sans/Serif CJK JP and
Source Han Serif JP fonts, dark/light themes, dim grey text, slight scaling and JPEG. Every JMdict kanji missing from
PP-OCR's `dict.txt` (plus 躾呟凧燵鯵縺鬱薔齟麒顰) that an installed font can draw gets at least one line. A
larger local set: `python -m ocr_eval.generate --scale large --out cases_large` (gitignored), then
`run --cases cases_large`. It reads `examples.sqlite` / `jmdict.sqlite` from the worktree or `$GATEN_MAIN`.

## Add a model
Create `ocr_eval/adapters/<name>.py` with a class extending `Adapter` (`adapters/base.py`):
`name`, `modes`, `available()` (return a skip reason or None), `version()`, `load()`,
`recognize_line(PIL image) -> str`, optionally `detect_full(image) -> [FullLine]` and
`can_output(ch)` (False when the char is structurally outside the model's vocabulary). Register it in
`adapters/__init__.py`, then `python -m ocr_eval run --models <name>`.

## Read the scoreboard
- **mean CER**: per-line edit distance / truth length, averaged (micro CER weights by length). Lower is better.
- **exact line**: share of lines read perfectly (whitespace ignored, `...` folded to `…`).
- **rare-kanji hit**: of the `hard` characters, how many were read correctly in place.
- **target word**: share of `targets` whose span was read exactly right.
- **lines detected**: full-image mode only: predicted lines / truth lines.
- **Per tag**: the same metrics per category. **Hard characters** lists which kanji each model misses
  and what it reads instead, and which characters a model *cannot output at all* (not in its
  vocabulary) — that is where PP-OCRv6's missing 躾 shows up even when nothing else is wrong.
- **Per-line diff**: every line some model got wrong, with each model's reading (`✓` = exact).
- The Markdown goes to stdout; the HTML (all diff rows) goes to `~/.cache/ocr-eval/report.html`, outside the repo.

## Caveats
- The PP host adapter matches `PpOcrEngine.kt` (BGR, height 48, width clamp 320..1280, mean/std 0.5,
  CTC greedy); only the bilinear resampler differs from Android's, so a few readings may differ from the phone.
- Host timings (ms/line) are CPU/laptop numbers; the `mlkit` row is the phone. Do not compare them as speed.
- Latest run per `model@version` is what the scoreboard uses; older runs stay in `runs/` and in the History table.
