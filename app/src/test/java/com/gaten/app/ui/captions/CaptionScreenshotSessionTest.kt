package com.gaten.app.ui.captions

import com.gaten.app.ocr.Box
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionScreenshotSessionTest {

    private class FakeBitmap(val id: String) {
        var recycled = false
    }

    private class FakeRepo {
        var current: FakeBitmap? = null
        var clearCalls = 0

        fun clear() {
            clearCalls++
            current = null
        }
    }

    @Test
    fun disabledImageModeClearsStaleScreenshotWithoutCapturingOrFeedback() = runBlocking {
        val repo = FakeRepo().apply { current = FakeBitmap("stale") }
        var captureCalls = 0
        var unavailableCalls = 0
        val session = CaptionLookupScreenshotSession(
            isImageEnabled = { false },
            isScreenLookupActive = { false },
            capturer = CaptionScreenCapturer { onResult ->
                captureCalls++
                onResult(CaptionScreenshotResult.Captured(FakeBitmap("new")))
                return@CaptionScreenCapturer {}
            },
            getScreenshot = { repo.current },
            setScreenshot = { repo.current = it },
            clearScreenshot = { repo.clear() },
            recycleBitmap = { it.recycled = true },
            onUnavailable = { unavailableCalls++ }
        )

        val captured = session.prepareForLookup()

        assertFalse(captured)
        assertNull(repo.current)
        assertEquals(0, captureCalls)
        assertEquals(0, unavailableCalls)
    }

    @Test
    fun enabledImageModeClearsStalePublishesCapturedAndClearsOwnedOnClose() = runBlocking {
        val stale = FakeBitmap("stale")
        val fresh = FakeBitmap("fresh")
        val repo = FakeRepo().apply { current = stale }
        var unavailableCalls = 0
        var screenshotDuringCapture: FakeBitmap? = stale
        val session = CaptionLookupScreenshotSession(
            isImageEnabled = { true },
            isScreenLookupActive = { false },
            capturer = CaptionScreenCapturer { onResult ->
                screenshotDuringCapture = repo.current
                onResult(CaptionScreenshotResult.Captured(fresh))
                return@CaptionScreenCapturer {}
            },
            getScreenshot = { repo.current },
            setScreenshot = { repo.current = it },
            clearScreenshot = { repo.clear() },
            recycleBitmap = { it.recycled = true },
            onUnavailable = { unavailableCalls++ }
        )

        val captured = session.prepareForLookup()

        assertTrue(captured)
        assertNull(screenshotDuringCapture)
        assertSame(fresh, repo.current)
        assertEquals(0, unavailableCalls)
        assertFalse(fresh.recycled)

        session.clearOwned()
        assertNull(repo.current)
        assertFalse(fresh.recycled)
    }

    @Test
    fun unavailableCaptureClearsStaleAndNotifiesFeedback() = runBlocking {
        val repo = FakeRepo().apply { current = FakeBitmap("stale") }
        var unavailableCalls = 0
        val session = CaptionLookupScreenshotSession(
            isImageEnabled = { true },
            isScreenLookupActive = { false },
            capturer = CaptionScreenCapturer.unavailable(),
            getScreenshot = { repo.current },
            setScreenshot = { repo.current = it },
            clearScreenshot = { repo.clear() },
            recycleBitmap = { it.recycled = true },
            onUnavailable = { unavailableCalls++ }
        )

        val captured = session.prepareForLookup()

        assertFalse(captured)
        assertNull(repo.current)
        assertEquals(1, unavailableCalls)
    }

    @Test
    fun cancelledCaptureInvokesCancelAndRecyclesLateBitmapWithoutFeedback() = runBlocking {
        val repo = FakeRepo()
        var pendingCallback: ((CaptionScreenshotResult<FakeBitmap>) -> Unit)? = null
        var cancelCalls = 0
        var unavailableCalls = 0
        val session = CaptionLookupScreenshotSession(
            isImageEnabled = { true },
            isScreenLookupActive = { false },
            capturer = CaptionScreenCapturer { onResult ->
                pendingCallback = onResult
                { cancelCalls++ }
            },
            getScreenshot = { repo.current },
            setScreenshot = { repo.current = it },
            clearScreenshot = { repo.clear() },
            recycleBitmap = { it.recycled = true },
            onUnavailable = { unavailableCalls++ }
        )

        val job = launch { session.prepareForLookup() }
        kotlinx.coroutines.yield()
        job.cancel()
        job.join()

        assertEquals(1, cancelCalls)
        val late = FakeBitmap("late")
        pendingCallback?.invoke(CaptionScreenshotResult.Captured(late))

        assertTrue(late.recycled)
        assertNull(repo.current)
        assertEquals(0, unavailableCalls)
    }

    @Test
    fun activeScreenLookupIsNotOverwrittenOrCleared() = runBlocking {
        val screenLookupBitmap = FakeBitmap("screen-lookup")
        val repo = FakeRepo().apply { current = screenLookupBitmap }
        var captureCalls = 0
        var unavailableCalls = 0
        val session = CaptionLookupScreenshotSession(
            isImageEnabled = { true },
            isScreenLookupActive = { true },
            capturer = CaptionScreenCapturer { onResult ->
                captureCalls++
                onResult(CaptionScreenshotResult.Captured(FakeBitmap("caption")))
                return@CaptionScreenCapturer {}
            },
            getScreenshot = { repo.current },
            setScreenshot = { repo.current = it },
            clearScreenshot = { repo.clear() },
            recycleBitmap = { it.recycled = true },
            onUnavailable = { unavailableCalls++ }
        )

        val captured = session.prepareForLookup()

        assertFalse(captured)
        assertSame(screenLookupBitmap, repo.current)
        assertEquals(0, captureCalls)
        assertEquals(1, unavailableCalls)
    }

    @Test
    fun clearOwnedPreservesNewerExternalScreenshot() = runBlocking {
        val captionBitmap = FakeBitmap("caption")
        val externalBitmap = FakeBitmap("external")
        val repo = FakeRepo()
        val session = CaptionLookupScreenshotSession(
            isImageEnabled = { true },
            isScreenLookupActive = { false },
            capturer = CaptionScreenCapturer { onResult ->
                onResult(CaptionScreenshotResult.Captured(captionBitmap))
                return@CaptionScreenCapturer {}
            },
            getScreenshot = { repo.current },
            setScreenshot = { repo.current = it },
            clearScreenshot = { repo.clear() },
            recycleBitmap = { it.recycled = true },
            onUnavailable = {}
        )

        assertTrue(session.prepareForLookup())
        assertSame(captionBitmap, repo.current)

        repo.current = externalBitmap
        session.clearOwned()
        assertSame(externalBitmap, repo.current)
    }

    @Test
    fun clampCaptionBoxToDisplayClampsToDisplayBounds() {
        val clamped = clampCaptionBoxToDisplay(
            left = -20,
            top = 1800,
            right = 1120,
            bottom = 2500,
            displayWidth = 1080,
            displayHeight = 2400
        )
        assertEquals(Box(0, 1800, 1080, 2400), clamped)
    }

    @Test
    fun clampCaptionBoxToDisplayReturnsNullWhenEmptyOrOffScreen() {
        assertNull(clampCaptionBoxToDisplay(1100, 100, 1300, 300, 1080, 2400))
        assertNull(clampCaptionBoxToDisplay(100, 200, 100, 400, 1080, 2400))
        assertNull(clampCaptionBoxToDisplay(0, 0, 100, 100, 0, 2400))
    }

}
