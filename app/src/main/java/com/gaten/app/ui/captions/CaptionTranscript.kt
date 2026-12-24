package com.gaten.app.ui.captions

/**
 * The caption box's text as one flowing paragraph: every final line, then the interim text.
 *
 * Segments are joined with a single space only when both sides of the seam are Latin-script (or
 * other non-CJK) characters; Japanese runs straight on, the way it is written. [segments] keeps
 * where each piece landed, so a tap on the joined paragraph maps back to the line it came from —
 * the word lookup scans one line and keeps it as the card's sentence context.
 */
internal data class CaptionTranscript(
    val text: String,
    val segments: List<Segment>,
    /** Where the interim text starts in [text]; equal to `text.length` when there is none. */
    val interimStart: Int
) {
    data class Segment(val text: String, val start: Int) {
        val end: Int get() = start + text.length
    }

    /**
     * The segment holding [offset] (a character index in [text]) and the offset inside it, or null
     * when the transcript is empty. An offset on a joining space belongs to the segment before it.
     */
    fun segmentAt(offset: Int): Pair<String, Int>? {
        if (segments.isEmpty()) return null
        val clamped = offset.coerceIn(0, (text.length - 1).coerceAtLeast(0))
        val segment = segments.lastOrNull { it.start <= clamped } ?: segments.first()
        val local = (clamped - segment.start).coerceIn(0, (segment.text.length - 1).coerceAtLeast(0))
        return segment.text to local
    }
}

internal fun buildCaptionTranscript(finals: List<String>, interim: String): CaptionTranscript {
    val builder = StringBuilder()
    val segments = mutableListOf<CaptionTranscript.Segment>()
    fun append(piece: String) {
        val trimmed = piece.trim()
        if (trimmed.isEmpty()) return
        if (builder.isNotEmpty() && needsSpaceBetween(builder[builder.length - 1], trimmed[0])) {
            builder.append(' ')
        }
        segments += CaptionTranscript.Segment(trimmed, builder.length)
        builder.append(trimmed)
    }
    finals.forEach(::append)
    val finalsEnd = builder.length
    val segmentsBeforeInterim = segments.size
    append(interim)
    val interimStart = if (segments.size > segmentsBeforeInterim) {
        segments.last().start
    } else {
        finalsEnd
    }
    return CaptionTranscript(builder.toString(), segments, interimStart)
}

/** A space goes between two pieces only when neither side of the seam is CJK text or punctuation. */
internal fun needsSpaceBetween(left: Char, right: Char): Boolean =
    !isCjk(left) && !isCjk(right)

private fun isCjk(c: Char): Boolean {
    val code = c.code
    return code in 0x3000..0x30FF || // CJK punctuation, hiragana, katakana
        code in 0x3400..0x4DBF || // CJK extension A
        code in 0x4E00..0x9FFF || // CJK unified ideographs
        code in 0xF900..0xFAFF || // CJK compatibility ideographs
        code in 0xFF00..0xFFEF || // fullwidth and halfwidth forms
        code in 0x31F0..0x31FF || // katakana phonetic extensions
        Character.isSurrogate(c) // supplementary ideographs arrive as surrogate pairs
}
