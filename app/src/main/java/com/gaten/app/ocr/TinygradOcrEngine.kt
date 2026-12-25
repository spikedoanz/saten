/*
 * Saten / Gaten — tinygrad Adreno OpenCL PP-OCRv6 recognition engine.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToInt

internal object TinygradClBridge {
    private const val TAG = "GatenOcr"

    val isAvailable: Boolean = try {
        System.loadLibrary("tinygrad_ocr")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.w(TAG, "libtinygrad_ocr.so unavailable: ${e.message}")
        false
    }

    @JvmStatic external fun nativeCreate(): Long
    @JvmStatic external fun nativeInit(handle: Long, modelDir: String, cacheDir: String): String?
    @JvmStatic external fun nativeDeviceInfo(handle: Long): String
    @JvmStatic external fun nativeSupportedWidths(handle: Long): IntArray?
    @JvmStatic external fun nativeRecognize(handle: Long, planarBgr: FloatArray, srcWidth: Int): IntArray?
    @JvmStatic external fun nativeRecognizeStrip(handle: Long, bitmap: Bitmap, itemSpecs: IntArray, stripWidth: Int): IntArray?
    @JvmStatic external fun nativeDestroy(handle: Long)
}

/**
 * GPU-accelerated PP-OCRv6 recognizer running tinygrad-compiled OpenCL kernels
 * directly on Qualcomm Adreno GPUs via `libOpenCL.so`.
 *
 * Key latency optimizations:
 *  - Zero-copy native bilinear resize + BGR FP16 conversion directly from locked `ARGB_8888`
 *    Bitmaps (`AndroidBitmap_lockPixels`), eliminating per-line Kotlin Bitmap/array allocations.
 *  - Horizontal strip-packing (`inferBatchStripPacked`): packs multiple screen lines separated by
 *    32 px mid-grey gaps into 1–2 GPU passes instead of N serial passes, sharing weight reads.
 *  - Cached bundle lookup (zero per-line filesystem `stat()` syscalls once initialized).
 *
 * Thread safety: callers hold [PpOcrEngine]'s mutex.
 */
internal object TinygradOcrEngine {
    private const val TAG = "GatenOcr"
    private const val BUNDLE_DIR = "pp-ocr/tinygrad"
    private const val MODEL_FILE = "model.tgcl"
    private const val WEIGHTS_FILE = "weights.bin"
    private const val DICT_FILE = "dict.txt"

    /** Blank mid-grey separator between lines packed into the same GPU strip (multiple of 8 px). */
    private const val STRIP_GAP_PX = 32

    /**
     * Conservative 0.85x horizontal aspect factor for lines wider than 384 px (verified 70/70 exact
     * on real Mahoyo VN dialogue, shrinking wide 1067 px lines into faster 960 px buckets and
     * letting more lines pack into fewer GPU strips).
     */
    private const val WIDE_LINE_SCALE_THRESHOLD = 384
    private const val WIDE_LINE_X_SCALE = 0.85

    private class Loaded(
        val key: String,
        val handle: Long,
        val vocab: List<String>,
        val widths: IntArray
    )

    @Volatile
    private var loaded: Loaded? = null
    private var failedKey: String? = null
    @Volatile
    private var cachedPresent: Boolean? = null

    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun isBundlePresent(context: Context): Boolean {
        if (loaded != null) return true
        cachedPresent?.let { return it }
        val present = resolveBundle(context) != null
        cachedPresent = present
        return present
    }

    /** Preloads the Adreno OpenCL binary cache and GPU weights once in the background. */
    fun preloadAsync(context: Context) {
        if (!TinygradClBridge.isAvailable) return
        val appContext = context.applicationContext
        if (!isBundlePresent(appContext)) return
        preloadScope.launch {
            PpOcrEngine.preloadTinygrad(appContext)
        }
    }

    internal fun ensureLoaded(context: Context): Boolean = load(context) != null

    fun infer(context: Context, crop: Bitmap): String? = inferDetailed(context, crop)?.text

    fun inferDetailed(context: Context, crop: Bitmap): PpOcrRecognition? {
        if (!TinygradClBridge.isAvailable) return null
        val session = load(context) ?: return null
        val cropBox = Box(0, 0, crop.width, crop.height)
        return inferFromBitmapBox(session, crop, cropBox)
    }

    /** Zero-copy single-line recognition directly from a region of [bitmap]. */
    fun inferDetailedRegion(context: Context, bitmap: Bitmap, cropBox: Box): PpOcrRecognition? {
        if (!TinygradClBridge.isAvailable) return null
        val session = load(context) ?: return null
        return inferFromBitmapBox(session, bitmap, cropBox)
    }

    private fun inferFromBitmapBox(session: Loaded, bitmap: Bitmap, cropBox: Box): PpOcrRecognition? {
        val started = SystemClock.elapsedRealtime()
        val plan = planFor(cropBox.width, cropBox.height, session.widths)

        // Fast zero-copy native path for ARGB_8888 Bitmaps
        val tokens = if (bitmap.config == Bitmap.Config.ARGB_8888) {
            val specs = intArrayOf(
                cropBox.left, cropBox.top, cropBox.right, cropBox.bottom,
                0, plan.resizedWidth, if (plan.rotated) 1 else 0
            )
            TinygradClBridge.nativeRecognizeStrip(session.handle, bitmap, specs, plan.width)
        } else {
            val sub = if (cropBox.left == 0 && cropBox.top == 0 &&
                cropBox.width == bitmap.width && cropBox.height == bitmap.height
            ) bitmap else Bitmap.createBitmap(bitmap, cropBox.left, cropBox.top, cropBox.width, cropBox.height)
            try {
                val input = PpOcrPreprocess.toModelInput(sub, plan)
                TinygradClBridge.nativeRecognize(session.handle, input, plan.width)
            } finally {
                if (sub !== bitmap) sub.recycle()
            }
        } ?: return null

        val spans = PpOcrCtc.decodeTokensWithSteps(tokens, session.vocab)
        val text = spans.joinToString("") { it.text }
        Log.d(
            TAG,
            "tinygrad-ocr wall=${SystemClock.elapsedRealtime() - started}ms " +
                "srcW=${plan.resizedWidth} bktW=${plan.width} textLen=${text.length}"
        )
        return PpOcrRecognition(text = text, spans = spans, plan = plan, stepWidth = 8.0)
    }

    /** Input descriptor for strip-packed batch recognition. */
    internal data class BatchLineInput(
        val lineIndex: Int,
        val line: ScreenLine,
        val cropBox: Box
    )

    /**
     * Recognizes multiple screen lines in 1–2 strip-packed GPU passes (packing lines horizontally
     * with 32 px mid-grey gaps into the tightest compiled bucket width), returning exact
     * CTC-anchored [LineReading] per line index.
     */
    internal fun inferBatchStripPacked(
        context: Context,
        bitmap: Bitmap,
        items: List<BatchLineInput>
    ): Map<Int, LineReading>? {
        if (!TinygradClBridge.isAvailable || items.isEmpty()) return null
        if (bitmap.config != Bitmap.Config.ARGB_8888) return null
        val session = load(context) ?: return null
        val maxBucketW = session.widths.maxOrNull() ?: PpOcrGeometry.MAX_WIDTH
        val tBatch0 = SystemClock.elapsedRealtime()

        data class Planned(
            val input: BatchLineInput,
            val rotated: Boolean,
            val resizedW: Int
        )

        val planned = items.map { item ->
            val rot = item.cropBox.height > item.cropBox.width
            val cw = if (rot) item.cropBox.height else item.cropBox.width
            val ch = if (rot) item.cropBox.width else item.cropBox.height
            val natural = if (ch <= 0) 1 else ceil(PpOcrGeometry.MODEL_HEIGHT.toDouble() * cw / ch).toInt().coerceAtLeast(1)
            val scaled = if (natural > WIDE_LINE_SCALE_THRESHOLD) {
                (natural * WIDE_LINE_X_SCALE).roundToInt().coerceAtLeast(WIDE_LINE_SCALE_THRESHOLD)
            } else {
                natural
            }
            val clampedW = scaled.coerceIn(16, maxBucketW)
            Planned(item, rot, clampedW)
        }

        // First-Fit Decreasing bin-packing into strips of width <= maxBucketW.
        // Round each item's start offset to a multiple of 8 px so CTC stride-8 timesteps align cleanly!
        data class PlacedItem(val planned: Planned, val dstX: Int)
        data class Strip(val items: MutableList<PlacedItem>, var usedWidth: Int)

        val strips = ArrayList<Strip>()
        for (p in planned.sortedByDescending { it.resizedW }) {
            var placed = false
            for (s in strips) {
                val startX = ((s.usedWidth + STRIP_GAP_PX + 7) / 8) * 8
                if (startX + p.resizedW <= maxBucketW) {
                    s.items.add(PlacedItem(p, startX))
                    s.usedWidth = startX + p.resizedW
                    placed = true
                    break
                }
            }
            if (!placed) {
                strips.add(Strip(mutableListOf(PlacedItem(p, 0)), p.resizedW))
            }
        }

        val results = HashMap<Int, LineReading>(items.size)
        for (strip in strips) {
            val stripW = strip.usedWidth.coerceAtMost(maxBucketW)
            val specs = IntArray(strip.items.size * 7)
            for (i in strip.items.indices) {
                val pi = strip.items[i]
                val cb = pi.planned.input.cropBox
                specs[i * 7 + 0] = cb.left
                specs[i * 7 + 1] = cb.top
                specs[i * 7 + 2] = cb.right
                specs[i * 7 + 3] = cb.bottom
                specs[i * 7 + 4] = pi.dstX
                specs[i * 7 + 5] = pi.planned.resizedW
                specs[i * 7 + 6] = if (pi.planned.rotated) 1 else 0
            }

            val tokens = TinygradClBridge.nativeRecognizeStrip(session.handle, bitmap, specs, stripW) ?: continue
            val allSpans = PpOcrCtc.decodeTokensWithSteps(tokens, session.vocab)

            // Partition decoded CTC spans back to each line by timestep center vs item midpoint boundaries.
            val boundaries = DoubleArray(strip.items.size + 1)
            boundaries[0] = -1e9
            for (i in 0 until strip.items.size - 1) {
                val endA = strip.items[i].dstX + strip.items[i].planned.resizedW
                val startB = strip.items[i + 1].dstX
                boundaries[i + 1] = ((endA + startB) * 0.5) / 8.0
            }
            boundaries[strip.items.size] = 1e9

            val perItemSpans = Array(strip.items.size) { ArrayList<CtcCharSpan>() }
            for (sp in allSpans) {
                val mid = 0.5 * (sp.startStep + sp.endStep)
                for (i in strip.items.indices) {
                    if (mid >= boundaries[i] && mid < boundaries[i + 1]) {
                        val stepOffset = strip.items[i].dstX / 8
                        val localStart = (sp.startStep - stepOffset).coerceAtLeast(0)
                        val localEnd = (sp.endStep - stepOffset).coerceAtLeast(localStart)
                        perItemSpans[i].add(CtcCharSpan(sp.text, localStart, localEnd))
                        break
                    }
                }
            }

            for (i in strip.items.indices) {
                val pi = strip.items[i]
                val spans = perItemSpans[i]
                val text = spans.joinToString("") { it.text }
                if (OcrLinePolicy.isUnreadable(text) || !JapaneseText.isJapaneseLine(text)) continue
                val line = pi.planned.input.line
                val plan = PpOcrPlan(
                    width = pi.planned.resizedW,
                    resizedWidth = pi.planned.resizedW,
                    rotated = pi.planned.rotated
                )
                val charBoxes = PpOcrCtc.buildCharBoxes(
                    spans = spans,
                    cropBox = pi.planned.input.cropBox,
                    lineBounds = line.bounds,
                    plan = plan,
                    stepWidth = 8.0,
                    vertical = line.vertical,
                    bitmapWidth = bitmap.width,
                    bitmapHeight = bitmap.height
                )
                results[pi.planned.input.lineIndex] = LineReading(text, charBoxes)
            }
        }

        Log.i(
            TAG,
            "tinygrad batch: ${items.size} lines -> ${strips.size} strip(s), " +
                "${results.size} Japanese hits in ${SystemClock.elapsedRealtime() - tBatch0} ms"
        )
        return results
    }

    private fun planFor(sourceWidth: Int, sourceHeight: Int, supportedWidths: IntArray): PpOcrPlan {
        val rotated = sourceHeight > sourceWidth
        val cw = if (rotated) sourceHeight else sourceWidth
        val ch = if (rotated) sourceWidth else sourceHeight
        val maxW = supportedWidths.maxOrNull() ?: PpOcrGeometry.MAX_WIDTH
        val minW = supportedWidths.minOrNull() ?: PpOcrGeometry.MIN_WIDTH
        val natural = if (ch <= 0) 1 else ceil(PpOcrGeometry.MODEL_HEIGHT.toDouble() * cw / ch).toInt().coerceAtLeast(1)
        val scaled = if (natural > WIDE_LINE_SCALE_THRESHOLD) {
            (natural * WIDE_LINE_X_SCALE).roundToInt().coerceAtLeast(WIDE_LINE_SCALE_THRESHOLD)
        } else {
            natural
        }
        val resizedW = scaled.coerceAtMost(maxW)
        val bucketW = supportedWidths.firstOrNull { it >= resizedW } ?: maxW.coerceAtLeast(minW)
        return PpOcrPlan(width = bucketW, resizedWidth = resizedW, rotated = rotated)
    }

    fun release(): Boolean {
        val dropped = loaded ?: return false
        loaded = null
        TinygradClBridge.nativeDestroy(dropped.handle)
        return true
    }

    private data class BundleFiles(val dir: File, val model: File, val weights: File, val dict: File)

    private fun resolveBundle(context: Context): BundleFiles? {
        val ext = context.getExternalFilesDir(null) ?: return null
        val dir = File(ext, BUNDLE_DIR)
        val model = File(dir, MODEL_FILE)
        val weights = File(dir, WEIGHTS_FILE)
        if (!model.isFile || !weights.isFile) return null
        val dict = File(dir, DICT_FILE).takeIf { it.isFile }
            ?: File(ext, "${PpOcrPack.ASSET_DIR}/$DICT_FILE").takeIf { it.isFile }
            ?: PpOcrModel.dictFile(context)?.takeIf { it.isFile }
            ?: return null
        return BundleFiles(dir, model, weights, dict)
    }

    private fun load(context: Context): Loaded? {
        // Fast path: already resident in VRAM — zero filesystem stat() syscalls on hot path!
        loaded?.let { return it }

        val bundle = resolveBundle(context) ?: run {
            cachedPresent = false
            release()
            return null
        }
        cachedPresent = true
        val key = "${bundle.model.length()}:${bundle.model.lastModified()}:" +
            "${bundle.weights.length()}:${bundle.weights.lastModified()}:" +
            "${bundle.dict.length()}:${bundle.dict.lastModified()}"

        if (failedKey == key) return null

        val cacheDir = File(context.codeCacheDir, "tinygrad_cl").apply { mkdirs() }
        val handle = TinygradClBridge.nativeCreate()
        if (handle == 0L) return null

        val err = TinygradClBridge.nativeInit(handle, bundle.dir.absolutePath, cacheDir.absolutePath)
        if (err != null) {
            Log.w(TAG, "tinygrad-cl init failed, will fall back to ORT CPU: $err")
            TinygradClBridge.nativeDestroy(handle)
            failedKey = key
            return null
        }

        val vocab = PpOcrVocabulary.load(bundle.dict)
        val widths = TinygradClBridge.nativeSupportedWidths(handle)?.takeIf { it.isNotEmpty() }
            ?: intArrayOf(320, 640, 1024, 1280)
        Log.i(TAG, "tinygrad-cl initialized on ${TinygradClBridge.nativeDeviceInfo(handle)} widths=${widths.joinToString()}")
        return Loaded(key, handle, vocab, widths).also { loaded = it }
    }
}
