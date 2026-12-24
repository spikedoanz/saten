/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ui.lookup

import com.gaten.app.dict.dictionaryOf
import com.gaten.app.dict.typedDictionaryOf
import com.gaten.app.ocr.Box
import com.gaten.app.ocr.LineSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TapLookupResultTest {
    @Test
    fun onlyTheEngineReadingSuppliesWordsAndContext() {
        val result = tapLookupResult(screenLine("猫と呪分と犬", top = 100),
            "注文", 100, 130, dictionaryOf("猫", "注文", "犬"))
        assertEquals("注文", result.ocrText)
        assertEquals(listOf("注文"), result.words.map { it.surface })
        assertTrue(result.words.all { it.context == "注文" })
    }

    @Test
    fun failedRecognitionNeverReturnsIndexedWordsForEitherGesture() {
        val line = screenLine("猫と犬", top = 100)
        val lookup = dictionaryOf("猫", "犬")
        for (reading in listOf(null, "", "   ", "[UNK]", "□", "letters")) {
            for (result in listOf(tapLookupResult(line, reading, 20, 130, lookup),
                readingLookupResult(reading, lookup))) {
                assertEquals("", result.ocrText)
                assertTrue(result.words.isEmpty())
                assertTrue(result.error != null)
            }
        }
    }

    @Test
    fun deduplicationKeepsTheRepeatedOccurrenceNearestTheTap() {
        val line = screenLine("猫と犬と猫", top = 100)
        val result = tapLookupResult(line, line.text, 180, 130, dictionaryOf("猫", "犬"))
        assertEquals(listOf("猫", "犬"), result.words.map { it.surface })
        assertEquals(4, result.words.first().start)
    }

    @Test
    fun aTapOnAWordMarksItAsTheTouchedWord() {
        val line = screenLine("猫と犬", top = 100)
        // 犬 spans x 80..120; the finger is on it.
        val result = tapLookupResult(line, line.text, 100, 130, dictionaryOf("猫", "犬"))
        assertEquals("犬", result.words.first().surface)
        assertEquals(0, result.touchedIndex)
    }

    @Test
    fun aTapBetweenWordsTouchesNoWordEvenThoughOneRanksFirst() {
        val line = screenLine("猫と犬", top = 100)
        // The finger is on と (x 40..80), which the dictionary does not know: 猫 only ranks nearest.
        val result = tapLookupResult(line, line.text, 60, 130, dictionaryOf("猫", "犬"))
        assertEquals(listOf("猫", "犬"), result.words.map { it.surface })
        assertNull(result.touchedIndex)
    }

    @Test
    fun aLassoReadingNamesNoTouchedWord() {
        assertNull(readingLookupResult("猫と犬", dictionaryOf("猫", "犬")).touchedIndex)
    }

    @Test
    fun aWordNearTheEndOfALongLineSurvivesTheDisplayLimit() {
        val terms = (0 until 30).map { ('一'.code + it).toChar().toString() }
        val text = terms.joinToString("を")
        val line = screenLine(text, top = 100, charWidth = 10, charHeight = 20)
        val result = tapLookupResult(line, text, text.length * 10 - 5, 110,
            dictionaryOf(*terms.toTypedArray()))
        assertEquals(24, result.words.size)
        assertEquals(terms.last(), result.words.first().surface)
    }

    @Test
    fun wrappedSubtitleLineContinuesAcrossBreakAndHighlightsBothLines() {
        // Full YouTube subtitle scenario from the bug report:
        // line 1: すごくギャップがあってとても惹きつけ
        // line 2: られるそういう裏切りです
        val line1Text = "すごくギャップがあってとても惹きつけ"
        val line2Text = "られるそういう裏切りです"
        val line1 = screenLine(line1Text, top = 500, left = 100, charWidth = 20, charHeight = 20)
        val line2 = screenLine(line2Text, top = 524, left = 140, charWidth = 20, charHeight = 20)
        val lookup = typedDictionaryOf(
            "惹きつける" to listOf("Ichidan verb", "transitive verb"),
            "着付け" to listOf("noun (common) (futsuumeishi)"),
            "裏切り" to listOf("noun (common) (futsuumeishi)")
        )

        // Tap on 惹 (index 14 -> x = 100 + 14*20 + 10 = 390, y = 510).
        val result = tapLookupResult(
            line1,
            line1Text,
            390,
            510,
            lookup,
            nextLine = line2,
            nextReading = line2Text
        )

        val first = result.words.first()
        assertEquals("惹きつけられる", first.surface)
        assertEquals("惹きつける", first.baseForm)
        // Words wholly on line 2 (such as 裏切り) must not be emitted when tapping line 1.
        assertTrue(result.words.none { it.surface == "裏切り" })
        // Highlight covers 惹きつけ on line 1 (14..18 -> x 380..460) and られる on line 2 (0..3 -> x 140..200).
        assertEquals(
            listOf(Box(380, 500, 460, 520), Box(140, 524, 200, 544)),
            result.highlightBoxes
        )
    }

    @Test
    fun unreadableContinuationLineStillAnswersFromTappedLine() {
        val line1 = screenLine("惹きつけ", top = 500, left = 100, charWidth = 20, charHeight = 20)
        val line2 = screenLine("られる", top = 524, left = 100, charWidth = 20, charHeight = 20)
        val lookup = typedDictionaryOf("惹きつける" to listOf("Ichidan verb"))

        val result = tapLookupResult(
            line1,
            "惹きつけ",
            110,
            510,
            lookup,
            nextLine = line2,
            nextReading = null
        )

        assertEquals("惹きつけ", result.words.first().surface)
        assertEquals("惹きつける", result.words.first().baseForm)
        assertTrue(result.highlightBoxes.isEmpty())
    }

    @Test
    fun tapOnLowerHalfOfWrappedOcrLineJoinsPreviousLineAndHighlightsBoth() {
        val line1 = screenLine("今日は猫と一緒に勉", top = 351, left = 50, charWidth = 108, charHeight = 123)
        val line2 = screenLine("強します。", top = 474, left = 50, charWidth = 108, charHeight = 123)
        val lookup = dictionaryOf("今日", "猫", "一緒", "勉強", "する")

        val tapBox = line2.charBoxes.first()
        val result = tapLookupResult(
            line2,
            line2.text,
            tapBox.centreX,
            tapBox.centreY,
            lookup,
            prevLine = line1,
            prevReading = line1.text
        )

        assertEquals("勉強", result.words.first().surface)
        assertTrue(result.words.none { it.surface == "今日" })
        assertEquals(
            listOf(line1.charBoxes.last(), line2.charBoxes.first()),
            result.highlightBoxes
        )
    }

    @Test
    fun mixedExactAndOcrContinuationRepairsOnlyOcrText() {
        val upperExact = screenLine("コーヒ一と勉", top = 351, left = 50, charWidth = 108, charHeight = 123)
            .copy(source = LineSource.ACCESSIBILITY)
        val lowerOcr = screenLine("強コーヒ一", top = 474, left = 50, charWidth = 108, charHeight = 123)
        val lookup = dictionaryOf("コーヒー", "勉強")

        val upperTap = exactTapLookupResult(
            upperExact,
            upperExact.charBoxes.last().centreX,
            upperExact.charBoxes.last().centreY,
            lookup,
            nextLine = lowerOcr,
            nextReading = lowerOcr.text
        )
        assertEquals("勉強", upperTap.words.first().surface)
        assertEquals("コーヒ一と勉強コーヒー", upperTap.ocrText)
        assertEquals(
            listOf(upperExact.charBoxes.last(), lowerOcr.charBoxes.first()),
            upperTap.highlightBoxes
        )

        val lowerTap = tapLookupResult(
            lowerOcr,
            lowerOcr.text,
            lowerOcr.charBoxes.first().centreX,
            lowerOcr.charBoxes.first().centreY,
            lookup,
            prevLine = upperExact
        )
        assertEquals("勉強", lowerTap.words.first().surface)
        assertEquals("コーヒ一と勉強コーヒー", lowerTap.ocrText)
        assertEquals(
            listOf(upperExact.charBoxes.last(), lowerOcr.charBoxes.first()),
            lowerTap.highlightBoxes
        )
    }
}
