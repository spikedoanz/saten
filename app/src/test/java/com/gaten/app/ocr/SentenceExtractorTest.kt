package com.gaten.app.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceExtractorTest {

    private fun ocrLine(
        text: String,
        top: Int,
        left: Int = 0,
        charWidth: Int = 40,
        charHeight: Int = 60,
        vertical: Boolean = false,
        blockId: Int? = null
    ): ScreenLine {
        val bounds = if (vertical) {
            Box(left, top, left + charWidth, top + charHeight * text.length)
        } else {
            Box(left, top, left + charWidth * text.length, top + charHeight)
        }
        return ScreenLine(
            text = text,
            bounds = bounds,
            vertical = vertical,
            charBoxes = interpolateCharBoxes(text, bounds, vertical),
            source = LineSource.OCR,
            blockId = blockId
        )
    }

    @Test
    fun singleLineExtractsSentenceAndBoxes() {
        val line = ocrLine("今日は猫と遊ぶ。", top = 200, left = 50)
        val result = SentenceExtractor.extract(listOf(line), 0, 3, 4)
        assertEquals("今日は猫と遊ぶ。", result.text)
        assertEquals(3, result.targetStart)
        assertEquals(4, result.targetEnd)
        assertEquals("猫", result.text.substring(result.targetStart, result.targetEnd))
        assertEquals(listOf(line.bounds), result.boxes)
    }

    @Test
    fun twoLineCenteredSubtitleWithoutTerminatorStitchesBothLines() {
        val line1 = ocrLine("すごくギャップがあってとても惹きつけ", top = 800, left = 160, charWidth = 40, charHeight = 50, blockId = 1)
        val line2 = ocrLine("られるそういう裏切りです", top = 860, left = 280, charWidth = 40, charHeight = 50, blockId = 1)
        assertEquals(line1.bounds.centreX, line2.bounds.centreX)

        val result = SentenceExtractor.extract(listOf(line1, line2), 0, 14, 21)
        assertEquals("すごくギャップがあってとても惹きつけられるそういう裏切りです", result.text)
        assertEquals("惹きつけられる", result.text.substring(result.targetStart, result.targetEnd))
        assertEquals(listOf(line1.bounds, line2.bounds), result.boxes)
    }

    @Test
    fun twoLineCenteredSubtitleAcrossDifferentMlKitBlocksStillStitches() {
        val line1 = ocrLine("今日は本当にいい", top = 800, left = 340, charWidth = 40, charHeight = 50, blockId = 1)
        val line2 = ocrLine("天気だと思います", top = 860, left = 360, charWidth = 40, charHeight = 50, blockId = 2)
        val result = SentenceExtractor.extract(listOf(line1, line2), 1, 0, 2)
        assertEquals("今日は本当にいい天気だと思います", result.text)
        assertEquals("天気", result.text.substring(result.targetStart, result.targetEnd))
        assertEquals(listOf(line1.bounds, line2.bounds), result.boxes)
    }

    @Test
    fun twoLineWrappedParagraphWithTerminatorSlicesAccurately() {
        val line1 = ocrLine("前の文です。今日は猫と", top = 100, left = 40, charWidth = 40, charHeight = 50, blockId = 1)
        val line2 = ocrLine("一緒に勉強します。次の文です。", top = 160, left = 40, charWidth = 40, charHeight = 50, blockId = 1)

        val result = SentenceExtractor.extract(listOf(line1, line2), 1, 3, 5)
        assertEquals("今日は猫と一緒に勉強します。", result.text)
        assertEquals("勉強", result.text.substring(result.targetStart, result.targetEnd))

        val expectedLine1Box = Box(40 + 6 * 40, 100, 40 + 11 * 40, 150)
        val expectedLine2Box = Box(40, 160, 40 + 9 * 40, 210)
        assertEquals(listOf(expectedLine1Box, expectedLine2Box), result.boxes)
    }

    @Test
    fun verticalTategakiTwoColumnMangaBubbleStitchesRightToLeft() {
        val col1 = ocrLine("今日は猫と", top = 100, left = 500, charWidth = 50, charHeight = 50, vertical = true, blockId = 1)
        val col2 = ocrLine("公園へ行く", top = 100, left = 430, charWidth = 50, charHeight = 50, vertical = true, blockId = 1)

        val result = SentenceExtractor.extract(listOf(col1, col2), 1, 0, 2)
        assertEquals("今日は猫と公園へ行く", result.text)
        assertEquals("公園", result.text.substring(result.targetStart, result.targetEnd))
        assertEquals(listOf(col1.bounds, col2.bounds), result.boxes)
    }

    @Test
    fun accessibilitySameBlockParagraphStitchesWithoutCrossingNewlineParagraphs() {
        val text = "見出し\n今日は猫と一緒に勉強します。明日は友達と公園で遊ぶ予定です。"
        val lines = AccessibilityLines.linesFor(
            A11yTextNode(text, Box(50, 100, 530, 400), null)
        )
        assertTrue(lines.size >= 3)
        val benkyouLineIdx = lines.indexOfFirst { it.text.contains("勉強") || it.text.endsWith("勉") }
        assertTrue(benkyouLineIdx > 0)
        val lineText = lines[benkyouLineIdx].text
        val nekoIdx = lines.indexOfFirst { it.text.contains("猫") }
        val nekoStart = lines[nekoIdx].text.indexOf("猫")

        val result = SentenceExtractor.extract(lines, nekoIdx, nekoStart, nekoStart + 1)
        assertEquals("今日は猫と一緒に勉強します。", result.text)
        assertEquals("猫", result.text.substring(result.targetStart, result.targetEnd))

        val headingResult = SentenceExtractor.extract(lines, 0, 0, 3)
        assertEquals("見出し", headingResult.text)
    }

    @Test
    fun accessibilityInlineSameRowSiblingsMergeOnBaseline() {
        val nodes = listOf(
            A11yTextNode("しつけ（", Box(40, 200, 200, 260)),
            A11yTextNode("躾", Box(200, 200, 240, 260)),
            A11yTextNode("・仕付け）", Box(240, 200, 440, 260))
        )
        val lines = AccessibilityLines.linesFor(nodes)
        assertEquals(3, lines.size)

        val result = SentenceExtractor.extract(lines, 1, 0, 1)
        assertEquals("しつけ（躾・仕付け）", result.text)
        assertEquals("躾", result.text.substring(result.targetStart, result.targetEnd))
        assertEquals(3, result.boxes.size)
    }

    @Test
    fun sameRowOcrFragmentsMergeWhenGapIsSmall() {
        val leftFrag = ocrLine("今日は", top = 300, left = 100, charWidth = 40, charHeight = 50)
        val rightFrag = ocrLine("いい天気だ", top = 302, left = 230, charWidth = 40, charHeight = 50)
        val distantCol = ocrLine("別の列", top = 300, left = 700, charWidth = 40, charHeight = 50)

        val result = SentenceExtractor.extract(listOf(leftFrag, rightFrag, distantCol), 1, 2, 4)
        assertEquals("今日はいい天気だ", result.text)
        assertEquals("天気", result.text.substring(result.targetStart, result.targetEnd))
    }

    @Test
    fun sentenceSlicingMidParagraphHandlesClosingQuotesAndMultipleTerminators() {
        val line = ocrLine("「すごい！？」と彼は言った。次の話だ。", top = 100, left = 0)
        val quoteResult = SentenceExtractor.extract(listOf(line), 0, 1, 4)
        assertEquals("「すごい！？」", quoteResult.text)
        assertEquals("すごい", quoteResult.text.substring(quoteResult.targetStart, quoteResult.targetEnd))

        val secondResult = SentenceExtractor.extract(listOf(line), 0, 8, 9)
        assertEquals("と彼は言った。", secondResult.text)
        assertEquals("彼", secondResult.text.substring(secondResult.targetStart, secondResult.targetEnd))
    }

    @Test
    fun neededNeighborIndicesStopsWhenBoundaryAlreadyExists() {
        val lines = listOf(
            ocrLine("一行目", top = 100, left = 40),
            ocrLine("二行目。猫が走る。", top = 165, left = 40),
            ocrLine("三行目", top = 230, left = 40)
        )
        val screen = ScreenText(lines, 1080, 2400)
        val bounded = SentenceExtractor.neededNeighborIndices(screen, 1, lines[1].text, 4, 5)
        assertEquals(emptyList<Int>() to emptyList<Int>(), bounded)

        val needBoth = SentenceExtractor.neededNeighborIndices(
            ScreenText(
                listOf(
                    ocrLine("一行目", top = 100, left = 40),
                    ocrLine("二行目", top = 165, left = 40),
                    ocrLine("三行目", top = 230, left = 40)
                ),
                1080,
                2400
            ),
            1,
            "二行目",
            0,
            2
        )
        assertEquals(listOf(0) to listOf(2), needBoth)
    }

    @Test
    fun neededNeighborIndicesLimitsWalkToThreeLinesEachWayInReadingOrder() {
        val lines = (0 until 9).map { idx ->
            ocrLine("行${idx}", top = 100 + idx * 60, left = 40, charWidth = 40, charHeight = 50)
        }
        val screen = ScreenText(lines, 1080, 2400)
        val (prev, next) = SentenceExtractor.neededNeighborIndices(screen, 4, "行4", 0, 1)
        assertEquals(listOf(1, 2, 3), prev)
        assertEquals(listOf(5, 6, 7), next)
    }

    @Test
    fun highlightHtmlEscapesAndBoldsTargetSpan() {
        assertEquals(
            "A &lt;b&gt; &amp; <b>猫</b> &gt; B",
            SentenceExtractor.highlightHtml("A <b> & 猫 > B", 8, 9)
        )
        assertEquals(
            "今日は<b>猫</b>と遊ぶ",
            SentenceExtractor.highlightWordInText("今日は猫と遊ぶ", "猫")
        )
        assertEquals(
            "A &amp; B",
            SentenceExtractor.highlightWordInText("A & B", "missing")
        )
    }

    @Test
    fun latinWordsKeepSpaceAcrossWrappedLinesWhileJapaneseDoesNot() {
        val en1 = ocrLine("Hello", top = 100, left = 40, charWidth = 20, charHeight = 40)
        val en2 = ocrLine("world", top = 145, left = 40, charWidth = 20, charHeight = 40)
        val enResult = SentenceExtractor.extract(listOf(en1, en2), 0, 0, 5)
        assertEquals("Hello world", enResult.text)
        assertEquals("Hello", enResult.text.substring(enResult.targetStart, enResult.targetEnd))
    }
}
