package com.gaten.app.ui.captions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptionTranscriptTest {

    @Test
    fun latinFinalsAndInterimFlowAsOneParagraphWithSpaces() {
        val t = buildCaptionTranscript(listOf("Hello there.", "OK"), "so then")
        assertEquals("Hello there. OK so then", t.text)
        assertEquals(16, t.interimStart)
    }

    @Test
    fun japaneseSegmentsJoinWithoutSpaces() {
        val t = buildCaptionTranscript(listOf("今日は", "いい天気ですね。"), "そうですね")
        assertEquals("今日はいい天気ですね。そうですね", t.text)
        assertEquals("今日はいい天気ですね。".length, t.interimStart)
    }

    @Test
    fun mixedScriptsGetASpaceOnlyBetweenLatinSides() {
        val t = buildCaptionTranscript(listOf("OK", "はい", "YouTube", "見て"), "")
        assertEquals("OKはいYouTube見て", t.text)
        val u = buildCaptionTranscript(listOf("OK", "fine"), "")
        assertEquals("OK fine", u.text)
    }

    @Test
    fun blankPiecesAreSkippedAndInterimIsTrimmed() {
        val t = buildCaptionTranscript(listOf("one", "  ", "two"), "  three  ")
        assertEquals("one two three", t.text)
        assertEquals(3, t.segments.size)
        assertEquals(8, t.interimStart)
    }

    @Test
    fun noInterimPutsInterimStartAtTheEnd() {
        val t = buildCaptionTranscript(listOf("one"), " ")
        assertEquals("one", t.text)
        assertEquals(3, t.interimStart)
    }

    @Test
    fun emptyTranscriptMapsNothing() {
        val t = buildCaptionTranscript(emptyList(), "")
        assertEquals("", t.text)
        assertEquals(0, t.interimStart)
        assertNull(t.segmentAt(0))
    }

    @Test
    fun tapOffsetsMapBackToTheirSegment() {
        val t = buildCaptionTranscript(listOf("Hello there.", "OK"), "so then")
        assertEquals("Hello there." to 0, t.segmentAt(0))
        assertEquals("Hello there." to 6, t.segmentAt(6))
        // The joining space belongs to the segment before it.
        assertEquals("Hello there." to 11, t.segmentAt(12))
        assertEquals("OK" to 0, t.segmentAt(13))
        assertEquals("OK" to 1, t.segmentAt(14))
        assertEquals("so then" to 0, t.segmentAt(16))
        assertEquals("so then" to 6, t.segmentAt(22))
        // Out of range clamps to the ends.
        assertEquals("so then" to 6, t.segmentAt(99))
        assertEquals("Hello there." to 0, t.segmentAt(-4))
    }

    @Test
    fun japaneseTapOffsetsMapBackWithoutSeparators() {
        val t = buildCaptionTranscript(listOf("今日は", "いい天気"), "です")
        assertEquals("今日は" to 2, t.segmentAt(2))
        assertEquals("いい天気" to 0, t.segmentAt(3))
        assertEquals("いい天気" to 3, t.segmentAt(6))
        assertEquals("です" to 1, t.segmentAt(8))
    }
}
