package com.gaten.app.dict

import org.junit.Assert.assertEquals
import org.junit.Test

class SentenceFuriganaTest {
    private fun entry(kanji: String, kana: String, id: Int = 1, pos: List<String> = emptyList()) =
        DictEntry(
            id = id,
            primary = kanji,
            kanji = listOf(kanji),
            kana = listOf(kana),
            glosses = listOf("gloss"),
            pos = pos,
            common = true
        )

    private fun lookupOf(vararg items: DictEntry): (String) -> List<DictEntry> {
        val byForm = HashMap<String, MutableList<DictEntry>>()
        for (item in items) {
            for (form in item.kanji + item.kana) {
                byForm.getOrPut(form) { ArrayList() }.add(item)
            }
        }
        return { term -> byForm[term] ?: emptyList() }
    }

    @Test
    fun annotatesSentenceWithOkuriganaAndInflections() {
        val lookup = lookupOf(
            entry("少女", "しょうじょ", 1),
            entry("夢", "ゆめ", 2),
            entry("見つける", "みつける", 3, listOf("Ichidan verb")),
            entry("花開く", "はなひらく", 4, listOf("Godan verb with 'ku' ending")),
            entry("珍道中", "ちんどうちゅう", 5)
        )
        val sentence = "少女が夢を見つけて花開かせるまでの珍道中。"
        val spans = SentenceFurigana.annotate(sentence, lookup)
        assertEquals(
            listOf(
                FuriganaSpan(0, 2, "しょうじょ"),
                FuriganaSpan(3, 4, "ゆめ"),
                FuriganaSpan(5, 6, "み"),
                FuriganaSpan(9, 11, "はなひら"),
                FuriganaSpan(17, 18, "ちん"),
                FuriganaSpan(18, 20, "どうちゅう")
            ),
            spans
        )
    }

    @Test
    fun splitsMixedKanjiAndInternalKana() {
        val lookup = lookupOf(
            entry("食べ物", "たべもの", 1),
            entry("お姉さん", "おねえさん", 2)
        )
        val sentence = "お姉さんの食べ物"
        val spans = SentenceFurigana.annotate(sentence, lookup)
        assertEquals(
            listOf(
                FuriganaSpan(1, 2, "ねえ"),
                FuriganaSpan(5, 6, "た"),
                FuriganaSpan(7, 8, "もの")
            ),
            spans
        )
    }

    @Test
    fun handlesIrregularKuru() {
        val lookup = lookupOf(
            entry("来る", "くる", 1, listOf("Kuru verb - special class"))
        )
        assertEquals(listOf(FuriganaSpan(0, 1, "こ")), SentenceFurigana.annotate("来ない", lookup))
        assertEquals(listOf(FuriganaSpan(0, 1, "き")), SentenceFurigana.annotate("来て", lookup))
        assertEquals(listOf(FuriganaSpan(0, 1, "く")), SentenceFurigana.annotate("来る", lookup))
    }

    @Test
    fun foldsKatakanaReadingsToHiragana() {
        val lookup = lookupOf(
            entry("薔薇", "バラ", 1)
        )
        assertEquals(
            listOf(FuriganaSpan(0, 2, "ばら")),
            SentenceFurigana.annotate("薔薇", lookup)
        )
    }

    @Test
    fun annotatesReportedSentenceWithContextualReadings() {
        val sentence = "一番...若干の癖っ毛の人が多い白人圏では髭っていうのは許容されている"
        val spans = SentenceFurigana.annotate(sentence) { emptyList() }
        val bySurface = spans.map { sentence.substring(it.start, it.end) to it.reading }
        assertEquals(
            true,
            bySurface.contains("一番" to "いちばん")
        )
        assertEquals(
            true,
            bySurface.contains("若干" to "じゃっかん")
        )
        assertEquals(
            true,
            bySurface.contains("多" to "おお")
        )
        val hitoIndex = sentence.indexOf("人が多い")
        assertEquals(
            FuriganaSpan(hitoIndex, hitoIndex + 1, "ひと"),
            spans.first { it.start == hitoIndex }
        )
        assertEquals(
            true,
            bySurface.contains("白人" to "はくじん")
        )
        assertEquals(
            true,
            bySurface.contains("圏" to "けん")
        )
        assertEquals(
            true,
            bySurface.contains("許容" to "きょよう")
        )
    }

    @Test
    fun disambiguatesContextualNinHitoJinReadings() {
        val emptyLookup: (String) -> List<DictEntry> = { emptyList() }
        val hitoSpans = SentenceFurigana.annotate("人が多い", emptyLookup)
        assertEquals("ひと", hitoSpans.first { it.start == 0 }.reading)

        val nihonjinSpans = SentenceFurigana.annotate("日本人", emptyLookup)
        assertEquals(
            "にっぽんじん",
            nihonjinSpans.joinToString("") { it.reading }
        )
        assertEquals(
            true,
            nihonjinSpans.any { it.end == 3 && it.reading.endsWith("じん") }
        )

        val sanninSpans = SentenceFurigana.annotate("三人", emptyLookup)
        assertEquals(
            "さんにん",
            sanninSpans.joinToString("") { it.reading }
        )
        assertEquals(
            true,
            sanninSpans.any { it.end == 2 && it.reading.endsWith("にん") }
        )
    }

    @Test
    fun disambiguatesContextualMultiReadingKanji() {
        val emptyLookup: (String) -> List<DictEntry> = { emptyList() }
        assertEquals(
            listOf(FuriganaSpan(0, 2, "きょう")),
            SentenceFurigana.annotate("今日", emptyLookup)
        )
        assertEquals(
            listOf(FuriganaSpan(0, 2, "おとな")),
            SentenceFurigana.annotate("大人", emptyLookup)
        )
        val ikuSpans = SentenceFurigana.annotate("学校へ行く", emptyLookup)
        assertEquals(
            listOf(
                FuriganaSpan(0, 2, "がっこう"),
                FuriganaSpan(3, 4, "い")
            ),
            ikuSpans
        )
        val okonauSpans = SentenceFurigana.annotate("式を行う", emptyLookup)
        assertEquals(
            listOf(
                FuriganaSpan(0, 1, "しき"),
                FuriganaSpan(2, 3, "おこな")
            ),
            okonauSpans
        )
    }

    @Test
    fun fallsBackToDictionaryAndPrefersNonAffixEntries() {
        val lookup = lookupOf(
            entry("靉靆", "さふぃっくす", 1, listOf("noun, used as a suffix")),
            entry("靉靆", "あいたい", 2, listOf("noun")),
            entry("靐龘", "かうんたー", 3, listOf("counter"))
        )
        val sentence = "今日は靉靆と靐龘を見る"
        val spans = SentenceFurigana.annotate(sentence, lookup)
        assertEquals(
            listOf(
                FuriganaSpan(0, 2, "きょう"),
                FuriganaSpan(3, 5, "あいたい"),
                FuriganaSpan(6, 8, "かうんたー"),
                FuriganaSpan(9, 10, "み")
            ),
            spans
        )
    }
}
