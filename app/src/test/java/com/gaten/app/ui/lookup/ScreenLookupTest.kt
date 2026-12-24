/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ui.lookup

import com.gaten.app.dict.DictEntry
import com.gaten.app.dict.dictionaryOf
import com.gaten.app.dict.typedDictionaryOf
import com.gaten.app.ocr.A11yTextNode
import com.gaten.app.ocr.AccessibilityLines
import com.gaten.app.ocr.Box
import com.gaten.app.ocr.LineSource
import com.gaten.app.ocr.ScreenHits
import com.gaten.app.ocr.ScreenLine
import com.gaten.app.ocr.ScreenText
import com.gaten.app.ocr.withText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [lookupFromSelection] (a lasso) and [lookupFromTap] (a tap), answered from the screen index. */
class ScreenLookupTest {

    /** A repaired, inflected tap reuses hits and misses while the next tap starts a fresh cache. */
    @Test
    fun tapMemoizesRepeatedRepairAndInflectionQueriesForOneOperation() {
        val screen = screenOf(screenLine("コーヒ一を注文します", top = 100))
        val dictionary = dictionaryOf("コーヒー", "注文", "する")
        val calls = mutableMapOf<String, Int>()
        val lookup: (String) -> List<DictEntry> = { term ->
            calls[term] = (calls[term] ?: 0) + 1
            dictionary(term)
        }

        val first = lookupFromTap(screen, x = 60, y = 130, tolerancePx = 0, lookup = lookup)

        assertNotNull(first)
        assertEquals("コーヒーを注文します", first!!.result.ocrText)
        // A tap answers nearest-first: the tapped コーヒー heads the line, the scan's
        // complex-first order survives as ties behind it.
        assertEquals(listOf("コーヒー", "注文", "します"), first.result.words.map { it.surface })
        assertEquals(listOf("コーヒー", "注文", "する"), first.result.words.map { it.baseForm })
        assertEquals(listOf(0, 5, 7), first.result.words.map { it.start })
        assertEquals(listOf(4, 7, 10), first.result.words.map { it.end })
        assertTrue(first.result.words.all { it.context == "コーヒーを注文します" })
        assertEquals(screen.lines.single().bounds, first.selectionBox)
        assertTrue(calls.keys.any { dictionary(it).isEmpty() })
        // Both successful and failed terms are delegated at most once during repair + tap scans.
        assertTrue(calls.values.all { it == 1 })

        val firstCalls = calls.toMap()
        val second = lookupFromTap(screen, x = 60, y = 130, tolerancePx = 0, lookup = lookup)

        assertEquals(first, second)
        assertEquals(firstCalls.keys, calls.keys)
        assertTrue(firstCalls.keys.all { calls[it] == 2 })
    }

    @Test
    fun aTapAfterTheTextWasReplacedSelectsTheWholeBox() {
        // ML Kit read three characters of this line; the engine read five, so the boxes were rebuilt.
        val line = screenLine("猫カド", top = 100).withText("猫がカード")
        val screen = screenOf(line)
        val lookup = dictionaryOf("猫", "カード")

        // ML Kit's boxes touch, so が and ー, which it never saw, share the spans of their neighbours;
        // x = 110 addresses ド at index 4 in the new text and at index 2 in ML Kit's, so the offset
        // moved with the text rather than being carried over.
        assertEquals(2, ScreenHits.hitTest(screenOf(screenLine("猫カド", top = 100)), 110, 130, 8)?.charIndex)
        assertEquals(4, ScreenHits.hitTest(screen, 110, 130, 8)?.charIndex)

        val tap = lookupFromTap(screen, 110, 130, 8, lookup)

        assertNotNull(tap)
        // The tap lands on ド, so カード ranks ahead of the farther 猫.
        assertEquals(listOf("カード", "猫"), tap!!.result.words.map { it.surface })
        assertEquals(line.bounds, tap.selectionBox)
        assertEquals("猫がカード", tap.result.ocrText)
    }

    @Test
    fun aWordStraddlingTheSelectionEdgeIsKeptWholeAndWordsOutsideAreDropped() {
        val screen = screenOf(screenLine("猫が水を飲む", top = 100))
        val lookup = dictionaryOf("猫", "水", "飲む")

        // 40 px characters: 水 80..120, を 120..160, 飲 160..200, む 200..240. The selection covers
        // 水, を and 飲 and stops before む, and there is no slack: a character the loop did not
        // reach is not selected.
        val result = lookupFromSelection(screen, Box(100, 110, 170, 140), lookup)

        assertEquals(listOf("水", "飲む"), result.words.map { it.surface })
        // 猫 lies outside the selection and is gone; 飲む is not clipped to 飲.
        assertTrue(result.words.none { it.surface == "猫" })
        // Every word travels the line it was read from.
        assertEquals(listOf("猫が水を飲む", "猫が水を飲む"), result.words.map { it.context })
        // Only the selected characters feed the sheet's copy button.
        assertEquals("水を飲", result.ocrText)
    }

    @Test
    fun aRepairedLookalikeReachesTheDictionaryAndEveryWordCarriesTheRepairedLine() {
        val screen = screenOf(screenLine("コーヒ一を注文する", top = 100))
        val lookup = dictionaryOf("コーヒー", "注文")

        val result = lookupFromSelection(screen, Box(0, 110, 360, 140), lookup)

        // The misread 一 (the prolonged sound mark after ヒ) is repaired, so コーヒー matches.
        assertEquals(2, result.words.size)
        assertTrue(result.words.any { it.surface == "コーヒー" })
        assertTrue(result.words.any { it.surface == "注文" })
        // The context is the repaired line text, on every returned word.
        assertEquals(
            listOf("コーヒーを注文する", "コーヒーを注文する"),
            result.words.map { it.context }
        )
        assertEquals("コーヒーを注文する", result.ocrText)
    }

    @Test
    fun anEmptySelectionFarFromEveryLineYieldsAnEmptyResult() {
        val screen = screenOf(screenLine("猫が水を飲む", top = 100))

        val result = lookupFromSelection(screen, Box(500, 2000, 600, 2100), dictionaryOf("猫"))

        assertEquals("", result.ocrText)
        assertTrue(result.words.isEmpty())
    }

    @Test
    fun aMultiLineSelectionConcatenatesTheLinesInOrder() {
        val screen = screenOf(
            screenLine("今日は", top = 100),
            screenLine("晴れです", top = 300)
        )
        val lookup = dictionaryOf("今日", "晴れ")

        val result = lookupFromSelection(screen, Box(0, 110, 480, 400), lookup)

        assertEquals("今日は\n晴れです", result.ocrText)
        assertEquals(listOf("今日", "晴れ"), result.words.map { it.surface })
    }

    @Test
    fun tappingTheSecondCharacterSelectsTheWholeBox() {
        val screen = screenOf(screenLine("コンピュータを使います", top = 100))
        val lookup = dictionaryOf("コンピュータ", "使う")

        // ン is the second character: its box spans x 40..80.
        val tap = lookupFromTap(screen, x = 60, y = 130, tolerancePx = 0, lookup = lookup)

        assertNotNull(tap)
        // A tap ranks nearest-first, so the tapped word コンピュータ heads the line.
        val word = tap!!.result.words.first()
        assertEquals("コンピュータ", word.surface)
        assertEquals(0, word.start)
        assertEquals(6, word.end)
        // The whole line comes back, nearest the tap first rather than complex-first.
        assertEquals(listOf("コンピュータ", "使います"), tap.result.words.map { it.surface })
        assertEquals(screen.lines.single().bounds, tap.selectionBox)
        assertEquals("コンピュータを使います", tap.result.ocrText)
    }

    @Test
    fun aTapOnALoneKanaParticleIncludesWordsBeforeAndAfterIt() {
        val screen = screenOf(screenLine("猫を食べる", top = 100))
        val lookup = dictionaryOf("猫", "食べる")

        // を is the second character: its box spans x 40..80.
        val tap = lookupFromTap(screen, x = 60, y = 130, tolerancePx = 0, lookup = lookup)

        assertNotNull(tap)
        assertEquals(listOf("猫", "食べる"), tap!!.result.words.map { it.surface })
        assertEquals(screen.lines.single().bounds, tap.selectionBox)
    }

    @Test
    fun aTapBeyondToleranceHitsNothing() {
        val screen = screenOf(screenLine("猫を食べる", top = 100))

        assertNull(lookupFromTap(screen, x = 800, y = 1000, tolerancePx = 24, lookup = dictionaryOf("猫")))
    }

    @Test
    fun aTapOnATategakiLineWorks() {
        val screen = screenOf(screenLine("猫が水を飲む", top = 100, vertical = true))
        val lookup = dictionaryOf("猫", "水", "飲む")

        // The character boxes stack downward: 水 is the third character, y 220..280.
        val tap = lookupFromTap(screen, x = 20, y = 250, tolerancePx = 0, lookup = lookup)

        assertNotNull(tap)
        // 水 is under the tap; 猫 and 飲む tie at one character's gap, so their scan order stands.
        assertEquals(listOf("水", "猫", "飲む"), tap!!.result.words.map { it.surface })
        assertEquals(screen.lines.single().bounds, tap.selectionBox)
    }

    @Test
    fun aBoxOnlyLineIsSkippedByALassoAndATap() {
        val box = Box(0, 100, 400, 160)
        val screen = screenOf(ScreenLine("", box, vertical = false, charBoxes = listOf(box)))

        val lasso = lookupFromSelection(screen, Box(0, 90, 400, 170), { emptyList() })
        val tap = lookupFromTap(screen, x = 10, y = 120, tolerancePx = 0, lookup = { emptyList() })

        assertEquals("", lasso.ocrText)
        assertTrue(lasso.words.isEmpty())
        assertNull(tap)
    }

    @Test
    fun aTapContinuesAcrossAWrappedHorizontalLineAndHighlightsBothLines() {
        // Line 1: とても惹きつけ (x: 0..280, y: 100..160), Line 2: られるです (x: 0..200, y: 170..230).
        val line1 = screenLine("とても惹きつけ", top = 100, left = 0, charWidth = 40, charHeight = 60)
        val line2 = screenLine("られるそう", top = 170, left = 0, charWidth = 40, charHeight = 60)
        val screen = screenOf(line1, line2)
        val lookup = typedDictionaryOf(
            "とても" to listOf("adverb (fukushi)"),
            "惹きつける" to listOf("Ichidan verb", "transitive verb")
        )

        // Tap on 惹 (index 3 -> x = 140, y = 130).
        val tap = lookupFromTap(screen, x = 140, y = 130, tolerancePx = 0, lookup = lookup)

        assertNotNull(tap)
        val topWord = tap!!.result.words.first()
        assertEquals("惹きつけられる", topWord.surface)
        assertEquals("惹きつける", topWord.baseForm)
        assertEquals("とても惹きつけられるそう", tap.result.ocrText)
        assertEquals(topWord.surface, topWord.context.substring(topWord.start, topWord.end))
        // Highlight boxes cover 惹きつけ (120..280, 100..160) on line 1 and られる (0..120, 170..230) on line 2.
        assertEquals(
            listOf(Box(120, 100, 280, 160), Box(0, 170, 120, 230)),
            tap.result.highlightBoxes
        )
    }

    @Test
    fun aTapContinuesAcrossAWrappedVerticalColumnToTheLeft() {
        // Vertical columns: col1 at x 400..440, col2 directly to the left at x 340..380 (gap 20 <= 40).
        val col1 = screenLine("とても惹きつけ", top = 100, left = 400, charWidth = 40, charHeight = 60, vertical = true)
        val col2 = screenLine("られるそう", top = 100, left = 340, charWidth = 40, charHeight = 60, vertical = true)
        val screen = screenOf(col1, col2)
        val lookup = typedDictionaryOf(
            "惹きつける" to listOf("Ichidan verb", "transitive verb")
        )

        // Tap on 惹 in col1 (index 3 -> y = 280..340, x = 420).
        val tap = lookupFromTap(screen, x = 420, y = 310, tolerancePx = 0, lookup = lookup)

        assertNotNull(tap)
        assertEquals("惹きつけられる", tap!!.result.words.first().surface)
        assertEquals("惹きつける", tap.result.words.first().baseForm)
        assertEquals(
            listOf(Box(400, 280, 440, 520), Box(340, 100, 380, 280)),
            tap.result.highlightBoxes
        )
    }

    @Test
    fun unrelatedColumnsAndDistantBlocksAreNeverJoined() {
        // Side-by-side columns (no x-overlap) and distant block (gap > line height).
        val leftCol = screenLine("惹きつけ", top = 100, left = 0, charWidth = 40, charHeight = 60)
        val rightCol = screenLine("られる", top = 100, left = 300, charWidth = 40, charHeight = 60)
        val distantBelow = screenLine("られる", top = 300, left = 0, charWidth = 40, charHeight = 60)
        val screen = screenOf(leftCol, rightCol, distantBelow)

        assertNull(nextContinuationLine(screen, 0))
        assertNull(previousContinuationLine(screen, 2))
    }

    private fun assertBothHalvesRankBenkyouFirst(
        screen: ScreenText,
        upperLineIndex: Int = 0,
        lowerLineIndex: Int = 1
    ) {
        val lookup = dictionaryOf("今日", "猫", "一緒", "勉強", "する", "明日", "友達", "公園", "遊ぶ", "予定", "楽しみ", "天気")
        val upperChar = screen.lines[upperLineIndex].charBoxes.last()
        val lowerChar = screen.lines[lowerLineIndex].charBoxes.first()
        val expectedHighlights = listOf(upperChar, lowerChar)

        val upperTap = lookupFromTap(screen, upperChar.centreX, upperChar.centreY, tolerancePx = 0, lookup = lookup)
        assertNotNull(upperTap)
        assertEquals("勉強", upperTap!!.result.words.first().surface)
        assertEquals(expectedHighlights, upperTap.result.highlightBoxes)

        val lowerTap = lookupFromTap(screen, lowerChar.centreX, lowerChar.centreY, tolerancePx = 0, lookup = lookup)
        assertNotNull(lowerTap)
        assertEquals("勉強", lowerTap!!.result.words.first().surface)
        assertEquals(expectedHighlights, lowerTap.result.highlightBoxes)
    }

    @Test
    fun wrappedWordLookupWorksOnBothHalvesForTwoOcrLines() {
        val line1 = screenLine("今日は猫と一緒に勉", top = 351, left = 50, charWidth = 108, charHeight = 123)
        val line2 = screenLine("強します。", top = 474, left = 50, charWidth = 108, charHeight = 123)
        assertBothHalvesRankBenkyouFirst(screenOf(line1, line2))
    }

    @Test
    fun wrappedWordLookupWorksOnBothHalvesForTwoA11yLinesFromPerCharRects() {
        val rects1 = List(9) { Box(50 + it * 108, 351, 50 + (it + 1) * 108, 474) }
        val rects2 = List(5) { Box(50 + it * 108, 474, 50 + (it + 1) * 108, 597) }
        val lines = AccessibilityLines.linesFor(
            listOf(
                A11yTextNode("今日は猫と一緒に勉", Box(50, 351, 1022, 474), rects1),
                A11yTextNode("強します。", Box(50, 474, 590, 597), rects2)
            )
        )
        assertEquals(2, lines.size)
        assertBothHalvesRankBenkyouFirst(ScreenText(lines, 1080, 2400))
    }

    @Test
    fun wrappedWordLookupWorksOnBothHalvesForChromeA11yBlockWithRects() {
        val text = "今日は猫と一緒に勉強します。明日は友達と公園で遊ぶ予定です。とても楽しみにしています。天気"
        val bounds = Box(50, 351, 1030, 966)
        val rects = List(text.length) { index ->
            val row = index / 9
            val col = index % 9
            Box(
                50 + 980 * col / 9,
                351 + 615 * row / 5,
                50 + 980 * (col + 1) / 9,
                351 + 615 * (row + 1) / 5
            )
        }
        val lines = AccessibilityLines.linesFor(A11yTextNode(text, bounds, rects))
        assertEquals(5, lines.size)
        assertBothHalvesRankBenkyouFirst(ScreenText(lines, 1080, 2400))
    }

    @Test
    fun wrappedWordLookupWorksOnBothHalvesForChromeA11yBlockWithoutRects() {
        val text = "今日は猫と一緒に勉強します。明日は友達と公園で遊ぶ予定です。とても楽しみにしています。天気"
        val bounds = Box(50, 351, 1030, 966)
        val lines = AccessibilityLines.linesFor(A11yTextNode(text, bounds, null))
        assertEquals(5, lines.size)
        assertBothHalvesRankBenkyouFirst(ScreenText(lines, 1080, 2400))
    }

    @Test
    fun wrappedWordLookupWorksOnBothHalvesForMixedA11yUpperAndOcrLowerLines() {
        val rects1 = List(9) { Box(50 + it * 108, 351, 50 + (it + 1) * 108, 474) }
        val upperA11y = AccessibilityLines.linesFor(
            A11yTextNode("今日は猫と一緒に勉", Box(50, 351, 1022, 474), rects1)
        ).single()
        val lowerOcr = screenLine("強します。", top = 474, left = 50, charWidth = 108, charHeight = 123)
        assertEquals(LineSource.ACCESSIBILITY, upperA11y.source)
        assertEquals(LineSource.OCR, lowerOcr.source)
        assertBothHalvesRankBenkyouFirst(screenOf(upperA11y, lowerOcr))
    }

    @Test
    fun tategakiPreviousAndNextContinuationWorksOnBothHalves() {
        val col1 = screenLine("今日は猫と一緒に勉", top = 100, left = 400, charWidth = 40, charHeight = 60, vertical = true)
        val col2 = screenLine("強します。", top = 100, left = 340, charWidth = 40, charHeight = 60, vertical = true)
        val screen = screenOf(col1, col2)

        assertEquals(1, nextContinuationLine(screen, 0))
        assertEquals(0, previousContinuationLine(screen, 1))
        assertBothHalvesRankBenkyouFirst(screen, upperLineIndex = 0, lowerLineIndex = 1)
    }
}
