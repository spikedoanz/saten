/*
 * Saten — Yomitan-style screen word segmentation & live furigana overlay.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.ui.lookup

import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.saten.app.dict.DictEntry
import com.saten.app.dict.JmdictRepository
import com.saten.app.dict.ScannedWord
import com.saten.app.dict.SentenceFurigana
import com.saten.app.dict.WordScanner
import com.saten.app.ocr.Box
import com.saten.app.ocr.JapaneseText
import com.saten.app.ocr.OcrRepair
import com.saten.app.ocr.ScreenText
import com.saten.app.ocr.SentenceExtractor
import com.saten.app.ocr.withText
import com.saten.app.ui.overlay.ViewMapping
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/** One segmented Japanese word positioned in bitmap pixels. */
internal data class AnnotatedWord(
    val lineIndex: Int,
    val word: ScannedWord,
    val box: Box,
    val vertical: Boolean
)

/** One furigana ruby span positioned over (or beside, for tategaki) its kanji span in bitmap pixels. */
internal data class AnnotatedFurigana(
    val lineIndex: Int,
    val reading: String,
    val box: Box,
    val vertical: Boolean
)

/** All segmented words on a single OCR/accessibility line in reading order. */
internal data class AnnotatedLine(
    val lineIndex: Int,
    val text: String,
    val words: List<AnnotatedWord>
)

/** Whole-screen word segmentation + furigana annotations computed once per frozen capture. */
internal data class ScreenAnnotations(
    val lines: Map<Int, AnnotatedLine>,
    val words: List<AnnotatedWord>,
    val furigana: List<AnnotatedFurigana>,
    val repairedTexts: Map<Int, String>
)

/**
 * Per-line cache reused across incremental updates to avoid O(N^2) re-scanning of unchanged lines
 * as lines stream in from OCR.
 */
internal class LineAnnotationCache {
    data class CachedLine(
        val rawText: String,
        val boxesHash: Int,
        val repairedText: String,
        val aligned: com.saten.app.ocr.ScreenLine,
        val annotated: AnnotatedLine?
    )
    val byIndex = HashMap<Int, CachedLine>()
}

/**
 * Segments every detected Japanese line on [screen] into non-overlapping `[word]` spans via
 * [WordScanner] and annotates kanji spans with furigana via [SentenceFurigana] (Kuromoji + JMdict).
 */
internal fun buildScreenAnnotations(
    screen: ScreenText,
    repo: JmdictRepository,
    lineCache: LineAnnotationCache? = null
): ScreenAnnotations {
    val cache = HashMap<String, List<DictEntry>>()
    val lookup: (String) -> List<DictEntry> = { term -> cache.getOrPut(term) { repo.lookup(term) } }

    val lineMap = LinkedHashMap<Int, AnnotatedLine>()
    val allWords = ArrayList<AnnotatedWord>()
    val allFurigana = ArrayList<AnnotatedFurigana>()
    val repairedTexts = HashMap<Int, String>()
    val alignedLines = ArrayList<Pair<Int, com.saten.app.ocr.ScreenLine>>()

    for ((lineIndex, rawLine) in screen.lines.withIndex()) {
        if (!repo.isOpen) break
        if (rawLine.text.isBlank() || rawLine.charBoxes.isEmpty()) {
            lineCache?.byIndex?.remove(lineIndex)
            continue
        }
        if (!JapaneseText.isJapaneseLine(rawLine.text)) {
            lineCache?.byIndex?.remove(lineIndex)
            continue
        }

        val boxesHash = rawLine.charBoxes.hashCode()
        val hit = lineCache?.byIndex?.get(lineIndex)
        if (hit != null && hit.rawText == rawLine.text && hit.boxesHash == boxesHash) {
            repairedTexts[lineIndex] = hit.repairedText
            alignedLines.add(lineIndex to hit.aligned)
            if (hit.annotated != null) {
                lineMap[lineIndex] = hit.annotated
                allWords.addAll(hit.annotated.words)
            }
            continue
        }

        val text = if (rawLine.isExact) rawLine.text else OcrRepair.repair(rawLine.text, lookup)
        if (!JapaneseText.isJapaneseLine(text)) continue
        repairedTexts[lineIndex] = text

        val aligned = if (rawLine.isExact || text == rawLine.text) rawLine else rawLine.withText(text)
        val charBoxes = aligned.charBoxes
        if (charBoxes.size != text.length) continue
        alignedLines.add(lineIndex to aligned)

        // 1. Segment into non-overlapping [word] blocks in reading order.
        val scanned = WordScanner.scan(text, lookup, maxWords = 64).sortedBy { it.start }
        val lineWords = ArrayList<AnnotatedWord>(scanned.size)
        var cursor = 0
        for (w in scanned) {
            if (w.start < cursor || w.start < 0 || w.end > charBoxes.size || w.start >= w.end) continue
            val box = unionCharBoxes(charBoxes, w.start, w.end) ?: continue
            val annotated = AnnotatedWord(
                lineIndex = lineIndex,
                word = w,
                box = box,
                vertical = aligned.vertical
            )
            lineWords.add(annotated)
            allWords.add(annotated)
            cursor = w.end
        }
        val annotatedLine = if (lineWords.isNotEmpty()) AnnotatedLine(lineIndex, text, lineWords) else null
        if (annotatedLine != null) {
            lineMap[lineIndex] = annotatedLine
        }
        lineCache?.byIndex?.set(
            lineIndex,
            LineAnnotationCache.CachedLine(rawLine.text, boxesHash, text, aligned, annotatedLine)
        )
    }

    // 2. Stitch neighboring lines into whole-sentence paragraphs so Kuromoji IPADIC chooses
    // contextual readings across wrapped lines (e.g. visual novel dialogue boxes).
    data class ParagraphSlice(
        val lineIndex: Int,
        val line: com.saten.app.ocr.ScreenLine,
        val globalStart: Int,
        val globalEnd: Int
    )
    val paragraphs = ArrayList<MutableList<Pair<Int, com.saten.app.ocr.ScreenLine>>>()
    for (entry in alignedLines) {
        val currentLine = entry.second
        val prevGroup = paragraphs.lastOrNull()
        val prevLine = prevGroup?.lastOrNull()?.second
        val sameParagraph = prevLine != null &&
            prevLine.vertical == currentLine.vertical &&
            if (!currentLine.vertical) {
                val lineH = max(prevLine.bounds.height, currentLine.bounds.height).coerceAtLeast(1)
                val gapY = currentLine.bounds.top - prevLine.bounds.bottom
                gapY in -lineH..(lineH * 2)
            } else {
                val lineW = max(prevLine.bounds.width, currentLine.bounds.width).coerceAtLeast(1)
                val gapX = prevLine.bounds.left - currentLine.bounds.right
                gapX in -lineW..(lineW * 2)
            }
        if (sameParagraph && prevGroup != null) {
            prevGroup.add(entry)
        } else {
            paragraphs.add(mutableListOf(entry))
        }
    }

    for (group in paragraphs) {
        if (!repo.isOpen) break
        val sb = StringBuilder()
        val slices = ArrayList<ParagraphSlice>(group.size)
        for ((lineIndex, line) in group) {
            val start = sb.length
            sb.append(line.text)
            slices.add(ParagraphSlice(lineIndex, line, start, sb.length))
        }
        val spans = SentenceFurigana.annotate(sb.toString(), lookup)
        for (span in spans) {
            if (span.reading.isBlank() || span.start >= span.end) continue
            for (slice in slices) {
                val overlapStart = max(span.start, slice.globalStart)
                val overlapEnd = minOf(span.end, slice.globalEnd)
                if (overlapStart >= overlapEnd) continue
                val localStart = overlapStart - slice.globalStart
                val localEnd = overlapEnd - slice.globalStart
                val box = unionCharBoxes(slice.line.charBoxes, localStart, localEnd) ?: continue
                allFurigana.add(
                    AnnotatedFurigana(
                        lineIndex = slice.lineIndex,
                        reading = span.reading,
                        box = box,
                        vertical = slice.line.vertical
                    )
                )
                break
            }
        }
    }

    return ScreenAnnotations(
        lines = lineMap,
        words = allWords,
        furigana = allFurigana,
        repairedTexts = repairedTexts
    )
}

/** Hit-tests a tap in bitmap pixels against the segmented word boxes. */
internal fun hitTestAnnotatedWord(
    annotations: ScreenAnnotations,
    x: Int,
    y: Int,
    tolerancePx: Int
): AnnotatedWord? {
    var bestExact: AnnotatedWord? = null
    var bestExactArea = Int.MAX_VALUE
    var bestNear: AnnotatedWord? = null
    var bestNearDist = Float.MAX_VALUE

    for (item in annotations.words) {
        val b = item.box
        if (x in b.left..b.right && y in b.top..b.bottom) {
            val area = b.width * b.height
            if (area < bestExactArea) {
                bestExact = item
                bestExactArea = area
            }
        } else if (bestExact == null) {
            val dx = when {
                x < b.left -> (b.left - x).toFloat()
                x > b.right -> (x - b.right).toFloat()
                else -> 0f
            }
            val dy = when {
                y < b.top -> (b.top - y).toFloat()
                y > b.bottom -> (y - b.bottom).toFloat()
                else -> 0f
            }
            val dist = hypot(dx, dy)
            if (dist <= tolerancePx && dist < bestNearDist) {
                bestNear = item
                bestNearDist = dist
            }
        }
    }
    return bestExact ?: bestNear
}

/**
 * Builds an instant [LookupResult] for [tapped] with full sentence context for AnkiDroid export
 * and [LookupResult.touchedIndex] pointed directly at the tapped word.
 */
internal fun buildResultForAnnotatedWord(
    screen: ScreenText,
    annotations: ScreenAnnotations,
    tapped: AnnotatedWord
): LookupResult {
    val line = annotations.lines[tapped.lineIndex]
    val extracted = SentenceExtractor.extract(
        screen.lines,
        tapped.lineIndex,
        tapped.word.start,
        tapped.word.end,
        annotations.repairedTexts
    )
    val enriched = tapped.word.copy(
        context = extracted.text.ifEmpty { line?.text ?: tapped.word.surface },
        start = if (extracted.text.isNotEmpty()) extracted.targetStart else tapped.word.start,
        end = if (extracted.text.isNotEmpty()) extracted.targetEnd else tapped.word.end,
        sentenceBoxes = extracted.boxes
    )

    return LookupResult(
        ocrText = line?.text ?: tapped.word.surface,
        words = listOf(enriched),
        highlightBoxes = listOf(tapped.box),
        touchedIndex = 0
    )
}

private fun unionCharBoxes(charBoxes: List<Box>, start: Int, end: Int): Box? {
    if (start < 0 || end > charBoxes.size || start >= end) return null
    var left = Int.MAX_VALUE
    var top = Int.MAX_VALUE
    var right = Int.MIN_VALUE
    var bottom = Int.MIN_VALUE
    for (i in start until end) {
        val b = charBoxes[i]
        if (b.left < left) left = b.left
        if (b.top < top) top = b.top
        if (b.right > right) right = b.right
        if (b.bottom > bottom) bottom = b.bottom
    }
    if (right <= left || bottom <= top) return null
    return Box(left, top, right, bottom)
}

/**
 * Draws strictly square dimmed regions over detected Japanese words (no outline boxes) and
 * translucent, strictly square furigana ruby bands over kanji. Touches pass through to
 * [LassoLayer] underneath.
 */
@Composable
internal fun ScreenAnnotationsLayer(
    annotations: ScreenAnnotations,
    mapping: ViewMapping,
    selectedWord: AnnotatedWord?,
    style: OverlayStyle,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val density = LocalDensity.current

    val selectedBorderStroke = remember(density) { Stroke(width = with(density) { 1.5.dp.toPx() }) }
    val wordGapPx = with(density) { 1.5.dp.toPx() }
    val wordPadY = with(density) { 1.dp.toPx() }

    val pillPadH = with(density) { 3.dp.toPx() }
    val pillPadV = with(density) { 1.dp.toPx() }
    val pillGapPx = with(density) { 2.dp.toPx() }
    val edgeMarginPx = with(density) { 4.dp.toPx() }
    val minFuriPx = with(density) { 10.dp.toPx() }
    val maxFuriPx = with(density) { 16.dp.toPx() }
    val minVertFuriPx = with(density) { 9.dp.toPx() }
    val maxVertFuriPx = with(density) { 14.dp.toPx() }

    val pillFillPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            setStyle(Paint.Style.FILL)
        }
    }
    val furiTextPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
    }
    val pillRect = remember { RectF() }

    Canvas(modifier = modifier.fillMaxSize()) {
        val wordDimColor = Color.Black.copy(alpha = style.wordDimAlpha)
        val selectedFill = primary.copy(alpha = 0.24f)

        // Pass 1: Strictly square dimmed regions over detected Japanese words (no outline boxes).
        for (item in annotations.words) {
            val viewRect = mapping.toView(item.box)
            val isSelected = selectedWord != null &&
                item.lineIndex == selectedWord.lineIndex &&
                item.word.start == selectedWord.word.start &&
                item.word.end == selectedWord.word.end

            // Tiny gap along reading axis so adjacent dimmed words remain cleanly separated.
            val insetX = if (!item.vertical && viewRect.width > wordGapPx * 4f) wordGapPx else 0f
            val insetY = if (item.vertical && viewRect.height > wordGapPx * 4f) wordGapPx else -wordPadY
            val chip = Rect(
                left = viewRect.left + insetX,
                top = viewRect.top + insetY,
                right = viewRect.right - insetX,
                bottom = viewRect.bottom - insetY
            )
            if (chip.width <= 1f || chip.height <= 1f) continue

            if (isSelected) {
                drawRect(
                    color = selectedFill,
                    topLeft = chip.topLeft,
                    size = chip.size
                )
                drawRect(
                    color = primary,
                    topLeft = chip.topLeft,
                    size = chip.size,
                    style = selectedBorderStroke
                )
            } else if (style.wordDimAlpha > 0.001f) {
                drawRect(
                    color = wordDimColor,
                    topLeft = chip.topLeft,
                    size = chip.size
                )
            }
        }

        // Pass 2: Strictly square, translucent furigana ruby labels so overlapped text stays legible.
        if (!style.showFurigana) return@Canvas

        val bgAlphaByte = (style.furiganaBgAlpha * 255f).roundToInt().coerceIn(0, 255)
        val textAlphaByte = (style.furiganaTextAlpha * 255f).roundToInt().coerceIn(0, 255)
        pillFillPaint.color = (bgAlphaByte shl 24) or 0x000A0C10
        furiTextPaint.color = (textAlphaByte shl 24) or 0x00F4F7FF

        val native = drawContext.canvas.nativeCanvas
        val canvasW = size.width
        val canvasH = size.height

        for (furi in annotations.furigana) {
            val viewRect = mapping.toView(furi.box)
            if (!furi.vertical) {
                val textSize = (viewRect.height * 0.44f).coerceIn(minFuriPx, maxFuriPx)
                furiTextPaint.textSize = textSize
                val fm = furiTextPaint.fontMetrics
                val textHeight = fm.descent - fm.ascent
                val textWidth = furiTextPaint.measureText(furi.reading)

                val pillW = textWidth + pillPadH * 2f
                val pillH = textHeight + pillPadV * 2f

                val centerX = viewRect.center.x
                    .coerceIn(edgeMarginPx + pillW / 2f, max(edgeMarginPx + pillW / 2f, canvasW - edgeMarginPx - pillW / 2f))
                val aboveTop = viewRect.top - pillGapPx - pillH
                val pillTop = if (aboveTop >= edgeMarginPx) {
                    aboveTop
                } else {
                    (viewRect.bottom + pillGapPx).coerceAtMost(canvasH - edgeMarginPx - pillH)
                }

                pillRect.set(
                    centerX - pillW / 2f,
                    pillTop,
                    centerX + pillW / 2f,
                    pillTop + pillH
                )
                if (bgAlphaByte > 0) {
                    native.drawRect(pillRect, pillFillPaint)
                }
                native.drawText(
                    furi.reading,
                    centerX,
                    pillRect.top + pillPadV - fm.ascent,
                    furiTextPaint
                )
            } else {
                // Vertical / tategaki furigana: stacked vertically to the right of the kanji span.
                val textSize = (viewRect.width * 0.42f).coerceIn(minVertFuriPx, maxVertFuriPx)
                furiTextPaint.textSize = textSize
                val fm = furiTextPaint.fontMetrics
                val charH = (fm.descent - fm.ascent) * 0.92f
                val chars = furi.reading
                val pillW = textSize + pillPadH * 1.4f
                val pillH = charH * chars.length + pillPadV * 2f

                val rightX = viewRect.right + pillGapPx
                val pillLeft = if (rightX + pillW <= canvasW - edgeMarginPx) {
                    rightX
                } else {
                    (viewRect.left - pillGapPx - pillW).coerceAtLeast(edgeMarginPx)
                }
                val pillTop = (viewRect.center.y - pillH / 2f)
                    .coerceIn(edgeMarginPx, max(edgeMarginPx, canvasH - edgeMarginPx - pillH))

                pillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
                if (bgAlphaByte > 0) {
                    native.drawRect(pillRect, pillFillPaint)
                }

                val cx = pillRect.centerX()
                var y = pillRect.top + pillPadV - fm.ascent
                for (i in chars.indices) {
                    native.drawText(chars, i, i + 1, cx, y, furiTextPaint)
                    y += charH
                }
            }
        }
    }
}
