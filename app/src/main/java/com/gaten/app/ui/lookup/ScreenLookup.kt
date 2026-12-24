/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ui.lookup

import com.gaten.app.dict.DictEntry
import com.gaten.app.dict.ScannedWord
import com.gaten.app.dict.WordScanner
import com.gaten.app.ocr.Box
import com.gaten.app.ocr.OcrRepair
import com.gaten.app.ocr.ScreenHits
import com.gaten.app.ocr.ScreenLine
import com.gaten.app.ocr.ScreenText
import com.gaten.app.ocr.SentenceExtractor
import com.gaten.app.ocr.interpolateCharBoxes
import com.gaten.app.ocr.withText
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A tap answered from the screen index: every word in the tapped line and the box to highlight. */
data class TapLookup(val result: LookupResult, val selectionBox: Box)

/**
 * The phrase window a tap reads with the model: the [Box] the crop is cut from, and the tapped
 * line's character-cell span it covers. [start]/[endExclusive] index the line's own text —
 * character cells, so a surrogate pair is never split.
 */
internal data class TapPhrase(val bounds: Box, val start: Int, val endExclusive: Int)

/**
 * Selects up to twelve cells around the nearest glyph of the chosen line, extending boundaries
 * to keep shared glyphs and surrogate pairs whole. Restores detector slack plus a cross-axis
 * margin, clips added space against nearby text, and returns null if screenshot bounds lose ink.
 */
internal fun tapPhraseCrop(screen: ScreenText, lineIndex: Int, x: Int, y: Int): TapPhrase? {
    val line = screen.lines.getOrNull(lineIndex) ?: return null
    if (screen.width <= 0 || screen.height <= 0 || line.text.isEmpty() ||
        line.charBoxes.size != line.text.length
    ) return null
    // Work in horizontal coordinates for both orientations: x is along the line, y across it.
    val boxes = line.charBoxes.map { it.forLineAxis(line.vertical) }
    if (boxes.any { it.width <= 0 || it.height <= 0 }) return null
    val tapX = if (line.vertical) y else x
    val tapY = if (line.vertical) x else y
    val cell = boxes.indices.minByOrNull { pointDistanceSq(boxes[it], tapX, tapY) } ?: return null
    var start = (cell - 5).coerceIn(0, (boxes.size - 12).coerceAtLeast(0))
    var end = min(boxes.size, start + 12)
    var glyphs: Box
    while (true) {
        val oldStart = start
        val oldEnd = end
        if (start > 0 && line.text[start].isLowSurrogate() && line.text[start - 1].isHighSurrogate()) start--
        if (end < boxes.size && line.text[end - 1].isHighSurrogate() && line.text[end].isLowSurrogate()) end++
        val selected = boxes.subList(start, end)
        glyphs = Box(selected.minOf { it.left }, selected.minOf { it.top },
            selected.maxOf { it.right }, selected.maxOf { it.bottom })
        if (start > 0 && boxes[start - 1].right > glyphs.left && boxes[start - 1].left < glyphs.right) start--
        if (end < boxes.size && boxes[end].left < glyphs.right && boxes[end].right > glyphs.left) end++
        if (start == oldStart && end == oldEnd) break
    }
    val detector = line.detectorBounds.forLineAxis(line.vertical)
    val detectorValid = detector.width > 0 && detector.height > 0
    val pad = max(2, ((if (detectorValid) detector.height else glyphs.height) * 0.1).roundToInt())
    val detectorContainsGlyphs = detectorValid && detector.top <= glyphs.top && detector.bottom >= glyphs.bottom
    val crossStart = if (detectorContainsGlyphs) detector.top else glyphs.top
    val crossEnd = if (detectorContainsGlyphs) detector.bottom else glyphs.bottom
    var low = crossStart - pad
    var high = crossEnd + pad
    var mainStart = glyphs.left - 2
    var mainEnd = glyphs.right + 2
    if (start > 0) mainStart = max(mainStart, (boxes[start - 1].right + glyphs.left) / 2)
    if (end < boxes.size) mainEnd = min(mainEnd, (glyphs.right + boxes[end].left) / 2)
    for ((index, neighbour) in screen.lines.withIndex()) {
        if (index == lineIndex) continue
        val other = neighbour.detectorBounds.forLineAxis(line.vertical)
        if (other.width <= 0 || other.height <= 0 || other.left >= mainEnd || other.right <= mainStart) continue
        when {
            other.bottom <= glyphs.top -> {
                val boundary = max(other.bottom, (other.bottom + crossStart) / 2)
                low = max(low, min(glyphs.top, boundary))
            }
            other.top >= glyphs.bottom -> {
                val boundary = min(other.top, (crossEnd + other.top) / 2)
                high = min(high, max(glyphs.bottom, boundary))
            }
            else -> {
                // Overlapping detector extents leave no dependable space for extra padding.
                low = glyphs.top
                high = glyphs.bottom
            }
        }
    }
    val bounds = if (line.vertical) {
        Box(low, mainStart, high, mainEnd)
    } else {
        Box(mainStart, low, mainEnd, high)
    }
    val clamped = Box(bounds.left.coerceIn(0, screen.width), bounds.top.coerceIn(0, screen.height),
        bounds.right.coerceIn(0, screen.width), bounds.bottom.coerceIn(0, screen.height))
    val ink = if (line.vertical) Box(glyphs.top, glyphs.left, glyphs.bottom, glyphs.right) else glyphs
    if (clamped.width <= 0 || clamped.height <= 0 || clamped.left > ink.left || clamped.top > ink.top ||
        clamped.right < ink.right || clamped.bottom < ink.bottom
    ) return null
    return TapPhrase(clamped, start, end)
}

/** Transposes a vertical line so geometry can use the same main/cross axes as a horizontal line. */
private fun Box.forLineAxis(vertical: Boolean): Box = if (vertical) Box(top, left, bottom, right) else this

/** Squared distance to the nearest rectangle edge; zero inside it. */
private fun pointDistanceSq(box: Box, x: Int, y: Int): Long {
    val dx = maxOf(box.left.toLong() - x, 0L, x.toLong() - box.right)
    val dy = maxOf(box.top.toLong() - y, 0L, y.toLong() - box.bottom)
    return dx * dx + dy * dy
}

/** Reuses exact-term results for one lookup operation, including empty results. */
internal fun memoizedLookup(lookup: (String) -> List<DictEntry>): (String) -> List<DictEntry> {
    val results = HashMap<String, List<DictEntry>>()
    return { term -> results.getOrPut(term) { lookup(term) } }
}

/**
 * Answers a lasso from the pre-recognised screen index, with no further OCR.
 *
 * The spans the selection covered are scanned one line at a time — the line is scanned entire so
 * that context (ます behind 飲み) survives, then only the words the span touches are kept — and
 * the lines are concatenated in reading order. Each line's text is repaired with [OcrRepair]
 * first: one character for one, so the spans still address the repaired text. Every word carries
 * its repaired line as [ScannedWord.context], which is what the Anki export shows. At most
 * [maxWords] are returned.
 */
fun lookupFromSelection(
    screen: ScreenText,
    selection: Box,
    lookup: (String) -> List<DictEntry>,
    maxWords: Int = 24
): LookupResult {
    val spans = ScreenHits.spansInSelection(screen, selection)
    if (spans.isEmpty()) return LookupResult(ocrText = "", words = emptyList())

    val cachedLookup = memoizedLookup(lookup)
    val repairedTexts = HashMap<Int, String>()
    val words = ArrayList<ScannedWord>()
    val selected = ArrayList<String>(spans.size)
    for (span in spans) {
        val text = repairedLineText(screen, span.lineIndex, repairedTexts, cachedLookup)
        if (span.start >= span.endExclusive || span.endExclusive > text.length) continue
        selected.add(text.substring(span.start, span.endExclusive))
        for (word in WordScanner.scanLine(text, span.start, span.endExclusive, cachedLookup)) {
            populateRepairedNeighbors(screen, span.lineIndex, text, word.start, word.end, repairedTexts, cachedLookup)
            val extracted = SentenceExtractor.extract(screen.lines, span.lineIndex, word.start, word.end, repairedTexts)
            words.add(
                word.copy(
                    context = extracted.text,
                    start = extracted.targetStart,
                    end = extracted.targetEnd,
                    sentenceBoxes = extracted.boxes
                )
            )
        }
    }
    return LookupResult(ocrText = selected.joinToString("\n"), words = words.take(maxWords))
}

/**
 * Selects the entire visible line box under a tap, with no further OCR.
 * The full line is repaired and scanned, then ranked nearest the tap first — the reader picked a
 * line, not a position, so the word under the finger heads the list and the scan's complex-first
 * order survives as ties. The highlight stays on the line bounds even when no dictionary word
 * matches. Returns null when no visible box is within [tolerancePx].
 */
fun lookupFromTap(
    screen: ScreenText,
    x: Int,
    y: Int,
    tolerancePx: Int,
    lookup: (String) -> List<DictEntry>,
    maxWords: Int = 24
): TapLookup? {
    val lineIndex = ScreenHits.hitTestLine(screen, x, y, tolerancePx) ?: return null
    val line = screen.lines[lineIndex]
    // A box-only line has no reading yet; the tap path reads it (runTapLookup), this one cannot.
    if (line.text.isEmpty()) return null
    val cachedLookup = memoizedLookup(lookup)
    val repairedTexts = HashMap<Int, String>()
    val text = repairedLineText(screen, lineIndex, repairedTexts, cachedLookup)
    if (maxWords <= 0) return TapLookup(LookupResult(text, emptyList()), line.bounds)
    val prevIndex = previousContinuationLine(screen, lineIndex)
    val prevLine = prevIndex?.let { screen.lines[it] }?.takeIf { it.text.isNotEmpty() }
    val prevText = prevIndex?.takeIf { prevLine != null }?.let { repairedLineText(screen, it, repairedTexts, cachedLookup) }
    val nextIndex = nextContinuationLine(screen, lineIndex)
    val nextLine = nextIndex?.let { screen.lines[it] }?.takeIf { it.text.isNotEmpty() }
    val nextText = nextIndex?.takeIf { nextLine != null }?.let { repairedLineText(screen, it, repairedTexts, cachedLookup) }
    val outcome = scanTapLinesWithRanges(
        line = line,
        text = text,
        nextLine = nextLine,
        nextText = nextText,
        x = x,
        y = y,
        lookup = cachedLookup,
        maxWords = maxWords,
        prevLine = prevLine,
        prevText = prevText
    )
    val enrichedWords = outcome.result.words.mapIndexed { index, word ->
        val (wStart, wEnd) = outcome.lineWordRanges[index]
        populateRepairedNeighbors(screen, lineIndex, text, wStart, wEnd, repairedTexts, cachedLookup)
        val extracted = SentenceExtractor.extract(screen.lines, lineIndex, wStart, wEnd, repairedTexts)
        word.copy(
            context = extracted.text,
            start = extracted.targetStart,
            end = extracted.targetEnd,
            sentenceBoxes = extracted.boxes
        )
    }
    return TapLookup(outcome.result.copy(words = enrichedWords), line.bounds)
}

/**
 * Finds the next visual line in reading order that wraps directly from [lineIndex], or null when
 * [lineIndex] ends its block or adjacent lines belong to separate columns or distant blocks.
 *
 * Horizontal lines match directly below with an overlapping x-range and gap <= max line height;
 * vertical (tategaki) lines match the next column directly to the left with an overlapping y-range
 * and gap <= max column width.
 */
internal fun nextContinuationLine(screen: ScreenText, lineIndex: Int): Int? {
    val line = screen.lines.getOrNull(lineIndex) ?: return null
    if (line.charBoxes.isEmpty() || line.bounds.width <= 0 || line.bounds.height <= 0) return null
    val thickness1 = if (line.vertical) line.bounds.width else line.bounds.height
    var bestIndex: Int? = null
    var bestPrimary = Int.MAX_VALUE
    var bestSecondary = Int.MAX_VALUE

    screen.lines.forEachIndexed { index, cand ->
        if (index == lineIndex) return@forEachIndexed
        if (cand.vertical != line.vertical) return@forEachIndexed
        if (cand.charBoxes.isEmpty() || cand.bounds.width <= 0 || cand.bounds.height <= 0) return@forEachIndexed

        val thickness2 = if (cand.vertical) cand.bounds.width else cand.bounds.height
        if (maxOf(thickness1, thickness2) > minOf(thickness1, thickness2) * 2) return@forEachIndexed

        if (!line.vertical) {
            val xOverlap = cand.bounds.left < line.bounds.right && line.bounds.left < cand.bounds.right
            if (!xOverlap) return@forEachIndexed
            if (cand.bounds.centreY <= line.bounds.centreY || cand.bounds.bottom <= line.bounds.bottom) return@forEachIndexed
            if (cand.bounds.top < line.bounds.bottom - minOf(thickness1, thickness2) / 3) return@forEachIndexed
            val gap = cand.bounds.top - line.bounds.bottom
            if (gap > maxOf(thickness1, thickness2)) return@forEachIndexed

            val primary = cand.bounds.top
            val secondary = abs(cand.bounds.left - line.bounds.left)
            if (bestIndex == null || primary < bestPrimary || (primary == bestPrimary && secondary < bestSecondary)) {
                bestIndex = index
                bestPrimary = primary
                bestSecondary = secondary
            }
        } else {
            val yOverlap = cand.bounds.top < line.bounds.bottom && line.bounds.top < cand.bounds.bottom
            if (!yOverlap) return@forEachIndexed
            if (cand.bounds.centreX >= line.bounds.centreX || cand.bounds.left >= line.bounds.left) return@forEachIndexed
            if (cand.bounds.right > line.bounds.left + minOf(thickness1, thickness2) / 3) return@forEachIndexed
            val gap = line.bounds.left - cand.bounds.right
            if (gap > maxOf(thickness1, thickness2)) return@forEachIndexed

            val primary = -cand.bounds.right
            val secondary = abs(cand.bounds.top - line.bounds.top)
            if (bestIndex == null || primary < bestPrimary || (primary == bestPrimary && secondary < bestSecondary)) {
                bestIndex = index
                bestPrimary = primary
                bestSecondary = secondary
            }
        }
    }
    return bestIndex
}

internal fun previousContinuationLine(screen: ScreenText, lineIndex: Int): Int? {
    val line = screen.lines.getOrNull(lineIndex) ?: return null
    if (line.charBoxes.isEmpty() || line.bounds.width <= 0 || line.bounds.height <= 0) return null
    val thickness1 = if (line.vertical) line.bounds.width else line.bounds.height
    var bestIndex: Int? = null
    var bestPrimary = Int.MAX_VALUE
    var bestSecondary = Int.MAX_VALUE

    screen.lines.forEachIndexed { index, cand ->
        if (index == lineIndex) return@forEachIndexed
        if (cand.vertical != line.vertical) return@forEachIndexed
        if (cand.charBoxes.isEmpty() || cand.bounds.width <= 0 || cand.bounds.height <= 0) return@forEachIndexed

        val thickness2 = if (cand.vertical) cand.bounds.width else cand.bounds.height
        if (maxOf(thickness1, thickness2) > minOf(thickness1, thickness2) * 2) return@forEachIndexed

        if (!line.vertical) {
            val xOverlap = cand.bounds.left < line.bounds.right && line.bounds.left < cand.bounds.right
            if (!xOverlap) return@forEachIndexed
            if (cand.bounds.centreY >= line.bounds.centreY || cand.bounds.top >= line.bounds.top) return@forEachIndexed
            if (line.bounds.top < cand.bounds.bottom - minOf(thickness1, thickness2) / 3) return@forEachIndexed
            val gap = line.bounds.top - cand.bounds.bottom
            if (gap > maxOf(thickness1, thickness2)) return@forEachIndexed

            val primary = -cand.bounds.bottom
            val secondary = abs(cand.bounds.left - line.bounds.left)
            if (bestIndex == null || primary < bestPrimary || (primary == bestPrimary && secondary < bestSecondary)) {
                bestIndex = index
                bestPrimary = primary
                bestSecondary = secondary
            }
        } else {
            val yOverlap = cand.bounds.top < line.bounds.bottom && line.bounds.top < cand.bounds.bottom
            if (!yOverlap) return@forEachIndexed
            if (cand.bounds.centreX <= line.bounds.centreX || cand.bounds.right <= line.bounds.right) return@forEachIndexed
            if (line.bounds.right > cand.bounds.left + minOf(thickness1, thickness2) / 3) return@forEachIndexed
            val gap = cand.bounds.left - line.bounds.right
            if (gap > maxOf(thickness1, thickness2)) return@forEachIndexed

            val primary = cand.bounds.left
            val secondary = abs(cand.bounds.top - line.bounds.top)
            if (bestIndex == null || primary < bestPrimary || (primary == bestPrimary && secondary < bestSecondary)) {
                bestIndex = index
                bestPrimary = primary
                bestSecondary = secondary
            }
        }
    }
    return bestIndex
}

/**
 * Scans [line1] ([text1]) and optionally its wrapped continuation [line2] ([text2]), keeping only
 * words starting on [line1], ranked nearest `(x, y)`. When the top-ranked word spans into [line2],
 * `highlightBoxes` covers the matched characters on both lines.
 */
internal data class TapScanOutcome(
    val result: LookupResult,
    val lineWordRanges: List<Pair<Int, Int>>
)

internal fun repairedLineText(
    screen: ScreenText,
    index: Int,
    repairedTexts: MutableMap<Int, String>,
    cachedLookup: (String) -> List<DictEntry>
): String = repairedTexts.getOrPut(index) {
    val line = screen.lines[index]
    if (line.isExact) line.text else OcrRepair.repair(line.text, cachedLookup)
}

internal fun populateRepairedNeighbors(
    screen: ScreenText,
    lineIndex: Int,
    lineText: String,
    wordStart: Int,
    wordEnd: Int,
    repairedTexts: MutableMap<Int, String>,
    cachedLookup: (String) -> List<DictEntry>
) {
    val (prevIndices, nextIndices) = SentenceExtractor.neededNeighborIndices(
        screen, lineIndex, lineText, wordStart, wordEnd
    )
    for (idx in prevIndices) {
        if (screen.lines[idx].text.isNotEmpty()) {
            repairedLineText(screen, idx, repairedTexts, cachedLookup)
        }
    }
    for (idx in nextIndices) {
        if (screen.lines[idx].text.isNotEmpty()) {
            repairedLineText(screen, idx, repairedTexts, cachedLookup)
        }
    }
}

internal fun scanTapLines(
    line: ScreenLine,
    text: String,
    nextLine: ScreenLine?,
    nextText: String?,
    x: Int,
    y: Int,
    lookup: (String) -> List<DictEntry>,
    maxWords: Int = 24,
    prevLine: ScreenLine? = null,
    prevText: String? = null
): LookupResult {
    val outcome = scanTapLinesWithRanges(
        line = line,
        text = text,
        nextLine = nextLine,
        nextText = nextText,
        x = x,
        y = y,
        lookup = lookup,
        maxWords = maxWords,
        prevLine = prevLine,
        prevText = prevText
    )
    val pText = prevText?.takeIf { prevLine != null && it.isNotBlank() }
    val nText = nextText?.takeIf { nextLine != null && it.isNotBlank() }
    val localLines = ArrayList<ScreenLine>(3)
    val localTexts = HashMap<Int, String>(3)
    if (pText != null && prevLine != null) {
        localTexts[localLines.size] = pText
        localLines.add(prevLine)
    }
    val anchorIndex = localLines.size
    localTexts[anchorIndex] = text
    localLines.add(line)
    if (nText != null && nextLine != null) {
        localTexts[localLines.size] = nText
        localLines.add(nextLine)
    }
    val words = outcome.result.words.mapIndexed { index, word ->
        val (wStart, wEnd) = outcome.lineWordRanges[index]
        val extracted = SentenceExtractor.extract(localLines, anchorIndex, wStart, wEnd, localTexts)
        word.copy(
            context = extracted.text,
            start = extracted.targetStart,
            end = extracted.targetEnd,
            sentenceBoxes = extracted.boxes
        )
    }
    return outcome.result.copy(words = words)
}

internal fun scanTapLinesWithRanges(
    line: ScreenLine,
    text: String,
    nextLine: ScreenLine?,
    nextText: String?,
    x: Int,
    y: Int,
    lookup: (String) -> List<DictEntry>,
    maxWords: Int = 24,
    prevLine: ScreenLine? = null,
    prevText: String? = null
): TapScanOutcome {
    if (text.isBlank() || maxWords <= 0) return TapScanOutcome(LookupResult(text, emptyList()), emptyList())
    val cachedLookup = memoizedLookup(lookup)
    val currBoxes = alignedBoxesFor(line, text)
    val pText = prevText?.takeIf { prevLine != null && it.isNotBlank() }
    val nText = nextText?.takeIf { nextLine != null && it.isNotBlank() }
    if (pText == null && nText == null) {
        val words = WordScanner
            .scan(text, cachedLookup, maxOf(24, text.length))
            .map { it.copy(context = text) }
        val ranked = rankWordsByTapDistance(words, currBoxes, x, y)
            .distinctBy { it.surface }
            .take(maxWords)
        val touched = ranked.firstOrNull()?.takeIf { isUnderFinger(currBoxes, it.start, it.end, x, y) }
        val ranges = ranked.map { it.start to it.end }
        return TapScanOutcome(
            LookupResult(ocrText = text, words = ranked, touchedIndex = touched?.let { 0 }),
            ranges
        )
    }

    val prevBoxes = if (pText != null) alignedBoxesFor(prevLine!!, pText) else emptyList()
    val nextBoxes = if (nText != null) alignedBoxesFor(nextLine!!, nText) else emptyList()
    val currStart = pText?.length ?: 0
    val currEnd = currStart + text.length
    val combinedText = (pText ?: "") + text + (nText ?: "")
    val combinedBoxes = prevBoxes + currBoxes + nextBoxes
    val scanned = WordScanner
        .scan(combinedText, cachedLookup, maxOf(24, combinedText.length))
        .filter { it.start < currEnd && it.end > currStart }
    val crossesPrev = pText != null && scanned.any { it.start < currStart }
    val crossesNext = nText != null && scanned.any { it.end > currEnd }
    val contextOffset = if (crossesPrev) 0 else currStart
    val resultText = (if (crossesPrev) pText else "") + text + (if (crossesNext) nText else "")
    val rankedCombined = rankWordsByTapDistance(scanned, combinedBoxes, x, y)
        .distinctBy { it.surface }
        .take(maxWords)
    val words = rankedCombined.map {
        it.copy(
            start = it.start - contextOffset,
            end = it.end - contextOffset,
            context = resultText
        )
    }
    val ranges = rankedCombined.map { (it.start - currStart) to (it.end - currStart) }

    val top = rankedCombined.firstOrNull()
    val highlightBoxes = if (top != null && (top.start < currStart || top.end > currEnd)) {
        val prevBox = if (top.start < currStart && prevBoxes.isNotEmpty()) {
            val from = top.start.coerceIn(0, prevBoxes.size)
            val to = minOf(top.end, currStart).coerceIn(from, prevBoxes.size)
            if (to > from) unionBoxes(prevBoxes.subList(from, to)) else null
        } else {
            null
        }
        val currFrom = (top.start - currStart).coerceIn(0, currBoxes.size)
        val currTo = (top.end - currStart).coerceIn(currFrom, currBoxes.size)
        val currBox = if (currTo > currFrom) unionBoxes(currBoxes.subList(currFrom, currTo)) else null
        val nextBox = if (top.end > currEnd && nextBoxes.isNotEmpty()) {
            val from = (top.start - currEnd).coerceIn(0, nextBoxes.size)
            val to = (top.end - currEnd).coerceIn(from, nextBoxes.size)
            if (to > from) unionBoxes(nextBoxes.subList(from, to)) else null
        } else {
            null
        }
        listOfNotNull(prevBox, currBox, nextBox)
    } else {
        emptyList()
    }
    val touched = top?.takeIf { isUnderFinger(combinedBoxes, it.start, it.end, x, y) }
    return TapScanOutcome(
        LookupResult(
            ocrText = resultText,
            words = words,
            highlightBoxes = highlightBoxes,
            touchedIndex = touched?.let { 0 }
        ),
        ranges
    )
}

/**
 * True when ([x], [y]) lands on one of the glyph boxes covering [start] until [end], allowing a quarter
 * glyph of slack for a finger that falls in the gap between two characters. A tap that only came
 * nearest to a word — on punctuation, or on text the dictionary does not know — is not on it.
 */
internal fun isUnderFinger(boxes: List<Box>, start: Int, end: Int, x: Int, y: Int): Boolean {
    val from = start.coerceIn(0, boxes.size)
    val to = end.coerceIn(from, boxes.size)
    for (index in from until to) {
        val box = boxes[index]
        val slack = minOf(box.width, box.height).toLong() / 4
        if (pointDistanceSq(box, x, y) <= slack * slack) return true
    }
    return false
}

private fun alignedBoxesFor(line: ScreenLine, text: String): List<Box> {
    if (line.text == text && line.charBoxes.size == text.length) return line.charBoxes
    if (line.isExact) {
        return if (line.charBoxes.size == text.length) line.charBoxes
        else interpolateCharBoxes(text, line.bounds, line.vertical)
    }
    return line.withText(text).charBoxes
}

internal fun unionBoxes(boxes: List<Box>): Box? {
    if (boxes.isEmpty()) return null
    var left = boxes[0].left
    var top = boxes[0].top
    var right = boxes[0].right
    var bottom = boxes[0].bottom
    for (i in 1 until boxes.size) {
        val b = boxes[i]
        if (b.left < left) left = b.left
        if (b.top < top) top = b.top
        if (b.right > right) right = b.right
        if (b.bottom > bottom) bottom = b.bottom
    }
    return Box(left, top, right, bottom)
}

internal fun rankWordsByTapDistance(
    words: List<ScannedWord>,
    boxes: List<Box>,
    x: Int,
    y: Int
): List<ScannedWord> {
    if (words.size < 2) return words
    return words
        .mapIndexed { index, word ->
            val distance = tapDistanceSq(boxes, word.start, word.end, x, y)
            Ranked(distance, 0, index, word)
        }
        .sortedWith(compareBy({ it.distance }, { it.order }))
        .map { it.word }
}

/**
 * Ranks [words] nearest the tapped point first: a word's distance is the smallest squared gap
 * from ([x], [y]) to any glyph box inside its span, so the word under the finger (distance 0)
 * heads the list and a tap just outside the line still orders by the nearest edge — the metric is
 * plain 2D rectangles, so horizontal and tategaki lines both work. Ties keep the list's own order,
 * which is the scan's complex-first ranking. A word's spans address its own line reading
 * ([ScannedWord.context]), while [line]'s boxes address the index's reading, so the spans are
 * mapped onto the geometry with [ScreenLine.withText], aligned once per distinct context. Words
 * with no placeable span sort last. Pure: boxes in, order out — no OCR, no dictionary work.
 *
 * [preferredStart]/[preferredEndExclusive], when not both 0, are a span of [line]'s own text —
 * the crop the model read itself. Words overlapping it tie-break ahead of words outside it, so
 * the tapped phrase keeps its lead even against equally distant words read from the line alone.
 */
internal fun rankWordsByTapDistance(
    words: List<ScannedWord>,
    line: ScreenLine,
    x: Int,
    y: Int,
    preferredStart: Int = 0,
    preferredEndExclusive: Int = 0
): List<ScannedWord> {
    if (words.size < 2) return words
    val hasPreferred = preferredStart < preferredEndExclusive
    val alignedBoxes = HashMap<String, List<Box>>(2)
    return words
        .mapIndexed { index, word ->
            val boxes = alignedBoxes.getOrPut(word.context) {
                line.withText(word.context).charBoxes
            }
            val distance = tapDistanceSq(boxes, word.start, word.end, x, y)
            // The preferred span addresses the line's own text, while a word's span addresses its
            // context; every caller that passes one ranks against words whose context IS the
            // line's text, so the overlap test reads the boxes that span maps to.
            val preferred = hasPreferred && word.context == line.text &&
                word.start < preferredEndExclusive && preferredStart < word.end
            Ranked(distance, if (preferred) 0 else 1, index, word)
        }
        .sortedWith(compareBy({ it.distance }, { it.preferred }, { it.order }))
        .map { it.word }
}

/** One word's ranking keys, kept together for the comparator. */
private data class Ranked(
    val distance: Long,
    val preferred: Int,
    val order: Int,
    val word: ScannedWord
)

/** Smallest squared distance from ([x], [y]) to the boxes covering [start] until [end]; a span with no boxes sorts last. */
private fun tapDistanceSq(boxes: List<Box>, start: Int, end: Int, x: Int, y: Int): Long {
    val from = start.coerceIn(0, boxes.size)
    val to = end.coerceIn(from, boxes.size)
    if (to <= from) return Long.MAX_VALUE
    var best = Long.MAX_VALUE
    for (index in from until to) {
        val distance = pointDistanceSq(boxes[index], x, y)
        if (distance < best) best = distance
    }
    return best
}
