# Saten

A handheld-focused fork of [Anurag-Raut/Gaten](https://github.com/Anurag-Raut/Gaten) (GPL-3.0-or-later), tailored for Android gaming handhelds (tested on the **AYN Thor**, Snapdragon 8 Gen 2 / Adreno 740, Android 13).

## Key Changes Over Upstream Gaten (`v0.6.2`)

1. **tinygrad Adreno OpenCL GPU Backend (`app/src/main/jni/tinygrad/`, `TinygradOcrEngine.kt`, `tools/export_ppocr_tinygrad.py`)**
   - Compiles PP-OCRv6 Medium (`rec.onnx`) ahead-of-time using [tinygrad](https://github.com/tinygrad/tinygrad) with comma.ai-style Adreno OpenCL settings (`IMAGE=2 FLOAT16=1 IMAGE_PITCH_ALIGN=64`), stripping the redundant final 18,959-way `Softmax`, padding the prime classifier width `18959 -> 19008` (divisible by 64), and fusing CTC `argmax` onto the GPU.
   - Zero-dependency C++17 JNI runner (`libtinygrad_ocr.so`) loads Qualcomm's public `/vendor/lib64/libOpenCL.so` via `dlopen` (declared via `<uses-native-library android:name="libOpenCL.so" android:required="false" />`), executes Phase-0 `image2d_t` weight packing once at startup, caches compiled Adreno ELF binaries on disk (`codeCacheDir/tinygrad_cl`, ~79 ms warm reload), and dispatches across 4 width buckets (`320, 640, 1024, 1280`) sharing a single 38.3 MB `weights.bin`.
   - Background preload on service connect + 30-minute idle retention eliminates cold stalls and CPU thermal spikes. Falls back cleanly to ONNX Runtime CPU if no tinygrad bundle or OpenCL driver is present.
2. **Low-Key AssistiveTouch, Compact Native Word Popup & Hold-to-Configure Square Overlay (`FloatingTriggerButton.kt`, `OverlayStylePreferences.kt`, `ScreenAnnotations.kt`, `CompactWordPopup.kt`, `LookupOverlay.kt`, `LassoLayer.kt`)**
   - Translucent iPhone AssistiveTouch-style concentric circle trigger (`38%` idle alpha, enabled by default): **tap** to scan, **hold** to open a strictly square dark monochrome Quick Settings panel right over the game (`Word dim`, `Furigana bg`, `Furigana text`, `Screen dim`, `FURI` toggle, `RESET`, `DONE`) with live preview.
   - Zero whole-screen dimming on activate by default (`0%`), outer glowing bars (`EdgeOutline`) and `"Reading screen..."` status rail (`FloatingStatusRail`) removed.
   - Detected Japanese words are highlighted via subtle, strictly square dimmed regions (no outline boxes) with translucent strictly square furigana (paragraph-stitched **Kuromoji IPADIC** contextual readings, horizontal & vertical tategaki).
   - **Compact single-word native Compose popup (`CompactWordPopup.kt`):** Tapping any dimmed word opens an instant, strictly square bottom card containing only that word's headword, reading, compact inline meanings, deck picker, and 1-tap `Add to Anki` (no search bar, no multi-word tab strip, no React Native overlay surface overhead). Closing the popup (`×`, Back, or tapping outside) returns to the active Saten scan frame so you can inspect multiple words per scan.
3. **Bottom-Screen Screenshot-to-Pi Roam Widget & Borderless `Pi` Wrapper (`BottomScreenshotWidget.kt`, `GatenAccessibilityService.kt`, `PiRoamActivity.kt`, `res/xml/network_security_config.xml`)**
   - On dual-screen devices (AYN Thor Display #4), attaches a small draggable strictly square camera button (`FLAG_NOT_FOCUSABLE`) onto the secondary screen.
   - One tap captures the top display (`Display.DEFAULT_DISPLAY`) silently (without hiding/bouncing Display #0's floating bubble), encodes a max-1280px JPEG (`q=88`), and `HTTP POST`s it directly to the on-device **Pi Roam** `saten.snap` plugin (`http://127.0.0.1:8799/x/saten.snap/shot` with `X-Saten-Snap: 1`; `network_security_config.xml` allows cleartext on `127.0.0.1` / `localhost` only), attaching the screenshot to the active session and submitting the turn immediately with zero keyboard popup.
   - Ships a dedicated borderless, immersive fullscreen **`Pi`** launcher activity (`PiRoamActivity`, separate task affinity `com.gaten.pi`) for Display #4: zero browser top/bottom toolbars, zero system bars, auto-signs in via `saten.snap`'s loopback `GET /x/saten.snap/owner-url`, and pairs with `saten.snap/compact.css` to devote ~93% of Display #4 to scrollable chat.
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
    --out ./tg_ppocr \
    --widths 320,640,1024,1280 \
    --image 2

adb shell mkdir -p /sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad
adb push ./tg_ppocr/model.tgcl ./tg_ppocr/weights.bin /path/to/dict.txt \
    /sdcard/Android/data/com.gaten/files/pp-ocr/tinygrad/
```

## License

GPL-3.0-or-later, matching upstream [Anurag-Raut/Gaten](https://github.com/Anurag-Raut/Gaten).
