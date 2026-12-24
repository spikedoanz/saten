/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ui.lookup

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.geometry.Rect
import com.gaten.app.dict.DictEntry
import com.gaten.app.dict.JmdictRepository
import com.gaten.app.dict.ScannedWord
import com.gaten.app.dict.WordScanner
import com.gaten.app.ocr.Box
import com.gaten.app.ocr.JapaneseOcr
import com.gaten.app.ocr.JapaneseText
import com.gaten.app.ocr.OcrLinePolicy
import com.gaten.app.ocr.OcrRepair
import com.gaten.app.ocr.PpOcrModel
import com.gaten.app.ocr.RecognitionMode
import com.gaten.app.ocr.RecognitionPreference
import com.gaten.app.ocr.LineSpan
import com.gaten.app.ocr.ScreenHits
import com.gaten.app.ocr.ScreenLine
import com.gaten.app.ocr.ScreenText
import com.gaten.app.ocr.SentenceExtractor
import com.gaten.app.ocr.withText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import java.util.LinkedHashMap

private const val LOOKUP_TAG = "GatenLookup"

/** Everything the result sheet needs after one selection lookup. */
data class LookupResult(
    val ocrText: String,
    val words: List<ScannedWord>,
    val error: String? = null,
    val highlightBoxes: List<Box> = emptyList(),
    /**
     * The index in [words] of the word the reader's finger actually landed on, or null when the
     * gesture named no single word (a lasso, or a tap between words). Only this word counts as
     * looked up when the sheet opens; the rest of the line waits for the reader to pick a tab.
     */
    val touchedIndex: Int? = null
)

/** The dictionary accessor when the dictionary failed to open: every word list comes back empty. */
private val NO_LOOKUP: (String) -> List<DictEntry> = { emptyList() }

/**
 * Screenshot-scoped cache for raw recognition readings. Calls for the same crop join one read;
 * failed, cancelled, and null reads are removed so a later lookup can retry. Create one instance
 * per screenshot and call [setModelRevision] when the selected engine or an installed model
 * changes, so a result read by one engine is never served after a switch.
 */
internal class ExactCropOcrCache(
    modelRevision: String = "default",
    maxResults: Int = 24
) {
    private data class Key(val left: Int, val top: Int, val right: Int, val bottom: Int, val revision: String)

    private val lock = Any()
    private val maxResults = maxResults.coerceAtLeast(1)
    private val entries = LinkedHashMap<Key, CompletableDeferred<String?>>(0, 0.75f, true)
    private var revision = modelRevision

    /** Invalidates subsequent cache requests; in-flight callers finish their model snapshot. */
    fun setModelRevision(value: String) {
        synchronized(lock) {
            if (revision == value) return
            revision = value
            entries.clear()
        }
    }

    /** Returns a cached reading or runs [read] once for this exact, already-clamped crop. */
    suspend fun read(box: Box, read: suspend () -> String?): String? {
        val key: Key
        val deferred: CompletableDeferred<String?>
        val owner: Boolean
        synchronized(lock) {
            key = Key(box.left, box.top, box.right, box.bottom, revision)
            val existing = entries[key]
            if (existing != null) {
                deferred = existing
                owner = false
            } else {
                deferred = CompletableDeferred()
                entries[key] = deferred
                owner = true
            }
        }
        if (!owner) return deferred.await()

        try {
            val result = read()
            synchronized(lock) {
                if (result == null) {
                    if (entries[key] === deferred) entries.remove(key)
                } else {
                    deferred.complete(result)
                    while (entries.values.count { it.isCompleted } > maxResults) {
                        val completed = entries.entries.firstOrNull { it.value.isCompleted } ?: break
                        entries.remove(completed.key)
                    }
                }
            }
            if (result == null) deferred.complete(null)
            return result
        } catch (e: CancellationException) {
            synchronized(lock) { if (entries[key] === deferred) entries.remove(key) }
            deferred.cancel(e)
            throw e
        } catch (e: Throwable) {
            synchronized(lock) { if (entries[key] === deferred) entries.remove(key) }
            deferred.completeExceptionally(e)
            throw e
        }
    }

    /** Releases screenshot results and cancels joined waiters; the overlay scope owns active reads. */
    fun clear() {
        synchronized(lock) {
            entries.values.forEach { if (!it.isCompleted) it.cancel() }
            entries.clear()
        }
    }
}

/** Reads the drawn selection with the selected recognizer; detector text never supplies results. */
internal suspend fun runLookup(
    context: Context,
    screenshot: Bitmap,
    selection: Rect,
    repo: JmdictRepository?,
    cache: ExactCropOcrCache? = null,
    screen: ScreenText? = null
): LookupResult {
    val box = clampedBox(screenshot, Box(selection.left.toInt(), selection.top.toInt(),
        selection.right.toInt(), selection.bottom.toInt()))
    val lookup: (String) -> List<DictEntry> = if (repo == null) NO_LOOKUP else { term -> repo.lookup(term) }

    // Text the apps handed over is looked up as it is. Only a screen with accessibility lines under
    // the loop takes this branch; every other loop reads its crop exactly as before.
    val exactSpans = screen?.let { ScreenHits.exactSpansInSelection(it, box) }.orEmpty()
    if (screen != null && exactSpans.isNotEmpty()) {
        val exact = withContext(Dispatchers.Default) { exactSelectionResult(screen, exactSpans, lookup) }
        // OCR is still needed when the loop also encloses text nobody exposed (an image, a caption).
        val ocrLines = screen.lines.filter { !it.isExact && it.charBoxes.isNotEmpty() && it.bounds.overlaps(box) }
        if (ocrLines.isEmpty()) return exact
        val crop = withContext(Dispatchers.Default) {
            maskedCrop(screenshot, box, screen.lines.filter { it.isExact && it.bounds.overlaps(box) }.map { it.bounds })
        }
        val reading = readExactCrop(context, crop, box, null)
        val ocr = withContext(Dispatchers.Default) { readingLookupResult(reading, lookup) }
        return if (ocr.error != null) exact else mergeExactAndOcr(exact, ocr)
    }

    val crop = Bitmap.createBitmap(screenshot, box.left, box.top, box.width, box.height)
    val reading = readExactCrop(context, crop, box, cache)
    return withContext(Dispatchers.Default) { readingLookupResult(reading, lookup) }
}

/**
 * The answer for the exact lines a lasso enclosed: each span's text and the words inside it, with
 * the line's own text as every word's context. No repair and no recogniser — the text is the app's.
 * Spans come in index order; the lines' texts are joined with newlines.
 */
internal fun exactSelectionResult(
    screen: ScreenText,
    spans: List<LineSpan>,
    lookup: (String) -> List<DictEntry>,
    maxWords: Int = 24
): LookupResult {
    val cachedLookup = memoizedLookup(lookup)
    val repairedTexts = HashMap<Int, String>()
    val words = ArrayList<ScannedWord>()
    val selected = ArrayList<String>(spans.size)
    for (span in spans) {
        val text = screen.lines[span.lineIndex].text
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
    return LookupResult(ocrText = selected.joinToString("\n"), words = words.distinctBy { it.surface }.take(maxWords))
}

/** The exact answer first, then what OCR read of the rest of the selection, words deduplicated. */
internal fun mergeExactAndOcr(exact: LookupResult, ocr: LookupResult, maxWords: Int = 24): LookupResult =
    LookupResult(
        ocrText = listOf(exact.ocrText, ocr.ocrText).filter { it.isNotEmpty() }.joinToString("\n"),
        words = (exact.words + ocr.words).distinctBy { it.surface }.take(maxWords)
    )

/**
 * [screenshot]'s [box] with each of [exact] painted over in the colour just outside it, so the
 * recogniser reads only the text that has no accessibility string and never re-reads what the app
 * already gave exactly.
 */
private fun maskedCrop(screenshot: Bitmap, box: Box, exact: List<Box>): Bitmap {
    val crop = Bitmap.createBitmap(screenshot, box.left, box.top, box.width, box.height)
        .copy(Bitmap.Config.ARGB_8888, true)
    val canvas = android.graphics.Canvas(crop)
    val paint = android.graphics.Paint()
    for (cover in exact) {
        val left = (cover.left - box.left).coerceIn(0, crop.width)
        val top = (cover.top - box.top).coerceIn(0, crop.height)
        val right = (cover.right - box.left).coerceIn(0, crop.width)
        val bottom = (cover.bottom - box.top).coerceIn(0, crop.height)
        if (right <= left || bottom <= top) continue
        paint.color = crop.getPixel((left - 1).coerceAtLeast(0), (top - 1).coerceAtLeast(0))
        canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), paint)
    }
    return crop
}

/**
 * Rejects a failed recognition instead of silently answering with an empty result: a reading that
 * holds no Japanese is no reading, and the reader gets [error] with no words.
 */
internal fun readingLookupResult(
    reading: String?,
    lookup: (String) -> List<DictEntry>,
    error: String = UNREADABLE_READING
): LookupResult {
    if (acceptedReading(reading) == null) {
        return LookupResult("", emptyList(), error)
    }
    return mergeLookup(reading, null, lookup)
}

/**
 * What a failed read tells the reader: retry.
 *
 * The bundled ML Kit always reads, so every engine failure already ends in an ML Kit reading of the
 * crop and this message appears only when even that held no Japanese. There is no "download a model"
 * advice to give and no install state to probe: a missing downloadable engine is not a failure, it
 * is a fallback.
 */
internal const val UNREADABLE_READING =
    "Text recognition could not read this text. Please select it again."

/** Reads an already-cut bitmap with the same foreground OCR and screenshot cache for both gestures. */
private suspend fun readExactCrop(
    context: Context,
    crop: Bitmap,
    box: Box,
    cache: ExactCropOcrCache?
): String? = withContext(Dispatchers.Default) {
    cache?.setModelRevision(modelRevision(context))
    val started = SystemClock.elapsedRealtime()
    val bounds = Box(0, 0, crop.width, crop.height)
    val read = suspend {
        // The selected downloadable engine first; the bundled ML Kit reading is the fallback, since
        // the rectangle cut here may cover text the screen index never held.
        JapaneseOcr.readLine(context, crop, bounds) ?: JapaneseOcr.readWithMlKit(crop, bounds)
    }
    (if (cache == null) read() else cache.read(box, read)).also {
        Log.d(LOOKUP_TAG, "crop read=${SystemClock.elapsedRealtime() - started}ms")
    }
}

/**
 * Reads the entire tapped line (and, when it wraps directly to a continuation line, that next line)
 * with the selected recognizer, then ranks words nearest the tap.
 */
internal suspend fun runTapLookup(
    context: Context,
    screenshot: Bitmap,
    screen: ScreenText,
    lineIndex: Int,
    x: Int,
    y: Int,
    repo: JmdictRepository?,
    cache: ExactCropOcrCache
): LookupResult = withContext(Dispatchers.Default) {
    val line = screen.lines[lineIndex]
    val lookup: (String) -> List<DictEntry> = if (repo == null) NO_LOOKUP else { term -> repo.lookup(term) }
    val cachedLookup = memoizedLookup(lookup)
    val lineTexts = HashMap<Int, String>()
    val failedReads = HashSet<Int>()

    val anchorLine: ScreenLine
    val tappedText: String
    if (line.isExact) {
        if (line.text.isBlank()) return@withContext LookupResult(line.text, emptyList())
        anchorLine = line
        tappedText = line.text
    } else {
        val reading = readTapLineCrop(context, screenshot, line, cache)
        val accepted = acceptedReading(reading) ?: return@withContext readingLookupResult(reading, cachedLookup)
        val corrected = line.withText(OcrRepair.repair(accepted, cachedLookup))
        anchorLine = corrected
        tappedText = corrected.text
    }
    lineTexts[lineIndex] = tappedText

    suspend fun resolveLineText(idx: Int): String? {
        lineTexts[idx]?.let { return it }
        if (idx in failedReads) return null
        val candidate = screen.lines[idx]
        if (candidate.isExact) {
            val text = candidate.text.takeIf { it.isNotBlank() }
            if (text != null) lineTexts[idx] = text else failedReads.add(idx)
            return text
        }
        val raw = readTapLineCrop(context, screenshot, candidate, cache)
        val accepted = acceptedReading(raw)
        if (accepted == null) {
            failedReads.add(idx)
            return null
        }
        val repaired = OcrRepair.repair(accepted, cachedLookup)
        lineTexts[idx] = repaired
        return repaired
    }

    val prevIndex = previousContinuationLine(screen, lineIndex)
    val nextIndex = nextContinuationLine(screen, lineIndex)
    val prevText = if (prevIndex != null && !startsWithSentenceBoundary(tappedText)) resolveLineText(prevIndex) else null
    val nextText = if (nextIndex != null && !endsWithSentenceBoundary(tappedText)) resolveLineText(nextIndex) else null
    val prevLine = if (prevIndex != null && prevText != null) {
        screen.lines[prevIndex].let { if (it.isExact) it else it.withText(prevText) }
    } else {
        null
    }
    val nextLine = if (nextIndex != null && nextText != null) {
        screen.lines[nextIndex].let { if (it.isExact) it else it.withText(nextText) }
    } else {
        null
    }

    val outcome = scanTapLinesWithRanges(
        line = anchorLine,
        text = tappedText,
        nextLine = nextLine,
        nextText = nextText,
        x = x,
        y = y,
        lookup = cachedLookup,
        prevLine = prevLine,
        prevText = prevText
    )

    val enrichedWords = outcome.result.words.mapIndexed { idx, word ->
        val (wStart, wEnd) = outcome.lineWordRanges[idx]
        val (prevIndices, nextIndices) = SentenceExtractor.neededNeighborIndices(
            screen, lineIndex, tappedText, wStart, wEnd
        )
        for (pIdx in prevIndices.asReversed()) {
            val text = resolveLineText(pIdx) ?: break
            if (containsSentenceBoundary(text)) break
        }
        for (nIdx in nextIndices) {
            val text = resolveLineText(nIdx) ?: break
            if (containsSentenceBoundary(text)) break
        }
        val extracted = SentenceExtractor.extract(screen.lines, lineIndex, wStart, wEnd, lineTexts)
        word.copy(
            context = extracted.text,
            start = extracted.targetStart,
            end = extracted.targetEnd,
            sentenceBoxes = extracted.boxes
        )
    }

    outcome.result.copy(words = enrichedWords)
}

private fun startsWithSentenceBoundary(text: String): Boolean {
    val first = text.trimStart().firstOrNull() ?: return false
    return first == '。' || first == '！' || first == '？' || first == '!' || first == '?'
}

private fun endsWithSentenceBoundary(text: String): Boolean {
    var i = text.length - 1
    while (i >= 0 && (text[i].isWhitespace() || text[i] == '」' || text[i] == '』' || text[i] == '”' || text[i] == '"')) {
        i--
    }
    if (i < 0) return false
    val ch = text[i]
    return ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?'
}

private fun containsSentenceBoundary(text: String): Boolean =
    text.any { it == '。' || it == '！' || it == '？' || it == '!' || it == '?' || it == '\n' || it == '\r' }

private suspend fun readTapLineCrop(
    context: Context,
    screenshot: Bitmap,
    line: ScreenLine,
    cache: ExactCropOcrCache
): String? {
    // Pad before cutting: preprocessing cannot restore pixels outside an already-cut bitmap.
    val bounds = line.detectorBounds
    val pad = maxOf(2, ((if (line.vertical) bounds.width else bounds.height) * 0.1f).toInt())
    val box = clampedBox(
        screenshot,
        Box(bounds.left - pad, bounds.top - pad, bounds.right + pad, bounds.bottom + pad)
    )
    val crop = Bitmap.createBitmap(screenshot, box.left, box.top, box.width, box.height)
    return try {
        readExactCrop(context, crop, box, cache)
    } finally {
        if (crop !== screenshot) crop.recycle()
    }
}

/**
 * The tap answer for an exact (accessibility) line (and optional wrapped continuation line): its
 * text as the app gave it, scanned whole and ranked nearest the tap. Unlike [tapLookupResult]
 * nothing is repaired — there is no reading to repair, the text is the source.
 */
internal fun exactTapLookupResult(
    line: ScreenLine,
    x: Int,
    y: Int,
    lookup: (String) -> List<DictEntry>,
    maxWords: Int = 24,
    nextLine: ScreenLine? = null,
    nextReading: String? = null,
    prevLine: ScreenLine? = null,
    prevReading: String? = null
): LookupResult {
    val text = line.text
    if (text.isBlank() || maxWords <= 0) return LookupResult(text, emptyList())
    val cachedLookup = memoizedLookup(lookup)
    val resolvedPrev = resolveContinuationLine(prevLine, prevReading, cachedLookup)
    val resolvedNext = resolveContinuationLine(nextLine, nextReading, cachedLookup)
    return scanTapLines(
        line = line,
        text = text,
        nextLine = resolvedNext?.first,
        nextText = resolvedNext?.second,
        x = x,
        y = y,
        lookup = cachedLookup,
        maxWords = maxWords,
        prevLine = resolvedPrev?.first,
        prevText = resolvedPrev?.second
    )
}

internal fun tapLookupResult(
    line: ScreenLine,
    reading: String?,
    x: Int,
    y: Int,
    lookup: (String) -> List<DictEntry>,
    maxWords: Int = 24,
    error: String = UNREADABLE_READING,
    nextLine: ScreenLine? = null,
    nextReading: String? = null,
    prevLine: ScreenLine? = null,
    prevReading: String? = null
): LookupResult {
    val text = acceptedReading(reading) ?: return readingLookupResult(reading, lookup, error)
    val cachedLookup = memoizedLookup(lookup)
    val corrected = line.withText(OcrRepair.repair(text, cachedLookup))
    if (maxWords <= 0) return LookupResult(corrected.text, emptyList())
    val resolvedPrev = resolveContinuationLine(prevLine, prevReading, cachedLookup)
    val resolvedNext = resolveContinuationLine(nextLine, nextReading, cachedLookup)
    return scanTapLines(
        line = corrected,
        text = corrected.text,
        nextLine = resolvedNext?.first,
        nextText = resolvedNext?.second,
        x = x,
        y = y,
        lookup = cachedLookup,
        maxWords = maxWords,
        prevLine = resolvedPrev?.first,
        prevText = resolvedPrev?.second
    )
}

private fun resolveContinuationLine(
    neighbor: ScreenLine?,
    reading: String?,
    cachedLookup: (String) -> List<DictEntry>
): Pair<ScreenLine, String>? {
    if (neighbor == null) return null
    if (neighbor.isExact) {
        val text = neighbor.text.takeIf { it.isNotBlank() } ?: return null
        return neighbor to text
    }
    val accepted = acceptedReading(reading) ?: return null
    val corrected = neighbor.withText(OcrRepair.repair(accepted, cachedLookup))
    return corrected to corrected.text
}

internal fun mergePrimary(primary: LookupResult, supplement: LookupResult, maxWords: Int = 24): LookupResult =
    primary.copy(
        ocrText = primary.ocrText.ifEmpty { supplement.ocrText },
        words = (primary.words + supplement.words).distinctBy { it.surface }.take(maxWords)
    )

/**
 * The key that decides whether a cached crop reading is still current: the selected mode and the
 * installed files behind the optional engine. Switching engines, or re-installing a PP model,
 * therefore invalidates the exact-crop cache instead of serving a reading from the previous engine.
 *
 * Pure, so the composition is unit-tested.
 */
internal fun recognitionRevision(
    mode: RecognitionMode,
    ppRevision: String
): String = "${mode.id}|pp:$ppRevision"

private fun modelRevision(context: Context): String = recognitionRevision(
    RecognitionPreference.mode(context),
    PpOcrModel.revision(context)
)

/**
 * The circle's answer, assembled: the crop reading first, the index's own words behind it.
 *
 * The crop is what was circled, so it is [LookupResult.ocrText] whenever it came back a reading at
 * all ([acceptedReading]), whatever the index read instead — a Latin or placeholder answer from the
 * model is noise and leaves the index's text in place. Its text is repaired one character for one
 * ([OcrRepair]), so the words' offsets address the text they were read from, and every crop word
 * carries that text as its context.
 *
 * The index's words only supplement it: appended after the crop's, deduplicated by surface so a
 * word the crop already gave is not listed twice, and capped at [maxWords] together. Each keeps the
 * context and the offsets it was read with. When there is no crop reading, the index's own answer
 * is the whole result, which may be empty.
 *
 * Pure: the dictionary arrives as [lookup], so the priority of the two answers, the acceptance of
 * the reading and the deduplication are unit-tested directly.
 */
fun mergeLookup(
    cropReading: String?,
    index: LookupResult?,
    lookup: (String) -> List<DictEntry>,
    maxWords: Int = 24
): LookupResult {
    val cachedLookup = memoizedLookup(lookup)
    val cropText = acceptedReading(cropReading)?.let { OcrRepair.repair(it, cachedLookup) }
    val cropWords = cropText?.let { text ->
        WordScanner.scan(text, cachedLookup).map { it.copy(context = text) }
    }.orEmpty()

    val words = (cropWords + (index?.words ?: emptyList()))
        .distinctBy { it.surface }
        .take(maxWords)

    return LookupResult(ocrText = cropText ?: index?.ocrText.orEmpty(), words = words)
}

/**
 * The crop reading when it is a reading at all: not blank, not one of the model's placeholders, and
 * Japanese — the recognizer writes Japanese, so a reading without any is noise the sheet must not show
 * and the dictionary must not be handed.
 *
 * Deliberately not [OcrLinePolicy.acceptsEngineText]: the whole selection is one line, so there is
 * no ML Kit reading of it to measure the length against, and a long crop reading is a legitimate
 * one — a circle can hold a whole sentence.
 */
private fun acceptedReading(reading: String?): String? =
    reading?.trim()?.takeIf { !OcrLinePolicy.isUnreadable(it) && JapaneseText.isJapaneseLine(it) }

private fun clampedBox(screenshot: Bitmap, box: Box): Box {
    val left = box.left.coerceIn(0, screenshot.width - 1)
    val top = box.top.coerceIn(0, screenshot.height - 1)
    val right = box.right.coerceIn(left + 1, screenshot.width)
    val bottom = box.bottom.coerceIn(top + 1, screenshot.height)
    return Box(left, top, right, bottom)
}
