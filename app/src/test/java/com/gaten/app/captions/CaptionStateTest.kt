package com.gaten.app.captions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CaptionStateTest {

    @Before
    fun resetBus() {
        CaptionBus.reset()
    }

    @Test
    fun sessionStatesHaveExpectedBridgeIds() {
        assertEquals("idle", CaptionSessionState.IDLE.id)
        assertEquals("starting", CaptionSessionState.STARTING.id)
        assertEquals("listening", CaptionSessionState.LISTENING.id)
        assertEquals("paused", CaptionSessionState.PAUSED.id)
        assertEquals("error", CaptionSessionState.ERROR.id)
    }

    @Test
    fun failedKeepsLinesButClearsLiveFieldsAndShowsTheMessage() {
        CaptionBus.appendFinal("こんにちは")
        CaptionBus.setInterim("途中")
        CaptionBus.update { it.copy(silenceDetected = true) }

        CaptionBus.update { it.failed(CaptionFailure.OVERLAY_MESSAGE) }

        val state = CaptionBus.state.value
        assertEquals(CaptionSessionState.ERROR, state.sessionState)
        assertEquals("", state.interimText)
        assertFalse(state.silenceDetected)
        assertEquals(CaptionFailure.OVERLAY_MESSAGE, state.errorMessage)
        assertEquals(1, state.lines.size)
    }

    @Test
    fun appendFinalTrimsClearsInterimAndAssignsIncreasingIds() {
        CaptionBus.setInterim("途中の文字")
        assertEquals("途中の文字", CaptionBus.state.value.interimText)

        CaptionBus.appendFinal("  こんにちは  ")
        val state1 = CaptionBus.state.value
        assertEquals("", state1.interimText)
        assertEquals(1, state1.lines.size)
        assertEquals("こんにちは", state1.lines[0].text)

        CaptionBus.setInterim("次の文")
        CaptionBus.appendFinal("   ")
        val state2 = CaptionBus.state.value
        assertEquals("", state2.interimText)
        assertEquals(1, state2.lines.size)

        CaptionBus.appendFinal("こんばんは")
        val state3 = CaptionBus.state.value
        assertEquals(2, state3.lines.size)
        assertTrue(state3.lines[1].id > state3.lines[0].id)
    }

    @Test
    fun appendFinalCapsHistoryAtFiftyLines() {
        for (i in 1..60) {
            CaptionBus.appendFinal("行$i")
        }
        val lines = CaptionBus.state.value.lines
        assertEquals(50, lines.size)
        assertEquals("行11", lines.first().text)
        assertEquals("行60", lines.last().text)
    }

    @Test
    fun updateAndResetStateTransitions() {
        CaptionBus.update {
            it.copy(
                sessionState = CaptionSessionState.LISTENING,
                activeEngine = SpeechMode.GEMINI,
                silenceDetected = true,
                errorMessage = "test error"
            )
        }
        val updated = CaptionBus.state.value
        assertEquals(CaptionSessionState.LISTENING, updated.sessionState)
        assertEquals(SpeechMode.GEMINI, updated.activeEngine)
        assertTrue(updated.silenceDetected)
        assertEquals("test error", updated.errorMessage)

        CaptionBus.reset()
        val reset = CaptionBus.state.value
        assertEquals(CaptionSessionState.IDLE, reset.sessionState)
        assertEquals(SpeechMode.STANDARD, reset.activeEngine)
        assertFalse(reset.silenceDetected)
        assertNull(reset.errorMessage)
        assertTrue(reset.lines.isEmpty())
    }

    @Test
    fun pausePromotesInterimTextToAHistoryLine() {
        CaptionBus.appendFinal("一行目")
        CaptionBus.update { it.copy(sessionState = CaptionSessionState.LISTENING) }
        CaptionBus.setInterim("  二行目の途中  ")

        CaptionBus.pauseCaptions()

        val state = CaptionBus.state.value
        assertEquals(CaptionSessionState.PAUSED, state.sessionState)
        assertEquals("", state.interimText)
        assertEquals(listOf("一行目", "二行目の途中"), state.lines.map { it.text })
    }

    @Test
    fun pauseWithBlankInterimAddsNoLine() {
        CaptionBus.appendFinal("一行目")
        CaptionBus.setInterim("   ")

        CaptionBus.pauseCaptions()

        val state = CaptionBus.state.value
        assertEquals(CaptionSessionState.PAUSED, state.sessionState)
        assertEquals(listOf("一行目"), state.lines.map { it.text })
    }

    @Test
    fun finalForTheUtteranceInFlightReplacesThePromotedLineWithoutDuplicating() {
        CaptionBus.setInterim("今日はいい天")
        CaptionBus.pauseCaptions()
        val promotedId = CaptionBus.state.value.lines.single().id

        CaptionBus.completePausedFinal("今日はいい天気ですね")

        val lines = CaptionBus.state.value.lines
        assertEquals(1, lines.size)
        assertEquals("今日はいい天気ですね", lines.single().text)
        assertEquals(promotedId, lines.single().id)
    }

    @Test
    fun pausedFinalIsAddedWhenNothingWasPromoted() {
        CaptionBus.pauseCaptions()

        CaptionBus.completePausedFinal("こんにちは")

        assertEquals(listOf("こんにちは"), CaptionBus.state.value.lines.map { it.text })
    }

    @Test
    fun onlyOneFinalIsAcceptedWhilePaused() {
        CaptionBus.setInterim("途中")
        CaptionBus.pauseCaptions()

        CaptionBus.completePausedFinal("途中です")
        CaptionBus.completePausedFinal("別の文")

        assertEquals(listOf("途中です"), CaptionBus.state.value.lines.map { it.text })
    }

    @Test
    fun pausedFinalIsDroppedOutsideAPause() {
        CaptionBus.update { it.copy(sessionState = CaptionSessionState.LISTENING) }

        CaptionBus.completePausedFinal("入らない")

        assertTrue(CaptionBus.state.value.lines.isEmpty())
    }

    @Test
    fun pausedFinalIsDroppedOnceTheSessionResumed() {
        CaptionBus.setInterim("途中")
        CaptionBus.pauseCaptions()
        CaptionBus.update { it.copy(sessionState = CaptionSessionState.LISTENING) }

        CaptionBus.completePausedFinal("遅れた結果")

        assertEquals(listOf("途中"), CaptionBus.state.value.lines.map { it.text })
    }

    @Test
    fun blankPausedFinalLeavesThePromotedLineAlone() {
        CaptionBus.setInterim("途中")
        CaptionBus.pauseCaptions()

        CaptionBus.completePausedFinal("   ")

        assertEquals(listOf("途中"), CaptionBus.state.value.lines.map { it.text })
    }

    @Test
    fun acceptFinalAppendsWhileListening() {
        CaptionBus.update { it.copy(sessionState = CaptionSessionState.LISTENING) }
        CaptionBus.setInterim("今日は")

        CaptionBus.acceptFinal("今日はいい天気")

        assertEquals(listOf("今日はいい天気"), CaptionBus.state.value.lines.map { it.text })
        assertEquals("", CaptionBus.state.value.interimText)
    }

    @Test
    fun acceptFinalReplacesThePromotedLineOnceWhilePaused() {
        CaptionBus.update { it.copy(sessionState = CaptionSessionState.LISTENING) }
        CaptionBus.setInterim("今日はいい天")
        CaptionBus.pauseCaptions()

        CaptionBus.acceptFinal("今日はいい天気ですね")
        CaptionBus.acceptFinal("次の文")

        assertEquals(listOf("今日はいい天気ですね"), CaptionBus.state.value.lines.map { it.text })
    }

    @Test
    fun interimIsIgnoredWhilePaused() {
        CaptionBus.update { it.copy(sessionState = CaptionSessionState.LISTENING) }
        CaptionBus.pauseCaptions()

        CaptionBus.setInterim("聞こえない")

        assertEquals("", CaptionBus.state.value.interimText)
    }
}
