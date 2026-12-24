package com.gaten.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InAppUpdatesControllerTest {
    private var wallNow = 1_000_000_000L
    private var monotonicNow = 5_000L

    private val session = UpdateSession()
    private val store = FakeStore()
    private val platform = FakePlatform()
    private val controller = UpdateController(
        session = session,
        store = store,
        platform = platform,
        wallClock = { wallNow },
        monotonicClock = { monotonicNow },
    )

    private fun candidate(
        availability: UpdateAvailabilityState = UpdateAvailabilityState.AVAILABLE,
        versionCode: Int = 42,
    ) = UpdateCandidate(
        availability = availability,
        versionCode = versionCode,
    )

    private fun resumeWith(candidate: UpdateCandidate) {
        platform.candidate = candidate
        monotonicNow += UpdateCheckThrottle.MIN_INTERVAL_MS
        controller.onResume()
    }

    @Test
    fun `prompt keys match the bridge contract`() {
        assertEquals(
            listOf(null, "available", "open_failed", "play_handoff"),
            UpdatePrompt.entries.map { it.key },
        )
    }

    @Test
    fun `opening Play keeps progress accessible without repeating the same offer`() {
        resumeWith(candidate())
        assertEquals(UpdatePrompt.AVAILABLE, controller.prompt)
        assertTrue(controller.accept())
        assertEquals(1, platform.storeOpens)
        resumeWith(candidate())
        assertEquals(UpdatePrompt.PLAY_HANDOFF, controller.prompt)
        assertTrue(controller.accept())
        assertEquals(2, platform.storeOpens)
        assertEquals(UpdatePrompt.PLAY_HANDOFF, controller.prompt)
        assertNull(store.dismissedVersionCode)
    }

    @Test
    fun `a failed store redirect shows open_failed and logs a warning`() {
        platform.storeOpenResult = false
        resumeWith(candidate())
        assertFalse(controller.accept())
        assertEquals(1, platform.storeOpens)
        assertEquals(UpdatePrompt.OPEN_FAILED, controller.prompt)
        assertEquals(1, platform.warnings.size)
        assertNull(store.dismissedVersionCode)
    }

    @Test
    fun `retrying from open_failed shows the Play handoff on success`() {
        platform.storeOpenResult = false
        resumeWith(candidate())
        assertFalse(controller.accept())
        assertEquals(UpdatePrompt.OPEN_FAILED, controller.prompt)

        platform.storeOpenResult = true
        assertTrue(controller.accept())
        assertEquals(2, platform.storeOpens)
        assertEquals(UpdatePrompt.PLAY_HANDOFF, controller.prompt)
    }

    @Test
    fun `dismissed handoff stays quiet but a newer version can prompt`() {
        resumeWith(candidate())
        controller.accept()
        controller.dismiss()
        resumeWith(candidate())
        assertEquals(UpdatePrompt.NONE, controller.prompt)
        resumeWith(candidate(versionCode = 43))
        assertEquals(UpdatePrompt.AVAILABLE, controller.prompt)
        controller.accept()
        resumeWith(candidate(availability = UpdateAvailabilityState.NONE))
        assertEquals(UpdatePrompt.NONE, controller.prompt)
    }

    @Test
    fun `dismissing an available offer records dismissal and stays quiet`() {
        resumeWith(candidate())
        controller.dismiss()
        assertEquals(UpdatePrompt.NONE, controller.prompt)
        assertEquals(42, store.dismissedVersionCode)
        assertEquals(wallNow, store.dismissedAt)

        resumeWith(candidate())
        assertEquals(UpdatePrompt.NONE, controller.prompt)
    }

    @Test
    fun `dismissing open_failed records dismissal and stays quiet`() {
        platform.storeOpenResult = false
        resumeWith(candidate())
        controller.accept()
        assertEquals(UpdatePrompt.OPEN_FAILED, controller.prompt)

        controller.dismiss()
        assertEquals(UpdatePrompt.NONE, controller.prompt)
        assertEquals(42, store.dismissedVersionCode)
        assertEquals(wallNow, store.dismissedAt)

        resumeWith(candidate())
        assertEquals(UpdatePrompt.NONE, controller.prompt)
    }

    @Test
    fun `accept and dismiss do nothing when no prompt is shown`() {
        assertFalse(controller.accept())
        controller.dismiss()
        assertEquals(0, platform.storeOpens)
        assertNull(store.dismissedVersionCode)
        assertEquals(UpdatePrompt.NONE, controller.prompt)
    }

    @Test
    fun `no available update clears an existing prompt`() {
        resumeWith(candidate())
        assertEquals(UpdatePrompt.AVAILABLE, controller.prompt)
        resumeWith(candidate(availability = UpdateAvailabilityState.NONE))
        assertEquals(UpdatePrompt.NONE, controller.prompt)
    }

    @Test
    fun `rapid resumes are throttled`() {
        platform.candidate = candidate()
        controller.onResume()
        controller.onResume()
        assertEquals(1, platform.candidateRequests)
    }

    @Test
    fun `appUpdateInfo failure does not consume the throttle window`() {
        platform.candidate = null
        controller.onResume()
        assertEquals(1, platform.candidateRequests)
        assertNull(session.lastCheckAt)
        platform.candidate = candidate()
        controller.onResume()
        assertEquals(2, platform.candidateRequests)
        assertEquals(UpdatePrompt.AVAILABLE, controller.prompt)
    }

    @Test
    fun `listeners hear each prompt change once`() {
        resumeWith(candidate())
        resumeWith(candidate())
        assertEquals(1, platform.promptChanges)
    }

    @Test
    fun `store redirect opens Google Play listing first and skips web fallback on success`() {
        val calls = mutableListOf<Pair<String, String?>>()
        val opened = openPlayStoreListing("com.gaten") { uri, targetPackage ->
            calls += uri to targetPackage
            true
        }
        assertTrue(opened)
        assertEquals(
            listOf("market://details?id=com.gaten" to PLAY_STORE_PACKAGE),
            calls,
        )
    }

    @Test
    fun `store redirect falls back to Play web URL when Play app intent fails`() {
        val calls = mutableListOf<Pair<String, String?>>()
        val opened = openPlayStoreListing("com.gaten") { uri, targetPackage ->
            calls += uri to targetPackage
            targetPackage == null
        }
        assertTrue(opened)
        assertEquals(
            listOf(
                "market://details?id=com.gaten" to PLAY_STORE_PACKAGE,
                "https://play.google.com/store/apps/details?id=com.gaten" to null,
            ),
            calls,
        )
    }

    @Test
    fun `store redirect returns false when both Play app and web fallback fail`() {
        val calls = mutableListOf<Pair<String, String?>>()
        val opened = openPlayStoreListing("com.gaten") { uri, targetPackage ->
            calls += uri to targetPackage
            false
        }
        assertFalse(opened)
        assertEquals(2, calls.size)
    }

    private class FakeStore : UpdateStore {
        override var dismissedVersionCode: Int? = null
        override var dismissedAt = 0L

        override fun recordDismissal(versionCode: Int, at: Long) {
            dismissedVersionCode = versionCode
            dismissedAt = at
        }
    }

    private class FakePlatform : UpdatePlatform {
        var candidate: UpdateCandidate? = null
        var candidateRequests = 0
        var storeOpenResult = true
        var storeOpens = 0
        var promptChanges = 0
        val warnings = mutableListOf<String>()

        override fun requestCandidate(onCandidate: (UpdateCandidate) -> Unit) {
            candidateRequests++
            candidate?.let(onCandidate)
        }

        override fun openStoreListing(): Boolean {
            storeOpens++
            return storeOpenResult
        }

        override fun promptChanged() {
            promptChanges++
        }

        override fun warn(message: String, error: Throwable?) {
            warnings += message
        }
    }
}
