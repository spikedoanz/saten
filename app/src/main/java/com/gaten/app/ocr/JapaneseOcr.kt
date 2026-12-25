/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One recognised text line; [bounds] are relative to the bitmap that was recognised. */
data class OcrLine(val text: String, val bounds: Box)

/**
 * On-device Japanese OCR for a single cropped box.
 *
 * ML Kit is the bundled detector and recognizer: [RecognitionMode.ML_KIT] finds lines and reads them
 * with ML Kit alone — it never touches the PP detector — so a fresh install reads with nothing to
 * download. [RecognitionMode.PP_MEDIUM] is installed on demand in Settings and never ships in the
 * APK, so a read can only use it once it is installed. Once it is, the screen's lines come from the
 * PP-OCRv6 detector too when the pack carries it ([detectWithPpOcr]); a missing or failing detector
 * leaves ML Kit finding the lines, and a selected engine that is missing, fails, or returns blank /
 * placeholder / no-Japanese text falls back to ML Kit for the reading.
 * Every path that reads a box — the overlay's index line by line, and a circle's whole selection —
 * reads it through [readLine] (or [readWithMlKit] where the index holds no ML Kit reading of the
 * box), so they crop and route the same way.
 */
object JapaneseOcr {
    private const val TAG = "GatenOcr"

    /** The ML Kit client, kept across calls and dropped by [release] when the models go idle. */
    private val mlKit = MlKitClient()

    /** Pre-warms ML Kit's Japanese recognizer client off the main thread so the first scan is fast. */
    fun preloadMlKitAsync() {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                val tiny = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                try {
                    mlKitResult(tiny)
                } finally {
                    tiny.recycle()
                }
            }
        }
    }

    /**
     * The raw ML Kit result for [bitmap], shared with callers that need a pass of their own
     * ([ScreenTextScanner]) so the client and the [Task] bridge stay in one place. The use is
     * counted for as long as the pass runs — the [Task] completing ends it, not the coroutine
     * returning, since cancelling the coroutine does not stop the native pass.
     */
    internal suspend fun mlKitResult(bitmap: Bitmap): Text {
        OcrModels.begin()
        val task = mlKit.run(onComplete = OcrModels::end) { recognizer ->
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
        }
        return task.await()
    }

    /**
     * The lines ML Kit reads in [bitmap], in the order it reported them. Always ML Kit, never the PP
     * detector: it is the fallback the region path takes after the PP engine read nothing, and a
     * second PP pass over that same crop would only repeat the failure. Never throws: a failed pass
     * is an empty list, which the region path answers by reading the selection box itself.
     */
    suspend fun detectLines(bitmap: Bitmap): List<OcrLine> {
        if (bitmap.width <= 0 || bitmap.height <= 0) return emptyList()
        val plan = LineCrop.mlKitScalePlan(bitmap.width, bitmap.height)
        var scaled: Bitmap? = null
        return try {
            // ML Kit rejects bitmaps < 32 px on either side; bilinear upscaling keeps small
            // crops readable and returned geometry is mapped back to original bitmap pixels.
            val input = if (plan.isScaled) {
                Bitmap.createScaledBitmap(bitmap, plan.width, plan.height, true).also { scaled = it }
            } else {
                bitmap
            }
            val result = mlKitResult(input)
            val lines = ArrayList<OcrLine>()
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val text = line.text.trim()
                    if (text.isEmpty()) continue
                    val box = line.boundingBox ?: continue
                    lines.add(
                        OcrLine(
                            text,
                            LineCrop.unscaleBox(
                                Box(box.left, box.top, box.right, box.bottom),
                                plan,
                                bitmap.width,
                                bitmap.height
                            )
                        )
                    )
                }
            }
            lines
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "ML Kit Japanese OCR failed", e)
            emptyList()
        } finally {
            val temp = scaled
            if (temp != null && temp !== bitmap) temp.recycle()
        }
    }

    /**
     * The text boxes of the whole [bitmap] from the PP-OCRv6 detector, or null when ML Kit must find
     * the lines instead: Standard mode, the detector or the recogniser not installed, or the
     * detector failing or finding nothing. See [DetectionRouting]. Never throws except to propagate
     * cancellation.
     *
     * Boxes only, nothing is read here: the reader's tap or circle reads the box it picks (see
     * [readLine]), so opening the overlay costs one detector pass however many boxes there are.
     */
    internal suspend fun detectBoxesWithPpOcr(context: Context, bitmap: Bitmap): List<Box>? {
        val mode = RecognitionPreference.mode(context)
        // Standard never looks at the pack: decide on the mode before any install check runs.
        if (mode != RecognitionMode.PP_MEDIUM) return null
        if (!DetectionRouting.shouldTryDetector(
                mode,
                detectorInstalled = PpOcrModel.isDetectorInstalled(context),
                recognizerInstalled = PpOcrModel.isInstalled(context)
            )
        ) {
            return null
        }
        val boxes = try {
            PpOcrDetector.detect(context, bitmap)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "PP-OCR detection failed", e)
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "PP-OCR detection ran out of memory", e)
            null
        }
        return boxes?.takeIf {
            DetectionRouting.choose(mode, it.size) == DetectionSource.PP_DETECTOR
        }
    }

    /**
     * Reads one box with the selected mode's downloadable engine: [RecognitionMode.PP_MEDIUM] uses
     * the PP-OCRv6 recogniser, [RecognitionMode.ML_KIT] has no engine of its own.
     *
     * Returns the reading when the engine produced one worth keeping, and null when it must fall
     * back to ML Kit: for [RecognitionMode.ML_KIT] the screen index already holds ML Kit's reading
     * of the box, and for a downloadable engine that is missing, fails, or returns blank /
     * placeholder / no-Japanese text there is nothing to keep. The index path keeps ML Kit's own
     * text on null ([ScreenLineReader]); the region path reads the crop with [readWithMlKit], because
     * the rectangle a circle cut may not be in the index at all.
     *
     * A non-empty Japanese misread is kept as it is — an engine can be confidently wrong, and a
     * wrong-but-Japanese reading is not detectable from its shape.
     *
     * A circle passes the exact crop it cut out of the capture as both [bitmap] and [bounds], so
     * the padding is clamped to that crop's edge and the read cannot reach the lines beside the
     * selection.
     */
    suspend fun readLine(
        context: Context,
        bitmap: Bitmap,
        bounds: Box,
        priority: OcrJobPriority = OcrJobPriority.FOREGROUND
    ): String? {
        val engine = RecognitionPreference.mode(context).ppEngine()
        val reading = engine?.let { readWithPpOcr(context, bitmap, bounds, it, priority) }
        return reading?.takeIf {
            !OcrLinePolicy.isUnreadable(it) && JapaneseText.isJapaneseLine(it)
        }
    }

    /**
     * Same as [readLine], also returning exact per-character boxes projected from PP-OCRv6's CTC
     * timesteps back into [bitmap] pixels (zero-copy directly from [bitmap] on tinygrad).
     */
    suspend fun readLineDetailed(
        context: Context,
        bitmap: Bitmap,
        bounds: Box,
        vertical: Boolean,
        priority: OcrJobPriority = OcrJobPriority.FOREGROUND
    ): LineReading? {
        val engine = RecognitionPreference.mode(context).ppEngine() ?: return null
        if (!PpOcrModel.isInstalled(context)) return null
        val cropBox = LineCrop.cropFor(bounds, bitmap.width, bitmap.height)
        val rec = try {
            PpOcrEngine.recognizeRegionDetailed(context, bitmap, cropBox, engine, priority)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "PP-OCR (${engine.id}) inference failed", e)
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "PP-OCR (${engine.id}) ran out of memory", e)
            null
        } ?: return null

        if (OcrLinePolicy.isUnreadable(rec.text) || !JapaneseText.isJapaneseLine(rec.text)) {
            return null
        }
        val charBoxes = PpOcrCtc.buildCharBoxes(
            spans = rec.spans,
            cropBox = cropBox,
            lineBounds = bounds,
            plan = rec.plan,
            stepWidth = rec.stepWidth,
            vertical = vertical,
            bitmapWidth = bitmap.width,
            bitmapHeight = bitmap.height
        )
        return LineReading(rec.text, charBoxes)
    }

    /**
     * Batch-reads all non-exact lines on [screen] using strip-packed tinygrad GPU inference
     * (1–2 GPU passes instead of N serial passes). Returns null if tinygrad is not active.
     */
    suspend fun readLinesBatch(
        context: Context,
        bitmap: Bitmap,
        screen: ScreenText
    ): Map<Int, LineReading>? {
        val engine = RecognitionPreference.mode(context).ppEngine() ?: return null
        if (!TinygradOcrEngine.isBundlePresent(context)) return null
        val inputs = ArrayList<TinygradOcrEngine.BatchLineInput>(screen.lines.size)
        for (i in screen.lines.indices) {
            val line = screen.lines[i]
            if (line.isExact) continue
            val cropBox = LineCrop.cropFor(line.bounds, bitmap.width, bitmap.height)
            inputs.add(TinygradOcrEngine.BatchLineInput(i, line, cropBox))
        }
        if (inputs.isEmpty()) return emptyMap()
        return PpOcrEngine.recognizeBatch(context, bitmap, inputs)
    }

    /**
     * The ML Kit reading of [bounds]: the bundled recognizer, and the fallback for a downloadable
     * engine that read nothing usable.
     *
     * The screen index already holds ML Kit's reading of every line it detected, so the index path
     * does not come here — only a region the index may not cover (a circle or a tap on a line) needs
     * this re-read. The crop is the padded, clamped line box in its original pixels; ML Kit does its
     * own preprocessing. Null when the crop cannot be cut or the pass fails, and never a partial
     * answer: a failed pass is nothing to read, which the caller answers as unreadable.
     */
    suspend fun readWithMlKit(bitmap: Bitmap, bounds: Box): String? {
        val crop = rgbCrop(bitmap, bounds) ?: return null
        return try {
            detectLines(crop).takeIf { it.isNotEmpty() }?.joinToString("\n") { it.text }
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "ML Kit crop ran out of memory for $bounds", e)
            null
        } finally {
            if (crop !== bitmap) crop.recycle()
        }
    }

    /**
     * The optional PP-OCR read: the padded line box in its original RGB pixels, because PP-OCR's
     * recogniser takes color and resizes internally. Null when the engine is not installed, the crop
     * cannot be cut, or inference fails.
     */
    private suspend fun readWithPpOcr(
        context: Context,
        bitmap: Bitmap,
        bounds: Box,
        engine: PpOcrModel.Engine,
        priority: OcrJobPriority
    ): String? {
        // Cheap check first: an uninstalled engine never allocates a crop it cannot use.
        if (!PpOcrModel.isInstalled(context)) return null
        val crop = rgbCrop(bitmap, bounds) ?: return null
        return try {
            // PpOcrEngine counts its own use against OcrModels' idle clock.
            PpOcrEngine.recognize(context, crop, engine, priority)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "PP-OCR (${engine.id}) inference failed", e)
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "PP-OCR (${engine.id}) ran out of memory", e)
            null
        } finally {
            if (crop !== bitmap) crop.recycle()
        }
    }

    /**
     * The padded, clamped line box in its original colors and resolution. [LineCrop.cropFor]
     * supplies the geometry; its scale is deliberately not applied — PP-OCR resizes the line itself
     * and a pre-upscaled crop only adds work.
     */
    private fun rgbCrop(bitmap: Bitmap, bounds: Box): Bitmap? {
        val crop = LineCrop.cropFor(bounds, bitmap.width, bitmap.height)
        return cropBitmap(bitmap, crop)
    }

    private fun cropBitmap(bitmap: Bitmap, crop: Box): Bitmap? = try {
        if (crop.left == 0 && crop.top == 0 &&
            crop.width == bitmap.width && crop.height == bitmap.height
        ) {
            bitmap
        } else {
            Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width, crop.height)
        }
    } catch (e: Exception) {
        Log.w(TAG, "PP-OCR crop failed for $crop", e)
        null
    } catch (e: OutOfMemoryError) {
        Log.w(TAG, "PP-OCR crop ran out of memory for $crop", e)
        null
    }

    /**
     * Drops the ML Kit client so the system can take its memory back; the next pass builds a new
     * one. A no-op while a pass is in flight, since closing the client under it would fail that
     * call. True when there was a client to drop.
     */
    fun release(): Boolean = mlKit.release()

    /** Bridges an ML Kit [Task] into coroutines without kotlinx-coroutines-play-services. */
    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
        addOnSuccessListener { result ->
            if (continuation.isActive) continuation.resume(result)
        }
        addOnFailureListener { error ->
            if (continuation.isActive) continuation.resumeWithException(error)
        }
        addOnCanceledListener {
            if (continuation.isActive) continuation.cancel()
        }
    }
}

/**
 * The ML Kit text client and the passes pinning it.
 *
 * `process()` is asynchronous: it returns a [Task] that finishes on ML Kit's own thread, so a
 * coroutine cancelled while awaiting it does not stop the native pass. The client therefore stays
 * pinned from before `process()` until the [Task] has actually completed, in any of its outcomes —
 * a coroutine returning or being cancelled is not the end of a use. [release], asked to drop the
 * client for memory, skips while any pass is pinned rather than close it under one; the next call
 * after a release builds a fresh client.
 */
internal class MlKitClient(
    private val build: () -> TextRecognizer = {
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    }
) {
    /** Runs a completion listener on the thread that finishes the task, so no Looper is needed. */
    private companion object {
        val DIRECT = Executor { it.run() }
    }

    private val lock = Any()

    /** The client, or null once [release] has dropped it. Guarded by [lock]. */
    private var client: TextRecognizer? = null

    /** Passes not yet completed; [release] skips while this is non-zero. Guarded by [lock]. */
    private var users = 0

    /**
     * Builds or reuses the client, runs [block] against it and returns its task. [onComplete] runs,
     * and the client unpins, exactly once: when the task completes (success, failure or cancel), or
     * right away if [block] throws before a task exists or the client cannot be built. The count
     * goes up only after the client is built, so a build that throws leaves nothing pinned.
     */
    fun <T> run(onComplete: () -> Unit = {}, block: (TextRecognizer) -> Task<T>): Task<T> {
        val recognizer = try {
            synchronized(lock) {
                val current = client ?: build().also { client = it }
                users++
                current
            }
        } catch (e: Throwable) {
            // No client was built, so nothing is pinned — but the caller's use still has to close.
            onComplete()
            throw e
        }
        val task = try {
            block(recognizer)
        } catch (e: Throwable) {
            // `process()` threw before a task existed: nothing will complete, so unpin here.
            finish(onComplete)
            throw e
        }
        task.addOnCompleteListener(DIRECT) { finish(onComplete) }
        return task
    }

    private fun finish(onComplete: () -> Unit) {
        synchronized(lock) { if (users > 0) users-- }
        onComplete()
    }

    /**
     * Drops the client so the system can take its memory back; the next [run] builds a new one. A
     * no-op while a pass is pinned, since closing the client under it would fail that call — the
     * idle timer or the next memory-pressure callback retries. True when there was a client to drop.
     */
    fun release(): Boolean {
        val dropped = synchronized(lock) {
            if (users > 0) return false
            val current = client
            client = null
            current
        }
        dropped?.close()
        return dropped != null
    }
}
