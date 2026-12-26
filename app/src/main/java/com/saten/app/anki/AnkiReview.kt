/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.anki

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.util.Log
import com.ichi2.anki.FlashCardsContract
import com.ichi2.anki.api.AddContentApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections

/** Why a review call could not be served. */
enum class AnkiReviewFailure {
    /** AnkiDroid is not installed, or its provider is not visible to Saten. */
    NOT_INSTALLED,

    /** AnkiDroid is installed but its database permission has not been granted. */
    PERMISSION,

    /** AnkiDroid has no collection folder chosen yet. */
    NOT_SET_UP,

    /** The note or card asked for is no longer in the collection. */
    NOT_FOUND,

    /** AnkiDroid failed, including a collection it cannot open. */
    PROVIDER,

    /** AnkiDroid answered something Saten could not make sense of. */
    MALFORMED
}

/** One deck of the AnkiDroid collection, with the counts AnkiDroid reports for it. */
data class AnkiDeck(
    val id: Long,
    val name: String,
    val newCount: Int,
    val learnCount: Int,
    val reviewCount: Int,
    val filtered: Boolean
)

/** Every deck AnkiDroid has, or why they could not be read. */
sealed interface AnkiDecks {
    data class Available(val decks: List<AnkiDeck>) : AnkiDecks

    data class Failed(val failure: AnkiReviewFailure, val detail: String?) : AnkiDecks
}

/**
 * The card AnkiDroid would show next, or why there is none.
 *
 * [Due.buttonLabels] and [Due.mediaFiles] come from the same scheduling answer as the card's
 * identity, so the labels always belong to the card being graded.
 */
sealed interface AnkiQueue {
    /**
     * The next card AnkiDroid has scheduled for the deck.
     *
     * [token] identifies this reading of the queue and is the only thing [AnkiReview.grade] accepts,
     * so a stale screen cannot answer the card that has taken this one's place.
     *
     * [buttonLabels] holds one label per answer button, in AnkiDroid's own order, so index `i` is
     * ease `i + 1` and its size is AnkiDroid's button count — not always four. [mediaFiles] holds
     * file names only: AnkiDroid's provider can add media but never serve it.
     */
    data class Due(
        val token: Long,
        val noteId: Long,
        val ord: Int,
        val buttonLabels: List<String>,
        val mediaFiles: List<String>,
        val flushedThrough: Long,
        val remaining: Int? = null
    ) : AnkiQueue

    /** AnkiDroid has nothing else to rate in the deck; the newest rating may still be held. */
    data class Empty(val flushedThrough: Long) : AnkiQueue

    /** [unsent] ratings are still held for another attempt. */
    data class Failed(
        val failure: AnkiReviewFailure,
        val detail: String?,
        val unsent: Int = 0,
        val flushedThrough: Long = 0
    ) : AnkiQueue
}

/**
 * One card of the collection, rendered by AnkiDroid.
 *
 * [question] and [answer] are AnkiDroid's own template-rendered HTML. The provider's simplified
 * question and purified answer omit card CSS; [css] is empty for that result so the app can style
 * it. Older providers fall back to the full rendered answer and its note CSS.
 *
 * [fieldNames] and [fields] are the note type's field names and the note's raw values in the same
 * order, so a caller can read a field by name without parsing the rendered HTML.
 */
sealed interface AnkiReviewCard {
    data class Available(
        val noteId: Long,
        val modelId: Long,
        val ord: Int,
        val deckName: String,
        val question: String,
        val answer: String,
        val css: String,
        val fieldNames: List<String>,
        val fields: List<String>,
        val typedAnswer: Boolean
    ) : AnkiReviewCard

    data class Failed(val failure: AnkiReviewFailure, val detail: String?) : AnkiReviewCard
}

/** What rating a card did. */
sealed interface AnkiGrade {
    /** The rating is held under [seq], to be sent later. */
    data class Held(val seq: Long, val flushedThrough: Long) : AnkiGrade

    /**
     * Nothing was held: the token is not the card on screen, so this is a stale screen or a second
     * tap. Not an error to report.
     */
    data class Ignored(val flushedThrough: Long) : AnkiGrade

    /** The rating could not be written down, so it was not taken. */
    data class Failed(val failure: AnkiReviewFailure, val detail: String?) : AnkiGrade
}

/** What taking the newest held rating back did. */
sealed interface AnkiUndo {
    /** The card the rating was for, armed under a fresh [token] as if just served. */
    data class Undone(
        val seq: Long,
        val token: Long,
        val noteId: Long,
        val ord: Int,
        val buttonLabels: List<String>,
        val mediaFiles: List<String>,
        val flushedThrough: Long,
        val remaining: Int? = null
    ) : AnkiUndo

    /** No rating is held. */
    data class Nothing(val flushedThrough: Long) : AnkiUndo

    data class Failed(val failure: AnkiReviewFailure, val detail: String?) : AnkiUndo
}

/** What can be done to the card on screen besides rating it. */
enum class AnkiCardAction {
    /** Hides the card until AnkiDroid's next day. */
    BURY,

    /** Hides the card until it is unsuspended in AnkiDroid. */
    SUSPEND,

    /** Deletes the card's note, with all of its cards. */
    DELETE
}

/** What a [AnkiCardAction] did. */
sealed interface AnkiActed {
    data class Done(val flushedThrough: Long) : AnkiActed

    /** Nothing was done: the token is not the card on screen. */
    data class Ignored(val flushedThrough: Long) : AnkiActed

    data class Failed(val failure: AnkiReviewFailure, val detail: String?) : AnkiActed
}

/** What sending the held ratings did. */
sealed interface AnkiFlush {
    data class Flushed(val flushedThrough: Long) : AnkiFlush

    /** [unsent] ratings are still held, in order, for another attempt. */
    data class Failed(
        val failure: AnkiReviewFailure,
        val detail: String?,
        val unsent: Int,
        val flushedThrough: Long
    ) : AnkiFlush
}

/**
 * Reviews an AnkiDroid collection through its `flashcards` provider.
 *
 * AnkiDroid stays the only thing that schedules, and Saten keeps no progress of its own beyond the
 * ratings it has not sent yet. Every call runs on [Dispatchers.IO] and fails by result rather than
 * throwing; only cancellation escapes.
 *
 * AnkiDroid must be declared in the manifest's `<queries>` for the provider to be visible at all on
 * Android 11+, and answering needs its `READ_WRITE_DATABASE` permission, which the API library
 * declares for us.
 *
 * The provider cannot undo an answer, so [grade] sends nothing: it holds the rating ([HeldRatings]),
 * [undo] can discard it, and [flush] sends what is held, oldest first. A rating is only ever accepted
 * for the card [nextCard] or [undo] handed out, and only once: see [ReviewGate].
 *
 * [act] is not held: burying, suspending and deleting reach AnkiDroid at once, and [undo] does not
 * cover them.
 */
object AnkiReview {

    /**
     * Serialises reading the queue with holding, undoing and sending ratings, so no rating can be
     * undone while it is being sent. Every other call is a plain read and needs no lock.
     */
    private val reviewLock = Mutex()

    private val gate = ReviewGate()

    /** Loaded from disk on first use; only touched while [reviewLock] is held. */
    private var heldRatings: HeldRatings? = null

    /** Outlives any screen or bridge module, so a flush started on the way out is not cancelled. */
    private val flushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun held(context: Context): HeldRatings = heldRatings ?: HeldRatings(
        FileHeldRatingStorage(File(context.applicationContext.filesDir, HELD_RATINGS_FILE))
    ).also { heldRatings = it }

    /**
     * Note types whose back template has already been looked at, so the check runs once per note type
     * per process rather than on every card. A model id goes in before the attempt, so a note type
     * whose migration failed is not tried again until the next process.
     *
     * A synchronized set because [card] reads are independent: adding is the check and the mark at
     * once, so two readers of the same note type cannot both migrate it.
     */
    private val checkedNoteTypes: MutableSet<Long> = Collections.synchronizedSet(mutableSetOf())

    /** Whether the review screen can do anything on this device. */
    fun status(context: Context): AnkiStatus = AnkiExporter.status(context)

    /** The deck Saten exports into, offered as the default for a review. */
    fun configuredDeckName(context: Context): String = AnkiPreferences.load(context).deckName

    /**
     * Every deck AnkiDroid has, case-insensitively sorted. Filtered decks are included, because
     * AnkiDroid schedules them like any other.
     */
    suspend fun decks(context: Context): AnkiDecks = withContext(Dispatchers.IO) {
        reviewLock.withLock {
            try {
                preflight(context)?.let { return@withLock AnkiDecks.Failed(it, null) }
                runCatching { flushLocked(context) }
                    .onFailure { Log.w(TAG, "Flushing held ratings before listing decks failed", it) }
                val decks = ArrayList<AnkiDeck>()
                val cursor = context.contentResolver.query(DECKS_URI, DECK_PROJECTION, null, null, null)
                    ?: return@withLock AnkiDecks.Failed(
                        AnkiReviewFailure.PROVIDER,
                        "AnkiDroid returned no decks cursor"
                    )
                cursor.use {
                    while (it.moveToNext()) {
                        val counts = deckCountsFrom(it.string(FlashCardsContract.Deck.DECK_COUNTS))
                        decks += AnkiDeck(
                            id = it.long(FlashCardsContract.Deck.DECK_ID),
                            name = it.string(FlashCardsContract.Deck.DECK_NAME).orEmpty(),
                            newCount = counts.new,
                            learnCount = counts.learn,
                            reviewCount = counts.review,
                            filtered = filteredFrom(it.string(FlashCardsContract.Deck.DECK_DYN))
                        )
                    }
                }
                AnkiDecks.Available(decks.sortedBy { it.name.lowercase() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Listing AnkiDroid's decks failed", e)
                AnkiDecks.Failed(reviewFailureOf(e), detailOf(e))
            }
        }
    }

    /**
     * The next card to rate in [deckId], read from AnkiDroid afresh every time: the first queued
     * card that is due and whose rating is not already held.
     *
     * [deckId] has to be one AnkiDroid reported. It answers an id it does not know the same way as a
     * deck with nothing due, so the deck is checked first and reported as
     * [AnkiReviewFailure.NOT_FOUND] rather than as an empty queue.
     *
     * AnkiDroid's queue lists an intraday learning card ahead of its due time, so its head can be a
     * card its own reviewer is still waiting for. Each queued card is therefore checked against its
     * due time, which is why the queue is read several cards deep. Only when none is due is a
     * learning card taken early, as AnkiDroid's learn-ahead limit does: see [withinLearnAhead].
     *
     * Held ratings are all sent here when another deck is asked for. All but the newest are sent
     * when more than [MAX_HELD] have piled up and when the read has no unheld due card left, so the
     * last rating can still be undone — except at the deck's end, when that rating is Again and so
     * brings its card back: see [nextToRate]. [AnkiQueue.Empty] can leave one rating held.
     */
    suspend fun nextCard(context: Context, deckId: Long): AnkiQueue = withContext(Dispatchers.IO) {
        reviewLock.withLock {
            try {
                // Reading the queue always invalidates the card the last read handed out, even when
                // this read cannot be served, so an old screen cannot keep answering from a token.
                gate.clear()
                preflight(context)?.let { return@withLock queueFailure(context, it, null) }
                val held = held(context)
                if (held.holdsOtherDeck(deckId)) flushLocked(context)
                val resolver = context.contentResolver
                val initialDeck = readDeckInfo(resolver, deckId)
                    ?: return@withLock queueFailure(context, AnkiReviewFailure.NOT_FOUND, "no deck $deckId")
                var flushed = false
                val card = nextToRate(
                    held,
                    send = { keep ->
                        flushed = true
                        flushLocked(context, keep)
                    },
                    read = { keys, learnAhead -> readNext(resolver, deckId, keys, learnAhead) }
                ) ?: return@withLock AnkiQueue.Empty(held.flushedThrough)
                val counts = if (flushed) {
                    runCatching { readDeckInfo(resolver, deckId)?.counts }.getOrNull()
                } else {
                    initialDeck.counts
                }
                AnkiQueue.Due(
                    token = gate.arm(card),
                    noteId = card.noteId,
                    ord = card.ord,
                    buttonLabels = card.buttonLabels,
                    mediaFiles = card.mediaFiles,
                    flushedThrough = held.flushedThrough,
                    remaining = remainingCards(counts, held.entries, deckId)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nothing is left armed on this path: the gate was cleared on the way in, and the
                // card is only ever armed once nothing after it can throw.
                Log.w(TAG, "Reading AnkiDroid's next card failed", e)
                queueFailure(context, reviewFailureOf(e), detailOf(e))
            }
        }
    }

    /** The question, answer and raw note of one card of the collection. */
    suspend fun card(context: Context, noteId: Long, ord: Int): AnkiReviewCard =
        withContext(Dispatchers.IO) {
            try {
                preflight(context)?.let { return@withContext AnkiReviewCard.Failed(it, null) }
                val resolver = context.contentResolver

                // The note carries the raw fields and the note type the CSS and field names hang off.
                var fields: List<String> = emptyList()
                var mid = 0L
                val note = resolver.query(noteUri(noteId), NOTE_PROJECTION, null, null, null)
                    ?: return@withContext AnkiReviewCard.Failed(
                        AnkiReviewFailure.PROVIDER,
                        "AnkiDroid returned no note cursor"
                    )
                val hasNote = note.use {
                    if (!it.moveToFirst()) {
                        false
                    } else {
                        fields = splitNoteFields(it.string(FlashCardsContract.Note.FLDS))
                        mid = it.long(FlashCardsContract.Note.MID)
                        true
                    }
                }
                if (!hasNote) {
                    return@withContext AnkiReviewCard.Failed(
                        AnkiReviewFailure.NOT_FOUND,
                        "no note $noteId"
                    )
                }

                // The card itself, rendered by AnkiDroid's own template renderer.
                var rendered = renderedCard(resolver, noteId, ord)
                    ?: return@withContext AnkiReviewCard.Failed(
                        AnkiReviewFailure.NOT_FOUND,
                        "no card $noteId/$ord"
                    )

                // CSS and field names belong to the note type, and neither is in the card's HTML.
                var css = ""
                var fieldNames: List<String> = emptyList()
                resolver.query(modelUri(mid), MODEL_PROJECTION, null, null, null)?.use {
                    if (it.moveToFirst()) {
                        css = it.string(FlashCardsContract.Model.CSS).orEmpty()
                        fieldNames = splitNoteFields(it.string(FlashCardsContract.Model.FIELD_NAMES))
                    }
                }

                // A note type of Saten's own from before the sentence line was dropped still draws
                // it, so its template is rewritten once and the card read again to show the result.
                if (isLegacyNoteType(fieldNames) && checkedNoteTypes.add(mid) &&
                    migrateLegacyBack(resolver, mid)
                ) {
                    rendered = renderedCard(resolver, noteId, ord) ?: rendered
                }

                var typedAnswer = false
                resolver.query(templatesUri(mid), TEMPLATE_PROJECTION, null, null, null)?.use {
                    while (it.moveToNext()) {
                        if (hasTypedAnswer(
                                it.string(FlashCardsContract.CardTemplate.QUESTION_FORMAT),
                                it.string(FlashCardsContract.CardTemplate.ANSWER_FORMAT)
                            )
                        ) {
                            typedAnswer = true
                        }
                    }
                }

                AnkiReviewCard.Available(
                    noteId = noteId,
                    modelId = mid,
                    ord = ord,
                    deckName = deckName(resolver, rendered.deckId),
                    question = rendered.question,
                    answer = rendered.answer,
                    css = if (rendered.simplified) "" else css,
                    fieldNames = fieldNames,
                    fields = fields,
                    typedAnswer = typedAnswer
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Reading AnkiDroid card $noteId/$ord failed", e)
                AnkiReviewCard.Failed(reviewFailureOf(e), detailOf(e))
            }
        }

    /**
     * Holds a rating of the card [token] was issued for, with [ease] counted from one and
     * [timeTakenMs] the time spent on it. Nothing is sent to AnkiDroid. A token that is not the live
     * one — a stale screen, or a second tap — is [AnkiGrade.Ignored].
     */
    suspend fun grade(
        context: Context,
        token: Long,
        ease: Int,
        timeTakenMs: Long
    ): AnkiGrade = withContext(Dispatchers.IO) {
        reviewLock.withLock {
            try {
                val held = held(context)
                val card = gate.take(token)
                    ?: return@withLock AnkiGrade.Ignored(held.flushedThrough)
                val rating = clampEase(ease, card.buttonLabels.size)
                    ?: return@withLock AnkiGrade.Ignored(held.flushedThrough)
                val pushed = held.push(
                    deckId = card.deckId,
                    noteId = card.noteId,
                    ord = card.ord,
                    ease = rating,
                    timeTakenMs = normaliseTimeTaken(timeTakenMs),
                    buttonLabels = card.buttonLabels,
                    mediaFiles = card.mediaFiles,
                    schedule = card.schedule
                ) ?: return@withLock AnkiGrade.Ignored(held.flushedThrough)
                AnkiGrade.Held(pushed.seq, held.flushedThrough)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Holding the rating for token $token failed", e)
                AnkiGrade.Failed(reviewFailureOf(e), detailOf(e))
            }
        }
    }

    /** Discards the newest held rating and arms its card to be rated again. */
    suspend fun undo(context: Context): AnkiUndo = withContext(Dispatchers.IO) {
        reviewLock.withLock {
            try {
                val held = held(context)
                val rating = held.popNewest()
                    ?: return@withLock AnkiUndo.Nothing(held.flushedThrough)
                val counts = runCatching {
                    readDeckInfo(context.contentResolver, rating.deckId)?.counts
                }.getOrNull()
                AnkiUndo.Undone(
                    seq = rating.seq,
                    token = gate.arm(
                        ReviewGate.Card(
                            deckId = rating.deckId,
                            noteId = rating.noteId,
                            ord = rating.ord,
                            buttonLabels = rating.buttonLabels,
                            mediaFiles = rating.mediaFiles,
                            schedule = rating.schedule
                        )
                    ),
                    noteId = rating.noteId,
                    ord = rating.ord,
                    buttonLabels = rating.buttonLabels,
                    mediaFiles = rating.mediaFiles,
                    flushedThrough = held.flushedThrough,
                    remaining = remainingCards(counts, held.entries, rating.deckId)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Undoing the last rating failed", e)
                AnkiUndo.Failed(reviewFailureOf(e), detailOf(e))
            }
        }
    }

    /**
     * Buries, suspends or deletes the card [token] was issued for, right away. The token is spent
     * the way [grade] spends it, so a stale screen cannot act on the card that replaced its own.
     * Deleting also discards the held ratings of the note's other cards.
     */
    suspend fun act(context: Context, token: Long, action: AnkiCardAction): AnkiActed =
        withContext(Dispatchers.IO) {
            reviewLock.withLock {
                try {
                    preflight(context)?.let { return@withLock AnkiActed.Failed(it, null) }
                    val held = held(context)
                    val card = gate.take(token)
                        ?: return@withLock AnkiActed.Ignored(held.flushedThrough)
                    val resolver = context.contentResolver
                    when (action) {
                        AnkiCardAction.DELETE -> {
                            if (resolver.delete(noteUri(card.noteId), null, null) <= 0) {
                                return@withLock AnkiActed.Failed(
                                    AnkiReviewFailure.NOT_FOUND,
                                    "no note ${card.noteId}"
                                )
                            }
                            // The note is gone whether or not this can be written down, and a
                            // rating left behind is dropped when its turn to be sent comes.
                            runCatching { held.removeNote(card.noteId) }
                                .onFailure { Log.w(TAG, "Discarding a deleted note's ratings failed", it) }
                        }

                        AnkiCardAction.BURY -> setAside(resolver, card, BURY_COLUMN)
                        AnkiCardAction.SUSPEND -> setAside(resolver, card, SUSPEND_COLUMN)
                    }
                    AnkiActed.Done(held.flushedThrough)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "$action for token $token failed", e)
                    AnkiActed.Failed(reviewFailureOf(e), detailOf(e))
                }
            }
        }

    /**
     * Takes [card] out of the queue through [column]. AnkiDroid reports a row as updated even when
     * its scheduler failed, so the queue is read again to see that the card has left it.
     */
    private fun setAside(resolver: ContentResolver, card: ReviewGate.Card, column: String) {
        val values = ContentValues().apply {
            put(FlashCardsContract.ReviewInfo.NOTE_ID, card.noteId)
            put(FlashCardsContract.ReviewInfo.CARD_ORD, card.ord)
            put(column, 1)
        }
        check(resolver.update(SCHEDULE_URI, values, null, null) > 0) { "AnkiDroid changed no card" }
        val key = CardKey(card.noteId, card.ord)
        check(readQueue(resolver, card.deckId, SCHEDULE_LIMIT).none { it.key == key }) {
            "AnkiDroid left the card in the queue"
        }
    }

    /**
     * Sends every held rating, oldest first. The card on screen keeps its token: flushing says
     * nothing about it.
     */
    suspend fun flush(context: Context): AnkiFlush = withContext(Dispatchers.IO) {
        reviewLock.withLock {
            try {
                flushLocked(context)
                AnkiFlush.Flushed(held(context).flushedThrough)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Sending held ratings failed", e)
                val held = heldRatings
                AnkiFlush.Failed(
                    failure = if (e is PreflightFailed) e.failure else reviewFailureOf(e),
                    detail = detailOf(e),
                    unsent = held?.size ?: 0,
                    flushedThrough = held?.flushedThrough ?: 0
                )
            }
        }
    }

    /** [flush] for callers with nowhere to report to: a failure leaves the ratings held. */
    fun flushInBackground(context: Context) {
        val application = context.applicationContext
        flushScope.launch { flush(application) }
    }

    private fun queueFailure(
        context: Context,
        failure: AnkiReviewFailure,
        detail: String?
    ): AnkiQueue.Failed {
        val held = runCatching { held(context) }.getOrNull()
        return AnkiQueue.Failed(failure, detail, held?.size ?: 0, held?.flushedThrough ?: 0)
    }

    private class PreflightFailed(val failure: AnkiReviewFailure) : IllegalStateException(failure.name)

    /** Sends held ratings until [keep] remain; throws with the unsent ones still held. */
    private fun flushLocked(context: Context, keep: Int = 0) {
        val held = held(context)
        if (held.size <= keep) return
        preflight(context)?.let { throw PreflightFailed(it) }
        flushHeld(held, keep) { send(context.contentResolver, it) }
    }

    private fun send(resolver: ContentResolver, rating: HeldRating): SendOutcome {
        val outcome = sendHeldRating(
            rating = rating,
            nowSeconds = nowSeconds(),
            lookup = { lookupCard(resolver, it.noteId, it.ord) },
            update = {
                val values = ContentValues().apply {
                    put(FlashCardsContract.ReviewInfo.NOTE_ID, it.noteId)
                    put(FlashCardsContract.ReviewInfo.CARD_ORD, it.ord)
                    put(FlashCardsContract.ReviewInfo.EASE, it.ease)
                    put(FlashCardsContract.ReviewInfo.TIME_TAKEN, it.timeTakenMs)
                }
                resolver.update(SCHEDULE_URI, values, null, null)
            }
        )
        if (outcome == SendOutcome.NOT_QUEUED) {
            Log.w(TAG, "Dropping the held rating of card ${rating.noteId}/${rating.ord}: schedule changed")
        } else if (outcome == SendOutcome.NOT_FOUND) {
            Log.w(TAG, "Dropping the held rating of card ${rating.noteId}/${rating.ord}: card not found")
        }
        return outcome
    }

    /** [nextUnheld] of [deckId]'s queue, or null when there is none. */
    private fun readNext(
        resolver: ContentResolver,
        deckId: Long,
        held: Set<CardKey>,
        learnAhead: Boolean
    ): ReviewGate.Card? {
        val rows = readQueue(resolver, deckId, SCHEDULE_LIMIT)
        val (index, schedule) = nextUnheld(rows.map { it.key }, held, nowSeconds(), learnAhead) {
            queuedCard(resolver, it.noteId, it.ord)
        } ?: return null
        val row = rows[index]
        return ReviewGate.Card(
            deckId = deckId,
            noteId = row.key.noteId,
            ord = row.key.ord,
            buttonLabels = row.buttonLabels,
            mediaFiles = row.mediaFiles,
            schedule = schedule
        )
    }

    // The schedule comes from AnkiDroid's content provider, so the collection's own clock is not
    // reachable here; wall time is the only clock the due comparison has.
    @Suppress("DirectSystemCurrentTimeMillisUsage")
    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    /** The deck name AnkiDroid reports for [deckId], or nothing when it no longer lists the deck. */
    private fun deckName(resolver: ContentResolver, deckId: Long): String =
        resolver.query(deckUri(deckId), DECK_NAME_PROJECTION, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.string(FlashCardsContract.Deck.DECK_NAME).orEmpty()
            } else {
                ""
            }
        } ?: ""

    /**
     * Whether AnkiDroid still lists [deckId]. Reading its schedule cannot say so: a deck that is
     * gone and a deck with nothing due both answer with an empty cursor.
     */
    private fun deckExists(resolver: ContentResolver, deckId: Long): Boolean =
        resolver.query(deckUri(deckId), DECK_NAME_PROJECTION, null, null, null)
            ?.use { it.moveToFirst() } ?: false

    /** Distinguish a missing deck from a provider that can serve cards but has no usable count. */
    private fun readDeckInfo(resolver: ContentResolver, deckId: Long): DeckInfo? =
        try {
            resolver.query(deckUri(deckId), DECK_COUNTS_PROJECTION, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) {
                    null
                } else {
                    val counts = runCatching {
                        deckCountsFrom(cursor.string(FlashCardsContract.Deck.DECK_COUNTS))
                    }.getOrNull()
                    DeckInfo(counts)
                }
            }
        } catch (_: UnsupportedOperationException) {
            if (deckExists(resolver, deckId)) DeckInfo(null) else null
        }

    /**
     * Up to [limit] cards AnkiDroid has queued for [deckId], in the order it would serve them. A
     * cursor AnkiDroid did not return throws, so it is never read as an empty queue.
     */
    private fun readQueue(resolver: ContentResolver, deckId: Long, limit: Int): List<QueueRow> {
        val cursor = resolver.query(
            SCHEDULE_URI,
            SCHEDULE_PROJECTION,
            scheduleSelection(limit),
            arrayOf(deckId.toString()),
            null
        ) ?: error("AnkiDroid returned no schedule cursor")
        return cursor.use {
            buildList {
                while (size < limit && it.moveToNext()) {
                    add(
                        QueueRow(
                            key = CardKey(
                                it.long(FlashCardsContract.ReviewInfo.NOTE_ID),
                                it.int(FlashCardsContract.ReviewInfo.CARD_ORD)
                            ),
                            buttonLabels = answerButtons(
                                it.int(FlashCardsContract.ReviewInfo.BUTTON_COUNT),
                                jsonStrings(it.string(FlashCardsContract.ReviewInfo.NEXT_REVIEW_TIMES))
                            ),
                            mediaFiles = jsonStrings(it.string(FlashCardsContract.ReviewInfo.MEDIA_FILES))
                        )
                    )
                }
            }
        }
    }

    private fun lookupCard(resolver: ContentResolver, noteId: Long, ord: Int): CardLookup =
        try {
            val cursor = resolver.query(cardUri(noteId, ord), DUE_PROJECTION, null, null, null)
                ?: error("AnkiDroid returned no card cursor")
            cursor.use {
                if (!it.moveToFirst()) {
                    CardLookup.Missing
                } else {
                    CardLookup.Present(
                        QueuedCard(
                            type = it.nullableInt(CARD_TYPE_COLUMN),
                            dueEpochSeconds = it.nullableLong(CARD_DUE_COLUMN)
                        )
                    )
                }
            }
        } catch (_: UnsupportedOperationException) {
            val cursor = resolver.query(cardUri(noteId, ord), CARD_EXISTS_PROJECTION, null, null, null)
                ?: error("AnkiDroid returned no card cursor")
            cursor.use {
                if (it.moveToFirst()) CardLookup.Present(UNREADABLE_CARD) else CardLookup.Missing
            }
        }

    private fun queuedCard(resolver: ContentResolver, noteId: Long, ord: Int): QueuedCard =
        try {
            resolver.query(cardUri(noteId, ord), DUE_PROJECTION, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    QueuedCard(
                        type = cursor.nullableInt(CARD_TYPE_COLUMN),
                        dueEpochSeconds = cursor.nullableLong(CARD_DUE_COLUMN)
                    )
                } else {
                    UNREADABLE_CARD
                }
            } ?: UNREADABLE_CARD
        } catch (_: UnsupportedOperationException) {
            UNREADABLE_CARD
        }

    /**
     * Prefer template-rendered content without note CSS; fall back only when the provider lacks
     * those columns.
     */
    private fun renderedCard(resolver: ContentResolver, noteId: Long, ord: Int): RenderedCard? {
        return try {
            readRenderedCard(resolver, noteId, ord, SIMPLE_CARD_PROJECTION, simplified = true)
        } catch (_: UnsupportedOperationException) {
            readRenderedCard(resolver, noteId, ord, CARD_PROJECTION, simplified = false)
        }
    }

    /** Read the provider's selected rendered HTML columns and remember whether note CSS is omitted. */
    private fun readRenderedCard(
        resolver: ContentResolver,
        noteId: Long,
        ord: Int,
        projection: Array<String>,
        simplified: Boolean
    ): RenderedCard? {
        val cursor = resolver.query(cardUri(noteId, ord), projection, null, null, null)
            ?: error("AnkiDroid returned no card cursor")
        val questionColumn =
            if (simplified) FlashCardsContract.Card.QUESTION_SIMPLE else FlashCardsContract.Card.QUESTION
        val answerColumn =
            if (simplified) FlashCardsContract.Card.ANSWER_PURE else FlashCardsContract.Card.ANSWER
        return cursor.use {
            if (!it.moveToFirst()) {
                null
            } else {
                RenderedCard(
                    question = it.string(questionColumn).orEmpty(),
                    answer = it.string(answerColumn).orEmpty(),
                    deckId = it.long(FlashCardsContract.Card.DECK_ID),
                    simplified = simplified
                )
            }
        }
    }

    /**
     * Drops the sentence line from a note type Saten wrote before the field existed, and reports
     * whether anything was written.
     *
     * The template is only rewritten when it is still byte-for-byte Saten's own: the current template
     * and one the user edited both differ, and neither may be touched. Best effort throughout — a
     * provider that refuses leaves the card as it was read, and the note type is not tried again
     * this process.
     */
    private fun migrateLegacyBack(resolver: ContentResolver, mid: Long): Boolean =
        try {
            val templateUri = templateUri(mid, LEGACY_TEMPLATE_ORD)
            val answerFormat = resolver.query(templateUri, TEMPLATE_BACK_PROJECTION, null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.string(FlashCardsContract.CardTemplate.ANSWER_FORMAT)
                    } else {
                        null
                    }
                }
            if (!isLegacySentenceBack(answerFormat)) {
                false
            } else {
                val values = ContentValues().apply {
                    put(FlashCardsContract.CardTemplate.ANSWER_FORMAT, AnkiSettings.LEGACY_DEFAULT_BACK)
                }
                resolver.update(templateUri, values, null, null) > 0
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Dropping the sentence line from AnkiDroid note type $mid failed", e)
            false
        }

    /**
     * What stops a call before it is made: the provider is only visible while AnkiDroid is installed,
     * and it refuses every caller without its database permission.
     */
    private fun preflight(context: Context): AnkiReviewFailure? = when {
        AddContentApi.getAnkiDroidPackageName(context) == null -> AnkiReviewFailure.NOT_INSTALLED
        context.checkSelfPermission(FlashCardsContract.READ_WRITE_PERMISSION) !=
            PackageManager.PERMISSION_GRANTED -> AnkiReviewFailure.PERMISSION
        else -> null
    }
}

private const val TAG = "Saten"

/** The held ratings, in the app's own files so a killed process loses none. */
private const val HELD_RATINGS_FILE = "anki_held_ratings.json"

private val DECKS_URI: Uri = FlashCardsContract.Deck.CONTENT_ALL_URI

private val SCHEDULE_URI: Uri = FlashCardsContract.ReviewInfo.CONTENT_URI

private val DECK_PROJECTION = arrayOf(
    FlashCardsContract.Deck.DECK_ID,
    FlashCardsContract.Deck.DECK_NAME,
    FlashCardsContract.Deck.DECK_COUNTS,
    FlashCardsContract.Deck.DECK_DYN
)

private val DECK_NAME_PROJECTION = arrayOf(FlashCardsContract.Deck.DECK_NAME)

private val DECK_COUNTS_PROJECTION = arrayOf(FlashCardsContract.Deck.DECK_COUNTS)

private class DeckInfo(val counts: DeckCounts?)

private val SCHEDULE_PROJECTION = arrayOf(
    FlashCardsContract.ReviewInfo.NOTE_ID,
    FlashCardsContract.ReviewInfo.CARD_ORD,
    FlashCardsContract.ReviewInfo.BUTTON_COUNT,
    FlashCardsContract.ReviewInfo.NEXT_REVIEW_TIMES,
    FlashCardsContract.ReviewInfo.MEDIA_FILES
)

/**
 * The card columns the due check reads. Their names are spelled out because the API library Saten
 * compiles against predates them: AnkiDroid maps "type" to the card's type code — 0 new, 1 learning,
 * 2 review, 3 relearning — and "due" to its raw due value, which is a Unix second only for a
 * learning card.
 */
private val DUE_PROJECTION = arrayOf(CARD_TYPE_COLUMN, CARD_DUE_COLUMN)

private val CARD_EXISTS_PROJECTION = arrayOf(FlashCardsContract.Card.DECK_ID)

private const val CARD_TYPE_COLUMN = "type"

private const val CARD_DUE_COLUMN = "due"

/** The schedule URI's own columns for setting a card aside, also newer than the API library. */
private const val BURY_COLUMN = "buried"

private const val SUSPEND_COLUMN = "suspended"

/** What the due check is handed when AnkiDroid cannot say what a card is or when it is due. */
private val UNREADABLE_CARD = QueuedCard(type = null, dueEpochSeconds = null)

/** One card as AnkiDroid has it rendered, with the deck it sits in. */
private class RenderedCard(
    val question: String,
    val answer: String,
    val deckId: Long,
    val simplified: Boolean
)

/** The template of a note type's card, at the ordinal AnkiDroid addresses it by. */
private fun templateUri(mid: Long, ord: Int): Uri =
    Uri.withAppendedPath(templatesUri(mid), ord.toString())

/** Only the back template, for deciding whether it is still the one Saten wrote. */
private val TEMPLATE_BACK_PROJECTION = arrayOf(FlashCardsContract.CardTemplate.ANSWER_FORMAT)

/** Saten's note type has one card, so its back template is the only one. */
private const val LEGACY_TEMPLATE_ORD = 0

/** One row of the queue, with what it takes to serve it. */
private class QueueRow(
    val key: CardKey,
    val buttonLabels: List<String>,
    val mediaFiles: List<String>
)

private val NOTE_PROJECTION = arrayOf(
    FlashCardsContract.Note.FLDS,
    FlashCardsContract.Note.MID
)

private val CARD_PROJECTION = arrayOf(
    FlashCardsContract.Card.QUESTION,
    FlashCardsContract.Card.ANSWER,
    FlashCardsContract.Card.DECK_ID
)

private val SIMPLE_CARD_PROJECTION = arrayOf(
    FlashCardsContract.Card.QUESTION_SIMPLE,
    FlashCardsContract.Card.ANSWER_PURE,
    FlashCardsContract.Card.DECK_ID
)

private val MODEL_PROJECTION = arrayOf(
    FlashCardsContract.Model.CSS,
    FlashCardsContract.Model.FIELD_NAMES
)

private val TEMPLATE_PROJECTION = arrayOf(
    FlashCardsContract.CardTemplate.QUESTION_FORMAT,
    FlashCardsContract.CardTemplate.ANSWER_FORMAT
)

private fun noteUri(noteId: Long): Uri =
    Uri.withAppendedPath(FlashCardsContract.Note.CONTENT_URI, noteId.toString())

private fun cardUri(noteId: Long, ord: Int): Uri =
    Uri.withAppendedPath(Uri.withAppendedPath(noteUri(noteId), "cards"), ord.toString())

private fun modelUri(mid: Long): Uri =
    Uri.withAppendedPath(FlashCardsContract.Model.CONTENT_URI, mid.toString())

private fun templatesUri(mid: Long): Uri = Uri.withAppendedPath(modelUri(mid), "templates")

private fun deckUri(deckId: Long): Uri =
    Uri.withAppendedPath(FlashCardsContract.Deck.CONTENT_ALL_URI, deckId.toString())

/** A column's text, or null when the provider sent nothing there. */
private fun Cursor.string(column: String): String? =
    getColumnIndex(column).takeIf { it >= 0 }?.let { if (isNull(it)) null else getString(it) }

private fun Cursor.long(column: String): Long =
    getColumnIndex(column).takeIf { it >= 0 }?.let { getLong(it) } ?: 0L

private fun Cursor.int(column: String): Int =
    getColumnIndex(column).takeIf { it >= 0 }?.let { getInt(it) } ?: 0

private fun Cursor.nullableLong(column: String): Long? =
    getColumnIndex(column).takeIf { it >= 0 }?.let { if (isNull(it)) null else getLong(it) }

private fun Cursor.nullableInt(column: String): Int? =
    getColumnIndex(column).takeIf { it >= 0 }?.let { if (isNull(it)) null else getInt(it) }
