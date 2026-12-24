package com.gaten.app.captions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechAutoSelectTest {

    @Test
    fun onlyStandardAndGeminiRemain() {
        assertEquals(listOf(SpeechMode.STANDARD, SpeechMode.GEMINI), SpeechMode.entries.toList())
    }

    @Test
    fun storedEnhancedResolvesToStandard() {
        assertEquals(SpeechMode.STANDARD, SpeechMode.fromId("enhanced"))
        assertEquals(SpeechMode.STANDARD, SpeechMode.fromId(null))
        assertEquals(SpeechMode.GEMINI, SpeechMode.fromId("gemini"))
    }

    @Test
    fun onlyUnknownStoredIdsAreRewritten() {
        assertTrue(SpeechAutoSelect.needsModeRewrite("enhanced"))
        assertFalse(SpeechAutoSelect.needsModeRewrite(null))
        assertFalse(SpeechAutoSelect.needsModeRewrite("standard"))
        assertFalse(SpeechAutoSelect.needsModeRewrite("gemini"))
    }

    @Test
    fun geminiKeyRemovalFallsBackToStandard() {
        assertEquals(SpeechMode.STANDARD, SpeechAutoSelect.modeAfterGeminiKeyRemoval(SpeechMode.GEMINI))
        assertEquals(SpeechMode.STANDARD, SpeechAutoSelect.modeAfterGeminiKeyRemoval(SpeechMode.STANDARD))
    }

    @Test
    fun geminiKeyRemovalStopsGeminiOrStartingSessions() {
        assertTrue(
            SpeechAutoSelect.requiresCaptionStopForGeminiKeyRemoval(
                serviceRunning = true,
                sessionState = CaptionSessionState.LISTENING,
                activeEngine = SpeechMode.GEMINI
            )
        )
        assertTrue(
            SpeechAutoSelect.requiresCaptionStopForGeminiKeyRemoval(
                serviceRunning = true,
                sessionState = CaptionSessionState.STARTING,
                activeEngine = SpeechMode.STANDARD
            )
        )
        assertFalse(
            SpeechAutoSelect.requiresCaptionStopForGeminiKeyRemoval(
                serviceRunning = true,
                sessionState = CaptionSessionState.LISTENING,
                activeEngine = SpeechMode.STANDARD
            )
        )
        assertFalse(
            SpeechAutoSelect.requiresCaptionStopForGeminiKeyRemoval(
                serviceRunning = false,
                sessionState = CaptionSessionState.STARTING,
                activeEngine = SpeechMode.GEMINI
            )
        )
    }

    @Test
    fun effectiveModeNeedsAKeyForGemini() {
        assertEquals(
            SpeechMode.GEMINI,
            SpeechAutoSelect.resolveEffectiveMode(SpeechMode.GEMINI, hasGeminiKey = true)
        )
        assertEquals(
            SpeechMode.STANDARD,
            SpeechAutoSelect.resolveEffectiveMode(SpeechMode.GEMINI, hasGeminiKey = false)
        )
        assertEquals(
            SpeechMode.STANDARD,
            SpeechAutoSelect.resolveEffectiveMode(SpeechMode.STANDARD, hasGeminiKey = true)
        )
    }
}
