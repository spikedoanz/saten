/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.anki

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AnkiHeldRatingsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class MemoryStorage : HeldRatingStorage {
        var text: String? = null
        var failing = false

        override fun read(): String? = text

        override fun write(text: String) {
            if (failing) throw IOException("disk full")
            this.text = text
        }
    }

    private val now = 1_000_000L
    private val newCard = QueuedCard(type = 0, dueEpochSeconds = 5)
    private val reviewCard = QueuedCard(type = 2, dueEpochSeconds = 5)

    private fun HeldRatings.rate(
        noteId: Long,
        ease: Int = 3,
        deckId: Long = 1,
        schedule: QueuedCard = newCard,
        buttonLabels: List<String> = listOf("1m", "6m", "10m", "4d")
    ) = push(
        deckId = deckId,
        noteId = noteId,
        ord = 0,
        ease = ease,
        timeTakenMs = noteId * 100,
        buttonLabels = buttonLabels,
        mediaFiles = listOf("a.mp3"),
        schedule = schedule
    )

    @Test
    fun aDeletedNotesRatingsAreNeverSentAndStayGoneAfterARestart() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        (1L..3L).forEach { held.rate(it) }

        held.removeNote(2)

        assertEquals(listOf(1L, 3L), held.entries.map { it.noteId })
        assertEquals(listOf(1L, 3L), HeldRatings(storage).entries.map { it.noteId })
        assertEquals(3L, held.popNewest()?.seq)
    }

    @Test
    fun heldRatingsAreSentOldestFirstWithTheirOwnEaseAndTime() {
        val held = HeldRatings(MemoryStorage())
        held.rate(1, ease = 1)
        held.rate(2, ease = 4)
        held.rate(3, ease = 2)
        val sent = mutableListOf<Triple<Long, Int, Long>>()

        flushHeld(held) {
            sent += Triple(it.noteId, it.ease, it.timeTakenMs)
            SendOutcome.SENT
        }

        assertEquals(listOf(Triple(1L, 1, 100L), Triple(2L, 4, 200L), Triple(3L, 2, 300L)), sent)
        assertTrue(held.isEmpty)
        assertEquals(3L, held.flushedThrough)
    }

    @Test
    fun aRefusedSendKeepsThatRatingAndEveryLaterOneForRetry() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        (1L..3L).forEach { held.rate(it) }

        assertThrows(IllegalStateException::class.java) {
            flushHeld(held) {
                check(it.noteId != 2L) { "provider down" }
                SendOutcome.SENT
            }
        }

        assertEquals(listOf(2L, 3L), held.entries.map { it.noteId })
        assertEquals(listOf(2L, 3L), HeldRatings(storage).entries.map { it.noteId })
        assertEquals(1L, held.flushedThrough)

        val retried = mutableListOf<Long>()
        flushHeld(held) { retried += it.noteId; SendOutcome.SENT }
        assertEquals(listOf(2L, 3L), retried)
    }

    @Test
    fun aRatingWhoseCardIsNoLongerQueuedOrFoundIsDroppedAndTheRestAreSent() {
        val held = HeldRatings(MemoryStorage())
        (1L..3L).forEach { held.rate(it) }
        val asked = mutableListOf<Long>()

        flushHeld(held) {
            asked += it.noteId
            when (it.noteId) {
                1L -> SendOutcome.NOT_QUEUED
                2L -> SendOutcome.NOT_FOUND
                else -> SendOutcome.SENT
            }
        }

        assertEquals(listOf(1L, 2L, 3L), asked)
        assertTrue(held.isEmpty)
    }

    @Test
    fun flushingDownToACountSendsOnlyTheOldest() {
        val held = HeldRatings(MemoryStorage())
        (1L..(MAX_HELD + 1L)).forEach { held.rate(it) }
        val sent = mutableListOf<Long>()

        flushHeld(held, keep = MAX_HELD) { sent += it.noteId; SendOutcome.SENT }

        assertEquals(listOf(1L), sent)
        assertEquals(MAX_HELD, held.size)
    }

    /**
     * [nextToRate] over a queue of notes `1..count` read [SCHEDULE_LIMIT] deep, each due now unless
     * [schedules] says otherwise. A send takes its card off the queue; Again puts it back at the end,
     * learning, due [againDelay] seconds on: past the one-minute allowance, as AnkiDroid's fuzz does.
     */
    private inner class Session(val held: HeldRatings, count: Long) {
        val queue = (1L..count).toMutableList()
        val schedules = mutableMapOf<Long, QueuedCard>()
        val sent = mutableListOf<Long>()
        var failing = false
        var againDelay = 61L

        fun next(): Long? = nextToRate(
            held,
            send = { keep ->
                flushHeld(held, keep) {
                    check(!failing) { "provider down" }
                    sent += it.noteId
                    queue.remove(it.noteId)
                    if (it.ease == 1) {
                        queue.add(it.noteId)
                        schedules[it.noteId] = QueuedCard(type = 1, dueEpochSeconds = now + againDelay)
                    } else {
                        val labelSeconds = parseIntervalSeconds(it.buttonLabels.getOrNull(it.ease - 1))
                        if (labelSeconds != null && labelSeconds < 86_400L) {
                            queue.add(it.noteId)
                            schedules[it.noteId] = QueuedCard(type = 1, dueEpochSeconds = now + labelSeconds)
                        }
                    }
                    SendOutcome.SENT
                }
            },
            read = { keys, learnAhead ->
                val rows = queue.take(SCHEDULE_LIMIT).map { CardKey(it, 0) }
                nextUnheld(rows, keys, now, learnAhead) { schedules[it.noteId] ?: newCard }
                    ?.let { rows[it.first].noteId }
            }
        )
    }

    private fun learningIn(seconds: Long, type: Int = 1) = QueuedCard(type, now + seconds)

    @Test
    fun anExhaustedBatchSendsAllButTheNewestAndReadsPastIt() {
        val session = Session(HeldRatings(MemoryStorage()), count = 20)
        repeat(SCHEDULE_LIMIT) { session.held.rate(session.next()!!) }
        assertEquals(emptyList<Long>(), session.sent)

        assertEquals(9L, session.next())

        assertEquals((1L..7L).toList(), session.sent)
        assertEquals(listOf(8L), session.held.entries.map { it.noteId })
    }

    @Test
    fun theEndOfTheDeckKeepsTheNewestRatingHeld() {
        val session = Session(HeldRatings(MemoryStorage()), count = 3)
        repeat(3) {
            session.held.rate(
                session.next()!!,
                schedule = reviewCard,
                buttonLabels = listOf("10m", "2d", "5d", "9d")
            )
        }

        assertNull(session.next())
        assertNull("asking again sends nothing more", session.next())

        assertEquals(listOf(1L, 2L), session.sent)
        assertEquals(listOf(3L), session.held.entries.map { it.noteId })
    }

    @Test
    fun anAgainAtTheEndOfTheDeckIsSentSoItsCardComesBack() {
        val session = Session(HeldRatings(MemoryStorage()), count = 2)
        session.held.rate(session.next()!!, schedule = reviewCard)
        session.held.rate(session.next()!!, ease = 1, schedule = reviewCard)

        assertEquals(2L, session.next())

        assertEquals(listOf(1L, 2L), session.sent)
        assertTrue("nothing is left to undo", session.held.isEmpty)
    }

    @Test
    fun theOnlyCardLeftKeepsComingBackWhileItIsRatedAgain() {
        val session = Session(HeldRatings(MemoryStorage()), count = 1)

        repeat(3) {
            assertEquals(1L, session.next())
            session.held.rate(1, ease = 1, schedule = reviewCard)
        }
        assertEquals(1L, session.next())
        assertEquals(listOf(1L, 1L, 1L), session.sent)
    }

    @Test
    fun lastHeldGoodTenMinutesFlushesAndAllowsLearnAhead() {
        listOf(0, 1, 3).forEach { type ->
            val session = Session(HeldRatings(MemoryStorage()), count = 1)
            session.held.rate(
                session.next()!!,
                ease = 3,
                schedule = QueuedCard(type, 5),
                buttonLabels = listOf("1m", "6m", "10m", "4d")
            )

            assertEquals("type $type", 1L, session.next())
            assertEquals("type $type", listOf(1L), session.sent)
            assertTrue("type $type", session.held.isEmpty)
        }
    }

    @Test
    fun graduatingOrBeyondLearnAheadRatingStaysHeldAtTheEndOfTheDeck() {
        listOf(
            3 to listOf("1m", "6m", "1d", "4d"),
            4 to listOf("1m", "6m", "10m", "4d"),
            3 to listOf("1m", "6m", "25m", "4d"),
            3 to listOf("", "", "", "")
        ).forEach { (ease, labels) ->
            val session = Session(HeldRatings(MemoryStorage()), count = 1)
            session.held.rate(
                session.next()!!,
                ease = ease,
                schedule = QueuedCard(1, 5),
                buttonLabels = labels
            )

            assertNull("ease $ease, labels $labels", session.next())
            assertEquals("ease $ease, labels $labels", emptyList<Long>(), session.sent)
            assertEquals("ease $ease, labels $labels", 1, session.held.size)
        }
    }

    @Test
    fun midSessionGoodTenMinutesStaysHeldWhileAnotherLearnAheadCardExists() {
        val session = Session(HeldRatings(MemoryStorage()), count = 2)
        session.schedules[2L] = learningIn(300)
        session.held.rate(
            session.next()!!,
            ease = 3,
            schedule = newCard,
            buttonLabels = listOf("1m", "6m", "10m", "4d")
        )

        assertEquals(2L, session.next())
        assertEquals(emptyList<Long>(), session.sent)
        assertEquals(1, session.held.size)
    }

    @Test
    fun parseIntervalSecondsHandlesCommonAndLocalizedFormats() {
        assertEquals(30L, parseIntervalSeconds("30s"))
        assertEquals(60L, parseIntervalSeconds("<1m"))
        assertEquals(600L, parseIntervalSeconds("10m"))
        assertEquals(600L, parseIntervalSeconds("\u206810\u2069m"))
        assertEquals(86_400L, parseIntervalSeconds("\u20681\u2069\u202fd"))
        assertEquals(600L, parseIntervalSeconds("< 10 min"))
        assertEquals(90L, parseIntervalSeconds("1.5m"))
        assertEquals(90L, parseIntervalSeconds("1,5m"))
        assertEquals(3600L, parseIntervalSeconds("1h"))
        assertEquals(86_400L, parseIntervalSeconds("1d"))
        assertEquals(345_600L, parseIntervalSeconds("4d"))
        assertEquals(3_110_400L, parseIntervalSeconds("1.2mo"))
        assertEquals(31_536_000L, parseIntervalSeconds("1y"))
        assertEquals(600L, parseIntervalSeconds("10分"))
        assertEquals(86_400L, parseIntervalSeconds("1日"))
        assertNull(parseIntervalSeconds(""))
        assertNull(parseIntervalSeconds(null))
        assertNull(parseIntervalSeconds("soon"))
    }

    @Test
    fun remainingCardsAccountsForHeldRatingsAndReturnsNullWhenUncertain() {
        val counts = DeckCounts(learn = 1, review = 2, new = 2)
        val held = HeldRatings(MemoryStorage())
        assertEquals(5, remainingCards(counts, held.entries, deckId = 1))

        held.rate(1, ease = 1, schedule = reviewCard, buttonLabels = listOf("10m", "2d", "5d", "9d"))
        assertEquals(5, remainingCards(counts, held.entries, deckId = 1))

        held.rate(2, ease = 3, schedule = newCard, buttonLabels = listOf("1m", "6m", "10m", "4d"))
        assertEquals(5, remainingCards(counts, held.entries, deckId = 1))

        held.rate(3, ease = 3, schedule = reviewCard, buttonLabels = listOf("10m", "2d", "5d", "9d"))
        assertEquals(4, remainingCards(counts, held.entries, deckId = 1))

        held.rate(4, ease = 4, schedule = newCard, buttonLabels = listOf("1m", "6m", "10m", "4d"))
        assertEquals(3, remainingCards(counts, held.entries, deckId = 1))

        held.rate(5, ease = 3, schedule = reviewCard, buttonLabels = listOf("", "", "", ""))
        assertEquals(2, remainingCards(counts, held.entries, deckId = 1))

        held.rate(6, ease = 3, schedule = newCard, buttonLabels = listOf("", "", "", ""))
        assertNull(remainingCards(counts, held.entries, deckId = 1))

        held.popNewest()
        assertEquals(2, remainingCards(counts, held.entries, deckId = 1))

        held.rate(7, ease = 3, schedule = newCard, buttonLabels = listOf("1m", "6m", "2h", "4d"))
        assertNull(remainingCards(counts, held.entries, deckId = 1))

        assertNull(remainingCards(null, emptyList(), deckId = 1))
        assertNull(remainingCards(DeckCounts(0, 0, 0), emptyList(), deckId = 1))
        assertNull(remainingCards(DeckCounts(0, 1, 0), held.entries.take(4), deckId = 1))
    }

    @Test
    fun anAgainMidSessionStaysHeldAndUndoable() {
        val session = Session(HeldRatings(MemoryStorage()), count = 3)
        session.held.rate(session.next()!!, ease = 1)

        assertEquals(2L, session.next())
        assertEquals(emptyList<Long>(), session.sent)
        assertEquals(1, session.held.size)
    }

    @Test
    fun aNewestRatingThatCannotBeSentAtTheEndStaysHeld() {
        val session = Session(HeldRatings(MemoryStorage()), count = 1)
        session.held.rate(session.next()!!, ease = 1)
        session.failing = true

        assertThrows(IllegalStateException::class.java) { session.next() }
        assertEquals(1, session.held.size)
    }

    @Test
    fun onlyAgainBringsACardBack() {
        listOf(0, 1, 2, 3, null).forEach { type ->
            (1..4).forEach { ease ->
                val rating = HeldRating(1, 1, 5, 0, ease, 0, List(4) { "" }, emptyList(), QueuedCard(type, 0))

                assertEquals("type $type, ease $ease", ease == 1, bringsCardBackToday(rating))
            }
        }
    }

    @Test
    fun theLastCardRatedAgainIsServedAgainByLearningAhead() {
        val session = Session(HeldRatings(MemoryStorage()), count = 1)
        session.held.rate(session.next()!!, ease = 1)

        assertEquals("due in 61 s, past the allowance", 1L, session.next())

        assertEquals(listOf(1L), session.sent)
        assertTrue(session.held.isEmpty)
    }

    @Test
    fun aLearningCardDuePastTheLearnAheadLimitLeavesTheDeckDone() {
        val session = Session(HeldRatings(MemoryStorage()), count = 1)
        session.againDelay = 25 * 60
        session.held.rate(session.next()!!, ease = 1)

        assertNull(session.next())
        assertEquals(listOf(1L), session.sent)
    }

    @Test
    fun aCardDueNowComesBeforeOneServedEarly() {
        val session = Session(HeldRatings(MemoryStorage()), count = 2)
        session.schedules[1L] = learningIn(300)

        assertEquals(2L, session.next())
    }

    @Test
    fun heldRatingsAreSentBeforeAnyCardIsServedEarly() {
        // Note 9 is learning ahead of a full batch of held cards, note 10 due beyond the batch.
        val session = Session(HeldRatings(MemoryStorage()), count = 10)
        repeat(7) { session.held.rate(session.next()!!, schedule = reviewCard) }
        session.schedules[8L] = learningIn(300)

        assertEquals(9L, session.next())

        assertEquals((1L..6L).toList(), session.sent)
    }

    @Test
    fun theEarliestLearningCardWithinTheLimitIsServedEarly() {
        val queued = listOf(CardKey(1, 0), CardKey(2, 0), CardKey(3, 0), CardKey(4, 0))
        val schedules = mapOf(
            1L to learningIn(900),
            2L to learningIn(120, type = 3),
            3L to learningIn(300),
            4L to learningIn(70)
        )
        // Note 4 is held; of the rest, note 2 is the soonest.
        val next = nextUnheld(queued, setOf(CardKey(4, 0)), now, true) { schedules.getValue(it.noteId) }

        assertEquals(1 to schedules.getValue(2L), next)
    }

    @Test
    fun onlyALearningOrRelearningCardWithinTwentyMinutesIsReachedEarly() {
        listOf(1, 3).forEach { type ->
            assertTrue(withinLearnAhead(type, now + 1200, now))
            assertFalse(withinLearnAhead(type, now + 1201, now))
        }
        listOf(0, 2, null).forEach { type -> assertFalse(withinLearnAhead(type, now, now)) }
        assertFalse(withinLearnAhead(1, null, now))
    }

    @Test
    fun aCardServedEarlyStillAwaitsItsRating() {
        val early = learningIn(600)

        assertTrue(awaitsRating(rating(early), early, now))
    }

    @Test
    fun moreThanEightHeldSendsAllButTheNewestEvenWithACardToShow() {
        val held = HeldRatings(MemoryStorage())
        (1L..(MAX_HELD + 1L)).forEach { held.rate(it) }
        val kept = mutableListOf<Int>()

        val next = nextToRate(
            held,
            send = { keep -> kept += keep; flushHeld(held, keep) { SendOutcome.SENT } }
        ) { _, _ -> 99L }

        assertEquals(99L, next)
        assertEquals(listOf(1), kept)
        assertEquals(listOf(MAX_HELD + 1L), held.entries.map { it.noteId })
    }

    @Test
    fun scheduleSelectionUsesRequestedLimit() {
        assertEquals("limit=8, deckID=?", scheduleSelection(SCHEDULE_LIMIT))
    }

    @Test
    fun undoTakesTheNewestRatingBackOneAtATime() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        held.rate(1)
        held.rate(2)

        assertEquals(2L, held.popNewest()?.noteId)
        assertEquals(listOf(1L), HeldRatings(storage).entries.map { it.noteId })
        assertEquals(1L, held.popNewest()?.noteId)
        assertNull(held.popNewest())
    }

    @Test
    fun aCardIsNeverHeldTwice() {
        val held = HeldRatings(MemoryStorage())
        assertNotNull(held.rate(1))

        assertNull(held.rate(1, ease = 1))
        assertEquals(1, held.size)
    }

    @Test
    fun aRatingThatCannotBeWrittenDownIsNotTaken() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        storage.failing = true

        assertThrows(IOException::class.java) { held.rate(1) }
        assertTrue(held.isEmpty)
    }

    @Test
    fun anUndoThatCannotBeWrittenDownKeepsTheRating() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        held.rate(1)
        storage.failing = true

        assertThrows(IOException::class.java) { held.popNewest() }
        assertEquals(1, held.size)
    }

    @Test
    fun ratingsSurviveTheProcessInTheirOrderWithEverythingNeededToSendThem() {
        val file = File(folder.root, "held.json")
        val first = HeldRatings(FileHeldRatingStorage(file))
        first.rate(1, ease = 1, deckId = 7, schedule = QueuedCard(type = 1, dueEpochSeconds = 999))
        first.rate(2, schedule = QueuedCard(type = null, dueEpochSeconds = null))

        val restored = HeldRatings(FileHeldRatingStorage(file))

        assertEquals(first.entries, restored.entries)
        assertFalse(File(file.path + ".tmp").exists())
    }

    @Test
    fun numbersAreNotReusedAfterARestart() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        held.rate(1)
        flushHeld(held) { SendOutcome.SENT }

        val restored = HeldRatings(storage)

        assertEquals(1L, restored.flushedThrough)
        assertEquals(2L, restored.rate(2)?.seq)
    }

    @Test
    fun aDamagedFileHoldsNothingRatherThanFailing() {
        val storage = MemoryStorage().apply { text = "{not json" }

        assertTrue(HeldRatings(storage).isEmpty)
    }

    @Test
    fun ratingsFromAnotherDeckAreNoticed() {
        val held = HeldRatings(MemoryStorage())
        assertFalse(held.holdsOtherDeck(1))
        held.rate(1, deckId = 1)

        assertFalse(held.holdsOtherDeck(1))
        assertTrue(held.holdsOtherDeck(2))
    }

    @Test
    fun theNextCardIsTheFirstDueOneNotAlreadyHeld() {
        val queued = listOf(CardKey(1, 0), CardKey(2, 0), CardKey(3, 0), CardKey(4, 0))
        val asked = mutableListOf<CardKey>()

        val next = nextUnheld(queued, setOf(CardKey(1, 0)), now, false) {
            asked += it
            if (it.noteId == 2L) QueuedCard(type = 1, dueEpochSeconds = now + 600) else newCard
        }

        assertEquals(2 to newCard, next)
        assertEquals("held cards and cards past the answer are not read", listOf(CardKey(2, 0), CardKey(3, 0)), asked)
    }

    @Test
    fun aSiblingOfAHeldCardIsADifferentCard() {
        val next = nextUnheld(listOf(CardKey(1, 0), CardKey(1, 1)), setOf(CardKey(1, 0)), now, false) { newCard }

        assertEquals(1, next?.first)
    }

    @Test
    fun thereIsNoNextCardWhenEveryDueOneIsHeld() {
        val queued = listOf(CardKey(1, 0), CardKey(2, 0))

        assertNull(nextUnheld(queued, setOf(CardKey(1, 0)), now, false) {
            QueuedCard(type = 1, dueEpochSeconds = now + 600)
        })
        assertNull(nextUnheld(emptyList(), emptySet(), now, false) { newCard })
    }

    private fun rating(schedule: QueuedCard = newCard) =
        HeldRatings(MemoryStorage()).rate(5, schedule = schedule)!!

    @Test
    fun aCardWithMatchingScheduleAwaitsItsRatingWithoutBeingInTopHundred() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        held.rate(5, schedule = newCard)
        val rescheduled = QueuedCard(type = 1, dueEpochSeconds = now + 600)
        var updated = 0

        flushHeld(held) {
            sendHeldRating(
                rating = it,
                nowSeconds = now,
                lookup = {
                    if (updated == 0) CardLookup.Present(newCard) else CardLookup.Present(rescheduled)
                },
                update = {
                    updated += 1
                    1
                }
            )
        }

        assertEquals(1, updated)
        assertTrue(held.isEmpty)
        assertTrue(HeldRatings(storage).isEmpty)
    }

    @Test
    fun aQueuedCardThatIsNotDueDoesNotAwaitItsRating() {
        val later = QueuedCard(type = 1, dueEpochSeconds = now + 1500)

        assertFalse(awaitsRating(rating(later), later, now))
    }

    @Test
    fun aCardRescheduledSinceItWasServedIsNotRatedAgain() {
        val served = QueuedCard(type = 1, dueEpochSeconds = now - 100)
        val moved = QueuedCard(type = 1, dueEpochSeconds = now + 30)

        assertFalse(awaitsRating(rating(served), moved, now))
        assertFalse(awaitsRating(rating(newCard), served, now))
    }

    @Test
    fun aCardWhoseScheduleCannotBeReadAwaitsItsRating() {
        val unreadable = QueuedCard(type = null, dueEpochSeconds = null)

        assertTrue(awaitsRating(rating(unreadable), newCard, now))
        assertTrue(awaitsRating(rating(newCard), unreadable, now))
    }

    @Test
    fun aRatingStaysHeldWhenUpdateReturnsPositiveButScheduleDoesNotChange() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        held.rate(1, schedule = newCard)
        held.rate(2, schedule = reviewCard)

        assertThrows(IllegalStateException::class.java) {
            flushHeld(held) { rating ->
                sendHeldRating(
                    rating = rating,
                    nowSeconds = now,
                    lookup = { CardLookup.Present(rating.schedule) },
                    update = { 1 }
                )
            }
        }

        assertEquals(listOf(1L, 2L), held.entries.map { it.noteId })
        assertEquals(listOf(1L, 2L), HeldRatings(storage).entries.map { it.noteId })
    }

    @Test
    fun aRatingStaysHeldWhenUpdateReturnsZeroAndCardStillMatches() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        held.rate(1, schedule = newCard)
        held.rate(2, schedule = reviewCard)

        assertThrows(IllegalStateException::class.java) {
            flushHeld(held) { rating ->
                sendHeldRating(
                    rating = rating,
                    nowSeconds = now,
                    lookup = { CardLookup.Present(rating.schedule) },
                    update = { 0 }
                )
            }
        }

        assertEquals(listOf(1L, 2L), held.entries.map { it.noteId })
        assertEquals(listOf(1L, 2L), HeldRatings(storage).entries.map { it.noteId })
    }

    @Test
    fun aRatingIsDroppedWhenCardIsMissingOrRescheduledExternally() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        held.rate(1, schedule = newCard)
        held.rate(2, schedule = QueuedCard(type = 1, dueEpochSeconds = now - 100))
        held.rate(3, schedule = reviewCard)
        val outcomes = mutableListOf<SendOutcome>()
        var updateCalls = 0

        flushHeld(held) {
            val outcome = sendHeldRating(
                rating = it,
                nowSeconds = now,
                lookup = { key ->
                    when (key.noteId) {
                        1L -> CardLookup.Missing
                        2L -> CardLookup.Present(QueuedCard(type = 1, dueEpochSeconds = now + 30))
                        else -> if (updateCalls == 0) CardLookup.Present(reviewCard) else CardLookup.Missing
                    }
                },
                update = {
                    updateCalls += 1
                    0
                }
            )
            outcomes += outcome
            outcome
        }

        assertEquals(listOf(SendOutcome.NOT_FOUND, SendOutcome.NOT_QUEUED, SendOutcome.NOT_FOUND), outcomes)
        assertEquals(1, updateCalls)
        assertTrue(held.isEmpty)
        assertTrue(HeldRatings(storage).isEmpty)
    }

    @Test
    fun anUnreadableProviderTreatsPositiveUpdateAsSent() {
        val storage = MemoryStorage()
        val held = HeldRatings(storage)
        val unreadable = QueuedCard(type = null, dueEpochSeconds = null)
        held.rate(1, schedule = newCard)
        held.rate(2, schedule = unreadable)
        val outcomes = mutableListOf<SendOutcome>()

        flushHeld(held) {
            val outcome = sendHeldRating(
                rating = it,
                nowSeconds = now,
                lookup = { CardLookup.Present(unreadable) },
                update = { 1 }
            )
            outcomes += outcome
            outcome
        }

        assertEquals(listOf(SendOutcome.SENT, SendOutcome.SENT), outcomes)
        assertTrue(held.isEmpty)
        assertTrue(HeldRatings(storage).isEmpty)
    }
}
