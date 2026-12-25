# Saten

A handheld-focused fork of [Anurag-Raut/Gaten](https://github.com/Anurag-Raut/Gaten) (GPL-3.0-or-later), tailored for Android gaming handhelds (tested on the **AYN Thor**, Snapdragon 8 Gen 2 / Adreno 740, Android 13).

## Key Changes Over Upstream Gaten (`v0.6.2`)

1. **tinygrad Adreno OpenCL GPU Backend (`app/src/main/jni/tinygrad/`, `TinygradOcrEngine.kt`, `tools/export_ppocr_tinygrad.py`)**
   - Compiles PP-OCRv6 Medium (`rec.onnx`) ahead-of-time using [tinygrad](https://github.com/tinygrad/tinygrad) with comma.ai-style Adreno OpenCL settings (`IMAGE=2 FLOAT16=1 IMAGE_PITCH_ALIGN=64`), stripping the redundant final 18,959-way `Softmax`, padding the prime classifier width `18959 -> 19008` (divisible by 64), and fusing CTC `argmax` onto the GPU.
   - **Pure FP16 accumulation + `H ↔ W` texture layout transpose (`--acc-half`, `safe_image_conv2d`):** Because wide OCR feature maps (`H=3..12, W=320..640`) overflowed Adreno's 16,384-texel `CL_DEVICE_IMAGE2D_MAX_WIDTH` (`320 * 1536 / 4 = 122,880`), transposing `H ↔ W` whenever `ix > iy` shrinks image width to `≤ 1,536` across all 62 convolutions (108/124 dispatches on `image2d_t` FP16 textures with `half acc0` across all 8 buckets). Cuts `W=1280` GPU latency on Adreno 740 from **307 ms → 89.4 ms (3.4× faster)** and `W=320` from **72 ms → 25.6 ms** at **70/70 exact characters** on Mahoyo dialogue.
   - **Zero-copy native RGBA→FP16 strip-packing + `CL_PERF_HINT_HIGH_QCOM`:** `libtinygrad_ocr.so` links `jnigraphics` (`AndroidBitmap_lockPixels`) to bilinear-resize, rotate, and convert multiple lines directly into planar-BGR FP16 strips separated by 32 px mid-grey gaps (~1.3 ms CPU prep, zero Bitmap/FloatArray copies), packing 2–4 screen lines into 1–2 GPU passes across 8 tight width buckets (`192, 320, 448, 576, 768, 960, 1152, 1280`) sharing a single 38.3 MB `weights.bin` (**4-line Mahoyo: 705 ms → 172.6 ms, 4.1× faster**; **~105 ms** warm binary cache load).
   - Background preload on service connect (tinygrad OpenCL + shared JMdict/Bloom + Kuromoji IPADIC + ML Kit) + 30-minute idle retention eliminates cold stalls and CPU thermal spikes. Falls back cleanly to ONNX Runtime CPU if no tinygrad bundle or OpenCL driver is present.
2. **End-to-End Headless Low-Latency Pipeline (`GatenAccessibilityService.kt`, `FloatingTriggerButton.kt`, `OverlayWindowController.kt`, `ScreenTextScanner.kt`, `JmdictRepository.kt`, `Deinflector.kt`, `WordScanner.kt`, `ScreenAnnotations.kt`)**
   - **Capture & UI stalls removed:** `FloatingTriggerButton.hideThen` triggers on frame commit without an extra vsync (`36–46 ms → 9 ms`), `takeScreenshot` delivers directly on the worker executor, and `OverlayWindowController.startEarlyPipeline()` kicks off `det → strip-packed GPU OCR → JMdict/Kuromoji` immediately on the worker while `windowManager.addView` + `ComposeView` attach on frame 0 (eliminating the `107 ms` frozen-frame gate and `150 ms` overlay fade-in).
   - **Fast box detection:** When tinygrad PP-OCRv6 is active, `ScreenTextScanner` downscales screenshots to `960×540` (4× fewer pixels) for ML Kit line detection and skips redundant `InkProjection` luminance passes.
   - **100× faster dictionary & annotation (`~620 ms → 6–13 ms` on Thor):** Process-wide warm `JmdictRepository.shared` with disk-cached 2 MB `TermBloomFilter` (`15.7×` fewer SQLite queries, `0.26%` FP rate) + 4,096-entry LRU cache, last-char-indexed `Deinflector` (O(1) rule dispatch instead of 550-rule scan), punctuation-pruned `WordScanner`, preloaded Kuromoji IPADIC, and `LineAnnotationCache` eliminating O(N²) incremental re-annotation.
   - **Measured live on AYN Thor (Chrono Trigger, 2 lines):** **`221–239 ms`** total tap-to-furigana (`hide+cap+copy=29 ms`, `det=75–101 ms`, `strip-packed GPU OCR=84–94 ms`, `ann=6–13 ms`), down from `~1,800 ms` (`~8×` end-to-end speedup).
3. **Low-Key AssistiveTouch, Compact Native Word Popup & Hold-to-Configure Square Overlay (`FloatingTriggerButton.kt`, `OverlayStylePreferences.kt`, `ScreenAnnotations.kt`, `CompactWordPopup.kt`, `LookupOverlay.kt`, `LassoLayer.kt`)**
   - Translucent iPhone AssistiveTouch-style concentric circle trigger (`38%` idle alpha, enabled by default): **tap** to scan, **hold** to open a strictly square dark monochrome Quick Settings panel right over the game (`Word dim`, `Furigana bg`, `Furigana text`, `Screen dim`, `FURI` toggle, `RESET`, `DONE`) with live preview.
   - Zero whole-screen dimming on activate by default (`0%`), outer glowing bars (`EdgeOutline`) and `"Reading screen..."` status rail (`FloatingStatusRail`) removed.
   - Detected Japanese words are highlighted via subtle, strictly square dimmed regions (no outline boxes) with translucent strictly square furigana (paragraph-stitched **Kuromoji IPADIC** contextual readings, horizontal & vertical tategaki).
   - **Compact single-word native Compose popup (`CompactWordPopup.kt`):** Tapping any dimmed word opens an instant, strictly square bottom card containing only that word's headword, reading, compact inline meanings, deck picker, and 1-tap `Add to Anki` (no search bar, no multi-word tab strip, no React Native overlay surface overhead). Closing the popup (`×`, Back, or tapping outside) returns to the active Saten scan frame so you can inspect multiple words per scan.
4. **CTC-Anchored Character Box Alignment (`PpOcrEngine.kt`, `TinygradOcrEngine.kt`, `JapaneseOcr.kt`, `ScreenLineReader.kt`, `ScreenText.kt`, `CharBoxAlign.kt`, `InkProjection.kt`)**
   - Projects each PP-OCRv6 CTC token's exact timestep span directly back into bitmap pixel coordinates (using PPLCNetV3's analytical `+0.25` stride-8 receptive-field center), keeping word dim boxes and furigana locked within ~1–2 px of each glyph even when ML Kit miscounts characters, PP-OCRv6 drops a rare kanji or punctuation mark, a visual space isn't transcribed, or a trailing UI icon sits inside the line box.
   - Fixes `CharBoxAlign` equal-length insertion+deletion drift and tie-breaking so shifted exact matches stay anchored when `OcrRepair` or fallback alignment runs, tightens `InkProjection.charCells` valley gating on noisy backgrounds, and guards `JmdictRepository` with a `ReentrantReadWriteLock` to eliminate SQLite close-races on rapid overlay dismissal.
5. **Immersive Fullscreen Preservation & Faster Single-ABI Builds (`OverlayWindowController.kt`, `app/build.gradle.kts`, `gradle.properties`)**
   - Keeps `WindowInsets.Type.systemBars()` hidden (`BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`) on `OverlayRoot` so dismissing the overlay over fullscreen emulators/games never pops up Android's 3-button navigation bar.
   - Wires `splits.abi` and CMake `abiFilters` to `-PreactNativeArchitectures` and enables Gradle build cache + parallel execution so `arm64-v8a` incremental builds take ~4–8 s instead of packaging all 3 ABIs (~712 MB).
6. **Sideloaded Scoped-Storage Model Loading (`PpOcrPack.kt`, `PpOcrModel.kt`, `RecognitionPreference.kt`)**
   - Reads tinygrad bundles from `/sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad/` (and ONNX fallback from `pp-ocr/medium/`) with zero `MANAGE_EXTERNAL_STORAGE` requirement.

## Exporting the tinygrad Adreno Bundle

```sh
PYTHONPATH=/path/to/tinygrad python3 tools/export_ppocr_tinygrad.py \
    --onnx /path/to/rec.onnx \
    --out ./tg_ppocr_fast \
    --widths 192,320,448,576,768,960,1152,1280 \
    --image 2

adb shell mkdir -p /sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad
adb push ./tg_ppocr_fast/model.tgcl ./tg_ppocr_fast/weights.bin /path/to/dict.txt \
    /sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad/
```

## License

GPL-3.0-or-later, matching upstream [Anurag-Raut/Gaten](https://github.com/Anurag-Raut/Gaten).
