package com.gaten.app.ui.captions

import com.gaten.app.captions.CaptionSessionState.ERROR
import com.gaten.app.captions.CaptionSessionState.IDLE
import com.gaten.app.captions.CaptionSessionState.LISTENING
import com.gaten.app.captions.CaptionSessionState.PAUSED
import com.gaten.app.captions.CaptionSessionState.STARTING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionMediaHoldTest {

    private val calls = mutableListOf<String>()
    private val hold = CaptionMediaHold(
        pause = { calls += "pause" },
        resume = { calls += "resume" },
        discard = { calls += "discard" }
    )

    @Test
    fun captionPauseAndResumePauseAndResumeMedia() {
        hold.acquire(CaptionMediaHold.Owner.SESSION)
        assertTrue(hold.isHeld)
        hold.release(CaptionMediaHold.Owner.SESSION)
        assertFalse(hold.isHeld)
        assertEquals(listOf("pause", "resume"), calls)
    }

    @Test
    fun lookupOverRunningCaptionsResumesOnlyAfterBothRelease() {
        // Lookup opens: it pauses the media and the caption session.
        hold.acquire(CaptionMediaHold.Owner.LOOKUP)
        hold.acquire(CaptionMediaHold.Owner.SESSION)
        // Lookup closes first, then captions resume.
        hold.release(CaptionMediaHold.Owner.LOOKUP)
        assertEquals(listOf("pause", "pause"), calls)
        hold.release(CaptionMediaHold.Owner.SESSION)
        assertEquals(listOf("pause", "pause", "resume"), calls)
    }

    @Test
    fun lookupWhileCaptionsPausedKeepsMediaPausedOnClose() {
        hold.acquire(CaptionMediaHold.Owner.SESSION)
        hold.acquire(CaptionMediaHold.Owner.LOOKUP)
        hold.release(CaptionMediaHold.Owner.LOOKUP)
        assertTrue(hold.isHeld)
        assertFalse("resume" in calls)
    }

    @Test
    fun repeatedAcquireAndStrayReleaseAreNoOps() {
        hold.acquire(CaptionMediaHold.Owner.SESSION)
        hold.acquire(CaptionMediaHold.Owner.SESSION)
        hold.release(CaptionMediaHold.Owner.LOOKUP)
        assertEquals(listOf("pause"), calls)
    }

    @Test
    fun releaseWithoutResumeDiscards() {
        hold.acquire(CaptionMediaHold.Owner.LOOKUP)
        hold.release(CaptionMediaHold.Owner.LOOKUP, resume = false)
        assertEquals(listOf("pause", "discard"), calls)
    }

    @Test
    fun dropClearsEveryOwnerWithoutResuming() {
        hold.acquire(CaptionMediaHold.Owner.SESSION)
        hold.acquire(CaptionMediaHold.Owner.LOOKUP)
        hold.drop()
        assertFalse(hold.isHeld)
        hold.release(CaptionMediaHold.Owner.SESSION)
        assertEquals(listOf("pause", "pause", "discard"), calls)
    }

    @Test
    fun sessionTransitionsMapToHoldActions() {
        assertEquals(CaptionMediaAction.ACQUIRE_SESSION, captionMediaActionFor(LISTENING, PAUSED))
        assertEquals(CaptionMediaAction.RELEASE_SESSION, captionMediaActionFor(PAUSED, LISTENING))
        assertEquals(CaptionMediaAction.DROP, captionMediaActionFor(PAUSED, IDLE))
        assertEquals(CaptionMediaAction.DROP, captionMediaActionFor(PAUSED, ERROR))
        assertEquals(CaptionMediaAction.NONE, captionMediaActionFor(PAUSED, PAUSED))
        assertEquals(CaptionMediaAction.NONE, captionMediaActionFor(IDLE, STARTING))
        assertEquals(CaptionMediaAction.NONE, captionMediaActionFor(STARTING, LISTENING))
    }
}
