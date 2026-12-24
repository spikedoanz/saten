/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * One text node of the accessibility tree, as far as the index cares: the exact string the app
 * exposed, where it sits on the display, and — when the node could provide them — one rectangle per
 * UTF-16 character of [text] (null for a character that is off screen).
 *
 * [bounds] and [charRects] are display pixels, which is the capture's coordinate space: the
 * screenshot is the whole display from its origin, so no transform is needed ([ViewMapping] then
 * carries both OCR and accessibility boxes to the window the same way).
 */
data class A11yTextNode(
    val text: String,
    val bounds: Box,
    val charRects: List<Box?>? = null
)

/**
 * The pure core of the accessibility text path: turns nodes into [ScreenLine]s and merges them with
 * the OCR index. No Android here, so the line splitting, the overlap rule and the Japanese filter
 * are unit-tested on the JVM; [AccessibilityText] is the thin Android layer that feeds it.
 *
 * Every line made here is tagged [LineSource.ACCESSIBILITY]: its text is the app's own string and
 * nothing downstream may re-read, repair or replace it.
 */
object AccessibilityLines {

    /** Fraction of an OCR line's box that accessibility text must cover for the OCR line to go. */
    const val COVERED_FRACTION = 0.5

    /** A box counts as one line of text when it is no taller than this many character cells. */
    private const val LINE_SHAPE_SLACK = 1.6

    private const val BLOCK_CELL_ASPECT = 1.15

    private val nextBlockId = AtomicInteger(1)

    /** What a node's box looks like when there are no per-character rectangles to go by. */
    enum class Shape { HORIZONTAL_LINE, VERTICAL_LINE, BLOCK }

    /**
     * The shape of a [length]-character text in [bounds]: a single row, a single column (tategaki),
     * or a block of several lines. A character cell is estimated as the box's short side, so a box
     * that holds the whole text in one row or one column is a line, and anything fatter is a block
     * that wrapped.
     */
    fun shapeOf(bounds: Box, length: Int): Shape {
        if (length <= 0 || bounds.width <= 0 || bounds.height <= 0) return Shape.BLOCK
        if (bounds.height <= LINE_SHAPE_SLACK * bounds.width / length) return Shape.HORIZONTAL_LINE
        if (length > 1 && bounds.width <= LINE_SHAPE_SLACK * bounds.height / length) return Shape.VERTICAL_LINE
        return Shape.BLOCK
    }

    /**
     * The Japanese lines [node] holds, with exact character boxes when [A11yTextNode.charRects]
     * lines up with its text, and the node's own box otherwise.
     *
     * With rectangles, the text is split into visual lines by where the characters actually sit
     * ([splitByRects]); without them, it is split on newlines, each piece gets an even share of the
     * node's box and [refine] — when given — may improve a line that looks like a single row or
     * column (the app tightens it onto its ink). A block that wrapped without telling us where
     * keeps its whole box: a tap on it still selects exactly the app's text.
     *
     * Lines with no Japanese in them are dropped, by the same rule as OCR lines
     * ([JapaneseText.isJapaneseLine]).
     */
    fun linesFor(node: A11yTextNode, refine: ((ScreenLine) -> ScreenLine)? = null): List<ScreenLine> {
        val rects = node.charRects
        val lines = if (rects != null && rects.size == node.text.length && hasUsableCharRects(node.text, rects)) {
            splitByRects(node.text, rects)
        } else {
            splitWithoutRects(node, refine)
        }
        return lines.filter { JapaneseText.isJapaneseLine(it.text) }
    }

    /** All usable nodes' lines, de-duplicated (two windows can expose the same node twice). */
    fun linesFor(nodes: List<A11yTextNode>, refine: ((ScreenLine) -> ScreenLine)? = null): List<ScreenLine> {
        val seen = HashSet<Pair<String, Box>>()
        return nodes.flatMap { linesFor(it, refine) }.filter { seen.add(it.text to it.bounds) }
    }

    private fun hasUsableCharRects(text: String, rects: List<Box?>): Boolean {
        var first: Box? = null
        var count = 0
        for (index in text.indices) {
            if (text[index].isWhitespace()) continue
            val rect = rects[index] ?: continue
            if (rect.width <= 0 || rect.height <= 0) continue
            count++
            if (first == null) {
                first = rect
            } else if (rect != first) {
                return true
            }
        }
        return count < 2
    }

    private fun splitWithoutRects(node: A11yTextNode, refine: ((ScreenLine) -> ScreenLine)?): List<ScreenLine> {
        val pieces = node.text.split('\n').map { it.trim('\r', ' ', '\t', '　') }.filter { it.isNotEmpty() }
        if (pieces.isEmpty()) return emptyList()
        val bounds = node.bounds
        if (bounds.width <= 0 || bounds.height <= 0) return emptyList()
        return pieces.flatMapIndexed { index, text ->
            val box = if (pieces.size == 1) bounds else Box(
                bounds.left,
                bounds.top + bounds.height * index / pieces.size,
                bounds.right,
                bounds.top + bounds.height * (index + 1) / pieces.size
            )
            val blockId = nextBlockId.getAndIncrement()
            val shape = shapeOf(box, text.length)
            if (shape == Shape.BLOCK) {
                splitBlockWithoutRects(text, box, blockId)
            } else {
                val vertical = shape == Shape.VERTICAL_LINE
                val line = ScreenLine(
                    text, box, vertical, interpolateCharBoxes(text, box, vertical),
                    source = LineSource.ACCESSIBILITY,
                    blockId = blockId
                )
                listOf(if (refine != null) refine(line) else line)
            }
        }
    }

    private fun splitBlockWithoutRects(text: String, bounds: Box, blockId: Int): List<ScreenLine> {
        val length = text.length
        if (length <= 1) {
            return listOf(
                ScreenLine(
                    text, bounds, false, interpolateCharBoxes(text, bounds, false),
                    source = LineSource.ACCESSIBILITY,
                    blockId = blockId
                )
            )
        }
        var rows = 2
        var cols = 1
        while (rows < length) {
            cols = ((bounds.width.toDouble() * BLOCK_CELL_ASPECT * rows) / bounds.height)
                .roundToInt()
                .coerceAtLeast(1)
            if (rows * cols >= length) break
            rows++
        }
        if (rows * cols < length) {
            cols = (length + rows - 1) / rows
        }
        val actualRows = (length + cols - 1) / cols
        if (actualRows <= 1) {
            return listOf(
                ScreenLine(
                    text, bounds, false, interpolateCharBoxes(text, bounds, false),
                    source = LineSource.ACCESSIBILITY,
                    blockId = blockId
                )
            )
        }
        val out = ArrayList<ScreenLine>(actualRows)
        for (row in 0 until actualRows) {
            val start = row * cols
            val end = minOf(start + cols, length)
            var from = start
            var to = end
            while (from < to && text[from].isWhitespace()) from++
            while (to > from && text[to - 1].isWhitespace()) to--
            if (from >= to) continue
            val top = bounds.top + bounds.height * row / actualRows
            val bottom = bounds.top + bounds.height * (row + 1) / actualRows
            val charBoxes = List(to - from) { offset ->
                val col = (from - start) + offset
                Box(
                    bounds.left + bounds.width * col / cols,
                    top,
                    bounds.left + bounds.width * (col + 1) / cols,
                    bottom
                )
            }
            val rowBounds = Box(
                charBoxes.first().left,
                top,
                charBoxes.last().right.coerceAtLeast(charBoxes.first().left + 1),
                bottom
            )
            out.add(
                ScreenLine(
                    text.substring(from, to), rowBounds, false, charBoxes,
                    source = LineSource.ACCESSIBILITY,
                    blockId = blockId
                )
            )
        }
        return out
    }

    /**
     * Splits [text] into visual lines using one rectangle per character.
     *
     * A newline ends a line and is not part of any. A null or empty rectangle is a character that
     * is off screen: it ends the line too, except for whitespace and invisible formatting marks,
     * which stay in place with a zero-width box so the text is never altered mid-line. A character
     * starts a new line when it does not sit on the current one — measured across the line's axis,
     * which is found from its first two characters (a row if they are side by side, a column if they
     * are one above the other) — or when it jumps back behind its predecessor along the axis, which
     * is how a wrap looks when line boxes overlap. Leading and trailing whitespace is trimmed off
     * each line, boxes with it, so `charBoxes.size == text.length` always holds.
     */
    fun splitByRects(text: String, rects: List<Box?>): List<ScreenLine> {
        require(rects.size == text.length) { "one rectangle per character" }
        val out = ArrayList<ScreenLine>()
        val chars = StringBuilder()
        val boxes = ArrayList<Box>()
        var vertical: Boolean? = null
        var union: Box? = null
        var blockId = nextBlockId.getAndIncrement()

        fun flush() {
            if (chars.isNotEmpty()) {
                var from = 0
                var to = chars.length
                while (from < to && chars[from].isWhitespace()) from++
                while (to > from && chars[to - 1].isWhitespace()) to--
                if (from < to) {
                    val kept = boxes.subList(from, to).toList()
                    val bounds = Box(
                        kept.minOf { it.left }, kept.minOf { it.top },
                        kept.maxOf { it.right }, kept.maxOf { it.bottom }
                    )
                    if (bounds.width > 0 && bounds.height > 0) {
                        val lineText = chars.substring(from, to)
                        val isVertical = vertical == true
                        val charBoxes = if (kept.size > 1 && kept.all { it == kept[0] }) {
                            interpolateCharBoxes(lineText, bounds, isVertical)
                        } else {
                            kept
                        }
                        out.add(
                            ScreenLine(
                                lineText, bounds, isVertical, charBoxes,
                                source = LineSource.ACCESSIBILITY,
                                blockId = blockId
                            )
                        )
                    }
                }
            }
            chars.setLength(0)
            boxes.clear()
            vertical = null
            union = null
        }

        for (index in text.indices) {
            val char = text[index]
            if (char == '\n' || char == '\r') {
                flush()
                if (char == '\n' || text.getOrNull(index + 1) != '\n') {
                    blockId = nextBlockId.getAndIncrement()
                }
                continue
            }
            val rect = rects[index]
            if (rect == null || rect.width <= 0 || rect.height <= 0) {
                if (chars.isNotEmpty() && (char.isWhitespace() || Character.getType(char) == Character.FORMAT.toInt())) {
                    val edge = boxes.last()
                    val x = if (vertical == true) edge.left else edge.right
                    val y = if (vertical == true) edge.bottom else edge.top
                    boxes.add(Box(x, y, x, y))
                    chars.append(char)
                } else if (!(chars.isEmpty() && char.isWhitespace())) {
                    flush()
                }
                continue
            }
            val current = union
            if (current != null) {
                val previous = boxes.last { it.width > 0 && it.height > 0 }
                val nextValid = if (vertical == null) nextValidRect(text, rects, index + 1) else null
                if (!continuesLine(current, previous, rect, vertical, nextValid)) {
                    flush()
                } else if (vertical == null) {
                    vertical = orientationOf(current, rect)
                }
            }
            chars.append(char)
            boxes.add(rect)
            union = union?.let { u ->
                Box(minOf(u.left, rect.left), minOf(u.top, rect.top), maxOf(u.right, rect.right), maxOf(u.bottom, rect.bottom))
            } ?: rect
        }
        flush()
        return out
    }

    /** Row or column, from how [next] sits against what the line holds so far; row when unclear. */
    private fun orientationOf(line: Box, next: Box): Boolean? = when {
        overlapFraction(line.top, line.bottom, next.top, next.bottom) >= 0.5 -> false
        overlapFraction(line.left, line.right, next.left, next.right) >= 0.5 -> true
        else -> null
    }

    private fun nextValidRect(text: String, rects: List<Box?>, fromIndex: Int): Box? {
        for (i in fromIndex until text.length) {
            val ch = text[i]
            if (ch == '\n' || ch == '\r') return null
            val r = rects[i]
            if (r != null && r.width > 0 && r.height > 0) return r
            if (!ch.isWhitespace() && Character.getType(ch) != Character.FORMAT.toInt()) return null
        }
        return null
    }

    private fun continuesLine(
        line: Box,
        previous: Box,
        next: Box,
        vertical: Boolean?,
        nextValid: Box?
    ): Boolean {
        val asRow = overlapFraction(line.top, line.bottom, next.top, next.bottom) >= 0.5 &&
            next.centreX >= previous.left &&
            (next.centreX > previous.centreX ||
                abs(next.centreY - previous.centreY) <= minOf(previous.height, next.height) / 4)
        val asColumn = overlapFraction(line.left, line.right, next.left, next.right) >= 0.5 &&
            next.centreY >= previous.top &&
            (next.centreY > previous.centreY ||
                abs(next.centreX - previous.centreX) <= minOf(previous.width, next.width) / 4)
        return when (vertical) {
            false -> asRow
            true -> asColumn
            null -> asRow || (asColumn && !continuesHorizontally(next, nextValid))
        }
    }

    private fun continuesHorizontally(first: Box, second: Box?): Boolean {
        if (second == null) return false
        return overlapFraction(first.top, first.bottom, second.top, second.bottom) >= 0.5 &&
            second.centreX > first.centreX
    }

    /** Overlap of two spans over the shorter one, 0 when they do not touch. */
    private fun overlapFraction(aLow: Int, aHigh: Int, bLow: Int, bHigh: Int): Double {
        val shorter = minOf(aHigh - aLow, bHigh - bLow)
        if (shorter <= 0) return 0.0
        val overlap = minOf(aHigh, bHigh) - maxOf(aLow, bLow)
        return if (overlap <= 0) 0.0 else overlap.toDouble() / shorter
    }

    /** [box] clipped to a [width]x[height] display, or null when nothing of it is on screen. */
    fun clip(box: Box, width: Int, height: Int): Box? {
        val clipped = Box(
            box.left.coerceIn(0, width), box.top.coerceIn(0, height),
            box.right.coerceIn(0, width), box.bottom.coerceIn(0, height)
        )
        return clipped.takeIf { it.width > 0 && it.height > 0 }
    }

    /** True when more than [COVERED_FRACTION] of [box] lies under the [covers]. */
    fun isCovered(box: Box, covers: List<Box>): Boolean {
        val area = box.width.toLong() * box.height
        if (area <= 0) return false
        var covered = 0L
        for (cover in covers) {
            val w = minOf(box.right, cover.right) - maxOf(box.left, cover.left)
            val h = minOf(box.bottom, cover.bottom) - maxOf(box.top, cover.top)
            if (w > 0 && h > 0) covered += w.toLong() * h
        }
        return covered > area * COVERED_FRACTION
    }

    /**
     * The screen index from the accessibility lines [a11y] and the OCR index [ocr].
     *
     * An OCR line whose box is more than [COVERED_FRACTION] covered by accessibility text is dropped:
     * the app's own string for that text wins over a reading of its pixels. The accessibility lines
     * come first, in tree order, then what is left of OCR in the order it had. With no accessibility
     * lines the OCR index comes back as it was — same object, so that path is exactly today's. With no
     * OCR index (the recogniser failed) the accessibility lines alone are the index; null only when
     * there is nothing at all.
     */
    fun merge(ocr: ScreenText?, a11y: List<ScreenLine>, width: Int, height: Int): ScreenText? {
        if (a11y.isEmpty()) return ocr
        if (ocr == null) return ScreenText(a11y, width, height)
        val covers = a11y.map { it.bounds }
        val remaining = ocr.lines.filterNot { isCovered(it.bounds, covers) }
        return ScreenText(a11y + remaining, ocr.width, ocr.height)
    }

    /**
     * Share of an accessibility line's characters that OCR must have read in the same place for the
     * line to count as what the frozen frame shows. Low on purpose: OCR misreading rare kanji is the
     * reason accessibility text exists, while a line that moved or changed shares almost nothing
     * with the pixels now under its box.
     */
    const val FRAME_AGREEMENT = 0.5

    /**
     * The lines of [a11y] that the frozen screenshot really shows, checked against the frame itself.
     *
     * The tree is read live, after the screenshot: a page that scrolled, a subtitle that changed or a
     * chat that moved on between the two leaves the tree describing a screen the user no longer
     * sees. No timer can say whether that happened, so the frame is asked instead: the OCR reading
     * of the same screenshot ([ocr]) must agree with the app's text in the same place — at least
     * [FRAME_AGREEMENT] of its characters, in order.
     *
     * A line passes on its own ([frameAgreement]) or together with the other app lines that sit on
     * the same OCR line ([rowAgreement]). The second matters because apps split a sentence into
     * nodes — a link, a bold word, a lone 躾 — and a one-character node whose one character OCR
     * misread agrees with nothing by itself, while the sentence it sits in plainly does.
     *
     * A line with no agreeing OCR text under it is not shown by the frame as far as anything can
     * tell (an icon's hidden label, text that moved) and goes; OCR is then what the index has there,
     * exactly as without accessibility text. With no OCR index (the recogniser failed) there is
     * nothing to check against and [a11y] is returned as it is.
     */
    fun matchingFrame(a11y: List<ScreenLine>, ocr: ScreenText?): List<ScreenLine> {
        if (ocr == null) return a11y
        val confirmed = HashSet<Int>()
        a11y.forEachIndexed { index, line -> if (frameAgreement(line, ocr) >= FRAME_AGREEMENT) confirmed.add(index) }
        for (ocrLine in ocr.lines) {
            if (ocrLine.isExact) continue
            val members = a11y.indices.filter { it !in confirmed && sitsOn(a11y[it], ocrLine) }
            if (members.isEmpty()) continue
            val row = a11y.indices.filter { sitsOn(a11y[it], ocrLine) }
            if (rowAgreement(row.map { a11y[it] }, ocrLine) >= FRAME_AGREEMENT) confirmed.addAll(members)
        }
        return a11y.filterIndexed { index, _ -> index in confirmed }
    }

    /** Whether [line]'s centre lies on [ocrLine], with half a character cell of slack. */
    private fun sitsOn(line: ScreenLine, ocrLine: ScreenLine): Boolean {
        val b = ocrLine.bounds
        val slack = minOf(b.width, b.height) / 2
        val x = line.bounds.centreX
        val y = line.bounds.centreY
        return x >= b.left - slack && x <= b.right + slack && y >= b.top - slack && y <= b.bottom + slack
    }

    /**
     * How well the app lines [row] — all sitting on [ocrLine] — spell, in reading order, what OCR read
     * there: the longest common subsequence over the app text's length.
     */
    fun rowAgreement(row: List<ScreenLine>, ocrLine: ScreenLine): Double {
        val ordered = if (ocrLine.vertical) row.sortedBy { it.bounds.top } else row.sortedBy { it.bounds.left }
        val expected = fold(ordered.joinToString("") { it.text })
        val read = fold(ocrLine.text)
        if (expected.isEmpty() || read.isEmpty()) return 0.0
        return commonSubsequence(expected, read).toDouble() / expected.length
    }

    /**
     * The fraction of [line]'s characters (whitespace aside, width-folded) that the OCR characters
     * whose cells' centres lie in [line]'s box spell, in order: their longest common subsequence
     * over the line's length. 0 when OCR read nothing there.
     */
    fun frameAgreement(line: ScreenLine, ocr: ScreenText): Double {
        val expected = fold(line.text)
        if (expected.isEmpty()) return 0.0
        // Half a character cell of slack: OCR boxes and the app's boxes need not agree to the pixel.
        val slack = minOf(line.bounds.width, line.bounds.height) / 2
        val area = Box(
            line.bounds.left - slack, line.bounds.top - slack,
            line.bounds.right + slack, line.bounds.bottom + slack
        )
        val seen = StringBuilder()
        for (ocrLine in ocr.lines) {
            if (ocrLine.isExact) continue
            val count = minOf(ocrLine.text.length, ocrLine.charBoxes.size)
            for (i in 0 until count) {
                val cell = ocrLine.charBoxes[i]
                if (cell.centreX >= area.left && cell.centreX <= area.right &&
                    cell.centreY >= area.top && cell.centreY <= area.bottom
                ) {
                    seen.append(ocrLine.text[i])
                }
            }
        }
        val read = fold(seen.toString())
        if (read.isEmpty()) return 0.0
        return commonSubsequence(expected, read).toDouble() / expected.length
    }

    /** [text] without whitespace and with full-width forms folded, so OCR's ASCII `?` meets `？`. */
    private fun fold(text: String): String =
        java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC).filterNot { it.isWhitespace() }

    /** Length of the longest common subsequence of [a] and [b], in O(|a|·|b|) time and O(|b|) space. */
    private fun commonSubsequence(a: String, b: String): Int {
        var previous = IntArray(b.length + 1)
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                current[j] = if (a[i - 1] == b[j - 1]) previous[j - 1] + 1 else maxOf(previous[j], current[j - 1])
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length]
    }

    /** True when [bounds] lies mostly under a window drawn above it, so its text is not what the user sees. */
    fun isOccluded(bounds: Box, occluders: List<Box>): Boolean = isCovered(bounds, occluders)
}
