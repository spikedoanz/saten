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
    @JvmStatic external fun nativeRecognize(handle: Long, planarBgr: FloatArray, srcWidth: Int): IntArray?
    @JvmStatic external fun nativeDestroy(handle: Long)
}

/**
 * GPU-accelerated PP-OCRv6 recognizer running tinygrad-compiled OpenCL kernels
 * directly on Qualcomm Adreno GPUs via `libOpenCL.so` (zero CPU thread spikes).
 *
 * Expects sideloaded files in `<externalFilesDir>/pp-ocr/tinygrad/`:
 *   - `model.tgcl`  (tinygrad OpenCL C kernels + execution schedules)
 *   - `weights.bin` (deduplicated FP16 weights)
 *   - `dict.txt`    (or falls back to `<externalFilesDir>/pp-ocr/medium/dict.txt`)
 *
 * Thread safety: callers hold [PpOcrEngine]'s mutex.
 */
internal object TinygradOcrEngine {
    private const val TAG = "GatenOcr"
    private const val BUNDLE_DIR = "pp-ocr/tinygrad"
    private const val MODEL_FILE = "model.tgcl"
    private const val WEIGHTS_FILE = "weights.bin"
    private const val DICT_FILE = "dict.txt"

    private class Loaded(
        val key: String,
        val handle: Long,
        val vocab: List<String>
    )

    private var loaded: Loaded? = null
    private var failedKey: String? = null

    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun isBundlePresent(context: Context): Boolean = resolveBundle(context) != null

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
        val started = SystemClock.elapsedRealtime()
        val session = load(context) ?: return null
        val plan = PpOcrGeometry.plan(crop.width, crop.height)
        val input = PpOcrPreprocess.toModelInput(crop, plan)
        val preAt = SystemClock.elapsedRealtime()

        val tokens = TinygradClBridge.nativeRecognize(session.handle, input, plan.width) ?: return null
        val spans = PpOcrCtc.decodeTokensWithSteps(tokens, session.vocab)
        val text = spans.joinToString("") { it.text }
        Log.d(
            TAG,
            "tinygrad-ocr wall: load+pre=${preAt - started}ms gpu+dec=${SystemClock.elapsedRealtime() - preAt}ms " +
                "width=${plan.width} textLen=${text.length}"
        )
        // Every compiled tinygrad bucket (320, 640, 1024, 1280) is padded on the right to bktW with
        // exactly bktW / 8 CTC timesteps, so each timestep advances exactly 8.0 resized pixels.
        return PpOcrRecognition(text = text, spans = spans, plan = plan, stepWidth = 8.0)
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
        val bundle = resolveBundle(context) ?: run {
            release()
            return null
        }
        val key = "${bundle.model.length()}:${bundle.model.lastModified()}:" +
            "${bundle.weights.length()}:${bundle.weights.lastModified()}:" +
            "${bundle.dict.length()}:${bundle.dict.lastModified()}"

        loaded?.let { if (it.key == key) return it }
        if (failedKey == key) return null
        release()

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
        Log.i(TAG, "tinygrad-cl initialized on ${TinygradClBridge.nativeDeviceInfo(handle)}")
        return Loaded(key, handle, vocab).also { loaded = it }
    }
}
