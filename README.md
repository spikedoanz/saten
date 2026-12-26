# Saten

A lean, low-latency Android Japanese OCR overlay fork of [Anurag-Raut/Gaten](https://github.com/Anurag-Raut/Gaten) (GPL-3.0-or-later).

## Showcase

![Saten Demo](screenshots/demo.webp)

*[Watch full 60 fps video (MP4)](screenshots/saten-demo.mp4)*

| Visual Novel (*Mahoutsukai no Yoru*) | Retro RPG (*Chrono Trigger*) |
| :---: | :---: |
| ![Mahoutsukai no Yoru furigana overlay](screenshots/mahoyo.jpg) | ![Chrono Trigger word popup](screenshots/chrono-trigger.jpg) |

| Web Content (Wikipedia) |
| :---: |
| ![Japanese Wikipedia furigana overlay](screenshots/web.jpg) |

## Highlights

- **~8× faster end-to-end (~1.8 s → ~220 ms):** Eliminated capture, UI, and dictionary stalls by preloading engines in the background, overlapping detection/OCR/annotation with window creation, caching dictionary lookups, and removing transition delays.
- **~4× faster GPU-accelerated OCR via tinygrad OpenCL:** Runs PP-OCRv6 directly on mobile GPUs with FP16 texture kernels and multi-line strip batching with zero accuracy loss.
- **Low-key overlay UX:** Translucent AssistiveTouch-style trigger (tap to scan, hold for Quick Settings), square dimmed word regions, translucent contextual furigana anchored to glyph positions, compact single-word popup with 1-tap AnkiDroid export, and fullscreen preservation.

## Build & Run

Requires JDK 17, Android SDK/NDK, Node.js, and Python 3.

```sh
npm ci

python3 tools/build_jmdict_db.py
python3 tools/build_examples_db.py
python3 tools/build_rtk_db.py

./gradlew :app:assembleDebug -PreactNativeArchitectures=arm64-v8a
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

## Export & Push the tinygrad OCR Bundle

```sh
PYTHONPATH=/path/to/tinygrad python3 tools/export_ppocr_tinygrad.py \
    --onnx /path/to/rec.onnx \
    --out ./tg_ppocr_fast

adb shell mkdir -p /sdcard/Android/data/com.saten/files/pp-ocr/tinygrad
adb push ./tg_ppocr_fast/model.tgcl ./tg_ppocr_fast/weights.bin /path/to/dict.txt \
    /sdcard/Android/data/com.saten/files/pp-ocr/tinygrad/
adb shell chmod 755 /sdcard/Android/data/com.saten/files/pp-ocr \
    /sdcard/Android/data/com.saten/files/pp-ocr/tinygrad
```

## License

GPL-3.0-or-later (see [LICENSE](LICENSE) and [NOTICE](NOTICE)).
