package com.saten.app.dict

import com.atilika.kuromoji.ipadic.Tokenizer

data class FuriganaSpan(
    val start: Int,
    val end: Int,
    val reading: String
)

object SentenceFurigana {
    private const val MAX_WORDS = 256
    private val tokenizer: Tokenizer by lazy { Tokenizer() }

    /** Warms Kuromoji IPADIC's ~15 MB double-array trie off the main thread at service connect. */
    fun preload() {
        tokenizer.tokenize("確認")
    }

    fun annotate(
        text: String,
        lookup: (String) -> List<DictEntry>
    ): List<FuriganaSpan> {
        if (text.isEmpty()) return emptyList()
        val tokens = tokenizer.tokenize(text)
        val spans = ArrayList<FuriganaSpan>()
        var unknownStart = -1
        var unknownEnd = -1

        for (token in tokens) {
            val reading: String? = token.reading
            if (!reading.isNullOrBlank() && reading != "*") {
                if (unknownStart >= 0) {
                    spans.addAll(
                        annotateWithDictionary(
                            text.substring(unknownStart, unknownEnd),
                            lookup,
                            unknownStart
                        )
                    )
                    unknownStart = -1
                    unknownEnd = -1
                }
                if (hasKanji(token.surface)) {
                    val aligned = alignWord(token.surface, token.surface, reading, token.position)
                    if (aligned.isNotEmpty()) {
                        spans.addAll(aligned)
                    }
                }
            } else if (hasKanji(token.surface)) {
                if (unknownStart < 0) {
                    unknownStart = token.position
                }
                unknownEnd = token.position + token.surface.length
            } else if (unknownStart >= 0) {
                spans.addAll(
                    annotateWithDictionary(
                        text.substring(unknownStart, unknownEnd),
                        lookup,
                        unknownStart
                    )
                )
                unknownStart = -1
                unknownEnd = -1
            }
        }

        if (unknownStart >= 0) {
            spans.addAll(
                annotateWithDictionary(
                    text.substring(unknownStart, unknownEnd),
                    lookup,
                    unknownStart
                )
            )
        }

        return spans
    }

    private fun annotateWithDictionary(
        text: String,
        lookup: (String) -> List<DictEntry>,
        baseOffset: Int
    ): List<FuriganaSpan> {
        val words = WordScanner.scan(text, lookup, maxWords = MAX_WORDS)
            .sortedBy { it.start }
        val spans = ArrayList<FuriganaSpan>()
        var cursor = 0
        for (word in words) {
            if (word.start < cursor) continue
            if (!hasKanji(word.surface)) {
                cursor = word.end
                continue
            }
            val reading = bestReading(word) ?: continue
            val aligned = alignWord(word.surface, word.baseForm, reading, baseOffset + word.start)
            if (aligned.isNotEmpty()) {
                spans.addAll(aligned)
                cursor = word.end
            }
        }
        return spans
    }

    internal fun alignWord(
        surface: String,
        baseForm: String,
        rawReading: String,
        offset: Int
    ): List<FuriganaSpan> {
        val reading = foldKatakanaToHiragana(rawReading.trim())
        if (reading.isEmpty() || !hasKanji(surface)) return emptyList()

        if (baseForm == "来る" && reading == "くる" && surface.startsWith("来")) {
            val stemReading = when {
                surface == "来る" -> "く"
                surface.startsWith("来な") ||
                    surface.startsWith("来ら") ||
                    surface.startsWith("来さ") ||
                    surface.startsWith("来い") ||
                    surface.startsWith("来よ") -> "こ"
                else -> "き"
            }
            return listOf(FuriganaSpan(offset, offset + 1, stemReading))
        }

        val base = if (hasKanji(baseForm)) baseForm else surface
        val baseFolded = foldKatakanaToHiragana(base)

        var bStart = 0
        var bEnd = base.length
        var rStart = 0
        var rEnd = reading.length

        while (bEnd > bStart && rEnd > rStart && !isKanjiChar(base[bEnd - 1]) && baseFolded[bEnd - 1] == reading[rEnd - 1]) {
            bEnd--
            rEnd--
        }
        while (bStart < bEnd && rStart < rEnd && !isKanjiChar(base[bStart]) && baseFolded[bStart] == reading[rStart]) {
            bStart++
            rStart++
        }

        if (bStart >= bEnd || rStart >= rEnd) return emptyList()
        if (surface.length < bEnd) return emptyList()
        if (foldKatakanaToHiragana(surface.substring(0, bEnd)) != baseFolded.substring(0, bEnd)) {
            return emptyList()
        }

        val baseStem = base.substring(bStart, bEnd)
        val readingStem = reading.substring(rStart, rEnd)
        if (!hasKanji(baseStem) || readingStem.isEmpty()) return emptyList()

        return splitMixedStem(baseStem, readingStem, offset + bStart)
    }

    private fun bestReading(word: ScannedWord): String? {
        for (entry in word.entries) {
            if (isAffixOnly(entry)) continue
            val kana = entry.kana.firstOrNull { it.isNotBlank() }
            if (kana != null) return kana
        }
        for (entry in word.entries) {
            val kana = entry.kana.firstOrNull { it.isNotBlank() }
            if (kana != null) return kana
        }
        return null
    }

    private fun isAffixOnly(entry: DictEntry): Boolean {
        if (entry.pos.isEmpty()) return false
        return entry.pos.all { pos ->
            val lower = pos.lowercase()
            lower.contains("suffix") || lower.contains("prefix") || lower.contains("counter")
        }
    }

    private data class StemBlock(val start: Int, val end: Int, val kanji: Boolean)

    private fun splitMixedStem(
        stem: String,
        reading: String,
        baseOffset: Int
    ): List<FuriganaSpan> {
        val blocks = ArrayList<StemBlock>()
        var i = 0
        while (i < stem.length) {
            val kanji = isKanjiChar(stem[i])
            var j = i + 1
            while (j < stem.length && isKanjiChar(stem[j]) == kanji) j++
            blocks.add(StemBlock(i, j, kanji))
            i = j
        }
        if (blocks.size == 1) {
            return listOf(FuriganaSpan(baseOffset, baseOffset + stem.length, reading))
        }

        val matched = matchBlocks(blocks, 0, stem, reading, 0, baseOffset, ArrayList())
        return matched ?: listOf(FuriganaSpan(baseOffset, baseOffset + stem.length, reading))
    }

    private fun matchBlocks(
        blocks: List<StemBlock>,
        blockIndex: Int,
        stem: String,
        reading: String,
        readingIndex: Int,
        baseOffset: Int,
        acc: MutableList<FuriganaSpan>
    ): List<FuriganaSpan>? {
        if (blockIndex == blocks.size) {
            return if (readingIndex == reading.length) acc.toList() else null
        }
        val block = blocks[blockIndex]
        if (!block.kanji) {
            val literal = foldKatakanaToHiragana(stem.substring(block.start, block.end))
            if (!reading.startsWith(literal, readingIndex)) return null
            return matchBlocks(blocks, blockIndex + 1, stem, reading, readingIndex + literal.length, baseOffset, acc)
        }
        if (blockIndex == blocks.lastIndex) {
            if (readingIndex >= reading.length) return null
            acc.add(FuriganaSpan(baseOffset + block.start, baseOffset + block.end, reading.substring(readingIndex)))
            val result = acc.toList()
            acc.removeAt(acc.lastIndex)
            return result
        }
        val next = blocks[blockIndex + 1]
        val nextLiteral = foldKatakanaToHiragana(stem.substring(next.start, next.end))
        var searchFrom = readingIndex + 1
        while (searchFrom < reading.length) {
            val hit = reading.indexOf(nextLiteral, searchFrom)
            if (hit < 0) break
            acc.add(FuriganaSpan(baseOffset + block.start, baseOffset + block.end, reading.substring(readingIndex, hit)))
            val result = matchBlocks(blocks, blockIndex + 1, stem, reading, hit, baseOffset, acc)
            if (result != null) return result
            acc.removeAt(acc.lastIndex)
            searchFrom = hit + 1
        }
        return null
    }

    private fun hasKanji(text: String): Boolean = text.any(::isKanjiChar)

    private fun isKanjiChar(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF ||
            code in 0x3400..0x4DBF ||
            code == 0x3005 ||
            code == 0x3006
    }
}
