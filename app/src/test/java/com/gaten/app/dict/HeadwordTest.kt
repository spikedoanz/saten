/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.dict

import com.gaten.app.ui.lookup.LookupSheetHost
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeadwordTest {

    private fun word(surface: String, baseForm: String, vararg entries: DictEntry) =
        ScannedWord(surface, 0, surface.length, baseForm, entries.toList())

    private fun entry(
        primary: String,
        kanji: List<String> = emptyList(),
        kana: List<String> = emptyList()
    ) = DictEntry(1, primary, kanji, kana, listOf("gloss"), listOf("n"), common = false)

    private fun headword(word: ScannedWord, entry: DictEntry) = headwordFor(word, entry)

    @Test
    fun directKanjiKeepsTheSelectedForm() {
        val entry = entry("事", kanji = listOf("事"), kana = listOf("こと"))
        assertEquals("事", headword(word("事", "事", entry), entry))
    }

    @Test
    fun kanaOnlyEntryKeepsTheSelectedForm() {
        val entry = entry("こと", kana = listOf("こと"))
        assertEquals("こと", headword(word("こと", "こと", entry), entry))
    }

    @Test
    fun katakanaSurfaceOverAHiraganaOnlyEntry() {
        val entry = entry("こーひー", kana = listOf("こーひー"))
        assertEquals("コーヒー", headword(word("コーヒー", "こーひー", entry), entry))
    }

    @Test
    fun katakanaSurfaceKeptWhenTheEntryAlsoHasIt() {
        val entry = entry("コーヒー", kana = listOf("コーヒー", "コーヒ"))
        assertEquals("コーヒー", headword(word("コーヒー", "コーヒー", entry), entry))
    }

    @Test
    fun deinflectedVerbUsesTheEntrysDictionaryForm() {
        val entry = entry("食べる", kanji = listOf("食べる"), kana = listOf("たべる"))
        assertEquals("食べる", headword(word("食べた", "食べる", entry), entry))
    }

    @Test
    fun deinflectedVerbOnAKanaOnlyEntry() {
        val entry = entry("たべる", kana = listOf("たべる"))
        assertEquals("たべる", headword(word("たべた", "たべる", entry), entry))
    }

    @Test
    fun selectedSpellingNotFirstAmongKanjiForms() {
        val entry = entry("奇麗", kanji = listOf("奇麗", "綺麗"), kana = listOf("きれい"))
        assertEquals("綺麗", headword(word("綺麗", "綺麗", entry), entry))
    }

    @Test
    fun selectedSpellingFirstAmongKanjiForms() {
        val entry = entry("綺麗", kanji = listOf("綺麗", "奇麗"), kana = listOf("きれい"))
        assertEquals("綺麗", headword(word("綺麗", "綺麗", entry), entry))
    }

    @Test
    fun emptyWordFallsBackToThePrimaryForm() {
        val entry = entry("食べる", kanji = listOf("食べる"), kana = listOf("たべる"))
        assertEquals("食べる", headword(word("", "", entry), entry))
    }

    @Test
    fun noNoteWhenTheHeadwordIsThePrimaryForm() {
        val entry = entry("事", kanji = listOf("事"), kana = listOf("こと"))
        assertNull(notedForm(word("事", "事", entry), entry))
    }

    @Test
    fun noteNamesThePrimaryFormWhenTheHeadwordDiffers() {
        val alternate = entry("奇麗", kanji = listOf("奇麗", "綺麗"), kana = listOf("きれい"))
        assertEquals("奇麗", notedForm(word("綺麗", "綺麗", alternate), alternate))
    }

    @Test
    fun noteAppearsWhenAKanaSurfaceHeadsAKanjiEntry() {
        val entry = entry("綺麗", kanji = listOf("綺麗"), kana = listOf("きれい"))
        assertEquals("綺麗", notedForm(word("きれい", "きれい", entry), entry))
    }

    @Test
    fun otherMatchKeepsTheSelectedFormWhenItHasIt() {
        val word = word("事", "事")
        val entry = entry("事", kanji = listOf("事"), kana = listOf("こと"))
        assertEquals("事", alternativeHeadwordFor(word, entry))
    }

    @Test
    fun otherMatchFallsBackToItsOwnPrimaryForm() {
        val word = word("事", "事")
        val entry = entry("こと", kana = listOf("こと"))
        assertEquals("こと", alternativeHeadwordFor(word, entry))
    }

    @Test
    fun unmatchedSurfaceFallsBackToEntryPrimary() {
        val entry = entry("食べる", kanji = listOf("食べる"), kana = listOf("たべる"))
        assertEquals("食べる", headword(word("なにか", "なにか", entry), entry))
    }

    @Test
    fun lookupSheetJsonUsesSelectedHeadwordAndKeepsPrimary() {
        val shimaru = DictEntry(
            id = 1436560,
            primary = "閉まる",
            kanji = listOf("閉まる", "締まる", "緊まる"),
            kana = listOf("しまる"),
            glosses = listOf("to be shut", "to be locked"),
            pos = listOf("v5r"),
            common = true
        )
        val direct = word("締まる", "締まる", shimaru)
        val deinflected = word("締まった", "締まる", shimaru)
        val kanaOnly = entry("こと", kana = listOf("こと"))
        val kanaWord = word("こと", "こと", kanaOnly)
        val foldedOnly = entry("こーひー", kana = listOf("こーひー"))
        val foldedWord = word("コーヒー", "こーひー", foldedOnly)

        val json = JSONArray(LookupSheetHost.wordsToJson(listOf(direct, deinflected, kanaWord, foldedWord)))

        val directEntry = json.getJSONObject(0).getJSONArray("entries").getJSONObject(0)
        assertEquals("締まる", directEntry.getString("headword"))
        assertEquals("閉まる", directEntry.getString("primary"))
        assertEquals("締まる", directEntry.getString("form"))

        val deinflectedEntry = json.getJSONObject(1).getJSONArray("entries").getJSONObject(0)
        assertEquals("締まる", deinflectedEntry.getString("headword"))
        assertEquals("閉まる", deinflectedEntry.getString("primary"))
        assertEquals("締まった", deinflectedEntry.getString("form"))

        val kanaEntry = json.getJSONObject(2).getJSONArray("entries").getJSONObject(0)
        assertEquals("こと", kanaEntry.getString("headword"))

        val foldedEntry = json.getJSONObject(3).getJSONArray("entries").getJSONObject(0)
        assertEquals("コーヒー", foldedEntry.getString("headword"))
    }

    @Test
    fun searchHeadwordKeepsMatchedKanjiAndFallsBackToPrimaryForKanaOrRomaji() {
        val shimaru = DictEntry(
            id = 1436560,
            primary = "閉まる",
            kanji = listOf("閉まる", "締まる", "緊まる"),
            kana = listOf("しまる"),
            glosses = listOf("to be shut"),
            pos = listOf("v5r"),
            common = true
        )
        val tokyo = DictEntry(
            id = 1445420,
            primary = "東京",
            kanji = listOf("東京"),
            kana = listOf("とうきょう"),
            glosses = listOf("Tokyo"),
            pos = listOf("n"),
            common = true
        )
        val lookup: (String, Int) -> List<DictEntry> = { term, _ ->
            when (term) {
                "閉まる", "締まる", "緊まる", "しまる" -> listOf(shimaru)
                else -> emptyList()
            }
        }
        val empty: (String, Int) -> List<DictEntry> = { _, _ -> emptyList() }
        val loose: (String, Int) -> List<DictEntry> = { reading, _ ->
            if (reading == "ときょ") listOf(tokyo) else emptyList()
        }

        val kanjiHit = DictionarySearch.search("締まる", lookup, empty, loose).single()
        assertEquals("締まる", searchHeadwordFor(kanjiHit))
        assertEquals("閉まる", kanjiHit.entry.primary)

        val deinflectedKanjiHit = DictionarySearch.search("締まった", lookup, empty, loose).single()
        assertEquals("締まる", searchHeadwordFor(deinflectedKanjiHit))

        val kanaHit = DictionarySearch.search("しまる", lookup, empty, loose).single()
        assertEquals("閉まる", searchHeadwordFor(kanaHit))

        val romajiHit = DictionarySearch.search("shimaru", lookup, empty, loose).single()
        assertEquals("閉まる", searchHeadwordFor(romajiHit))

        val looseRomajiHit = DictionarySearch.search("tokyo", lookup, empty, loose).single()
        assertEquals("東京", searchHeadwordFor(looseRomajiHit))
    }
}
