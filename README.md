# Saten

A lean, low-latency Android Japanese OCR overlay fork of [Anurag-Raut/Gaten](https://github.com/Anurag-Raut/Gaten) (GPL-3.0-or-later), built for gaming handhelds (AYN Thor / Snapdragon 8 Gen 2 / Adreno 740) and Android phones (Pixel 9 / Mali-G715).

## Highlights

- **tinygrad OpenCL GPU Backend (`app/src/main/jni/tinygrad/`, `tools/export_ppocr_tinygrad.py`):** Ahead-of-time compiles PP-OCRv6 Medium (`rec.onnx`) via [tinygrad](https://github.com/tinygrad/tinygrad) with `IMAGE=2 FLOAT16=1 IMAGE_PITCH_ALIGN=64`, pure FP16 accumulation (`half acc0`), `H ↔ W` texture-layout transpose (108/124 dispatches on `image2d_t` FP16 textures across all 62 convs), GPU-fused CTC `argmax`, `CL_PERF_HINT_HIGH_QCOM`, and zero-copy `AndroidBitmap_lockPixels` horizontal strip-packing across 8 buckets (`192..1280`).
  - **Adreno 740 (AYN Thor):** `W=192` **17.0 ms**, `W=320` **26.8 ms**, `W=1280` **90.8 ms**; 4-line Mahoyo strip-packed **172.6 ms** (70/70 exact).
  - **Mali-G715 (Pixel 9):** `W=192` **38.7 ms**, `W=320` **55.3 ms**, `W=1280` **178.1 ms**; 4-line Mahoyo strip-packed **344.4 ms** (70/70 exact).
- **Headless Low-Latency Pipeline (`~221–239 ms` live tap-to-furigana on Thor):** Parallel service preload (tinygrad OpenCL + shared JMdict & disk-cached 2 MB Bloom filter + Kuromoji IPADIC + ML Kit), 1-vsync bubble hide (`9 ms`), worker-direct `takeScreenshot`, headless `960×540` det → strip-packed GPU OCR → annotation overlapping frame-0 Compose attach, last-char-indexed `Deinflector`, and `0 ms` instant overlay reveal.
- **Low-Key AssistiveTouch & Strictly Square Overlay:** Translucent concentric-circle trigger (tap to scan, hold for live-preview Quick Settings), customizable square dimmed word regions, translucent contextual **Kuromoji IPADIC** furigana anchored directly to PP-OCRv6 CTC timesteps, compact single-word native Compose popup with 1-tap AnkiDroid export, and immersive fullscreen preservation.

## Build & Run

Requires JDK 17, Android SDK/NDK, Node.js, and Python 3.

```sh
# 1. Install JS dependencies (applies patches/ via postinstall)
npm ci

# 2. Generate offline SQLite databases (gitignored, verified by Gradle preBuild)
python3 tools/build_jmdict_db.py
python3 tools/build_examples_db.py
python3 tools/build_rtk_db.py

# 3. Build & install arm64-v8a APK
./gradlew :app:assembleDebug -PreactNativeArchitectures=arm64-v8a
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

## Export & Push the tinygrad OpenCL OCR Bundle

```sh
PYTHONPATH=/path/to/tinygrad python3 tools/export_ppocr_tinygrad.py \
    --onnx /path/to/rec.onnx \
    --out ./tg_ppocr_fast \
    --widths 192,320,448,576,768,960,1152,1280 \
    --image 2

adb shell mkdir -p /sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad
adb push ./tg_ppocr_fast/model.tgcl ./tg_ppocr_fast/weights.bin /path/to/dict.txt \
    /sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad/
adb shell chmod 755 /sdcard/Android/data/com.gaten/files/pp-ocr \
    /sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad
```

## License

GPL-3.0-or-later (see [LICENSE](LICENSE) and [NOTICE](NOTICE)).
