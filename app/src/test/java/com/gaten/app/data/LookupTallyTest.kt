/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LookupTallyTest {
    private val minute = 60_000L
    private val day = 24 * 60 * minute
    private val start = 1_800_000_000_000L

    private fun entry(id: Int, primary: String = "語$id") =
        JSONObject().put("id", id).put("primary", primary)

    /** Round-trips the book through its stored form, the way every write and read does. */
    private fun TallyBook.stored(): TallyBook = TallyBook.fromJson(toJson().toString())

    @Test
    fun aSecondLookupWithinThirtyMinutesCountsOnce() {
        val book = TallyBook.empty()
        book.record(entry(1), "sheet", start)
        book.record(entry(1), "sheet", start + 29 * minute)
        assertEquals(1, book.stored().count(1, start + 29 * minute))
    }

    @Test
    fun aLookupAfterThirtyMinutesCountsAgain() {
        val book = TallyBook.empty()
        book.record(entry(1), "sheet", start)
        book.record(entry(1), "search", start + 30 * minute)
        assertEquals(2, book.stored().count(1, start + 30 * minute))
    }

    @Test
    fun aDedupedLookupStillRefreshesTheSnapshot() {
        val book = TallyBook.empty()
        book.record(entry(1, "古"), "sheet", start)
        book.record(entry(1, "新"), "sheet", start + minute)
        book.record(entry(1, "新"), "sheet", start + 31 * minute)
        val row = book.stored().top(start + 31 * minute, 2, 5).single()
        assertEquals("新", row.entry.getString("primary"))
    }

    @Test
    fun lookupsOlderThanThirtyDaysArePrunedOnWrite() {
        val book = TallyBook.empty()
        book.record(entry(1), "sheet", start)
        book.record(entry(1), "sheet", start + day)
        book.record(entry(2), "sheet", start)
        // A write 30 days after the first lookups drops them, and word 2 with them.
        book.record(entry(3), "sheet", start + 30 * day)
        val stored = book.stored()
        assertEquals(listOf(start + day), stored.lookups(1).map { it.at })
        assertTrue(stored.lookups(2).isEmpty())
        assertEquals(2, stored.size)
    }

    @Test
    fun countAndTopIgnoreLookupsThatLeftTheWindowSinceTheLastWrite() {
        val book = TallyBook.empty()
        book.record(entry(1), "sheet", start)
        book.record(entry(1), "sheet", start + 2 * day)
        assertEquals(1, book.count(1, start + 31 * day))
        assertTrue(book.top(start + 31 * day, 2, 5).isEmpty())
    }

    @Test
    fun topRanksByCountThenByMostRecentLookup() {
        val book = TallyBook.empty()
        var now = start
        fun look(id: Int, times: Int) = repeat(times) {
            now += 31 * minute
            book.record(entry(id), "sheet", now)
        }
        look(1, 2)
        look(2, 3)
        look(3, 2) // same count as 1, looked up later
        val rows = book.stored().top(now, 2, 10)
        assertEquals(listOf(2, 3, 1), rows.map { it.entry.getInt("id") })
        assertEquals(listOf(3, 2, 2), rows.map { it.count })
        assertEquals(now, rows[1].lastAt)
    }

    @Test
    fun minCountTwoLeavesOutWordsLookedUpOnce() {
        val book = TallyBook.empty()
        book.record(entry(1), "sheet", start)
        book.record(entry(2), "sheet", start)
        book.record(entry(2), "sheet", start + 31 * minute)
        assertEquals(listOf(2), book.top(start + 31 * minute, 2, 10).map { it.entry.getInt("id") })
        assertEquals(2, book.top(start + 31 * minute, 1, 10).size)
    }

    @Test
    fun topHonoursTheLimit() {
        val book = TallyBook.empty()
        for (id in 1..4) {
            book.record(entry(id), "sheet", start)
            book.record(entry(id), "sheet", start + 31 * minute)
        }
        assertEquals(2, book.top(start + 31 * minute, 2, 2).size)
    }

    @Test
    fun theFiveHundredWordCapEvictsTheWordLookedUpLongestAgo() {
        val book = TallyBook.empty()
        for (id in 1..LookupTally.MAX_ENTRIES) {
            book.record(entry(id), "sheet", start + id * minute)
        }
        // Word 1 is looked up again, so word 2 is now the stalest.
        book.record(entry(1), "sheet", start + 1000 * minute)
        book.record(entry(9999), "sheet", start + 1001 * minute)
        val stored = book.stored()
        assertEquals(LookupTally.MAX_ENTRIES, stored.size)
        assertTrue(stored.lookups(2).isEmpty())
        assertEquals(2, stored.lookups(1).size)
        assertEquals(1, stored.lookups(9999).size)
    }

    @Test
    fun theSourceOfEachLookupIsKept() {
        val book = TallyBook.empty()
        book.record(entry(1), "sheet", start)
        book.record(entry(1), "search", start + 31 * minute)
        assertEquals(listOf("sheet", "search"), book.stored().lookups(1).map { it.source })
    }

    @Test(expected = IllegalArgumentException::class)
    fun anUnknownSourceIsRefused() {
        TallyBook.empty().record(entry(1), "home", start)
    }

    @Test(expected = IllegalArgumentException::class)
    fun anEntryWithoutAnIdIsRefused() {
        TallyBook.empty().record(JSONObject().put("primary", "語"), "sheet", start)
    }

    @Test
    fun anEmptyStoreReadsAsAnEmptyBook() {
        assertEquals(0, TallyBook.fromJson(null).size)
        assertEquals(0, TallyBook.fromJson("").count(1, start))
    }

    /** Round-trips the hidden set through its stored form. */
    private fun HiddenFrequent.stored(): HiddenFrequent = HiddenFrequent.fromJson(toJson())

    /** Two lookups an hour apart, so the word clears the frequent list's two-lookup floor. */
    private fun TallyBook.twice(id: Int, at: Long) {
        record(entry(id), "sheet", at)
        record(entry(id), "sheet", at + 60 * minute)
    }

    @Test
    fun aHiddenWordIsLeftOutOfTheTopAndTheNextOneFillsItsPlace() {
        val book = TallyBook.empty()
        book.twice(1, start)
        book.twice(1, start + day)
        book.twice(2, start)
        book.twice(3, start)
        val now = start + 2 * day
        assertEquals(listOf(1, 2), book.top(now, 2, 2).map { it.entry.getInt("id") })
        val hidden = HiddenFrequent.empty().apply { hide(1) }
        assertEquals(listOf(2, 3), book.top(now, 2, 2, hidden.ids).map { it.entry.getInt("id") })
    }

    @Test
    fun aHiddenWordIsStillCounted() {
        val book = TallyBook.empty()
        val hidden = HiddenFrequent.empty().apply { hide(1) }
        book.twice(1, start)
        book.record(entry(1), "search", start + 2 * 60 * minute)
        val now = start + 3 * 60 * minute
        assertEquals(3, book.stored().count(1, now))
        assertTrue(book.top(now, 2, 5, hidden.ids).isEmpty())
    }

    @Test
    fun unhidingBringsTheWordBack() {
        val book = TallyBook.empty()
        book.twice(1, start)
        val hidden = HiddenFrequent.empty().apply { hide(1) }
        hidden.unhide(1)
        assertFalse(1 in hidden)
        assertEquals(listOf(1), book.top(start + day, 2, 5, hidden.ids).map { it.entry.getInt("id") })
    }

    @Test
    fun theHiddenSetSurvivesItsStoredForm() {
        val hidden = HiddenFrequent.empty().apply {
            hide(7)
            hide(3)
            hide(7)
        }
        val stored = hidden.stored()
        assertEquals(setOf(3, 7), stored.ids)
        assertTrue(7 in stored)
        assertEquals(setOf(3, 7), stored.stored().ids)
    }

    @Test
    fun aHiddenWordStaysHiddenAfterItsLookupsArePrunedAndItIsLookedUpAgain() {
        val book = TallyBook.empty()
        val hidden = HiddenFrequent.empty().apply { hide(1) }.stored()
        book.twice(1, start)
        // Thirty days later the old lookups are gone, the word comes back to the tally on its own...
        book.twice(1, start + 31 * day)
        // ...and the hidden set, stored apart from the tally, still keeps it off the list.
        assertTrue(book.stored().top(start + 32 * day, 2, 5, hidden.ids).isEmpty())
        assertEquals(2, book.count(1, start + 32 * day))
    }

    @Test
    fun anEmptyHiddenStoreReadsAsNothingHidden() {
        assertTrue(HiddenFrequent.fromJson(null).ids.isEmpty())
        assertTrue(HiddenFrequent.fromJson("").ids.isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun hidingAWordWithoutAnIdIsRefused() {
        HiddenFrequent.empty().hide(0)
    }
}
