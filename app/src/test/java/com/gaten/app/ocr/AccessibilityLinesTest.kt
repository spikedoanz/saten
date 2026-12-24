/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityLinesTest {

    /** One 40x60 box per character along a row starting at ([left], [top]). */
    private fun row(count: Int, left: Int, top: Int, cell: Int = 40, height: Int = 60): List<Box> =
        List(count) { Box(left + it * cell, top, left + (it + 1) * cell, top + height) }

    private fun node(text: String, rects: List<Box?>?, bounds: Box = Box(0, 0, 1000, 1000)) =
        A11yTextNode(text, bounds, rects)

    @Test
    fun aWrappedNodeSplitsIntoOneLinePerVisualRow() {
        val rects = row(4, 100, 200) + row(3, 100, 260)
        val lines = AccessibilityLines.linesFor(node("躾ける犬が走る", rects))
        assertEquals(listOf("躾ける犬", "が走る"), lines.map { it.text })
        assertEquals(Box(100, 200, 260, 260), lines[0].bounds)
        assertEquals(Box(100, 260, 220, 320), lines[1].bounds)
        assertEquals(rects.subList(0, 4), lines[0].charBoxes)
        assertTrue(lines.all { it.source == LineSource.ACCESSIBILITY && !it.vertical })
        assertTrue(lines.all { it.charBoxes.size == it.text.length })
    }

    @Test
    fun aWrapWithOverlappingLineBoxesStillBreaksWhereTheTextJumpsBack() {
        // Line boxes taller than the line pitch overlap vertically; the jump back to the left edge is the wrap.
        val rects = row(3, 100, 200, height = 90) + row(3, 100, 230, height = 90)
        val lines = AccessibilityLines.linesFor(node("犬が走る猫が", rects))
        assertEquals(listOf("犬が走", "る猫が"), lines.map { it.text })
    }

    @Test
    fun aNewlineEndsALineAndIsNotPartOfAny() {
        val rects = row(2, 0, 0) + listOf(null) + row(2, 0, 100)
        val lines = AccessibilityLines.linesFor(node("犬猫\n犬猫", rects))
        assertEquals(listOf("犬猫", "犬猫"), lines.map { it.text })
    }

    @Test
    fun offScreenCharactersEndTheLineAndAreNeverSelectable() {
        val rects = listOf(Box(0, 0, 40, 60), Box(40, 0, 80, 60), null, null, Box(0, 0, 40, 60))
        val lines = AccessibilityLines.linesFor(node("犬猫の走る", rects))
        assertEquals(listOf("犬猫", "る"), lines.map { it.text })
    }

    @Test
    fun spacesInsideALineKeepTheTextExactEvenWithNoRectangle() {
        val rects = listOf(Box(0, 0, 40, 60), null, Box(40, 0, 80, 60))
        val line = AccessibilityLines.linesFor(node("犬 猫", rects)).single()
        assertEquals("犬 猫", line.text)
        assertEquals(3, line.charBoxes.size)
        assertEquals(0, line.charBoxes[1].width)
    }

    @Test
    fun leadingAndTrailingWhitespaceIsTrimmedWithItsBoxes() {
        val rects = row(5, 0, 0)
        val line = AccessibilityLines.linesFor(node("  犬猫 ", rects)).single()
        assertEquals("犬猫", line.text)
        assertEquals(rects.subList(2, 4), line.charBoxes)
        assertEquals(Box(80, 0, 160, 60), line.bounds)
    }

    @Test
    fun aColumnOfTategakiTextIsOneVerticalLine() {
        val rects = List(3) { Box(500, 100 + it * 40, 540, 100 + (it + 1) * 40) } +
            List(2) { Box(460, 100 + it * 40, 500, 100 + (it + 1) * 40) }
        val lines = AccessibilityLines.linesFor(node("縦書きの本", rects))
        assertEquals(listOf("縦書き", "の本"), lines.map { it.text })
        assertTrue(lines.all { it.vertical })
    }

    @Test
    fun withoutRectanglesTheNodeBoxIsCutEvenlyAndEveryLineStaysExact() {
        val bounds = Box(100, 100, 500, 160)
        val line = AccessibilityLines.linesFor(node("躾ける", null, bounds)).single()
        assertEquals("躾ける", line.text)
        assertEquals(bounds, line.bounds)
        assertEquals(interpolateCharBoxes("躾ける", bounds, false), line.charBoxes)
        assertEquals(LineSource.ACCESSIBILITY, line.source)
    }

    @Test
    fun withoutRectanglesNewlinesShareTheNodeBoxTopToBottom() {
        val lines = AccessibilityLines.linesFor(node("犬猫\n\n猫犬", null, Box(0, 0, 200, 200)))
        assertEquals(listOf("犬猫", "猫犬"), lines.map { it.text })
        assertEquals(Box(0, 0, 200, 100), lines[0].bounds)
        assertEquals(Box(0, 100, 200, 200), lines[1].bounds)
    }

    @Test
    fun mismatchedRectangleCountFallsBackToTheNodeBox() {
        val line = AccessibilityLines.linesFor(node("犬猫", row(5, 0, 0), Box(0, 0, 80, 60))).single()
        assertEquals(Box(0, 0, 80, 60), line.bounds)
        assertEquals("犬猫", line.text)
    }

    @Test
    fun theRefineStepOnlyTouchesSingleRowOrColumnFallbackLines() {
        var refined = 0
        val refine = { line: ScreenLine -> refined++; line.copy(bounds = Box(1, 1, 2, 2)) }
        val oneRow = AccessibilityLines.linesFor(node("犬猫犬猫", null, Box(0, 0, 400, 60)), refine).single()
        assertEquals(Box(1, 1, 2, 2), oneRow.bounds)
        val block = AccessibilityLines.linesFor(node("犬猫犬猫犬猫犬猫", null, Box(0, 0, 100, 400)), refine)
        assertTrue(block.size > 1)
        assertTrue(block.none { it.bounds == Box(1, 1, 2, 2) })
        // Exact rectangles are never "refined" off the ink.
        AccessibilityLines.linesFor(node("犬猫", row(2, 0, 0)), refine)
        assertEquals(1, refined)
    }

    @Test
    fun shapeOfSeparatesRowsColumnsAndWrappedBlocks() {
        assertEquals(AccessibilityLines.Shape.HORIZONTAL_LINE, AccessibilityLines.shapeOf(Box(0, 0, 400, 60), 8))
        assertEquals(AccessibilityLines.Shape.VERTICAL_LINE, AccessibilityLines.shapeOf(Box(0, 0, 60, 400), 8))
        assertEquals(AccessibilityLines.Shape.BLOCK, AccessibilityLines.shapeOf(Box(0, 0, 200, 400), 40))
        assertEquals(AccessibilityLines.Shape.BLOCK, AccessibilityLines.shapeOf(Box(0, 0, 0, 0), 4))
    }

    @Test
    fun linesWithNoJapaneseAreDroppedByTheSameRuleAsOcrLines() {
        assertTrue(AccessibilityLines.linesFor(node("Settings", row(8, 0, 0))).isEmpty())
        assertTrue(AccessibilityLines.linesFor(node("12:45", null, Box(0, 0, 100, 40))).isEmpty())
        assertTrue(AccessibilityLines.linesFor(node("一", row(1, 0, 0))).isEmpty())
        assertEquals(listOf("Lv.5 勇者"), AccessibilityLines.linesFor(node("Lv.5 勇者", row(7, 0, 0))).map { it.text })
    }

    @Test
    fun identicalNodesFromTwoWindowsAreIndexedOnce() {
        val a = node("犬猫", null, Box(0, 0, 80, 60))
        assertEquals(1, AccessibilityLines.linesFor(listOf(a, a.copy())).size)
    }

    @Test
    fun clipKeepsWhatIsOnTheDisplayAndNullsWhatIsNot() {
        assertEquals(Box(0, 10, 100, 200), AccessibilityLines.clip(Box(-50, 10, 100, 500), 1080, 200))
        assertNull(AccessibilityLines.clip(Box(2000, 0, 2100, 50), 1080, 2400))
    }

    @Test
    fun anOcrLineMostlyUnderAccessibilityTextIsDropped() {
        val a11y = listOf(ScreenLine("躾ける", Box(0, 0, 120, 60), false, interpolateCharBoxes("躾ける", Box(0, 0, 120, 60), false), source = LineSource.ACCESSIBILITY))
        val misread = ocrLine("残蹴る", Box(0, 0, 120, 60))
        val partly = ocrLine("猫", Box(100, 0, 220, 60)) // 20/120 covered
        val elsewhere = ocrLine("犬", Box(0, 500, 40, 560))
        val merged = AccessibilityLines.merge(ScreenText(listOf(misread, partly, elsewhere), 1080, 2400), a11y, 1080, 2400)!!
        assertEquals(listOf("躾ける", "猫", "犬"), merged.lines.map { it.text })
        assertEquals(
            listOf(LineSource.ACCESSIBILITY, LineSource.OCR, LineSource.OCR),
            merged.lines.map { it.source }
        )
    }

    @Test
    fun exactlyHalfCoveredStaysAndMoreThanHalfGoes() {
        val cover = listOf(Box(0, 0, 50, 100))
        assertFalse(AccessibilityLines.isCovered(Box(0, 0, 100, 100), cover))
        assertTrue(AccessibilityLines.isCovered(Box(0, 0, 100, 100), cover + Box(50, 0, 51, 100)))
        assertFalse(AccessibilityLines.isCovered(Box(0, 0, 0, 0), cover))
    }

    @Test
    fun withoutAccessibilityLinesTheOcrIndexIsReturnedUntouched() {
        val ocr = ScreenText(listOf(ocrLine("犬", Box(0, 0, 40, 60))), 1080, 2400)
        assertSame(ocr, AccessibilityLines.merge(ocr, emptyList(), 1080, 2400))
        assertNull(AccessibilityLines.merge(null, emptyList(), 1080, 2400))
    }

    @Test
    fun whenOcrFailedTheAccessibilityLinesAreTheWholeIndex() {
        val line = AccessibilityLines.linesFor(node("犬猫", null, Box(0, 0, 80, 60)))
        val merged = AccessibilityLines.merge(null, line, 1080, 2400)!!
        assertEquals(line, merged.lines)
        assertEquals(1080, merged.width)
    }

    @Test
    fun boxOnlyDetectorLinesUnderAccessibilityTextAreDropped() {
        val a11y = AccessibilityLines.linesFor(node("犬猫", null, Box(0, 0, 80, 60)))
        val boxOnly = ScreenLine("", Box(0, 0, 80, 60), false, listOf(Box(0, 0, 80, 60)))
        val merged = AccessibilityLines.merge(ScreenText(listOf(boxOnly), 100, 100), a11y, 100, 100)!!
        assertEquals(1, merged.lines.size)
    }

    @Test
    fun anExactLineIsNeverRewrittenOrDroppedByTheOcrStages() {
        val line = AccessibilityLines.linesFor(node("躾ける", null, Box(0, 0, 120, 60))).single()
        val screen = ScreenText(listOf(line), 1080, 2400)
        assertSame(line, line.withText("残蹴る"))
        assertSame(screen, screen.withLineText(0, "残蹴る"))
        assertSame(screen, screen.withDroppedLine(0))
        // An OCR line still follows the old rules.
        val ocr = ocrLine("残", Box(0, 0, 40, 60))
        assertEquals("躾", ocr.withText("躾").text)
    }

    private fun ocrLine(text: String, bounds: Box) =
        ScreenLine(text, bounds, false, interpolateCharBoxes(text, bounds, false))

    private fun ocrLine(text: String, left: Int, top: Int) =
        ScreenLine(text, Box(left, top, left + 40 * text.length, top + 60), false, row(text.length, left, top))

    private fun exactLine(text: String, left: Int, top: Int) =
        ScreenLine(text, Box(left, top, left + 40 * text.length, top + 60), false, row(text.length, left, top),
            source = LineSource.ACCESSIBILITY)

    @Test
    fun appTextThatOcrMisreadInPlaceIsKept() {
        // ML Kit's 残 for 躾: one character in twenty is wrong, the line is plainly the same one.
        val ocr = ScreenText(listOf(ocrLine("子供の頃から残けられてないとこうはならな", 40, 600)), 1080, 2400)
        val app = exactLine("子供の頃から躾けられてないとこうはならな", 40, 600)
        assertEquals(listOf(app), AccessibilityLines.matchingFrame(listOf(app), ocr))
    }

    @Test
    fun appTextThatMovedAfterTheScreenshotIsDropped() {
        // The page scrolled between the screenshot and the walk: the tree's line now sits where the
        // frozen frame shows a different line.
        val ocr = ScreenText(listOf(ocrLine("今日はいい天気ですね", 40, 600), ocrLine("明日は雨が降ります", 40, 700)), 1080, 2400)
        val moved = exactLine("子供の頃から躾けられて", 40, 600)
        val stillThere = exactLine("明日は雨が降ります", 40, 700)
        assertEquals(listOf(stillThere), AccessibilityLines.matchingFrame(listOf(moved, stillThere), ocr))
    }

    @Test
    fun appTextWhereTheFrameShowsNoTextIsDropped() {
        val ocr = ScreenText(listOf(ocrLine("明日は雨が降ります", 40, 700)), 1080, 2400)
        assertEquals(emptyList<ScreenLine>(), AccessibilityLines.matchingFrame(listOf(exactLine("消えた字幕", 40, 1500)), ocr))
    }

    @Test
    fun aShortLinkInsideALongerOcrLineIsKept() {
        // Chrome exposes a link as its own node in the middle of a sentence OCR reads as one line.
        val ocr = ScreenText(listOf(ocrLine("とは、人間社会・集団の規範", 40, 600)), 1080, 2400)
        val link = exactLine("集団", 40 + 40 * 7, 600)
        assertEquals(listOf(link), AccessibilityLines.matchingFrame(listOf(link), ocr))
    }

    @Test
    fun fullAndHalfWidthFormsAgree() {
        val ocr = ScreenText(listOf(ocrLine("本当?ABC", 40, 600)), 1080, 2400)
        val app = exactLine("本当？ＡＢＣ", 40, 600)
        assertEquals(1.0, AccessibilityLines.frameAgreement(app, ocr), 1e-9)
    }

    @Test
    fun withoutAnOcrIndexTheAppTextStands() {
        val app = exactLine("躾ける", 40, 600)
        assertEquals(listOf(app), AccessibilityLines.matchingFrame(listOf(app), null))
    }

    @Test
    fun aLoneMisreadKanjiNodeIsKeptByTheSentenceAroundIt() {
        // Chrome: しつけ（ | 躾 | ・仕付けまたは仕付）とは — the bold 躾 is its own node, and OCR read it as 残.
        val ocr = ScreenText(listOf(ocrLine("しつけ（残・仕付けまたは仕付）とは", 40, 600)), 1080, 2400)
        val before = exactLine("しつけ（", 40, 600)
        val kanji = exactLine("躾", 40 + 40 * 4, 600)
        val after = exactLine("・仕付けまたは仕付）とは", 40 + 40 * 5, 600)
        assertEquals(0.0, AccessibilityLines.frameAgreement(kanji, ocr), 1e-9)
        assertEquals(listOf(before, kanji, after), AccessibilityLines.matchingFrame(listOf(before, kanji, after), ocr))
    }

    @Test
    fun aLoneMisreadNodeWithNothingAroundItFallsBackToOcr() {
        val ocr = ScreenText(listOf(ocrLine("残", 40, 600)), 1080, 2400)
        assertEquals(emptyList<ScreenLine>(), AccessibilityLines.matchingFrame(listOf(exactLine("躾", 40, 600)), ocr))
    }

    @Test
    fun aStaleNodeIsNotRescuedByARowItDoesNotMatch() {
        val ocr = ScreenText(listOf(ocrLine("今日はいい天気ですね", 40, 600)), 1080, 2400)
        val stale = listOf(exactLine("子供の", 40, 600), exactLine("頃から", 160, 600))
        assertEquals(emptyList<ScreenLine>(), AccessibilityLines.matchingFrame(stale, ocr))
    }

    @Test
    fun aChromeShapedBlockWithoutRectsSplitsIntoVisualRowsWithPerCharBoxes() {
        val text = "今日は猫と一緒に勉強します。明日は友達と公園で遊ぶ予定です。とても楽しみにしています。天気"
        val bounds = Box(50, 351, 1030, 966)
        val lines = AccessibilityLines.linesFor(node(text, null, bounds))
        assertEquals(
            listOf(
                "今日は猫と一緒に勉",
                "強します。明日は友",
                "達と公園で遊ぶ予定",
                "です。とても楽しみ",
                "にしています。天気"
            ),
            lines.map { it.text }
        )
        assertTrue(lines.all { it.source == LineSource.ACCESSIBILITY && !it.vertical })
        assertTrue(lines.all { it.charBoxes.size == it.text.length })
        assertEquals(351, lines[0].bounds.top)
        assertEquals(966, lines[4].bounds.bottom)
        assertTrue(lines[0].charBoxes.last().left > lines[1].charBoxes.first().right)
    }

    @Test
    fun degenerateIdenticalCharRectsFallBackToBlockGridSplitting() {
        val text = "今日は猫と一緒に勉強します。明日は友達と公園で遊ぶ予定です。とても楽しみにしています。天気"
        val bounds = Box(50, 351, 1030, 966)
        val degenerateRects = List(text.length) { bounds }
        val lines = AccessibilityLines.linesFor(node(text, degenerateRects, bounds))
        assertEquals(5, lines.size)
        assertEquals("今日は猫と一緒に勉", lines[0].text)
        assertEquals("強します。明日は友", lines[1].text)
        assertTrue(lines.all { it.charBoxes.size == it.text.length })
    }

    @Test
    fun aSingleCharFirstRowFollowedByHorizontalRowIsNotTreatedAsVertical() {
        val rects = listOf(
            Box(50, 100, 90, 160),
            Box(50, 160, 90, 220),
            Box(90, 160, 130, 220)
        )
        val lines = AccessibilityLines.linesFor(node("猫犬鳥", rects))
        assertEquals(listOf("猫", "犬鳥"), lines.map { it.text })
        assertTrue(lines.none { it.vertical })
    }

    @Test
    fun perRowIdenticalCharRectsAreInterpolatedIntoPerCharBoxes() {
        val rects = listOf(
            Box(50, 100, 250, 160),
            Box(50, 100, 250, 160),
            Box(50, 160, 250, 220),
            Box(50, 160, 250, 220)
        )
        val lines = AccessibilityLines.linesFor(node("今日は猫", rects))
        assertEquals(listOf("今日", "は猫"), lines.map { it.text })
        assertEquals(listOf(Box(50, 100, 150, 160), Box(150, 100, 250, 160)), lines[0].charBoxes)
    }
}
