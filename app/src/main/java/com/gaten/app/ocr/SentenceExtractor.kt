package com.gaten.app.ocr

import kotlin.math.abs

data class ExtractedSentence(
    val text: String,
    val targetStart: Int,
    val targetEnd: Int,
    val boxes: List<Box>
)

object SentenceExtractor {

    private const val MAX_WALK_LINES = 3
    private val TERMINATORS = setOf('。', '！', '？', '!', '?')
    private val CLOSING_QUOTES = setOf('」', '』', '”', '"')

    private data class RowGroup(
        val indices: List<Int>,
        val bounds: Box,
        val vertical: Boolean,
        val thickness: Int,
        val primarySource: LineSource,
        val blockKeys: Set<Pair<LineSource, Int>>
    )

    private data class SegmentSpan(
        val lineIndex: Int,
        val start: Int,
        val end: Int,
        val boxes: List<Box>
    )

    fun extract(
        lines: List<ScreenLine>,
        lineIndex: Int,
        wordStartInLine: Int,
        wordEndInLine: Int,
        lineTexts: Map<Int, String> = emptyMap()
    ): ExtractedSentence {
        if (lineIndex !in lines.indices) return ExtractedSentence("", 0, 0, emptyList())
        val anchorText = textOf(lines, lineTexts, lineIndex)
        if (anchorText.isEmpty()) return ExtractedSentence("", 0, 0, emptyList())

        val segments = collectSegments(lines, lineIndex, wordStartInLine, wordEndInLine, lineTexts)
        if (segments.isEmpty()) return ExtractedSentence("", 0, 0, emptyList())

        val sb = StringBuilder()
        val spans = ArrayList<SegmentSpan>(segments.size)
        var prevText = ""
        for (idx in segments) {
            val text = textOf(lines, lineTexts, idx)
            if (text.isEmpty()) continue
            if (sb.isNotEmpty() && needsJoinSpace(prevText, text)) {
                sb.append(' ')
            }
            val start = sb.length
            sb.append(text)
            val end = sb.length
            spans.add(SegmentSpan(idx, start, end, alignedBoxes(lines[idx], text)))
            prevText = text
        }

        val anchorSpan = spans.firstOrNull { it.lineIndex == lineIndex }
            ?: return ExtractedSentence("", 0, 0, emptyList())

        val stitched = sb.toString()
        val rawTargetStart = (anchorSpan.start + wordStartInLine).coerceIn(0, stitched.length)
        val rawTargetEnd = (anchorSpan.start + wordEndInLine).coerceIn(rawTargetStart, stitched.length)

        var sliceStart = 0
        for (i in rawTargetStart - 1 downTo 0) {
            val ch = stitched[i]
            if (ch in TERMINATORS || ch == '\n' || ch == '\r') {
                sliceStart = i + 1
                if (ch in TERMINATORS) {
                    while (sliceStart < rawTargetStart && stitched[sliceStart] in CLOSING_QUOTES) {
                        sliceStart++
                    }
                }
                break
            }
        }
        while (sliceStart < rawTargetStart && stitched[sliceStart].isWhitespace()) {
            sliceStart++
        }

        var sliceEnd = stitched.length
        for (i in rawTargetEnd until stitched.length) {
            val ch = stitched[i]
            if (ch == '\n' || ch == '\r') {
                sliceEnd = i
                break
            }
            if (ch in TERMINATORS) {
                sliceEnd = i + 1
                while (sliceEnd < stitched.length && stitched[sliceEnd] in TERMINATORS) {
                    sliceEnd++
                }
                while (sliceEnd < stitched.length && stitched[sliceEnd] in CLOSING_QUOTES) {
                    sliceEnd++
                }
                break
            }
        }
        while (sliceEnd > rawTargetEnd && stitched[sliceEnd - 1].isWhitespace()) {
            sliceEnd--
        }

        val sentenceText = stitched.substring(sliceStart, sliceEnd)
        val targetStart = (rawTargetStart - sliceStart).coerceIn(0, sentenceText.length)
        val targetEnd = (rawTargetEnd - sliceStart).coerceIn(targetStart, sentenceText.length)

        val boxes = ArrayList<Box>(spans.size)
        for (span in spans) {
            val overlapStart = maxOf(sliceStart, span.start)
            val overlapEnd = minOf(sliceEnd, span.end)
            if (overlapEnd <= overlapStart) continue
            val localFrom = (overlapStart - span.start).coerceIn(0, span.boxes.size)
            val localTo = (overlapEnd - span.start).coerceIn(localFrom, span.boxes.size)
            if (localTo <= localFrom) continue
            val valid = span.boxes.subList(localFrom, localTo).filter { it.width > 0 && it.height > 0 }
            unionBoxes(valid)?.let { boxes.add(it) }
        }

        return ExtractedSentence(sentenceText, targetStart, targetEnd, boxes)
    }

    fun neededNeighborIndices(
        screen: ScreenText,
        lineIndex: Int,
        lineText: String,
        wordStart: Int,
        wordEnd: Int,
        maxLinesEachWay: Int = MAX_WALK_LINES
    ): Pair<List<Int>, List<Int>> {
        val lines = screen.lines
        if (lineIndex !in lines.indices || lineText.isEmpty() || maxLinesEachWay <= 0) {
            return emptyList<Int>() to emptyList()
        }
        val clampedStart = wordStart.coerceIn(0, lineText.length)
        val clampedEnd = wordEnd.coerceIn(clampedStart, lineText.length)
        val needPrev = wordStart < 0 || !hasBoundaryBefore(lineText, clampedStart)
        val needNext = wordEnd > lineText.length || !hasBoundaryAfter(lineText, clampedEnd)
        if (!needPrev && !needNext) return emptyList<Int>() to emptyList()

        val lineTexts = mapOf(lineIndex to lineText)
        val used = HashSet<Int>()
        val anchorRow = buildRowGroup(lineIndex, lines, lineTexts, used)
        val anchorPosInRow = anchorRow.indices.indexOf(lineIndex)

        val prevIndices = if (needPrev) {
            val out = ArrayList<Int>()
            val walkedRows = ArrayList<RowGroup>()
            var curr = anchorRow
            val blockId = lines[lineIndex].blockId
            val isExactBlock = lines[lineIndex].isExact && blockId != null
            if (isExactBlock) {
                val blockIndices = lines.indices.filter {
                    it != lineIndex && lines[it].isExact && lines[it].blockId == blockId && lines[it].text.isNotEmpty()
                }
                val beforeInBlock = blockIndices.filter { it < lineIndex }
                out.addAll(beforeInBlock)
                used.addAll(beforeInBlock)
                if (anchorPosInRow > 0) {
                    out.addAll(anchorRow.indices.subList(0, anchorPosInRow))
                }
                if (wordStart < 0 && out.isEmpty()) {
                    findContinuationRow(curr, forward = false, lines = lines, lineTexts = lineTexts, used = used, allowCrossA11yBlock = true)
                        ?.let { out.addAll(0, it.indices) }
                }
            } else {
                for (step in 0 until maxLinesEachWay) {
                    val prev = findContinuationRow(
                        curr,
                        forward = false,
                        lines = lines,
                        lineTexts = lineTexts,
                        used = used,
                        allowCrossA11yBlock = step == 0 && wordStart < 0
                    ) ?: break
                    walkedRows.add(prev)
                    curr = prev
                }
                for (r in walkedRows.asReversed()) {
                    out.addAll(r.indices)
                }
                if (anchorPosInRow > 0) {
                    out.addAll(anchorRow.indices.subList(0, anchorPosInRow))
                }
            }
            out
        } else {
            emptyList()
        }

        val nextIndices = if (needNext) {
            val out = ArrayList<Int>()
            var curr = anchorRow
            val blockId = lines[lineIndex].blockId
            val isExactBlock = lines[lineIndex].isExact && blockId != null
            if (isExactBlock) {
                if (anchorPosInRow in 0 until anchorRow.indices.lastIndex) {
                    out.addAll(anchorRow.indices.subList(anchorPosInRow + 1, anchorRow.indices.size))
                }
                val blockIndices = lines.indices.filter {
                    it != lineIndex && lines[it].isExact && lines[it].blockId == blockId && lines[it].text.isNotEmpty()
                }
                val afterInBlock = blockIndices.filter { it > lineIndex && it !in used && it !in out }
                out.addAll(afterInBlock)
                if (wordEnd > lineText.length && out.isEmpty()) {
                    findContinuationRow(curr, forward = true, lines = lines, lineTexts = lineTexts, used = used, allowCrossA11yBlock = true)
                        ?.let { out.addAll(it.indices) }
                }
            } else {
                if (anchorPosInRow in 0 until anchorRow.indices.lastIndex) {
                    out.addAll(anchorRow.indices.subList(anchorPosInRow + 1, anchorRow.indices.size))
                }
                for (step in 0 until maxLinesEachWay) {
                    val next = findContinuationRow(
                        curr,
                        forward = true,
                        lines = lines,
                        lineTexts = lineTexts,
                        used = used,
                        allowCrossA11yBlock = step == 0 && wordEnd > lineText.length
                    ) ?: break
                    out.addAll(next.indices)
                    curr = next
                }
            }
            out
        } else {
            emptyList()
        }

        return prevIndices to nextIndices
    }

    fun highlightHtml(sentence: String, start: Int, end: Int): String {
        if (sentence.isEmpty()) return ""
        if (start !in 0 until end || end > sentence.length) {
            return escapeHtml(sentence)
        }
        return buildString {
            append(escapeHtml(sentence.substring(0, start)))
            append("<b>")
            append(escapeHtml(sentence.substring(start, end)))
            append("</b>")
            append(escapeHtml(sentence.substring(end)))
        }
    }

    fun highlightWordInText(sentence: String, surface: String): String {
        if (surface.isEmpty()) return escapeHtml(sentence)
        val index = sentence.indexOf(surface)
        if (index < 0) return escapeHtml(sentence)
        return highlightHtml(sentence, index, index + surface.length)
    }

    private fun collectSegments(
        lines: List<ScreenLine>,
        lineIndex: Int,
        wordStartInLine: Int,
        wordEndInLine: Int,
        lineTexts: Map<Int, String>
    ): List<Int> {
        val anchorLine = lines[lineIndex]
        val anchorText = textOf(lines, lineTexts, lineIndex)
        val used = HashSet<Int>()

        if (anchorLine.isExact && anchorLine.blockId != null) {
            val rows = ArrayList<RowGroup>()
            val sameBlockIndices = lines.indices.filter {
                lines[it].isExact && lines[it].blockId == anchorLine.blockId && textOf(lines, lineTexts, it).isNotEmpty()
            }
            for (idx in sameBlockIndices) {
                if (idx in used) continue
                rows.add(buildRowGroup(idx, lines, lineTexts, used))
            }
            if (rows.isEmpty()) {
                rows.add(buildRowGroup(lineIndex, lines, lineTexts, used))
            }
            if (wordStartInLine < 0) {
                findContinuationRow(rows.first(), forward = false, lines = lines, lineTexts = lineTexts, used = used, allowCrossA11yBlock = true)
                    ?.let { rows.add(0, it) }
            }
            if (wordEndInLine > anchorText.length) {
                findContinuationRow(rows.last(), forward = true, lines = lines, lineTexts = lineTexts, used = used, allowCrossA11yBlock = true)
                    ?.let { rows.add(it) }
            }
            return rows.flatMap { it.indices }
        }

        val anchorRow = buildRowGroup(lineIndex, lines, lineTexts, used)
        val rows = ArrayDeque<RowGroup>()
        rows.add(anchorRow)

        val anchorLeftPrefix = buildString {
            for (idx in anchorRow.indices) {
                if (idx == lineIndex) {
                    append(anchorText.substring(0, wordStartInLine.coerceIn(0, anchorText.length)))
                    break
                }
                append(textOf(lines, lineTexts, idx))
            }
        }
        val needPrevInitially = wordStartInLine < 0 || !hasSentenceDelimiter(anchorLeftPrefix)
        if (needPrevInitially) {
            var remainingWordPrefix = if (wordStartInLine < 0) -wordStartInLine else 0
            for (step in 0 until MAX_WALK_LINES) {
                val forceForWord = remainingWordPrefix > 0
                val prev = findContinuationRow(
                    rows.first(),
                    forward = false,
                    lines = lines,
                    lineTexts = lineTexts,
                    used = used,
                    allowCrossA11yBlock = forceForWord
                ) ?: break
                rows.addFirst(prev)
                val prevText = prev.indices.joinToString("") { textOf(lines, lineTexts, it) }
                if (forceForWord) {
                    remainingWordPrefix = (remainingWordPrefix - prevText.length).coerceAtLeast(0)
                    if (remainingWordPrefix == 0 && hasSentenceDelimiter(prevText)) break
                } else if (hasSentenceDelimiter(prevText)) {
                    break
                }
            }
        }

        val anchorRightSuffix = buildString {
            var passedAnchor = false
            for (idx in anchorRow.indices) {
                if (idx == lineIndex) {
                    passedAnchor = true
                    append(anchorText.substring(wordEndInLine.coerceIn(0, anchorText.length)))
                } else if (passedAnchor) {
                    append(textOf(lines, lineTexts, idx))
                }
            }
        }
        val needNextInitially = wordEndInLine > anchorText.length || !hasSentenceDelimiter(anchorRightSuffix)
        if (needNextInitially) {
            var remainingWordSuffix = if (wordEndInLine > anchorText.length) wordEndInLine - anchorText.length else 0
            for (step in 0 until MAX_WALK_LINES) {
                val forceForWord = remainingWordSuffix > 0
                val next = findContinuationRow(
                    rows.last(),
                    forward = true,
                    lines = lines,
                    lineTexts = lineTexts,
                    used = used,
                    allowCrossA11yBlock = forceForWord
                ) ?: break
                rows.addLast(next)
                val nextText = next.indices.joinToString("") { textOf(lines, lineTexts, it) }
                if (forceForWord) {
                    remainingWordSuffix = (remainingWordSuffix - nextText.length).coerceAtLeast(0)
                    if (remainingWordSuffix == 0 && hasSentenceDelimiter(nextText)) break
                } else if (hasSentenceDelimiter(nextText)) {
                    break
                }
            }
        }

        return rows.flatMap { it.indices }
    }

    private fun buildRowGroup(
        anchorIndex: Int,
        lines: List<ScreenLine>,
        lineTexts: Map<Int, String>,
        used: MutableSet<Int>
    ): RowGroup {
        val anchor = lines[anchorIndex]
        if (anchor.bounds.width <= 0 || anchor.bounds.height <= 0) {
            used.add(anchorIndex)
            val blockKeys = anchor.blockId?.let { setOf(anchor.source to it) } ?: emptySet()
            return RowGroup(
                indices = listOf(anchorIndex),
                bounds = anchor.bounds,
                vertical = anchor.vertical,
                thickness = lineThickness(anchor).coerceAtLeast(1),
                primarySource = anchor.source,
                blockKeys = blockKeys
            )
        }

        val candidates = lines.indices.filter { i ->
            i == anchorIndex || (i !in used && isSameRowCandidate(anchor, lines[i], textOf(lines, lineTexts, i)))
        }.sortedBy { i ->
            if (anchor.vertical) lines[i].bounds.centreY else lines[i].bounds.centreX
        }

        val anchorPos = candidates.indexOf(anchorIndex)
        val group = ArrayList<Int>()
        if (anchorPos < 0) {
            group.add(anchorIndex)
        } else {
            var leftIdx = anchorPos
            var leftLine = anchor
            for (k in anchorPos - 1 downTo 0) {
                val candIdx = candidates[k]
                val cand = lines[candIdx]
                if (canMergeSameRow(cand, leftLine)) {
                    leftIdx = k
                    leftLine = cand
                } else {
                    break
                }
            }
            var rightIdx = anchorPos
            var rightLine = anchor
            for (k in anchorPos + 1 until candidates.size) {
                val candIdx = candidates[k]
                val cand = lines[candIdx]
                if (canMergeSameRow(rightLine, cand)) {
                    rightIdx = k
                    rightLine = cand
                } else {
                    break
                }
            }
            for (k in leftIdx..rightIdx) {
                group.add(candidates[k])
            }
        }

        used.addAll(group)
        val union = unionBoxes(group.map { lines[it].bounds }) ?: anchor.bounds
        val thickness = group.maxOf { lineThickness(lines[it]) }.coerceAtLeast(1)
        val blockKeys = group.mapNotNull { i -> lines[i].blockId?.let { lines[i].source to it } }.toSet()
        return RowGroup(group, union, anchor.vertical, thickness, anchor.source, blockKeys)
    }

    private fun isSameRowCandidate(anchor: ScreenLine, cand: ScreenLine, candText: String): Boolean {
        if (candText.isEmpty()) return false
        if (cand.vertical != anchor.vertical || cand.source != anchor.source) return false
        if (cand.bounds.width <= 0 || cand.bounds.height <= 0) return false
        val t1 = lineThickness(anchor)
        val t2 = lineThickness(cand)
        if (t1 <= 0 || t2 <= 0 || maxOf(t1, t2) > minOf(t1, t2) * 2) return false
        return if (!anchor.vertical) {
            overlapFraction(anchor.bounds.top, anchor.bounds.bottom, cand.bounds.top, cand.bounds.bottom) >= 0.5
        } else {
            overlapFraction(anchor.bounds.left, anchor.bounds.right, cand.bounds.left, cand.bounds.right) >= 0.5
        }
    }

    private fun canMergeSameRow(first: ScreenLine, second: ScreenLine): Boolean {
        val t1 = lineThickness(first)
        val t2 = lineThickness(second)
        if (t1 <= 0 || t2 <= 0 || maxOf(t1, t2) > minOf(t1, t2) * 2) return false
        val minT = minOf(t1, t2)
        val maxT = maxOf(t1, t2)
        return if (!first.vertical) {
            val yOverlap = overlapFraction(first.bounds.top, first.bounds.bottom, second.bounds.top, second.bounds.bottom) >= 0.5
            if (!yOverlap || second.bounds.centreX <= first.bounds.centreX) return false
            val gap = second.bounds.left - first.bounds.right
            gap >= -minT / 2 && gap <= maxT * 1.5
        } else {
            val xOverlap = overlapFraction(first.bounds.left, first.bounds.right, second.bounds.left, second.bounds.right) >= 0.5
            if (!xOverlap || second.bounds.centreY <= first.bounds.centreY) return false
            val gap = second.bounds.top - first.bounds.bottom
            gap >= -minT / 2 && gap <= maxT * 1.5
        }
    }

    private fun findContinuationRow(
        current: RowGroup,
        forward: Boolean,
        lines: List<ScreenLine>,
        lineTexts: Map<Int, String>,
        used: MutableSet<Int>,
        allowCrossA11yBlock: Boolean
    ): RowGroup? {
        val t1 = current.thickness
        if (t1 <= 0) return null
        var bestIndex: Int? = null
        var bestSameBlock = Int.MAX_VALUE
        var bestPrimary = Int.MAX_VALUE
        var bestSecondary = Int.MAX_VALUE

        for (index in lines.indices) {
            if (index in used) continue
            val cand = lines[index]
            if (textOf(lines, lineTexts, index).isEmpty()) continue
            if (cand.vertical != current.vertical) continue
            if (cand.bounds.width <= 0 || cand.bounds.height <= 0) continue

            val t2 = lineThickness(cand)
            if (t2 <= 0 || maxOf(t1, t2) > minOf(t1, t2) * 2) continue

            val sameBlock = cand.blockId != null &&
                cand.source == current.primarySource &&
                (cand.source to cand.blockId) in current.blockKeys

            if (!allowCrossA11yBlock &&
                cand.isExact && cand.blockId != null &&
                current.primarySource == LineSource.ACCESSIBILITY &&
                current.blockKeys.isNotEmpty() &&
                !sameBlock
            ) {
                continue
            }

            val maxT = maxOf(t1, t2)
            val minT = minOf(t1, t2)

            if (!current.vertical) {
                val xOverlap = cand.bounds.left < current.bounds.right && current.bounds.left < cand.bounds.right
                if (!xOverlap) continue
                val gap: Int
                val primary: Int
                if (forward) {
                    if (cand.bounds.centreY <= current.bounds.centreY || cand.bounds.bottom <= current.bounds.bottom) continue
                    if (cand.bounds.top < current.bounds.bottom - minT / 3) continue
                    gap = cand.bounds.top - current.bounds.bottom
                    primary = cand.bounds.top
                } else {
                    if (cand.bounds.centreY >= current.bounds.centreY || cand.bounds.top >= current.bounds.top) continue
                    if (current.bounds.top < cand.bounds.bottom - minT / 3) continue
                    gap = current.bounds.top - cand.bounds.bottom
                    primary = -cand.bounds.bottom
                }
                if (gap.toDouble() > maxT * 1.15) continue

                val alignTol = maxT * 2.0
                val leftDiff = abs(cand.bounds.left - current.bounds.left)
                val centreDiff = abs(cand.bounds.centreX - current.bounds.centreX)
                val rightDiff = abs(cand.bounds.right - current.bounds.right)
                val aligned = leftDiff <= alignTol || centreDiff <= alignTol || rightDiff <= alignTol
                if (!sameBlock && !aligned) continue

                val blockRank = if (sameBlock) 0 else 1
                val secondary = minOf(leftDiff, centreDiff, rightDiff)
                if (bestIndex == null ||
                    blockRank < bestSameBlock ||
                    (blockRank == bestSameBlock && (primary < bestPrimary || (primary == bestPrimary && secondary < bestSecondary)))
                ) {
                    bestIndex = index
                    bestSameBlock = blockRank
                    bestPrimary = primary
                    bestSecondary = secondary
                }
            } else {
                val yOverlap = cand.bounds.top < current.bounds.bottom && current.bounds.top < cand.bounds.bottom
                if (!yOverlap) continue
                val gap: Int
                val primary: Int
                if (forward) {
                    if (cand.bounds.centreX >= current.bounds.centreX || cand.bounds.left >= current.bounds.left) continue
                    if (cand.bounds.right > current.bounds.left + minT / 3) continue
                    gap = current.bounds.left - cand.bounds.right
                    primary = -cand.bounds.right
                } else {
                    if (cand.bounds.centreX <= current.bounds.centreX || cand.bounds.right <= current.bounds.right) continue
                    if (current.bounds.right > cand.bounds.left + minT / 3) continue
                    gap = cand.bounds.left - current.bounds.right
                    primary = cand.bounds.left
                }
                if (gap.toDouble() > maxT * 1.15) continue

                val alignTol = maxT * 2.0
                val topDiff = abs(cand.bounds.top - current.bounds.top)
                val centreDiff = abs(cand.bounds.centreY - current.bounds.centreY)
                val bottomDiff = abs(cand.bounds.bottom - current.bounds.bottom)
                val aligned = topDiff <= alignTol || centreDiff <= alignTol || bottomDiff <= alignTol
                if (!sameBlock && !aligned) continue

                val blockRank = if (sameBlock) 0 else 1
                val secondary = minOf(topDiff, centreDiff, bottomDiff)
                if (bestIndex == null ||
                    blockRank < bestSameBlock ||
                    (blockRank == bestSameBlock && (primary < bestPrimary || (primary == bestPrimary && secondary < bestSecondary)))
                ) {
                    bestIndex = index
                    bestSameBlock = blockRank
                    bestPrimary = primary
                    bestSecondary = secondary
                }
            }
        }

        return bestIndex?.let { buildRowGroup(it, lines, lineTexts, used) }
    }

    private fun lineThickness(line: ScreenLine): Int =
        if (line.vertical) line.bounds.width else line.bounds.height

    private fun textOf(lines: List<ScreenLine>, lineTexts: Map<Int, String>, index: Int): String =
        lineTexts[index] ?: lines[index].text

    private fun alignedBoxes(line: ScreenLine, text: String): List<Box> {
        if (line.text == text && line.charBoxes.size == text.length) return line.charBoxes
        if (line.isExact) {
            return if (line.charBoxes.size == text.length) line.charBoxes
            else interpolateCharBoxes(text, line.bounds, line.vertical)
        }
        return line.withText(text).charBoxes
    }

    private fun needsJoinSpace(left: String, right: String): Boolean {
        if (left.isEmpty() || right.isEmpty()) return false
        val last = left.last()
        val first = right.first()
        if (last.isWhitespace() || first.isWhitespace()) return false
        if (last.isAsciiWordChar() && first.isAsciiWordChar()) return true
        return last in ",.;:" && left.length >= 2 && left[left.length - 2].isAsciiWordChar() && first.isAsciiWordChar()
    }

    private fun Char.isAsciiWordChar(): Boolean =
        this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9'

    private fun hasBoundaryBefore(text: String, start: Int): Boolean {
        for (i in 0 until start.coerceIn(0, text.length)) {
            val ch = text[i]
            if (ch in TERMINATORS || ch == '\n' || ch == '\r') return true
        }
        return false
    }

    private fun hasBoundaryAfter(text: String, end: Int): Boolean {
        for (i in end.coerceIn(0, text.length) until text.length) {
            val ch = text[i]
            if (ch in TERMINATORS || ch == '\n' || ch == '\r') return true
        }
        return false
    }

    private fun hasSentenceDelimiter(text: String): Boolean =
        text.any { it in TERMINATORS || it == '\n' || it == '\r' }

    private fun overlapFraction(aLow: Int, aHigh: Int, bLow: Int, bHigh: Int): Double {
        val shorter = minOf(aHigh - aLow, bHigh - bLow)
        if (shorter <= 0) return 0.0
        val overlap = minOf(aHigh, bHigh) - maxOf(aLow, bLow)
        return if (overlap <= 0) 0.0 else overlap.toDouble() / shorter
    }

    private fun unionBoxes(boxes: List<Box>): Box? {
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

    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
