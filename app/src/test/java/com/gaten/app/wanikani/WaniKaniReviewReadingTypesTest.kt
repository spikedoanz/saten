/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a review item carries for the "we're looking for the on'yomi" nudge: the type of the reading
 * the review wants, and the readings WaniKani lists but does not accept.
 */
class WaniKaniReviewReadingTypesTest {

    private fun decode(readings: String): WaniKaniReviewItem {
        val body = """
            {"data": [{
              "id": 440, "object": "kanji",
              "data": {
                "characters": "人", "level": 1, "slug": "人",
                "meanings": [{"meaning": "Person", "primary": true, "accepted_answer": true}],
                "readings": [$readings]
              }
            }]}
        """.trimIndent()
        return decodeReviewSubjectCollection(body)!!.single()
    }

    @Test
    fun `the accepted reading's type is kept and the unaccepted readings are listed with theirs`() {
        val item = decode(
            """
            {"reading": "じん", "type": "onyomi", "primary": true, "accepted_answer": true},
            {"reading": "ニン", "type": "onyomi", "primary": false, "accepted_answer": true},
            {"reading": "ひと", "type": "kunyomi", "primary": false, "accepted_answer": false},
            {"reading": "ヒト", "type": "kunyomi", "primary": false, "accepted_answer": false},
            {"reading": "と", "type": "nanori", "primary": false, "accepted_answer": false}
            """
        )
        assertEquals(listOf("じん", "にん"), item.readings)
        assertEquals("onyomi", item.readingType)
        assertEquals(
            listOf(WaniKaniReadingHint("ひと", "kunyomi"), WaniKaniReadingHint("と", "nanori")),
            item.otherReadings
        )
    }

    @Test
    fun `a reading that is also accepted is never a near miss`() {
        val item = decode(
            """
            {"reading": "ひと", "type": "kunyomi", "primary": true, "accepted_answer": true},
            {"reading": "ヒト", "type": "onyomi", "primary": false, "accepted_answer": false}
            """
        )
        assertEquals("kunyomi", item.readingType)
        assertTrue(item.otherReadings.isEmpty())
    }

    @Test
    fun `no readings means no type and nothing to nudge`() {
        val item = decode("")
        assertNull(item.readingType)
        assertTrue(item.otherReadings.isEmpty())
    }
}
