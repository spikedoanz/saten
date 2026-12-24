/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.anki

import org.json.JSONArray
import org.json.JSONException

/** Anki's own button numbering: ease 1..4, in the order AnkiDroid lays its answer buttons out. */
internal const val MAX_EASE = 4

/** The deck counts AnkiDroid reports, in the order it reports them. */
internal data class DeckCounts(val learn: Int, val review: Int, val new: Int)

/**
 * The answer buttons to offer for a queued card: [labels] as AnkiDroid sent them, padded (or
 * trimmed) to [count] so index `i` always means ease `i + 1`. Empty when AnkiDroid reported none.
 *
 * AnkiDroid's own count is authoritative and is not always four: a current build hardcodes four, but
 * older ones derive it from the card's state and can send two or three.
 */
internal fun answerButtons(count: Int, labels: List<String>): List<String> =
    List(count.coerceIn(0, MAX_EASE)) { index -> labels.getOrElse(index) { "" } }

/**
 * The ease to send AnkiDroid, or null when [ease] is not one of [buttonCount]'s buttons.
 *
 * Out-of-range matters: AnkiDroid resolves the ease through `Ease.fromValue`, which throws for
 * anything outside 1..4 rather than ignoring it.
 */
internal fun clampEase(ease: Int, buttonCount: Int): Int? =
    ease.takeIf { buttonCount in 1..MAX_EASE && it in 1..buttonCount }

/** Answer time in ms. AnkiDroid reads a negative value as "start the timer now". */
internal fun normaliseTimeTaken(ms: Long): Long = ms.coerceAtLeast(0)

/**
 * The `deck_count` column — a JSON array AnkiDroid orders as `[learn, review, new]` — as a
 * [DeckCounts]. Missing or malformed counts fail the deck-list read instead of looking like zero.
 */
internal fun deckCountsFrom(raw: String?): DeckCounts {
    require(!raw.isNullOrBlank()) { "Missing deck_count" }
    val array = try {
        JSONArray(raw)
    } catch (e: JSONException) {
        throw IllegalArgumentException("Malformed deck_count", e)
    }
    require(array.length() == 3) { "deck_count must contain exactly three counts" }

    fun countAt(index: Int): Int {
        val value = array.get(index)
        val number = when (value) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }
        return number?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
            ?: throw IllegalArgumentException("Invalid deck_count value at index $index")
    }

    return DeckCounts(learn = countAt(0), review = countAt(1), new = countAt(2))
}

/** Whether the `deck_dyn` column marks the deck as a filtered deck. AnkiDroid writes a boolean. */
internal fun filteredFrom(raw: String?): Boolean = when (raw?.trim()?.lowercase()) {
    null, "", "0", "false" -> false
    else -> true
}

/** A note's raw field values. AnkiDroid joins them with [ANKI_FIELD_SEPARATOR]. */
internal fun splitNoteFields(raw: String?): List<String> =
    if (raw.isNullOrEmpty()) emptyList() else raw.split(ANKI_FIELD_SEPARATOR)

/** Whether either template asks AnkiDroid for a typed answer (`{{type:Field}}`). */
internal fun hasTypedAnswer(questionFormat: String?, answerFormat: String?): Boolean =
    questionFormat.orEmpty().contains(TYPED_ANSWER_MARKER) ||
        answerFormat.orEmpty().contains(TYPED_ANSWER_MARKER)

/**
 * The field only the note type Gaten wrote before the sentence line was dropped has. Its presence is
 * what marks a note type as one of those, so every other note type is left alone without asking
 * AnkiDroid anything.
 */
internal const val LEGACY_SENTENCE_FIELD = "Sentence"

/**
 * The back template Gaten wrote before the sentence line was dropped, exactly as it wrote it.
 *
 * Only a template still byte-for-byte this is migrated: anything else is either the current template
 * or one the user edited, and neither may be touched.
 */
internal const val LEGACY_SENTENCE_BACK =
    "{{FrontSide}}<hr id=answer>{{Reading}}<br>{{Meaning}}<br><small>{{Sentence}}</small>"

/** Whether [fieldNames] belong to the note type Gaten wrote before the sentence line was dropped. */
internal fun isLegacyNoteType(fieldNames: List<String>): Boolean =
    LEGACY_SENTENCE_FIELD in fieldNames && "SentenceFront" !in fieldNames

/**
 * Whether [answerFormat] is still, exactly, the back template Gaten wrote before the sentence line
 * was dropped. A template the user has edited differs by at least a character, so it is not this.
 */
internal fun isLegacySentenceBack(answerFormat: String?): Boolean =
    answerFormat == LEGACY_SENTENCE_BACK

/**
 * The two things the due check needs from a queued card: its type code and, for a learning card, the
 * second it becomes due. Either is null when AnkiDroid could not say.
 */
internal data class QueuedCard(val type: Int?, val dueEpochSeconds: Long?)

/**
 * Whether AnkiDroid would show this card now.
 *
 * AnkiDroid's queue lists an intraday learning card ahead of its due time, so the head of the queue
 * can be a card its own reviewer is still waiting for. Only a learning card is affected: a new
 * card's due value is a position and a review card's is a day count, so neither can be read as a
 * time and both count as due.
 *
 * A card whose type or due time could not be read counts as due too. Showing a card early is a
 * smaller error than hiding a session that still had cards in it, and an AnkiDroid without these
 * columns at all cannot be asked any other way.
 */
internal fun dueNow(cardType: Int?, dueEpochSeconds: Long?, nowSeconds: Long): Boolean {
    if (cardType != LEARNING_CARD_TYPE) return true
    if (dueEpochSeconds == null || dueEpochSeconds < 0) return true
    return dueEpochSeconds <= nowSeconds + DUE_ALLOWANCE_SECONDS
}

/**
 * Whether AnkiDroid's learn-ahead limit reaches this card: a learning or relearning card due within
 * [LEARN_AHEAD_SECONDS]. AnkiDroid's own reviewer shows such a card early once it has nothing else,
 * so this only matters when no card is [dueNow]. A card whose type or due time could not be read is
 * already [dueNow].
 */
internal fun withinLearnAhead(cardType: Int?, dueEpochSeconds: Long?, nowSeconds: Long): Boolean =
    (cardType == LEARNING_CARD_TYPE || cardType == RELEARNING_CARD_TYPE) &&
        dueEpochSeconds != null && dueEpochSeconds <= nowSeconds + LEARN_AHEAD_SECONDS

/**
 * How a provider call failed, from the exception that reached this process.
 *
 * AnkiDroid rewrites its own "storage not configured" failure into an [IllegalStateException]
 * because the binder cannot carry the original type, so that message is the only handle on it. A
 * locked collection is not distinguishable this way at all and lands on [AnkiReviewFailure.PROVIDER].
 */
internal fun reviewFailureOf(e: Throwable): AnkiReviewFailure = when {
    e is SecurityException -> AnkiReviewFailure.PERMISSION
    e is IllegalStateException &&
        e.message.orEmpty().contains(STORAGE_NOT_CONFIGURED, ignoreCase = true) ->
        AnkiReviewFailure.NOT_SET_UP
    e is IllegalArgumentException || e is UnsupportedOperationException -> AnkiReviewFailure.MALFORMED
    else -> AnkiReviewFailure.PROVIDER
}

/** The exception class and message a failure carries as its detail. */
internal fun detailOf(e: Throwable): String =
    e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")

/**
 * A JSON array of strings, or an empty list when AnkiDroid sent nothing usable.
 *
 * A null element reads as an empty string rather than the text "null", which is what `optString`
 * would make of it.
 */
internal fun jsonStrings(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return try {
        val array = JSONArray(raw)
        List(array.length()) { index ->
            if (array.isNull(index)) "" else array.optString(index, "")
        }
    } catch (e: JSONException) {
        emptyList()
    }
}

private fun jsonInts(raw: String?): List<Int> {
    if (raw.isNullOrBlank()) return emptyList()
    return try {
        val array = JSONArray(raw)
        List(array.length()) { index -> array.optInt(index, 0) }
    } catch (e: JSONException) {
        emptyList()
    }
}

/**
 * The card AnkiDroid has queued, under a token that changes on every queue read.
 *
 * AnkiDroid has no idempotency of its own — a repeated grade really does reschedule — so a rating is
 * only ever accepted for the token the card was loaded under, and the token is spent by the first
 * rating that reaches it. A second tap therefore holds nothing, and [HeldRatings] refuses a card it
 * already holds, so one showing of a card can never be sent twice.
 *
 * A token stops matching on the next queue read, so a stale screen cannot answer the card that has
 * taken the old one's place — the same note and card ordinal coming back after "Again" included.
 */
internal class ReviewGate {

    /** The card a token was issued for, with what holding its rating needs. */
    data class Card(
        val deckId: Long,
        val noteId: Long,
        val ord: Int,
        val buttonLabels: List<String>,
        val mediaFiles: List<String>,
        val schedule: QueuedCard
    )

    private var issued = 0L
    private var armed: Card? = null

    /** Issues a token for the card just handed to the screen, replacing any earlier one. */
    @Synchronized
    fun arm(card: Card): Long {
        issued += 1
        armed = card
        return issued
    }

    /** Spends [token] and returns the card it was issued for, or null when it is not the live one. */
    @Synchronized
    fun take(token: Long): Card? {
        if (token != issued) return null
        val current = armed
        armed = null
        return current
    }

    /** Forgets the queued card, so nothing can be graded until the queue is read again. */
    @Synchronized
    fun clear() {
        armed = null
    }
}

/**
 * How many queued cards a read for the next card looks at.
 *
 * The queue puts near-due learning cards first, so a card that is not due yet can sit in front of
 * cards that are. A handful is well past the number of learning cards a collection holds at once,
 * and reading deeper would only cost provider round-trips.
 */
internal const val SCHEDULE_LIMIT = 8

/**
 * The selection of a schedule read: the queue of the deck whose id is the argument, [limit] cards
 * deep. The provider temporarily selects that deck and puts the previous one back; an id it does not
 * know answers with an empty cursor.
 */
internal fun scheduleSelection(limit: Int): String = "limit=$limit, deckID=?"

private const val TYPED_ANSWER_MARKER = "{{type:"

/** AnkiDroid's own wording for the storage-not-configured failure it re-wraps for the binder. */
private const val STORAGE_NOT_CONFIGURED = "storage is not configured"

/** AnkiDroid's type code for an intraday learning card, the only type with a due time. */
private const val LEARNING_CARD_TYPE = 1

/** AnkiDroid's type code for a card being relearned after a lapse. */
private const val RELEARNING_CARD_TYPE = 3

/** AnkiDroid's default learn-ahead limit, 20 minutes. A collection's own setting is not readable. */
internal const val LEARN_AHEAD_SECONDS = 1200L

/**
 * How close to its due time a learning card counts as due while other cards are waiting, so an
 * interval the user just chose is not served minutes early. AnkiDroid adds a little to a one-minute
 * Again step, so such a card can land just past this; [withinLearnAhead] is what brings it back when
 * there is nothing else.
 */
private const val DUE_ALLOWANCE_SECONDS = 60L
