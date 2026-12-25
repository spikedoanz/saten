/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * PP-OCRv6 line recognition, on the optional model [PpOcrModel] installs.
 *
 * This is recognition only. The line box is decided by the caller — the same boxes ML Kit /
 * [ScreenLineReader] already produce — and this turns the crop into text. The graph is the
 * recogniser from the upstream PP-OCRv6 medium pair (ordinary screen and novel text): input `x`
 * `[N,3,48,W]` float32, output `fetch_name_0` `[N,T,18959]` float32 with `T` about `W/8`. Inputs are
 * BGR, scaled to `[0,1]` and normalised with mean and std of 0.5, exactly as PaddleOCR's
 * `RecResizeImg` does; this is deliberately not a grayscale square.
 *
 * The session is rebuilt when the files behind it change, and [OcrModels] releases it once idle.
 * Every call takes [mutex], so two lookups cannot drive the session at once.
 */
object PpOcrEngine {
    private const val TAG = "GatenOcr"

    /** Graph names, read off both exported models. */
    private const val INPUT_NAME = "x"
    private const val OUTPUT_NAME = "fetch_name_0"

    private val mutex = Mutex()

    /** The loaded session, together with the engine and files it was built from. */
    private var loaded: Loaded? = null

    private class Loaded(
        val engine: PpOcrModel.Engine,
        val key: String,
        val environment: OrtEnvironment,
        val session: OrtSession,
        val vocab: List<String>
    )

    /**
     * Reads the line in [crop] with [engine] and returns its text, or null when that model is not
     * installed, cannot be loaded, or inference fails. Never throws, and safe to call from several
     * coroutines: the calls are serialised on [mutex].
     */
    suspend fun recognize(
        context: Context,
        crop: Bitmap,
        engine: PpOcrModel.Engine,
        priority: OcrJobPriority = OcrJobPriority.FOREGROUND
    ): String? = recognizeDetailed(context, crop, engine, priority)?.text

    /**
     * Same as [recognize], also returning the raw CTC character spans and crop resize geometry so
     * callers can project each decoded character directly back to its exact bitmap coordinates.
     */
    internal suspend fun recognizeDetailed(
        context: Context,
        crop: Bitmap,
        engine: PpOcrModel.Engine,
        priority: OcrJobPriority = OcrJobPriority.FOREGROUND
    ): PpOcrRecognition? = withContext(Dispatchers.Default) {
        // The session is in use from here to the end of the call, so [OcrModels]' idle clock must
        // not run it out mid-inference: the use counts in on the way in and out on the way out.
        OcrModels.begin()
        if (priority == OcrJobPriority.FOREGROUND) OcrPriority.beginForeground()
        try {
            val queueStarted = SystemClock.elapsedRealtime()
            while (true) {
                if (priority == OcrJobPriority.BACKGROUND) OcrPriority.awaitBackgroundTurn()
                mutex.lock()
                if (priority == OcrJobPriority.BACKGROUND && OcrPriority.foregroundPending()) {
                    mutex.unlock()
                    continue
                }
                break
            }
            try {
                val queueWait = SystemClock.elapsedRealtime() - queueStarted
                if (queueWait > 0) Log.d(TAG, "pp-ocr queue wait=${queueWait}ms engine=${engine.id} priority=$priority")
                inferDetailed(context, crop, engine)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "pp-ocr inference failed (${engine.id})", e)
                null
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "pp-ocr ran out of memory", e)
                null
            } finally {
                mutex.unlock()
            }
        } finally {
            if (priority == OcrJobPriority.FOREGROUND) OcrPriority.endForeground()
            OcrModels.end()
        }
    }

    /**
     * One recogniser pass plus CTC decoding with per-character timestep spans. Returns null when
     * the model is not installed. Run on the caller's dispatcher ([Dispatchers.Default]).
     */
    private fun inferDetailed(context: Context, crop: Bitmap, engine: PpOcrModel.Engine): PpOcrRecognition? {
        // Prefer tinygrad Adreno OpenCL GPU backend when installed (zero CPU spikes, faster).
        if (TinygradOcrEngine.isBundlePresent(context)) {
            TinygradOcrEngine.inferDetailed(context, crop)?.let { return it }
        }
        val started = SystemClock.elapsedRealtime()
        val model = load(context, engine) ?: return null
        val plan = PpOcrGeometry.plan(crop.width, crop.height)
        val input = PpOcrPreprocess.toModelInput(crop, plan)
        val preprocessedAt = SystemClock.elapsedRealtime()

        OnnxTensor.createTensor(
            model.environment,
            FloatBuffer.wrap(input),
            longArrayOf(1, 3, PpOcrGeometry.MODEL_HEIGHT.toLong(), plan.width.toLong())
        ).use { tensor ->
            model.session.run(mapOf(INPUT_NAME to tensor)).use { result ->
                val output = result.get(OUTPUT_NAME).orElse(null) as? OnnxTensor ?: return null
                val shape = output.info.shape
                if (shape.size < 3) return null
                val steps = shape[shape.size - 2].toInt()
                val classes = shape[shape.size - 1].toInt()
                if (steps <= 0) return null
                val spans = PpOcrCtc.decodeWithSteps(output.floatBuffer, steps, classes, model.vocab)
                val text = spans.joinToString("") { it.text }
                Log.d(
                    TAG,
                    "pp-ocr timing: load=${preprocessedAt - started}ms infer=${SystemClock.elapsedRealtime() - preprocessedAt}ms " +
                        "engine=${engine.id} width=${plan.width} steps=$steps"
                )
                return PpOcrRecognition(
                    text = text,
                    spans = spans,
                    plan = plan,
                    stepWidth = plan.width.toDouble() / steps.toDouble()
                )
            }
        }
    }

    /**
     * The loaded session, built from the pack's files when they are not already resident, or when the
     * files behind it changed (a pack update or a removal). Null when the pack is not installed (per
     * [PpOcrModel.isInstalled], not a bare file test), or when it cannot be loaded at all.
     */
    private fun load(context: Context, engine: PpOcrModel.Engine): Loaded? {
        val modelFile = PpOcrModel.modelFile(context) ?: run {
            close()
            return null
        }
        val dictFile = PpOcrModel.dictFile(context) ?: run {
            close()
            return null
        }
        if (!modelFile.isFile || !dictFile.isFile) {
            close()
            return null
        }

        val key = "${engine.id}:${stamp(modelFile)}:${stamp(dictFile)}"
        loaded?.let { if (it.key == key) return it }
        close()

        return try {
            val environment = OrtEnvironment.getEnvironment()
            Log.d(TAG, "pp-ocr available ORT providers: ${OrtEnvironment.getAvailableProviders()}")
            OrtSession.SessionOptions().use { sessionOptions ->
                // Use 4 performance cores + CPU arena + XNNPACK (ARM NEON/FP16) for dynamic-width
                // CRNN recognition: dramatically faster and avoids pegging all 8 cores / spinning fans.
                sessionOptions.setCPUArenaAllocator(true)
                sessionOptions.setMemoryPatternOptimization(false)
                sessionOptions.setIntraOpNumThreads(4)
                sessionOptions.setInterOpNumThreads(1)
                sessionOptions.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                runCatching {
                    sessionOptions.addXnnpack(mapOf("intra_op_num_threads" to "4"))
                    Log.d(TAG, "pp-ocr enabled XNNPACK EP (4 threads)")
                }.onFailure {
                    Log.d(TAG, "pp-ocr XNNPACK unavailable, using CPU EP: ${it.message}")
                }
                val vocab = PpOcrVocabulary.load(dictFile)
                var session: OrtSession? = null
                try {
                    val created = environment.createSession(modelFile.path, sessionOptions)
                    session = created
                    if (rejectMismatchedGraph(created, vocab)) {
                        created.close()
                        return null
                    }
                    Loaded(engine, key, environment, created, vocab).also { loaded = it }
                } catch (e: Throwable) {
                    try {
                        session?.close()
                    } catch (closeError: Exception) {
                        e.addSuppressed(closeError)
                    }
                    throw e
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot load the pp-ocr model for ${engine.id}", e)
            null
        }
    }

    /**
     * True when [session] does not look like the recogniser this code drives: it must take
     * [INPUT_NAME], produce [OUTPUT_NAME], and have as many output classes as the dictionary has
     * symbols, so a mismatched model/dictionary pair is refused rather than decoded into garbage.
     */
    private fun rejectMismatchedGraph(session: OrtSession, vocab: List<String>): Boolean {
        if (INPUT_NAME !in session.inputNames) {
            Log.w(TAG, "pp-ocr graph has no '$INPUT_NAME' input")
            return true
        }
        if (OUTPUT_NAME !in session.outputNames) {
            Log.w(TAG, "pp-ocr graph has no '$OUTPUT_NAME' output")
            return true
        }
        val shape = (session.outputInfo[OUTPUT_NAME]?.info as? TensorInfo)?.shape ?: return false
        val classes = shape.lastOrNull()?.toInt() ?: return false
        if (classes > 0 && classes != vocab.size) {
            Log.w(TAG, "pp-ocr output has $classes classes but the dictionary has ${vocab.size}")
            return true
        }
        return false
    }

    /** Path, size and modification time: enough to tell one install of a file from the next. */
    private fun stamp(file: File): String = "${file.path}:${file.length()}:${file.lastModified()}"

    /** Drops the session. The environment is the process-wide singleton and stays open. */
    private fun close() {
        val dropped = loaded ?: return
        loaded = null
        dropped.session.close()
    }

    /**
     * Zero-copy single-line recognition directly from [bitmap]'s [cropBox] on tinygrad when
     * installed, falling back to cropped ONNX Runtime otherwise.
     */
    internal suspend fun recognizeRegionDetailed(
        context: Context,
        bitmap: Bitmap,
        cropBox: Box,
        engine: PpOcrModel.Engine,
        priority: OcrJobPriority = OcrJobPriority.FOREGROUND
    ): PpOcrRecognition? = withContext(Dispatchers.Default) {
        if (!TinygradOcrEngine.isBundlePresent(context)) {
            val crop = if (cropBox.left == 0 && cropBox.top == 0 &&
                cropBox.width == bitmap.width && cropBox.height == bitmap.height
            ) bitmap else Bitmap.createBitmap(bitmap, cropBox.left, cropBox.top, cropBox.width, cropBox.height)
            return@withContext try {
                recognizeDetailed(context, crop, engine, priority)
            } finally {
                if (crop !== bitmap) crop.recycle()
            }
        }
        OcrModels.begin()
        if (priority == OcrJobPriority.FOREGROUND) OcrPriority.beginForeground()
        try {
            while (true) {
                if (priority == OcrJobPriority.BACKGROUND) OcrPriority.awaitBackgroundTurn()
                mutex.lock()
                if (priority == OcrJobPriority.BACKGROUND && OcrPriority.foregroundPending()) {
                    mutex.unlock()
                    continue
                }
                break
            }
            try {
                TinygradOcrEngine.inferDetailedRegion(context, bitmap, cropBox)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "tinygrad region inference failed", e)
                null
            } finally {
                mutex.unlock()
            }
        } finally {
            if (priority == OcrJobPriority.FOREGROUND) OcrPriority.endForeground()
            OcrModels.end()
        }
    }

    /**
     * Strip-packed batch recognition of multiple screen lines in 1–2 Adreno GPU passes under
     * [mutex]. Returns null when tinygrad is unavailable so callers fall back to line-by-line reads.
     */
    internal suspend fun recognizeBatch(
        context: Context,
        bitmap: Bitmap,
        items: List<TinygradOcrEngine.BatchLineInput>
    ): Map<Int, LineReading>? = withContext(Dispatchers.Default) {
        if (items.isEmpty() || !TinygradOcrEngine.isBundlePresent(context)) return@withContext null
        OcrModels.begin()
        try {
            mutex.withLock {
                try {
                    TinygradOcrEngine.inferBatchStripPacked(context, bitmap, items)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "tinygrad batch inference failed", e)
                    null
                }
            }
        } finally {
            OcrModels.end()
        }
    }

    /** Preloads the tinygrad GPU runtime under [mutex] so the first lookup has zero init stall. */
    suspend fun preloadTinygrad(context: Context) = mutex.withLock {
        runCatching { TinygradOcrEngine.ensureLoaded(context) }
            .onFailure { Log.w(TAG, "tinygrad preload failed", it) }
    }

    /** Drops the session so its memory (tens of MB for medium) goes back to the system; the next
     * [recognize] builds it again. Call it from [OcrModels] once the models have been idle, and when
     * the system is short on memory. It waits on [mutex], so a call already inside [recognize] keeps
     * a session that is still open until it is done. True when a session was dropped.
     */
    suspend fun release(): Boolean = mutex.withLock {
        val hadTg = TinygradOcrEngine.release()
        val had = loaded != null
        close()
        had || hadTg
    }
}

/**
 * The shape of one recogniser input: how the crop is turned, the tensor width, and how much of that
 * width the resized crop actually fills.
 *
 * Vertical text — a manga balloon column, a tategaki line — is read after a quarter turn, matching the
 * upstream reference pipeline (`cv2.ROTATE_90_COUNTERCLOCKWISE` when the crop is taller than wide).
 * The input follows PaddleOCR's `RecResizeImg`: at height 48 the crop keeps its aspect ratio, its
 * width is `ceil(48 * w / h)`, and the tensor is `width` columns wide with the resized crop placed
 * from the left (`resizedWidth` columns) and zeros — normalised mid-grey, not black — filling the
 * rest. The width is the crop's own ratio clamped into `[MIN_WIDTH, MAX_WIDTH]`: short lines are
 * padded up to the official 320, wider ones grow to keep their text at its true aspect, and past
 * [PpOcrGeometry.MAX_WIDTH] they are squeezed as `RecResizeImg` does past its input width. That one
 * bound keeps the timestep count about `width/8` (160 at the 1280 maximum) — and so the `[T,18959]`
 * output — bounded. Pure Kotlin so it can be unit tested.
 */
internal data class PpOcrPlan(val width: Int, val resizedWidth: Int, val rotated: Boolean)

internal object PpOcrGeometry {
    /** Both recognisers were exported at height 48. */
    internal const val MODEL_HEIGHT = 48

    /**
     * The input width floor. 320 is PaddleOCR's `RecResizeImg` default (`image_shape: [3,48,320]`),
     * so a line narrower than it is padded to 320 in the normalised-grey the padding uses.
     */
    internal const val MIN_WIDTH = 320

    /**
     * The single upper bound on the input width. A 48-pixel line of CJK glyphs is about square, so
     * 1280 covers roughly 26 characters before the crop is squeezed; the timestep count stays at most
     * 160 and the `[T,18959]` logits under ~12 MB. Lines wider than this keep their whole text but are
     * squeezed, the same as `RecResizeImg` does past its input width.
     */
    internal const val MAX_WIDTH = 1280

    internal fun plan(sourceWidth: Int, sourceHeight: Int): PpOcrPlan {
        val rotated = sourceHeight > sourceWidth
        val cropWidth = if (rotated) sourceHeight else sourceWidth
        val cropHeight = if (rotated) sourceWidth else sourceHeight
        val natural = if (cropHeight <= 0) {
            1
        } else {
            ceil(MODEL_HEIGHT.toDouble() * cropWidth / cropHeight).toInt().coerceAtLeast(1)
        }
        val width = natural.coerceIn(MIN_WIDTH, MAX_WIDTH)
        return PpOcrPlan(width, natural.coerceAtMost(MAX_WIDTH), rotated)
    }
}

/**
 * Turns one crop into the `[1,3,48,W]` float tensor both recognisers take: a quarter turn first when
 * [PpOcrPlan.rotated], resized to the plan's width at height 48, left-aligned on a zero canvas, then
 * planar BGR scaled to `[0,1]` and normalised by mean 0.5 / std 0.5 — PaddleOCR's
 * `DecodeImage(img_mode=BGR)` + `RecResizeImg`, which both models were trained and exported under.
 * Zero on the canvas is normalised mid-grey (the value a 127.5 pixel maps to), which is what
 * `RecResizeImg` pads with, not black.
 *
 * Bitmaps it creates are recycled in a `finally`; the caller's [crop] is never recycled, and an
 * allocation failure in between still frees what was created already.
 */
internal object PpOcrPreprocess {
    internal fun toModelInput(crop: Bitmap, plan: PpOcrPlan): FloatArray {
        val turned = if (plan.rotated) quarterTurnCounterClockwise(crop) else crop
        try {
            val width = plan.resizedWidth.coerceAtLeast(1)
            val height = PpOcrGeometry.MODEL_HEIGHT
            val scaled = if (turned.width != width || turned.height != height) {
                Bitmap.createScaledBitmap(turned, width, height, true)
            } else {
                turned
            }
            try {
                val plane = plan.width * height
                val input = FloatArray(plane * 3)
                val pixels = IntArray(width * height)
                scaled.getPixels(pixels, 0, width, 0, 0, width, height)
                for (row in 0 until height) {
                    val sourceRow = row * width
                    val targetRow = row * plan.width
                    for (column in 0 until width) {
                        val pixel = pixels[sourceRow + column]
                        val index = targetRow + column
                        input[index] = ((pixel and 0xFF) * 2f / 255f) - 1f
                        input[plane + index] = (((pixel shr 8) and 0xFF) * 2f / 255f) - 1f
                        input[plane * 2 + index] = (((pixel shr 16) and 0xFF) * 2f / 255f) - 1f
                    }
                }
                return input
            } finally {
                if (scaled !== crop && scaled !== turned) scaled.recycle()
            }
        } finally {
            if (turned !== crop) turned.recycle()
        }
    }

    private fun quarterTurnCounterClockwise(bitmap: Bitmap): Bitmap {
        val matrix = Matrix().apply { postRotate(-90f) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}

/** One decoded CTC character emission with its inclusive timestep run `[startStep, endStep]`. */
internal data class CtcCharSpan(
    val text: String,
    val startStep: Int,
    val endStep: Int
)

/** Full PP-OCR recognition result carrying both text and CTC timestep geometry. */
internal data class PpOcrRecognition(
    val text: String,
    val spans: List<CtcCharSpan>,
    val plan: PpOcrPlan,
    val stepWidth: Double
)

/**
 * CTC greedy decoding for the recognisers' `[T,18959]` logits: per timestep take the most likely
 * class, drop blanks (class 0) and collapse a class repeated across consecutive timesteps (the
 * duplicate collapse of PaddleOCR's `CTCLabelDecode`, which keeps a class that recurs after a blank).
 * A space is class `dict.size + 1` and is kept, as the upstream decoder keeps it. Pure, so it can be
 * unit tested without a session.
 */
internal object PpOcrCtc {
    /**
     * Sub-timestep receptive-field center offset for PP-OCRv6's stride-8 PPLCNetV3 backbone:
     * two stride-2 3x3 convs (pad 1, centered at +0) followed by a stride-2 2x2 pool (+2 px / 8 = +0.25).
     */
    private const val RECEPTIVE_FIELD_STEP_OFFSET = 0.25

    internal fun decode(logits: FloatBuffer, steps: Int, classes: Int, vocab: List<String>): String =
        decodeWithSteps(logits, steps, classes, vocab).joinToString("") { it.text }

    internal fun decodeWithSteps(
        logits: FloatBuffer,
        steps: Int,
        classes: Int,
        vocab: List<String>
    ): List<CtcCharSpan> {
        val tokens = IntArray(steps)
        var validSteps = 0
        for (step in 0 until steps) {
            val base = step.toLong() * classes
            if (base + classes > logits.capacity()) break
            var best = 0
            var bestScore = logits.get(base.toInt())
            for (candidate in 1 until classes) {
                val score = logits.get((base + candidate).toInt())
                if (score > bestScore) {
                    bestScore = score
                    best = candidate
                }
            }
            tokens[step] = best
            validSteps = step + 1
        }
        return decodeTokensWithSteps(tokens, vocab, validSteps)
    }

    internal fun decodeTokensWithSteps(
        tokens: IntArray,
        vocab: List<String>,
        length: Int = tokens.size
    ): List<CtcCharSpan> {
        val spans = ArrayList<CtcCharSpan>()
        var previous = -1
        var step = 0
        while (step < length) {
            val id = tokens[step]
            if (id != 0 && id != previous && id > 0 && id < vocab.size) {
                val startStep = step
                var endStep = step
                while (endStep + 1 < length && tokens[endStep + 1] == id) {
                    endStep++
                }
                spans.add(CtcCharSpan(vocab[id], startStep, endStep))
                step = endStep + 1
                previous = id
            } else {
                previous = id
                step++
            }
        }
        return spans
    }

    /**
     * Projects [spans] from CTC timestep coordinates back onto exact bitmap-pixel [Box]es.
     *
     * Because each CTC spike fires at the visual location of the glyph it decoded, the resulting
     * boxes stay locked onto every word even when ML Kit drops/inserts characters, PP-OCRv6 drops
     * a rare kanji or punctuation mark, a visual space goes untranscribed, or a trailing UI icon
     * sits inside the line box.
     *
     * Returns one [Box] per UTF-16 character across [spans], or null if geometry is incompatible
     * (e.g. an almost-square box whose rotation disagrees with [vertical]).
     */
    internal fun buildCharBoxes(
        spans: List<CtcCharSpan>,
        cropBox: Box,
        lineBounds: Box,
        plan: PpOcrPlan,
        stepWidth: Double,
        vertical: Boolean,
        bitmapWidth: Int,
        bitmapHeight: Int
    ): List<Box>? {
        if (spans.isEmpty() || plan.resizedWidth <= 0 || stepWidth <= 0.0) return null
        if (plan.rotated != vertical) {
            return if (spans.size == 1 && spans[0].text.length == 1) listOf(lineBounds) else null
        }

        val cropMainStart = if (vertical) cropBox.top else cropBox.left
        val cropMainSize = if (vertical) cropBox.height else cropBox.width
        val cropMainEnd = cropMainStart + cropMainSize
        if (cropMainSize <= 0) return null

        val crossLow = (if (vertical) lineBounds.left else lineBounds.top).coerceIn(0, (if (vertical) bitmapWidth else bitmapHeight) - 1)
        val crossHigh = (if (vertical) lineBounds.right else lineBounds.bottom)
            .coerceIn(crossLow + 1, if (vertical) bitmapWidth else bitmapHeight)
        val crossSize = (crossHigh - crossLow).coerceAtLeast(1)
        val scale = cropMainSize.toDouble() / plan.resizedWidth.toDouble()

        val centers = DoubleArray(spans.size) { i ->
            val tMid = 0.5 * (spans[i].startStep + spans[i].endStep) + RECEPTIVE_FIELD_STEP_OFFSET
            (cropMainStart + tMid * stepWidth * scale).coerceIn(cropMainStart.toDouble(), cropMainEnd.toDouble())
        }

        // Estimate the nominal full-width character advance from normal adjacent spacings (excluding
        // large gaps over spaces or dropped characters) and clamp relative to the line thickness.
        val rawDeltas = ArrayList<Double>(spans.size)
        val normalDeltas = ArrayList<Double>(spans.size)
        for (i in 0 until spans.size - 1) {
            val d = centers[i + 1] - centers[i]
            if (d > 0.0) {
                rawDeltas.add(d)
                if (d <= crossSize * 1.6) normalDeltas.add(d)
            }
        }
        val chosenDeltas = if (normalDeltas.isNotEmpty()) normalDeltas else rawDeltas
        val em = if (chosenDeltas.isNotEmpty()) {
            chosenDeltas.sort()
            chosenDeltas[chosenDeltas.size / 2].coerceIn(crossSize * 0.60, crossSize * 1.35)
        } else {
            crossSize.toDouble()
        }

        val halfWidths = DoubleArray(spans.size) { i ->
            val s = spans[i].text
            if (s.length == 1) {
                val ch = s[0]
                when {
                    ch.code in 0x0020..0x007E -> 0.32 * em
                    ch in "「『（【」』）】。、.,・" -> 0.36 * em
                    else -> 0.50 * em
                }
            } else {
                0.50 * em * s.length
            }
        }

        val starts = DoubleArray(spans.size) { i -> centers[i] - halfWidths[i] }
        val ends = DoubleArray(spans.size) { i -> centers[i] + halfWidths[i] }

        // Resolve adjacent characters: split overlaps cleanly, close sub-0.35 em quantization slivers
        // inside contiguous words, and leave larger gaps (dropped chars / visual spaces) open so
        // word dim regions never stretch over empty space or unrecognised kanji.
        for (i in 0 until spans.size - 1) {
            val gap = starts[i + 1] - ends[i]
            if (gap < 0.0 || gap <= 0.35 * em) {
                val weight = halfWidths[i] / (halfWidths[i] + halfWidths[i + 1]).coerceAtLeast(1e-6)
                val split = centers[i] + (centers[i + 1] - centers[i]) * weight
                ends[i] = split
                starts[i + 1] = split
            }
        }

        val mainLimit = if (vertical) bitmapHeight else bitmapWidth
        val result = ArrayList<Box>(spans.sumOf { it.text.length })
        for (i in spans.indices) {
            val s = starts[i].roundToInt().coerceIn(0, (mainLimit - 1).coerceAtLeast(0))
            val e = ends[i].roundToInt().coerceIn(s + 1, mainLimit.coerceAtLeast(s + 1))
            val charCount = spans[i].text.length
            if (charCount <= 1) {
                result.add(if (vertical) Box(crossLow, s, crossHigh, e) else Box(s, crossLow, e, crossHigh))
            } else {
                for (c in 0 until charCount) {
                    val cs = s + (e - s) * c / charCount
                    val ce = (s + (e - s) * (c + 1) / charCount).coerceAtLeast(cs + 1)
                    result.add(
                        if (vertical) Box(crossLow, cs, crossHigh, ce.coerceAtMost(mainLimit.coerceAtLeast(cs + 1)))
                        else Box(cs, crossLow, ce.coerceAtMost(mainLimit.coerceAtLeast(cs + 1)), crossHigh)
                    )
                }
            }
        }
        return result
    }
}

/**
 * The recognisers' shared dictionary: one symbol per line, indexed from 1 with the CTC blank at 0 and
 * a space appended last, so a decoded class maps straight onto a string.
 */
internal object PpOcrVocabulary {
    internal fun load(file: File): List<String> = listOf("blank") + file.readLines() + listOf(" ")
}
