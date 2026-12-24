/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.anki

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Temp files for sharing an image with AnkiDroid, and Gaten's display copies of the images it sent
 * (see AnkiMediaStore.kt). The store is one per process over the app's private directories; its
 * maintenance runs on [Dispatchers.IO] after every save and once per process, on first use.
 */
object AnkiMediaCache {

    private const val TAG = "AnkiMediaCache"
    private const val SHARE_DIR = "anki_media_share"
    private const val LEGACY_CACHE_DIR = "anki_media_cache"
    private const val MEDIA_DIR = "anki_media"

    // A method reference, not a call: the AnkiDroid lint check the release build runs rejects a bare
    // `System.currentTimeMillis()` (see AccessibilityReturn.kt).
    private val now: () -> Long = System::currentTimeMillis
    private val engineInitLock = Any()
    @Volatile
    private var engineInstance: AnkiMediaEngine? = null
    private val startupMaintenanceScheduled = AtomicBoolean(false)
    private val maintenanceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val maintenanceMutex = Mutex()

    /**
     * Starts the once-per-process maintenance pass in the background, without waiting for the first
     * card that needs an image. Called at app start so an older build's `anki_media_cache` (which the
     * backup rules do not list) is moved into the backed-up store even if no card is opened.
     */
    fun startMaintenance(context: Context) {
        ensureStartupMaintenance(engineFor(context))
    }

    fun writeShareTempFile(context: Context, bytes: ByteArray, prefix: String = "gaten_card"): File {
        val dir = File(context.cacheDir, SHARE_DIR).apply { mkdirs() }
        val safePrefix = prefix
            .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            .ifEmpty { "gaten_card" }
        val file = File.createTempFile("${safePrefix}_", ".jpg", dir)
        file.writeBytes(bytes)
        return file
    }

    /**
     * Keeps a compact copy of [bytes], the image AnkiDroid stored as [filename]. Only Gaten's copy is
     * re-encoded; the bytes AnkiDroid got are untouched.
     */
    fun saveCached(context: Context, filename: String, bytes: ByteArray): File {
        val engine = engineFor(context)
        val saved = engine.save(filename, bytes)
        startupMaintenanceScheduled.set(true)
        scheduleMaintenance(engine)
        return saved
    }

    /** The stored copy of AnkiDroid's [filename] in either tier, or null when this phone does not have it. */
    fun cachedFile(context: Context, filename: String): File? {
        val engine = engineFor(context)
        ensureStartupMaintenance(engine)
        return engine.lookup(filename)
    }

    fun hasAllCached(context: Context, filenames: List<String>): Boolean {
        val engine = engineFor(context)
        ensureStartupMaintenance(engine)
        return engine.hasAll(filenames)
    }

    /** The MIME type of a stored copy: blobs are usually WebP even though the card asks for a `.jpg` name. */
    fun sniffMimeType(file: File, requestedFilename: String?): String {
        val header = ByteArray(12)
        val read = try {
            file.inputStream().use { it.read(header) }.coerceAtLeast(0)
        } catch (_: IOException) {
            0
        }
        return sniffImageMimeType(header, read, requestedFilename)
    }

    fun deleteShareTempFile(file: File) {
        runCatching {
            if (file.exists()) {
                file.delete()
            }
        }
    }

    private fun engineFor(context: Context): AnkiMediaEngine {
        engineInstance?.let { return it }
        return synchronized(engineInitLock) {
            engineInstance?.let { return it }
            val app = context.applicationContext
            AnkiMediaEngine(
                backedUpDir = File(app.filesDir, MEDIA_DIR),
                localOnlyDir = File(app.noBackupFilesDir, MEDIA_DIR),
                legacyDir = File(app.filesDir, LEGACY_CACHE_DIR),
                transcoder = AndroidMediaTranscoder,
                clock = now,
                onCapEvicted = { count, beforeBytes, afterBytes ->
                    Log.w(
                        TAG,
                        "Evicted $count oldest Anki media blobs to enforce safety cap ($beforeBytes -> $afterBytes bytes)"
                    )
                }
            ).also { engineInstance = it }
        }
    }

    private fun ensureStartupMaintenance(engine: AnkiMediaEngine) {
        if (startupMaintenanceScheduled.compareAndSet(false, true)) {
            scheduleMaintenance(engine)
        }
    }

    private fun scheduleMaintenance(engine: AnkiMediaEngine) {
        maintenanceScope.launch {
            maintenanceMutex.withLock {
                try {
                    engine.runMaintenance()
                } catch (e: Exception) {
                    Log.w(TAG, "Anki media maintenance failed", e)
                }
            }
        }
    }
}

private object AndroidMediaTranscoder : MediaTranscoder {

    override fun encodeInitial(originalBytes: ByteArray, maxEdgePx: Int, quality: Int): ByteArray? {
        val decoded = try {
            BitmapFactory.decodeByteArray(originalBytes, 0, originalBytes.size)
        } catch (_: Exception) {
            null
        } ?: return null

        var scaled: Bitmap? = null
        try {
            val longEdge = maxOf(decoded.width, decoded.height)
            val target = if (maxEdgePx > 0 && longEdge > maxEdgePx) {
                val ratio = maxEdgePx.toFloat() / longEdge.toFloat()
                val outW = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val outH = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, outW, outH, true).also { scaled = it }
            } else {
                decoded
            }
            val out = ByteArrayOutputStream()
            val ok = target.compress(webpLossyFormat(), quality.coerceIn(1, 100), out)
            if (!ok || out.size() == 0) return null
            return out.toByteArray()
        } catch (_: Exception) {
            return null
        } finally {
            if (scaled != null && scaled !== decoded) {
                scaled?.recycle()
            }
            decoded.recycle()
        }
    }

    override fun reencodeAged(blobBytes: ByteArray, maxEdgePx: Int, quality: Int): MediaReencodeResult {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(blobBytes, 0, blobBytes.size, opts)
        } catch (_: Exception) {
            return MediaReencodeResult.Failed
        }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
            return MediaReencodeResult.Failed
        }
        if (maxOf(opts.outWidth, opts.outHeight) <= maxEdgePx) {
            return MediaReencodeResult.Unchanged
        }
        val encoded = encodeInitial(blobBytes, maxEdgePx, quality) ?: return MediaReencodeResult.Failed
        return MediaReencodeResult.Encoded(encoded, MEDIA_LEVEL_480)
    }

    private fun webpLossyFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
}
