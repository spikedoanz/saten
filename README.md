# Saten

A lean, low-latency Android Japanese OCR overlay fork of [Anurag-Raut/Gaten](https://github.com/Anurag-Raut/Gaten) (GPL-3.0-or-later), built for gaming handhelds (AYN Thor) and Android phones (Pixel 9).

## Highlights

- **~8× faster end-to-end (~1.8 s → ~220 ms on AYN Thor):** Eliminated capture, UI, and dictionary stalls by preloading engines in the background, overlapping detection/OCR/annotation with window creation, caching dictionary lookups, and removing transition delays.
- **GPU-accelerated OCR via tinygrad OpenCL (~4× faster):** Runs PP-OCRv6 directly on mobile GPUs (Adreno 740 / Mali-G715) with FP16 texture kernels and multi-line strip batching—~90 ms full-width / ~173 ms for 4 lines on Adreno 740 (and ~344 ms on Pixel 9 Mali-G715) with zero accuracy loss.
- **Low-key handheld UX:** Translucent AssistiveTouch-style trigger (tap to scan, hold for Quick Settings), square dimmed word regions, translucent contextual furigana anchored to glyph positions, compact single-word popup with 1-tap AnkiDroid export, and fullscreen preservation.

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

adb shell mkdir -p /sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad
adb push ./tg_ppocr_fast/model.tgcl ./tg_ppocr_fast/weights.bin /path/to/dict.txt \
    /sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad/
adb shell chmod 755 /sdcard/Android/data/com.gaten/files/pp-ocr \
    /sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad
```

## License

GPL-3.0-or-later (see [LICENSE](LICENSE) and [NOTICE](NOTICE)).
