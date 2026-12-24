/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ui.lookup

import com.gaten.app.dict.dictionaryOf
import com.gaten.app.ocr.Box
import com.gaten.app.ocr.LineSource
import com.gaten.app.ocr.ScreenHits
import com.gaten.app.ocr.ScreenLine
import com.gaten.app.ocr.ScreenText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lines that came from the accessibility tree are looked up as the app wrote them. */
class ExactLookupTest {

    private fun exact(text: String, top: Int, left: Int = 0): ScreenLine =
        screenLine(text, top, left).copy(source = LineSource.ACCESSIBILITY)

    // コーヒ一 ends in the kanji for one: OcrRepair would "fix" it to コーヒー, an exact line must not be.
    private val unrepaired = "コーヒ一"

    @Test
    fun aTapOnAnExactLineKeepsTheAppsTextAndNeverRepairsIt() {
        val result = exactTapLookupResult(exact(unrepaired, 100), 20, 130, dictionaryOf("コーヒ一"))
        assertEquals(unrepaired, result.ocrText)
        assertEquals(unrepaired, result.words.single().context)
    }

    @Test
    fun theSameTextAsOcrIsStillRepaired() {
        val result = tapLookupResult(screenLine(unrepaired, 100), unrepaired, 20, 130, dictionaryOf("コーヒー"))
        assertEquals("コーヒー", result.ocrText)
    }

    @Test
    fun exactTapWordsAreRankedNearestTheTap() {
        val line = exact("猫と犬", 100)
        val result = exactTapLookupResult(line, 130, 130, dictionaryOf("猫", "犬"))
        assertEquals("猫と犬", result.ocrText)
        assertEquals("犬", result.words.first().surface)
    }

    @Test
    fun lookupFromTapAndFromSelectionSkipRepairForExactLines() {
        val screen = ScreenText(listOf(exact(unrepaired, 100)), 1080, 2400)
        val tap = lookupFromTap(screen, 20, 130, 10, dictionaryOf("コーヒ一"))!!
        assertEquals(unrepaired, tap.result.ocrText)
        val lasso = lookupFromSelection(screen, Box(0, 100, 160, 160), dictionaryOf("コーヒ一"))
        assertEquals(unrepaired, lasso.ocrText)
    }

    @Test
    fun aLassoOverExactTextSelectsCharactersByTheirCentres() {
        val screen = ScreenText(listOf(exact("躾ける犬", 100), screenLine("猫が走る", 300)), 1080, 2400)
        // Covers the middle of 躾ける and only the edge of 犬 (cells are 40 wide: 躾 0-40, ける 40-120, 犬 120-160).
        val spans = ScreenHits.exactSpansInSelection(screen, Box(0, 90, 130, 170))
        assertEquals(1, spans.size)
        assertEquals(0, spans.single().start)
        assertEquals(3, spans.single().endExclusive)
        val result = exactSelectionResult(screen, spans, dictionaryOf("躾ける"))
        assertEquals("躾け", result.ocrText.take(2))
        assertEquals("躾ける犬".substring(0, 3), result.ocrText)
    }

    @Test
    fun aLassoSmallerThanAGlyphStillAnswersFromTheExactLine() {
        val screen = ScreenText(listOf(exact("躾ける", 100)), 1080, 2400)
        val spans = ScreenHits.exactSpansInSelection(screen, Box(0, 100, 10, 160))
        assertEquals(listOf(0 to 1), spans.map { it.start to it.endExclusive })
    }

    @Test
    fun aLassoThatOnlyTouchesOcrLinesHasNoExactSpans() {
        val screen = ScreenText(listOf(exact("躾ける", 100), screenLine("猫が走る", 300)), 1080, 2400)
        assertTrue(ScreenHits.exactSpansInSelection(screen, Box(0, 290, 200, 370)).isEmpty())
    }

    @Test
    fun exactAndOcrAnswersMergeExactFirstWithoutDuplicateWords() {
        val exact = com.gaten.app.ui.lookup.LookupResult("躾ける", words = emptyList())
        val ocr = com.gaten.app.ui.lookup.LookupResult("猫が走る", words = emptyList())
        assertEquals("躾ける\n猫が走る", mergeExactAndOcr(exact, ocr).ocrText)
    }

    @Test
    fun exactTapContinuationKeepsAppsTextWithoutRepairAcrossWrappedExactLines() {
        val line1 = exact("コーヒ一と惹きつけ", 100)
        val line2 = exact("られる", 170)
        val result = exactTapLookupResult(
            line1,
            370,
            130,
            dictionaryOf("惹きつける", "コーヒ一"),
            nextLine = line2
        )
        assertEquals("コーヒ一と惹きつけられる", result.ocrText)
        assertEquals("惹きつけられる", result.words.first().surface)
        assertEquals("惹きつける", result.words.first().baseForm)
    }
}
