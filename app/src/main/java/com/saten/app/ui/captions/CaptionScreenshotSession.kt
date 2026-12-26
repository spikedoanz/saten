package com.saten.app.ui.captions

import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

sealed interface CaptionScreenshotResult<out T : Any> {
    data class Captured<T : Any>(val bitmap: T) : CaptionScreenshotResult<T>
    data object Unavailable : CaptionScreenshotResult<Nothing>
}

fun interface CaptionScreenCapturer<T : Any> {
    fun capture(onResult: (CaptionScreenshotResult<T>) -> Unit): () -> Unit

    companion object {
        fun <T : Any> unavailable(): CaptionScreenCapturer<T> = CaptionScreenCapturer { onResult ->
            onResult(CaptionScreenshotResult.Unavailable)
            return@CaptionScreenCapturer {}
        }
    }
}

internal class CaptionLookupScreenshotSession<T : Any>(
    private val isImageEnabled: () -> Boolean,
    private val isScreenLookupActive: () -> Boolean,
    private val capturer: CaptionScreenCapturer<T>,
    private val getScreenshot: () -> T?,
    private val setScreenshot: (T?) -> Unit,
    private val clearScreenshot: () -> Unit,
    private val recycleBitmap: (T) -> Unit,
    private val onUnavailable: () -> Unit
) {
    private var ownedScreenshot: T? = null

    /** Publish only a fresh frame belonging to this lookup. A regular screen lookup takes priority. */
    suspend fun prepareForLookup(): Boolean {
        clearOwnedAndStale()
        if (!isImageEnabled()) {
            return false
        }
        if (isScreenLookupActive()) {
            onUnavailable()
            return false
        }
        val result = kotlinx.coroutines.withTimeoutOrNull(2_000L) { awaitCapture() }
            ?: CaptionScreenshotResult.Unavailable
        return when (result) {
            is CaptionScreenshotResult.Captured -> {
                if (isScreenLookupActive()) {
                    recycleBitmap(result.bitmap)
                    onUnavailable()
                    false
                } else {
                    ownedScreenshot = result.bitmap
                    setScreenshot(result.bitmap)
                    true
                }
            }
            CaptionScreenshotResult.Unavailable -> {
                onUnavailable()
                false
            }
        }
    }

    fun clearOwned() {
        val owned = ownedScreenshot
        ownedScreenshot = null
        if (owned != null && getScreenshot() === owned) {
            clearScreenshot()
        }
    }

    private fun clearOwnedAndStale() {
        clearOwned()
        if (!isScreenLookupActive()) {
            clearScreenshot()
        }
    }

    /** Cancel the overlay hide on timeout or dismissal and discard any frame arriving afterwards. */
    private suspend fun awaitCapture(): CaptionScreenshotResult<T> =
        suspendCancellableCoroutine { continuation ->
            val finished = AtomicBoolean(false)
            val cancelCapture = capturer.capture { result ->
                if (!finished.compareAndSet(false, true)) {
                    if (result is CaptionScreenshotResult.Captured) {
                        recycleBitmap(result.bitmap)
                    }
                    return@capture
                }
                if (continuation.isActive) {
                    continuation.resume(result)
                } else if (result is CaptionScreenshotResult.Captured) {
                    recycleBitmap(result.bitmap)
                }
            }
            continuation.invokeOnCancellation {
                if (finished.compareAndSet(false, true)) {
                    cancelCapture()
                }
            }
        }
}
