/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

/** Where a [ScreenLine]'s text came from. */
enum class LineSource {
    /** Read off the screenshot by a recogniser: may be wrong, so it is re-read and repaired. */
    OCR,

    /**
     * The exact string an app handed Android's accessibility tree for this text. Nothing read it
     * off pixels, so nothing may re-read, repair or replace it.
     */
    ACCESSIBILITY
}

/**
 * One recognised line of on-screen text.
 *
 * [bounds] are bitmap pixels, [vertical] marks a tategaki line. [charBoxes] holds one box per
 * UTF-16 character of [text] — every index a hit test or a selection hands back addresses [text]
 * itself, so the two can never drift apart: `charBoxes.size == text.length` always holds.
 *
 * A line whose final text turned out to have no Japanese in it is dropped ([withDroppedLine]): it
 * keeps its place in the list, because every line index a gesture hands back addresses that list,
 * but it is left with no text and no boxes, so nothing can reach it.
 *
 * A line with [source] [LineSource.ACCESSIBILITY] is exact: [withText] and [withDroppedLine] leave
 * it untouched, so no later stage can swap its text for a recogniser's guess.
 */
data class ScreenLine(
    val text: String,
    val bounds: Box,
    val vertical: Boolean,
    val charBoxes: List<Box>,
    /** Original detector extent for tap crop margins; outlines and hit tests still use [bounds]. */
    val detectorBounds: Box = bounds,
    /** Whether the text was read off pixels or taken verbatim from the accessibility tree. */
    val source: LineSource = LineSource.OCR,
    val blockId: Int? = null
) {
    /** True for a line whose text is the app's own string and must never be re-read or repaired. */
    val isExact: Boolean get() = source == LineSource.ACCESSIBILITY
}

/**
 * Result of recognising one line: the decoded string plus optional per-character boxes derived
 * directly from the recogniser's CTC alignment (one box per UTF-16 character of [text]).
 */
data class LineReading(
    val text: String,
    val charBoxes: List<Box>? = null
)

/** Everything OCR found on one screen: the lines in reading order, plus the bitmap they came from. */
data class ScreenText(val lines: List<ScreenLine>, val width: Int, val height: Int)

/** Where the full-screen pass stands, as the overlay has to present it. */
sealed interface ScanState {
    data object Scanning : ScanState
    /**
     * [screen] is usable. [refining] while the app's own text (the accessibility pass) is still to
     * be merged in: the index is drawn, but a tap or lasso waits for the exact one.
     */
    data class Ready(val screen: ScreenText, val refining: Boolean = false) : ScanState
    data object Unavailable : ScanState
}

/**
 * Splits [bounds] evenly along its long axis into one box per UTF-16 character of [text].
 *
 * The OCR model reports layout down to the line, and only sometimes down to the symbol, so without
 * this a tap or a lasso could never address anything narrower than a whole line. Cutting the line
 * box up is the cheap approximation to fall back on: each slice is `lineLength / text.length`
 * wide, the last one ends exactly on [bounds]'s edge, and the slices tile the line with no gap and
 * no overhang, which is all [ScreenHits] needs.
 *
 * [vertical] picks the axis: a tategaki line is cut into horizontal slices down its height (all of
 * them as wide as the line), an ordinary line into vertical slices across its width.
 */
/**
 * Visual advance weights for characters inside an ink-tightened line box.
 *
 * Opening brackets (`「『（【...`) carry ~half an em of empty leading bearing on the left, and
 * closing/sentence punctuation (`」』）。、...`) carry ~half an em of empty trailing bearing on the
 * right. When [InkProjection.tighten] trims the box to the ink strokes, those leading/trailing
 * edge glyphs occupy ~0.42 em instead of 1.0 em; unweighted division shifts every following glyph
 * right by half a character.
 */
internal fun trimmedCharWeights(text: String): DoubleArray {
    val weights = DoubleArray(text.length) { i ->
        val ch = text[i]
        val code = ch.code
        when {
            code in 0x0020..0x007E -> 0.55
            else -> 1.0
        }
    }
    if (text.isNotEmpty() && isLeadingHalfInkPunct(text.first())) {
        weights[0] = 0.42
    }
    if (text.length > 1 && isTrailingHalfInkPunct(text.last())) {
        weights[text.lastIndex] = 0.42
    }
    return weights
}

private fun isLeadingHalfInkPunct(ch: Char): Boolean =
    ch in "「『（【〈《〔［｛“‘"

private fun isTrailingHalfInkPunct(ch: Char): Boolean =
    ch in "」』）】〉》〕］｝。、．，”’"

fun interpolateCharBoxes(text: String, bounds: Box, vertical: Boolean): List<Box> {
    if (text.isEmpty()) return emptyList()
    val weights = trimmedCharWeights(text)
    val totalWeight = weights.sum().coerceAtLeast(1e-6)
    var cum = 0.0
    return List(text.length) { index ->
        val startFrac = cum / totalWeight
        cum += weights[index]
        val endFrac = if (index == text.lastIndex) 1.0 else cum / totalWeight
        if (vertical) {
            val s = bounds.top + (bounds.height * startFrac).toInt()
            val e = (bounds.top + (bounds.height * endFrac).toInt()).coerceAtLeast(s + 1)
            Box(bounds.left, s, bounds.right, e.coerceAtMost(bounds.bottom.coerceAtLeast(s + 1)))
        } else {
            val s = bounds.left + (bounds.width * startFrac).toInt()
            val e = (bounds.left + (bounds.width * endFrac).toInt()).coerceAtLeast(s + 1)
            Box(s, bounds.top, e.coerceAtMost(bounds.right.coerceAtLeast(s + 1)), bounds.bottom)
        }
    }
}

/**
 * True when every character of [text] is full-width: kana, kanji, CJK punctuation or the full-width
 * forms block. Such a line is laid out on an even grid, one em per character, which is what lets
 * [interpolateCharBoxes] place its characters better than the model's own symbol boxes do. Any
 * Latin letter, digit or space makes the widths uneven, so it is false for those and for "".
 */
fun isFullWidthText(text: String): Boolean = text.isNotEmpty() && text.all { char ->
    val code = char.code
    code in 0x3000..0x30FF || code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF ||
        code in 0xFF00..0xFFEF
}

/**
 * The line with its text replaced by [text], and its character boxes re-aligned to it.
 *
 * A second reader gives back a different string — usually a different length — so the detector's
 * boxes no longer address it one for one. [CharBoxAlign] keeps the geometry anyway: every character
 * both readings share keeps the box the detector drew for it, the characters only the reader saw are
 * cut out of the gap their neighbours left, and the `…` it spells as dots takes the ellipsis's own
 * box. A tap or a highlight then lands on the glyph that was pointed at. The invariant holds:
 * `charBoxes.size == text.length`. An exact (accessibility) line, or the same text again, comes back
 * unchanged.
 */
fun ScreenLine.withText(text: String): ScreenLine {
    if (isExact || text == this.text) return this
    val boxes = if (isFullWidthText(text) && !isFullWidthText(this.text)) {
        interpolateCharBoxes(text, bounds, vertical)
    } else {
        CharBoxAlign.align(this.text, this.charBoxes, text, bounds, vertical)
    }
    return copy(text = text, charBoxes = boxes)
}

/**
 * Replaces this line's text with [reading], adopting its recogniser-produced per-character boxes
 * directly when present (and updating [bounds] along the reading axis to enclose them so trailing
 * icons or leading cropped punctuation stay geometrically accurate). Falls back to [withText] when
 * [reading] carries no matching per-character geometry.
 */
fun ScreenLine.withReading(reading: LineReading): ScreenLine {
    if (isExact) return this
    val ctcBoxes = reading.charBoxes
    if (ctcBoxes != null && ctcBoxes.size == reading.text.length && reading.text.isNotEmpty()) {
        val updatedBounds = if (vertical) {
            val top = ctcBoxes.minOf { it.top }
            val bottom = ctcBoxes.maxOf { it.bottom }.coerceAtLeast(top + 1)
            Box(bounds.left, top, bounds.right, bottom)
        } else {
            val left = ctcBoxes.minOf { it.left }
            val right = ctcBoxes.maxOf { it.right }.coerceAtLeast(left + 1)
            Box(left, bounds.top, right, bounds.bottom)
        }
        return copy(text = reading.text, bounds = updatedBounds, charBoxes = ctcBoxes)
    }
    return withText(reading.text)
}

/** [screen] with the text of line [index] replaced, or [screen] itself when there is no such line. */
fun ScreenText.withLineText(index: Int, text: String): ScreenText {
    val line = lines.getOrNull(index) ?: return this
    if (line.isExact) return this
    return copy(lines = lines.toMutableList().also { it[index] = line.withText(text) })
}

/** [screen] with line [index] replaced by [reading] (text + optional CTC char boxes). */
fun ScreenText.withLineReading(index: Int, reading: LineReading): ScreenText {
    val line = lines.getOrNull(index) ?: return this
    if (line.isExact) return this
    return copy(lines = lines.toMutableList().also { it[index] = line.withReading(reading) })
}

/**
 * [screen] with line [index] dropped, or [screen] itself when there is no such line.
 *
 * The line is left in place — indices are what a gesture hands back, and they address this list —
 * but with no text and no character boxes, so no tap, lasso or outline can reach it. That is the
 * state a line whose final text has no Japanese in it ends up in.
 */
fun ScreenText.withDroppedLine(index: Int): ScreenText {
    val line = lines.getOrNull(index) ?: return this
    if (line.isExact) return this
    return copy(
        lines = lines.toMutableList().also {
            it[index] = line.copy(text = "", charBoxes = emptyList())
        }
    )
}
