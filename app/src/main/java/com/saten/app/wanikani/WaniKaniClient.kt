/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.wanikani

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The lookup itself: which level the subscription grants, what the cache already knows, and what
 * still has to be asked of WaniKani.
 *
 * The order every read follows:
 *  1. No token, no answer - [WaniKaniLookup.NeedsToken], without touching the network.
 *  2. The entitlement of the last check sets the highest level that may be shown, and it is applied
 *     *before* the cache is read, so content above it is never handed out - not even from a copy
 *     that was fetched while the subscription was still active.
 *  3. Unless a refresh was asked for, the cache answers immediately: a cached subject, forever - the
 *     content of a subject does not change - or a recent "WaniKani has no subject for this" answer,
 *     which is stamped with the day it was observed and trusted for [MISSING_TTL_DAYS]. Either way no
 *     request is made here: a tap on a kanji the reader has already seen, or already seen to be
 *     absent, costs nothing.
 *  4. Otherwise one request is made: the character's kanji by slug, or a subject by id. A kanji
 *     brings its components in a second request - bounded by its own component list - so the
 *     composition can be drawn and tapped without a call per radical. A lookup that finds nothing
 *     records that not-found answer for the same TTL, so the next tap on it is answered locally,
 *     while a found subject is cached with no expiry at all.
 *  5. A failed request falls back to the cached copy, marked stale; with nothing cached, the failure
 *     is the answer. Auth is never retried: 401 and 403 become [WaniKaniLookup.AuthRejected] so the
 *     UI can ask for the token again, and 429 is reported rather than retried, since retrying is
 *     what makes a rate limit worse.
 *
 * Every operation runs on [Dispatchers.IO] and is serialized against the others by one lock, so the
 * cache a `disconnect` has just cleared cannot be written back by a request that was already in
 * flight. Nothing here throws: the outcomes are values.
 *
 * The queues and their writes live here too, because they are the same kind of operation: a request
 * made on the app's own credential, serialized with everything else, answered with a value. They are
 * the only ones that are not the reference lookup - [reviewQueue] and [lessonsQueue] read what is
 * due now and keep none of it, [submitReview] finishes a review, and [startLesson] starts a lesson.
 * Those last two are the only things Saten ever sends back to WaniKani.
 */
internal class WaniKaniClient(
    dir: File,
    private val credentials: WaniKaniCredentials,
    private val api: WaniKaniApi = WaniKaniApi(),
    /**
     * Root of the account files that are the user's own - [OUTBOX], [LEDGER] and its meta,
     * [LESSON_RESUME] - kept apart from the re-downloadable cache under [dir] so they can be backed
     * up. Defaults to [dir] (the layout before they moved) for tests that only need one folder.
     */
    private val stateDir: File = dir,
    private val now: () -> Long = System::currentTimeMillis
) {

    private val store = WaniKaniStore(dir)

    /** Whether a token is stored. Cheap enough for a screen's first composition. */
    fun isConfigured(): Boolean = credentials.hasToken()

    /**
     * Checks [token] against `GET /user` and stores it. Only the subscription's content entitlement
     * is read from the answer, and nothing is left behind when any part of it fails.
     */
    suspend fun connect(token: String): WaniKaniConnection = serialized {
        val clean = token.trim()
        if (!looksLikeToken(clean)) {
            WaniKaniConnection.InvalidToken
        } else {
            when (val check = verify(clean)) {
                is Check.Ok -> {
                    // The token goes in first, then the entitlement it was just checked for: a
                    // half-saved configuration - a stored token beside an entitlement it was not
                    // checked against - would decide what content is allowed from something never
                    // checked, so a failed write drops the token and says so. The cached subjects are
                    // left alone: they are unreachable without a token.
                    if (credentials.save(clean) && store.saveEntitlement(check.entitlement)) {
                        WaniKaniConnection.Connected(check.entitlement.maxLevelAt(now()))
                    } else {
                        credentials.clear()
                        WaniKaniConnection.Unavailable(WaniKaniFailure.STORAGE)
                    }
                }
                Check.InvalidToken -> WaniKaniConnection.InvalidToken
                is Check.Unavailable -> WaniKaniConnection.Unavailable(check.failure)
            }
        }
    }

    /** Checks the stored token again, which is also how a subscription's expiry is picked up. */
    suspend fun reconnect(): WaniKaniConnection = serialized {
        val token = credentials.read()
        if (token == null) {
            WaniKaniConnection.InvalidToken
        } else {
            when (val check = verify(token)) {
                is Check.Ok -> if (store.saveEntitlement(check.entitlement)) {
                    WaniKaniConnection.Connected(check.entitlement.maxLevelAt(now()))
                } else {
                    // The token is still good, but an entitlement that cannot be recorded would gate
                    // content from a stale one offline, so the caller is told instead.
                    WaniKaniConnection.Unavailable(WaniKaniFailure.STORAGE)
                }
                Check.InvalidToken -> WaniKaniConnection.InvalidToken
                is Check.Unavailable -> WaniKaniConnection.Unavailable(check.failure)
            }
        }
    }

    /**
     * Forgets the token and everything kept on the device: the cached subjects, and with them the
     * account's assignment copy, its answers still waiting to be sent, and its review ledger. True
     * only when neither the token nor the cache is left behind: the token goes first, and both steps
     * are reported rather than assumed.
     *
     * It waits for a send that is already in flight ([drainLock]), so a review's result cannot be
     * written back into files that have just been deleted.
     */
    suspend fun disconnect(): Boolean = serialized {
        drainLock.withLock {
            val tokenCleared = credentials.clear()
            val cacheCleared = synchronized(WaniKaniFiles.lock) {
                val cacheDone = store.clear()
                val stateDone = if (stateDir.absolutePath == store.root.absolutePath) {
                    true
                } else {
                    stateDir.deleteRecursively()
                    !stateDir.exists()
                }
                cacheDone && stateDone
            }
            LookupProgressResolver.forget()
            tokenCleared && cacheCleared
        }
    }

    /**
     * The subjects due for review right now.
     *
     * The assignments are brought up to date first - a delta sync with `updated_after`, or a full read
     * the first time (see [syncAssignments]) - and the queue is then cut from the local copy: started,
     * not burned, not hidden, `available_at` in the past, and not an assignment whose finished review
     * is still waiting in the outbox (WaniKani has not heard of it yet, so the server's copy would
     * offer it again). Then the subjects behind those ids are read, at most [SUBJECT_CHUNK] to a
     * request. Items come back earliest first, the assignment id breaking a tie.
     *
     * When the sync cannot be made - WaniKani is rate limiting, or the network dropped - the stored
     * copy answers and the result says so ([WaniKaniReviewQueue.Available.offline]). With no stored
     * copy the failure is the answer. A body that is not the collection expected is
     * [WaniKaniFailure.MALFORMED], never an empty queue: an empty queue is an answer about the
     * account, and a broken body is not one.
     */
    suspend fun reviewQueue(): WaniKaniReviewQueue = serialized {
        val token = credentials.read() ?: return@serialized WaniKaniReviewQueue.NeedsToken
        val account = WaniKaniFiles.accountDir(store.root, token)
        val sync = syncAssignments(token, account)
        val snapshot = when (sync) {
            is Sync.Synced -> sync.snapshot
            Sync.AuthRejected -> return@serialized WaniKaniReviewQueue.AuthRejected
            is Sync.Failed -> sync.stored ?: return@serialized WaniKaniReviewQueue.Unreachable(
                sync.failure,
                sync.retryAfterSeconds
            )
        }
        val waiting = outbox(token).read().pending.map { it.assignmentId }.toSet()
        val due = snapshot.assignments.values
            .filter { it.dueForReview(now()) && it.id !in waiting }
            .sortedWith(compareBy({ it.availableAt }, { it.id }))
        if (due.isEmpty()) return@serialized emptyOrUnreachable(sync)

        val ids = due.map { it.subjectId }.distinct()
        val subjects = when (val read = api.getSubjectsInChunks(ids, token, ::decodeReviewSubjectCollection)) {
            is ChunkedRead.Complete -> read.items
            ChunkedRead.Unauthorized -> return@serialized WaniKaniReviewQueue.AuthRejected
            is ChunkedRead.Failed -> return@serialized WaniKaniReviewQueue.Unreachable(read.failure, read.retryAfterSeconds)
        }
        noteLevels(account, snapshot, subjects.associate { it.subjectId to it.level })

        val byId = subjects.associateBy { it.subjectId }
        val items = due.mapNotNull { assignment ->
            byId[assignment.subjectId]?.copy(assignmentId = assignment.id, availableAt = assignment.availableAt)
        }
        if (items.isEmpty()) WaniKaniReviewQueue.Empty else WaniKaniReviewQueue.Available(items, offline = sync is Sync.Failed)
    }

    /**
     * An empty queue is an answer about the account, so it is only given from a copy that was just
     * brought up to date: when the sync failed, the stored copy having nothing due proves nothing
     * about now, and the failure is reported instead.
     */
    private fun emptyOrUnreachable(sync: Sync): WaniKaniReviewQueue =
        if (sync is Sync.Failed) WaniKaniReviewQueue.Unreachable(sync.failure, sync.retryAfterSeconds)
        else WaniKaniReviewQueue.Empty

    private fun lessonsEmptyOrUnreachable(sync: Sync): WaniKaniLessonQueue =
        if (sync is Sync.Failed) WaniKaniLessonQueue.Unreachable(sync.failure, sync.retryAfterSeconds)
        else WaniKaniLessonQueue.Empty

    /** What bringing the assignment copy up to date answered. */
    private sealed interface Sync {
        data class Synced(val snapshot: AssignmentSnapshot) : Sync
        data object AuthRejected : Sync
        data class Failed(val failure: WaniKaniFailure, val retryAfterSeconds: Long?, val stored: AssignmentSnapshot?) : Sync
    }

    /**
     * Brings the account's assignment copy up to date: every page of `GET /assignments` - all of them
     * the first time, only what changed since the newest `data_updated_at` seen after that - merged
     * into the stored records by assignment id.
     *
     * Fail-closed: a read that cannot reach its last page (a failing page, a cap hit, a body that is
     * not a collection) writes nothing and moves the marker nowhere, so a truncated read is never
     * mistaken for a complete one. The copy that was there stays, and comes back in [Sync.Failed].
     */
    private suspend fun syncAssignments(token: String, account: File): Sync {
        val assignments = WaniKaniAssignmentStore(File(account, ASSIGNMENTS))
        val stored = assignments.read()
        val query = stored?.updatedAfter?.let { listOf("updated_after" to it) } ?: emptyList()
        val pages = when (val read = api.getAllPages("assignments", query, token)) {
            is PagedRead.Complete -> read.bodies
            PagedRead.Unauthorized -> return Sync.AuthRejected
            is PagedRead.Failed -> return Sync.Failed(read.failure, read.retryAfterSeconds, stored)
        }
        val changed = ArrayList<StoredAssignment>()
        var newest: String? = null
        for (body in pages) {
            val page = decodeAssignmentPage(body) ?: return Sync.Failed(WaniKaniFailure.MALFORMED, null, stored)
            changed.addAll(page.assignments)
            newest = laterInstant(newest, page.newestUpdate)
        }
        val base = stored ?: AssignmentSnapshot(null, 0L, emptyMap())
        val merged = base.merged(changed, newest, now())
        // A copy that could not be saved still answers this queue; the marker is not advanced on disk,
        // so the next sync asks again from the old one.
        synchronized(WaniKaniFiles.lock) { assignments.write(merged) }
        return Sync.Synced(merged)
    }

    private fun laterInstant(a: String?, b: String?): String? {
        if (a == null) return b
        if (b == null) return a
        return if ((parseInstant(b) ?: 0L) > (parseInstant(a) ?: 0L)) b else a
    }

    /** Remembers the level of each subject a queue was built from, so a status can be gated by it later. */
    private fun noteLevels(account: File, snapshot: AssignmentSnapshot, levels: Map<Int, Int>) {
        val changed = snapshot.assignments.values.filter { a ->
            val level = levels[a.subjectId] ?: return@filter false
            level > 0 && a.level != level
        }
        if (changed.isEmpty()) return
        val updated = LinkedHashMap(snapshot.assignments)
        for (a in changed) updated[a.id] = a.copy(level = levels.getValue(a.subjectId))
        synchronized(WaniKaniFiles.lock) {
            val assignments = WaniKaniAssignmentStore(File(account, ASSIGNMENTS))
            // Re-read under the lock: a sync that finished since may have newer records than [snapshot].
            val current = assignments.read() ?: snapshot
            val merged = LinkedHashMap(current.assignments)
            for (a in changed) merged[a.id]?.let { merged[a.id] = it.copy(level = levels.getValue(a.subjectId)) }
            assignments.write(current.copy(assignments = merged))
        }
    }

    /**
     * Sends one finished review back: how many times the meaning and the reading were answered
     * incorrectly - zero and zero for an item answered right first time - which is all WaniKani's
     * `POST /reviews` takes.
     *
     * A subject id or a count that cannot be sent is refused as [WaniKaniFailure.MALFORMED] without a
     * request: a review for subject 0, or a negative number of wrong answers, is the caller's own bug
     * and there is nothing for WaniKani to answer about it.
     */
    suspend fun submitReview(
        subjectId: Int,
        incorrectMeaningAnswers: Int,
        incorrectReadingAnswers: Int
    ): WaniKaniReviewSubmission = serialized {
        if (subjectId <= 0 || incorrectMeaningAnswers < 0 || incorrectReadingAnswers < 0) {
            return@serialized WaniKaniReviewSubmission.Unreachable(WaniKaniFailure.MALFORMED)
        }
        val token = credentials.read() ?: return@serialized WaniKaniReviewSubmission.NeedsToken
        val body = "{\"review\":{" +
            "\"subject_id\":$subjectId," +
            "\"incorrect_meaning_answers\":$incorrectMeaningAnswers," +
            "\"incorrect_reading_answers\":$incorrectReadingAnswers}}"
        when (val fetch = api.post("reviews", body, token)) {
            is WaniKaniFetch.Body -> WaniKaniReviewSubmission.Submitted
            WaniKaniFetch.Unauthorized -> WaniKaniReviewSubmission.AuthRejected
            WaniKaniFetch.NotFound -> WaniKaniReviewSubmission.Unreachable(WaniKaniFailure.SERVER)
            is WaniKaniFetch.Failed -> WaniKaniReviewSubmission.Unreachable(
                fetch.failure,
                fetch.retryAfterSeconds
            )
        }
    }

    /**
     * The subjects waiting to be learned, asked of WaniKani every time and kept nowhere: the same two
     * requests the review queue makes, against the lessons filter, then joined and ordered the way
     * WaniKani presents them - by level, then by the subject's own lesson position.
     *
     * Subjects above the subscription's granted level are dropped rather than shown, because the API
     * rejects a lesson above it; when every waiting lesson is above it, the queue is
     * [WaniKaniLessonQueue.Locked] rather than empty. A malformed body is [WaniKaniFailure.MALFORMED],
     * never an empty queue: an empty queue is an answer about the account.
     *
     * The subjects a lesson is taught from - its components, and for a kanji the words it is used in -
     * are resolved for the first batch only, in one extra request that may fail without failing the
     * queue; see [enrichLessonItems].
     */
    suspend fun lessonsQueue(dailyBudget: Int = NO_LESSON_BUDGET): WaniKaniLessonQueue = serialized {
        val token = credentials.read() ?: return@serialized WaniKaniLessonQueue.NeedsToken
        val account = WaniKaniFiles.accountDir(store.root, token)
        when (val read = readLessonItems(token, account)) {
            is LessonItems.Terminal -> read.queue
            is LessonItems.Items -> {
                // The batch is the account's own size - best-effort, from the same GET /user the
                // entitlement comes from - still capped by what is left of the daily goal, and
                // arranged so it is not all vocabulary when a radical or kanji is waiting.
                val size = lessonBatchSize(accountLessonBatch(token), dailyBudget)
                val arranged = arrangeLessonBatch(read.items, size)
                WaniKaniLessonQueue.Available(
                    enrichLessonItems(arranged, token, entitlementLevel(), size.coerceAtLeast(1)),
                    offline = read.offline,
                    batchSize = size
                )
            }
        }
    }

    /** What reading the lesson queue produced before a batch is cut from it. */
    private sealed interface LessonItems {
        /** The queue is already answered: empty, locked, unreachable or needs a token. */
        data class Terminal(val queue: WaniKaniLessonQueue) : LessonItems

        /** The granted subjects waiting, in WaniKani's lesson order. */
        data class Items(val items: List<WaniKaniLessonItem>, val offline: Boolean) : LessonItems
    }

    /**
     * The lesson queue as WaniKani orders it: the assignments synced, the waiting ones resolved
     * through `GET /subjects`, and what the subscription does not grant left out.
     */
    private suspend fun readLessonItems(token: String, account: File): LessonItems {
        val sync = syncAssignments(token, account)
        val snapshot = when (sync) {
            is Sync.Synced -> sync.snapshot
            Sync.AuthRejected -> return LessonItems.Terminal(WaniKaniLessonQueue.AuthRejected)
            is Sync.Failed -> sync.stored ?: return LessonItems.Terminal(
                WaniKaniLessonQueue.Unreachable(sync.failure, sync.retryAfterSeconds)
            )
        }
        val waiting = snapshot.assignments.values.filter { it.waitingForLesson() }
        if (waiting.isEmpty()) return LessonItems.Terminal(lessonsEmptyOrUnreachable(sync))

        val assignmentIds = waiting.associate { it.subjectId to it.id }
        val subjects = when (
            val read = api.getSubjectsInChunks(assignmentIds.keys.toList(), token) {
                decodeLessonSubjectCollection(it, assignmentIds)
            }
        ) {
            is ChunkedRead.Complete -> read.items
            ChunkedRead.Unauthorized -> return LessonItems.Terminal(WaniKaniLessonQueue.AuthRejected)
            is ChunkedRead.Failed -> return LessonItems.Terminal(
                WaniKaniLessonQueue.Unreachable(read.failure, read.retryAfterSeconds)
            )
        }
        noteLevels(account, snapshot, subjects.associate { it.subjectId to it.level })

        val maxLevel = entitlementLevel()
        val items = subjects.filter { it.level <= maxLevel }
            .sortedWith(compareBy({ it.level }, { it.lessonPosition }, { it.assignmentId }))
        return when {
            items.isNotEmpty() -> LessonItems.Items(items, offline = sync is Sync.Failed)
            subjects.isNotEmpty() -> LessonItems.Terminal(WaniKaniLessonQueue.Locked)
            else -> LessonItems.Terminal(WaniKaniLessonQueue.Empty)
        }
    }

    /**
     * The account's `lessons_batch_size`: read fresh from `GET /user` (and the entitlement beside it
     * refreshed, as a reconnect would), or the last one stored when that read cannot be made. Null
     * when neither is known, which the batch rule reads as WaniKani's default.
     */
    private suspend fun accountLessonBatch(token: String): Int? = when (val check = verify(token)) {
        is Check.Ok -> {
            store.saveEntitlement(check.entitlement)
            check.entitlement.lessonsBatchSize
        }
        else -> store.entitlement()?.lessonsBatchSize
    }

    /**
     * Brings an unfinished batch back: the saved subjects revalidated against the live queue, with
     * their teaching detail filled in. A subject started elsewhere is dropped and one still waiting is
     * kept (a start that was pending is simply sent again); a batch with nothing left is cleared and
     * answers [WaniKaniLessonResume.Gone]. A queue that cannot be read keeps the saved batch.
     */
    suspend fun resumeLesson(): WaniKaniLessonResume = serialized {
        val token = credentials.read() ?: return@serialized WaniKaniLessonResume.NeedsToken
        val account = WaniKaniFiles.accountDir(store.root, token)
        val saves = WaniKaniLessonResumeStore(File(stateAccountDir(token), LESSON_RESUME))
        val saved = saves.read() ?: return@serialized WaniKaniLessonResume.Gone
        when (val read = readLessonItems(token, account)) {
            is LessonItems.Terminal -> when (val queue = read.queue) {
                WaniKaniLessonQueue.AuthRejected -> WaniKaniLessonResume.AuthRejected
                WaniKaniLessonQueue.NeedsToken -> WaniKaniLessonResume.NeedsToken
                is WaniKaniLessonQueue.Unreachable ->
                    WaniKaniLessonResume.Unreachable(queue.failure, queue.retryAfterSeconds)
                else -> {
                    saves.clear()
                    WaniKaniLessonResume.Gone
                }
            }
            is LessonItems.Items -> {
                val revised = reviseSavedLesson(saved, read.items)
                if (revised == null) {
                    saves.clear()
                    WaniKaniLessonResume.Gone
                } else {
                    val detailed = enrichLessonItems(revised.items, token, entitlementLevel(), revised.items.size)
                    WaniKaniLessonResume.Ready(
                        revised.copy(items = detailed),
                        remaining = read.items.size - revised.items.size,
                        offline = read.offline
                    )
                }
            }
        }
    }

    /** Keeps [saved] as the account's unfinished batch; false when it could not be written. */
    fun saveLessonProgress(saved: WaniKaniSavedLesson): Boolean {
        val token = credentials.read() ?: return false
        return WaniKaniLessonResumeStore(File(stateAccountDir(token), LESSON_RESUME)).write(saved)
    }

    /** Forgets the account's unfinished batch. */
    fun clearLessonProgress(): Boolean {
        val token = credentials.read() ?: return true
        return WaniKaniLessonResumeStore(File(stateAccountDir(token), LESSON_RESUME)).clear()
    }

    /**
     * What the hub's lessons row needs, from the device alone - no request: the Apprentice count in
     * the local assignment copy against [apprenticeLimit] (0 is off), the account's batch size as last
     * read, and the unfinished batch. Null when no token is configured.
     */
    fun lessonOverview(apprenticeLimit: Int): WaniKaniLessonOverview? {
        val token = credentials.read() ?: return null
        val account = WaniKaniFiles.accountDir(store.root, token)
        val snapshot = WaniKaniAssignmentStore(File(account, ASSIGNMENTS)).read()
        return WaniKaniLessonOverview(
            gate = WaniKaniLessonGate(apprenticeCount(snapshot?.assignments?.values ?: emptyList()), apprenticeLimit),
            batchSize = store.entitlement()?.lessonsBatchSize ?: DEFAULT_LESSON_BATCH,
            saved = WaniKaniLessonResumeStore(File(stateAccountDir(token), LESSON_RESUME)).read()
        )
    }

    /**
     * Fills the teaching detail of the first [count] items - their components' characters
     * and names, and, for a kanji, the vocabulary words it is used in - from one `GET /subjects`
     * request; the items after the batch are returned exactly as they came in.
     *
     * Only the batch is resolved because only the batch is taught: WaniKani starts a lesson for every
     * subject up to the account's batch size, and Saten finishes them together, so the rest of the
     * queue would be detail nobody sees. The request is bounded by the ids the batch actually names.
     *
     * This request is an extra, and failing it never fails the queue: the reader can still learn the
     * subject from its meanings and readings, with a composition chip reduced to its bare id and no
     * "Used in" list, which is how a lesson looked before this detail existed. A component or word
     * above the granted level is left out for the same reason the subject itself would be.
     */
    private suspend fun enrichLessonItems(
        items: List<WaniKaniLessonItem>,
        token: String,
        maxLevel: Int,
        count: Int
    ): List<WaniKaniLessonItem> {
        val batch = items.take(count)
        val ids = batch.flatMap { item -> item.components.map { it.id } + item.amalgamationIds }.distinct()
        if (ids.isEmpty()) return items
        val read = api.getSubjectsInChunks(ids, token, ::decodeSubjectBriefs)
        if (read !is ChunkedRead.Complete) return items
        val briefs = read.items.associateBy { it.id }
        val detailed = batch.map { item ->
            item.copy(
                components = item.components.map { component ->
                    val brief = briefs[component.id]
                    if (brief == null || brief.level > maxLevel) {
                        component
                    } else {
                        WaniKaniComponent(component.id, brief.characters, brief.primaryMeaning)
                    }
                },
                relatedWords = relatedWordsOf(item, briefs, maxLevel)
            )
        }
        return detailed + items.drop(count)
    }

    /**
     * The words a kanji is taught as being used in: its amalgamations that are vocabulary words with
     * characters to draw and within the subscription's grant, lowest level first, at most five.
     *
     * A word above the grant is dropped rather than shown, for the same reason the lesson itself
     * would be. Only a kanji has any: a radical is used in kanji, which are not words, and a
     * vocabulary word is itself what a kanji's list holds.
     */
    private fun relatedWordsOf(
        item: WaniKaniLessonItem,
        briefs: Map<Int, WaniKaniSubjectBrief>,
        maxLevel: Int
    ): List<WaniKaniRelatedWord> {
        if (item.type != "kanji") return emptyList()
        return item.amalgamationIds
            .mapNotNull { briefs[it] }
            .filter { it.type == "vocabulary" && it.level <= maxLevel && it.characters != null }
            .sortedWith(compareBy({ it.level }, { it.id }))
            .take(LESSON_DETAIL_LIMIT)
            .map { WaniKaniRelatedWord(it.characters.orEmpty(), it.primaryReading, it.primaryMeaning) }
    }

    /**
     * Starts one lesson: `PUT /assignments/<id>/start`, the only documented way to finish one, which
     * moves the assignment out of the lessons queue and into the review queue. A lesson quiz is never
     * sent as a review, so this is a different write from [submitReview] and takes the assignment id
     * rather than the subject id.
     *
     * An id that cannot be sent is refused as [WaniKaniFailure.MALFORMED] without a request: a lesson
     * for assignment 0 is the caller's own bug.
     */
    suspend fun startLesson(assignmentId: Int): WaniKaniLessonStart = serialized {
        if (assignmentId <= 0) return@serialized WaniKaniLessonStart.Unreachable(WaniKaniFailure.MALFORMED)
        val token = credentials.read() ?: return@serialized WaniKaniLessonStart.NeedsToken
        when (val fetch = api.put("assignments/$assignmentId/start", "{}", token)) {
            is WaniKaniFetch.Body -> WaniKaniLessonStart.Started
            WaniKaniFetch.Unauthorized -> WaniKaniLessonStart.AuthRejected
            WaniKaniFetch.NotFound -> WaniKaniLessonStart.Unreachable(WaniKaniFailure.SERVER)
            is WaniKaniFetch.Failed -> WaniKaniLessonStart.Unreachable(
                fetch.failure,
                fetch.retryAfterSeconds
            )
        }
    }

    /**
     * Writes a finished review to the account's outbox *before* anything is sent, so an answer
     * survives the process being killed with the request in flight. Does not touch the network and
     * does not wait for one: it takes only the short file lock, never the lock a request holds.
     *
     * One row per assignment - finishing the same assignment again replaces its row.
     * [availableAtMillis] is the assignment's `available_at` as the queue reported it (0 if unknown),
     * which decides later whether `created_at` may be sent.
     */
    fun queueReview(
        assignmentId: Int,
        subjectId: Int,
        incorrectMeaningAnswers: Int,
        incorrectReadingAnswers: Int,
        completedAtMillis: Long,
        availableAtMillis: Long
    ): WaniKaniReviewQueued {
        if (assignmentId <= 0 || subjectId <= 0 || incorrectMeaningAnswers < 0 || incorrectReadingAnswers < 0 ||
            completedAtMillis <= 0
        ) {
            return WaniKaniReviewQueued.Failed(WaniKaniFailure.MALFORMED)
        }
        val token = credentials.read() ?: return WaniKaniReviewQueued.NeedsToken
        val outbox = outbox(token)
        val queued = outbox.enqueue(
            PendingReview(
                assignmentId, subjectId, incorrectMeaningAnswers, incorrectReadingAnswers,
                completedAtMillis, availableAtMillis.coerceAtLeast(0L)
            )
        )
        return if (queued) WaniKaniReviewQueued.Queued(outbox.read().pending.size)
        else WaniKaniReviewQueued.Failed(WaniKaniFailure.STORAGE)
    }

    /**
     * Sends the outbox's rows. One pass at a time ([drainLock]), and not under the lock a lookup holds,
     * so queueing the next answer never waits behind a slow request. Rows still inside their backoff
     * are left alone unless [force] - the reader pressing "Send again" - is set.
     */
    suspend fun drainReviewOutbox(force: Boolean): WaniKaniDrainResult = withContext(Dispatchers.IO) {
        drainLock.withLock {
            val token = credentials.read() ?: return@withLock WaniKaniDrainResult(
                WaniKaniDrainResult.Outcome.NEEDS_TOKEN, 0, 0, 0
            )
            val stateAccount = stateAccountDir(token)
            val result = WaniKaniReviewSender(api, WaniKaniOutbox(File(stateAccount, OUTBOX)), WaniKaniLedger(File(stateAccount, LEDGER)), now)
                .drain(token, force)
            WaniKaniDrainResult(
                WaniKaniDrainResult.Outcome.valueOf(result.outcome.name),
                result.sent, result.pending, result.rejected, result.failure, result.retryAfterSeconds
            )
        }
    }

    /** What the outbox holds; null when no token is configured. */
    fun reviewOutbox(): WaniKaniOutboxStatus? {
        val token = credentials.read() ?: return null
        val state = outbox(token).read()
        return WaniKaniOutboxStatus(
            pending = state.pending.size,
            rejected = state.rejected.map { WaniKaniRejectedReview(it.assignmentId, it.subjectId, it.completedAt, it.message) },
            authRejected = state.authRejected,
            lastError = state.pending.mapNotNull { it.lastError }.lastOrNull()
        )
    }

    /** Clears the rejected list the reader has seen. False when there is no token or the file could not be written. */
    fun clearRejectedReviews(): Boolean {
        val token = credentials.read() ?: return false
        return outbox(token).clearRejected()
    }

    /**
     * How each of [subjectIds] stands on the account, from the local copy alone - no request is made.
     * A subject with no assignment in the copy answers untracked. While the entitlement is restricted
     * (a free account, or a lapsed subscription) only a subject whose level is known and granted is
     * answered; the rest are returned untracked rather than from a copy that may predate the lapse.
     */
    fun subjectStatuses(subjectIds: List<Int>): WaniKaniSubjectStatuses {
        val token = credentials.read() ?: return WaniKaniSubjectStatuses(subjectIds.map(::untracked), null)
        val snapshot = WaniKaniAssignmentStore(File(WaniKaniFiles.accountDir(store.root, token), ASSIGNMENTS)).read()
            ?: return WaniKaniSubjectStatuses(subjectIds.map(::untracked), null)
        val maxLevel = entitlementLevel()
        val bySubject = HashMap<Int, StoredAssignment>(snapshot.assignments.size * 2)
        for (a in snapshot.assignments.values) if (!a.hidden) bySubject[a.subjectId] = a
        val statuses = subjectIds.map { id ->
            val a = bySubject[id]
            when {
                a == null -> untracked(id)
                maxLevel < WaniKaniEntitlement.MAX_LEVEL && (a.level <= 0 || a.level > maxLevel) -> untracked(id)
                else -> WaniKaniSubjectStatus(
                    subjectId = id, tracked = true, srsStage = a.srsStage, unlocked = a.unlockedAt > 0,
                    started = a.startedAt > 0, passed = a.passedAt > 0, burned = a.burnedAt > 0
                )
            }
        }
        return WaniKaniSubjectStatuses(statuses, snapshot.syncedAt.takeIf { it > 0 })
    }

    private fun untracked(id: Int) = WaniKaniSubjectStatus(id, false, 0, false, false, false, false)

    /**
     * How each kanji or word of a lookup stands on the account, from the local copy alone: the
     * assignment copy and the subject index are read from the account's own files (kept in memory
     * between lookups), and no request is ever made - this is the path the lookup overlay takes, and
     * it must never wait on the network. With no token, no copy or no match everything answers
     * [WaniKaniProgress.NOT_ON_WANIKANI], which the screens draw as no mark at all.
     */
    fun lookupProgress(requests: List<LookupProgressRequest>): LookupProgressResult {
        val token = credentials.read()
        if (token == null || requests.isEmpty()) {
            return LookupProgressResult(
                requests.map { LookupProgress(it, null, WaniKaniProgress.NOT_ON_WANIKANI, 0) }, null, 0L
            )
        }
        val account = WaniKaniFiles.accountDir(store.root, token)
        return LookupProgressResolver.resolve(
            account, File(account, ASSIGNMENTS), File(account, SUBJECT_INDEX), entitlementLevel(), requests
        )
    }

    /**
     * Brings the local copy that lookups are coloured from up to date: a delta sync of the
     * assignments (skipped when the copy was synced less than [maxAgeMillis] ago), then the subject
     * index - the characters of every subject an assignment points at - read a chunk at a time with
     * `GET /subjects?ids=`, at most [INDEX_FILL_CHUNKS] requests in one call, five to a lock hold so a
     * kanji page opened meanwhile is not kept waiting behind it. A pass that is cut short (a rate limit,
     * the network) keeps what it read and says how many subjects wait.
     *
     * The token is re-read between the steps: a disconnect (or another account) that happened
     * meanwhile stops the pass before it writes into files that are no longer this account's.
     */
    suspend fun syncLookupProgress(maxAgeMillis: Long): WaniKaniLookupSync {
        val first = serialized { syncAssignmentsForLookup(maxAgeMillis) }
        val (token, snapshot, start) = when (first) {
            is LookupAssignments.Ready -> Triple(first.token, first.snapshot, first.outcome)
            is LookupAssignments.Stop -> return first.result
        }
        val account = WaniKaniFiles.accountDir(store.root, token)
        val indexFile = File(account, SUBJECT_INDEX)
        val wanted = snapshot.assignments.values.filter { !it.hidden }.map { it.subjectId }.distinct()
        var used = 0
        var outcome = start
        var failure: WaniKaniFailure? = null
        var retry: Long? = null
        var remaining = 0
        while (true) {
            val step: IndexStep = serialized {
                if (credentials.read() != token) return@serialized IndexStep.Gone
                val index = SubjectIndexStore(indexFile).read()
                val before = index.size
                when (val fill = fillSubjectIndex(api, token, index, wanted, maxChunks = minOf(CHUNKS_PER_HOLD, INDEX_FILL_CHUNKS - used))) {
                    is IndexFill.AuthRejected -> IndexStep.Rejected
                    is IndexFill.Stopped -> {
                        saveIndex(indexFile, fill.index)
                        IndexStep.Halted(fill.index.size, fill.failure, fill.retryAfterSeconds)
                    }
                    is IndexFill.Done -> {
                        if (fill.index.size != before) saveIndex(indexFile, fill.index)
                        IndexStep.Progress(fill.index.size, fill.remaining, (fill.index.size - before + SUBJECT_CHUNK - 1) / SUBJECT_CHUNK)
                    }
                }
            }
            when (step) {
                IndexStep.Gone -> return WaniKaniLookupSync(WaniKaniLookupSync.Outcome.NEEDS_TOKEN, 0, 0, null)
                IndexStep.Rejected -> return WaniKaniLookupSync(WaniKaniLookupSync.Outcome.AUTH_REJECTED, 0, 0, snapshot.syncedAt.takeIf { it > 0 })
                is IndexStep.Halted -> {
                    failure = step.failure
                    retry = step.retryAfter
                    remaining = SubjectIndexStore(indexFile).read().missing(wanted).size
                    outcome = WaniKaniLookupSync.Outcome.FAILED
                    break
                }
                is IndexStep.Progress -> {
                    remaining = step.remaining
                    if (step.chunksRead > 0) {
                        outcome = if (outcome == WaniKaniLookupSync.Outcome.UP_TO_DATE) WaniKaniLookupSync.Outcome.SYNCED else outcome
                    }
                    used += maxOf(step.chunksRead, 1)
                    if (remaining == 0 || used >= INDEX_FILL_CHUNKS || step.chunksRead == 0) break
                }
            }
        }
        if (outcome != WaniKaniLookupSync.Outcome.FAILED && remaining > 0) outcome = WaniKaniLookupSync.Outcome.PARTIAL
        val indexed = SubjectIndexStore(indexFile).read().size
        return WaniKaniLookupSync(outcome, indexed, remaining, snapshot.syncedAt.takeIf { it > 0 }, failure, retry)
    }

    private sealed interface LookupAssignments {
        data class Ready(val token: String, val snapshot: AssignmentSnapshot, val outcome: WaniKaniLookupSync.Outcome) : LookupAssignments
        data class Stop(val result: WaniKaniLookupSync) : LookupAssignments
    }

    private sealed interface IndexStep {
        data object Gone : IndexStep
        data object Rejected : IndexStep
        data class Halted(val indexed: Int, val failure: WaniKaniFailure, val retryAfter: Long?) : IndexStep
        data class Progress(val indexed: Int, val remaining: Int, val chunksRead: Int) : IndexStep
    }

    private suspend fun syncAssignmentsForLookup(maxAgeMillis: Long): LookupAssignments {
        val token = credentials.read() ?: return LookupAssignments.Stop(
            WaniKaniLookupSync(WaniKaniLookupSync.Outcome.NEEDS_TOKEN, 0, 0, null)
        )
        val account = WaniKaniFiles.accountDir(store.root, token)
        val stored = WaniKaniAssignmentStore(File(account, ASSIGNMENTS)).read()
        if (stored != null && stored.syncedAt > 0 && now() - stored.syncedAt in 0 until maxAgeMillis) {
            return LookupAssignments.Ready(token, stored, WaniKaniLookupSync.Outcome.UP_TO_DATE)
        }
        return when (val sync = syncAssignments(token, account)) {
            is Sync.Synced -> {
                LookupProgressResolver.forget()
                LookupAssignments.Ready(token, sync.snapshot, WaniKaniLookupSync.Outcome.SYNCED)
            }
            Sync.AuthRejected -> LookupAssignments.Stop(WaniKaniLookupSync(WaniKaniLookupSync.Outcome.AUTH_REJECTED, 0, 0, null))
            is Sync.Failed -> sync.stored?.let {
                // The stored copy still answers and its index can still be filled; the failure is
                // reported so a caller can say the copy is not fresh.
                LookupAssignments.Ready(token, it, WaniKaniLookupSync.Outcome.FAILED)
            } ?: LookupAssignments.Stop(
                WaniKaniLookupSync(WaniKaniLookupSync.Outcome.FAILED, 0, 0, null, sync.failure, sync.retryAfterSeconds)
            )
        }
    }

    private fun saveIndex(file: File, index: SubjectIndex) {
        synchronized(WaniKaniFiles.lock) { SubjectIndexStore(file).write(index) }
        LookupProgressResolver.forget()
    }

    /** The ledger of accepted reviews, with reviews per local day; null when no token is configured. */
    fun reviewLedger(zone: ZoneId = ZoneId.systemDefault()): WaniKaniLedgerSummary? {
        val token = credentials.read() ?: return null
        val ledger = WaniKaniLedger(File(stateAccountDir(token), LEDGER))
        val snapshot = ledger.read()
        return WaniKaniLedgerSummary(
            total = snapshot.entries.size,
            perDay = ledger.perDay(zone),
            truncatedThrough = snapshot.truncatedThrough,
            dropped = snapshot.dropped
        )
    }

    private fun outbox(token: String) = WaniKaniOutbox(File(stateAccountDir(token), OUTBOX))

    /**
     * The account's folder under [stateDir], with any of its files an older build left in the cache
     * moved over first. The fingerprint is the token's, so after a reinstall and restore the same
     * token finds the same folder.
     */
    private fun stateAccountDir(token: String): File {
        val legacy = WaniKaniFiles.accountDir(store.root, token)
        val state = WaniKaniFiles.accountDir(stateDir, token)
        WaniKaniFiles.migrateAccountState(legacy, state, STATE_FILES)
        return state
    }

    /** The content behind one tap, from the cache when it is there and from WaniKani when it is not. */
    suspend fun lookup(target: WaniKaniTarget, refresh: Boolean): WaniKaniLookup = serialized {
        val token = credentials.read() ?: return@serialized WaniKaniLookup.NeedsToken
        val maxLevel = entitlementLevel()
        when (target) {
            is WaniKaniTarget.Kanji ->
                if (isSingleIdeograph(target.character)) lookupKanji(target.character, token, maxLevel, refresh)
                else WaniKaniLookup.NoEntry
            is WaniKaniTarget.Radical -> lookupRadical(target.id, token, maxLevel, refresh)
            is WaniKaniTarget.Vocabulary ->
                if (target.word.isNotBlank()) lookupVocabulary(target.word, token, maxLevel, refresh)
                else WaniKaniLookup.NoEntry
        }
    }

    /**
     * The kanji of [character], by slug: `types=kanji` plus `slugs=<character>` returns at most the
     * one subject WaniKani knows that character as.
     */
    private suspend fun lookupKanji(
        character: String,
        token: String,
        maxLevel: Int,
        refresh: Boolean
    ): WaniKaniLookup {
        val cachedId = store.index()[character]
        if (!refresh) {
            if (cachedId != null) {
                val cached = store.subject(cachedId)?.let { decodeSubjectResource(it) }
                if (cached != null && cached.subject is WaniKaniSubject.Kanji &&
                    cached.subject.character == character
                ) {
                    return fromCache(cached, maxLevel, stale = false)
                }
            } else if (isMissingFresh(store.missingCharacter(character))) {
                // WaniKani had no subject for this character when it was last asked, and that answer
                // is still young enough to trust: tapping it again costs no request.
                return WaniKaniLookup.NoEntry
            }
        }
        return when (val fetch = api.get("subjects", listOf("types" to "kanji", "slugs" to character), token)) {
            is WaniKaniFetch.Body -> {
                val subjects = decodeSubjectCollection(fetch.text)
                if (subjects == null) {
                    // A body that is not a collection is a failed answer, not "WaniKani has no such
                    // kanji": the reader has to be told to try again, not that nothing exists.
                    fromCacheOrFailure(cachedId, maxLevel, WaniKaniFailure.MALFORMED)
                } else {
                    val kanji = subjects.firstOrNull {
                        it.subject is WaniKaniSubject.Kanji && it.subject.character == character
                    }
                    when {
                        kanji == null -> {
                            store.putMissingCharacter(character, today())
                            WaniKaniLookup.NoEntry
                        }
                        kanji.level > maxLevel -> WaniKaniLookup.Restricted
                        else -> {
                            val writes = CacheWrites()
                            cache(kanji, writes)
                            refreshComponents(kanji, token, writes, refresh)
                            WaniKaniLookup.Available(
                                render(kanji, refetchImages = true, maxLevel, writes),
                                cached = false,
                                stale = false,
                                cacheFailure = writes.failure
                            )
                        }
                    }
                }
            }
            WaniKaniFetch.Unauthorized -> WaniKaniLookup.AuthRejected
            WaniKaniFetch.NotFound -> WaniKaniLookup.NoEntry
            is WaniKaniFetch.Failed -> fromCacheOrFailure(cachedId, maxLevel, fetch.failure)
        }
    }

    /**
     * The vocabulary (or kana vocabulary) of [word], by slug: `types=vocabulary,kana_vocabulary`
     * plus `slugs=<word>` returns at most the one word WaniKani knows with those characters.
     */
    private suspend fun lookupVocabulary(
        word: String,
        token: String,
        maxLevel: Int,
        refresh: Boolean
    ): WaniKaniLookup {
        val cachedId = store.vocabularyIndex()[word]
        if (!refresh) {
            if (cachedId != null) {
                val cached = store.subject(cachedId)?.let { decodeSubjectResource(it) }
                if (cached != null && cached.subject is WaniKaniSubject.Vocabulary &&
                    cached.subject.characters == word
                ) {
                    return fromCache(cached, maxLevel, stale = false)
                }
            } else if (isMissingFresh(store.missingVocabulary(word))) {
                return WaniKaniLookup.NoEntry
            }
        }
        val query = listOf("types" to "vocabulary,kana_vocabulary", "slugs" to word)
        return when (val fetch = api.get("subjects", query, token)) {
            is WaniKaniFetch.Body -> {
                val subjects = decodeSubjectCollection(fetch.text)
                if (subjects == null) {
                    fromCacheOrFailure(cachedId, maxLevel, WaniKaniFailure.MALFORMED)
                } else {
                    val vocabulary = subjects.firstOrNull {
                        it.subject is WaniKaniSubject.Vocabulary && it.subject.characters == word
                    }
                    when {
                        vocabulary == null -> {
                            store.putMissingVocabulary(word, today())
                            WaniKaniLookup.NoEntry
                        }
                        vocabulary.level > maxLevel -> WaniKaniLookup.Restricted
                        else -> {
                            val writes = CacheWrites()
                            cache(vocabulary, writes)
                            refreshComponents(vocabulary, token, writes, refresh)
                            WaniKaniLookup.Available(
                                render(vocabulary, refetchImages = true, maxLevel, writes),
                                cached = false,
                                stale = false,
                                cacheFailure = writes.failure
                            )
                        }
                    }
                }
            }
            WaniKaniFetch.Unauthorized -> WaniKaniLookup.AuthRejected
            WaniKaniFetch.NotFound -> WaniKaniLookup.NoEntry
            is WaniKaniFetch.Failed -> fromCacheOrFailure(cachedId, maxLevel, fetch.failure)
        }
    }

    /** A subject by id: the radical behind a component of a kanji that is already on screen. */
    private suspend fun lookupRadical(id: Int, token: String, maxLevel: Int, refresh: Boolean): WaniKaniLookup {
        if (!refresh) {
            val cached = store.subject(id)?.let { decodeSubjectResource(it) }
            if (cached != null && cached.subject is WaniKaniSubject.Radical) {
                return fromCache(cached, maxLevel, stale = false)
            }
            if (isMissingFresh(store.missingSubject(id))) return WaniKaniLookup.NoEntry
        }
        return when (val fetch = api.get("subjects/$id", emptyList(), token)) {
            is WaniKaniFetch.Body -> when (val body = decodeSubjectBody(fetch.text)) {
                SubjectBody.Malformed -> fromCacheOrFailure(id, maxLevel, WaniKaniFailure.MALFORMED)
                SubjectBody.NotASubject -> {
                    store.putMissingSubject(id, today())
                    WaniKaniLookup.NoEntry
                }
                is SubjectBody.Subject -> {
                    val subject = body.decoded
                    if (subject.subject !is WaniKaniSubject.Radical) {
                        store.putMissingSubject(id, today())
                        return WaniKaniLookup.NoEntry
                    }
                    when {
                        subject.level > maxLevel -> WaniKaniLookup.Restricted
                        else -> {
                            val writes = CacheWrites()
                            cache(subject, writes)
                            refreshComponents(subject, token, writes, refresh)
                            WaniKaniLookup.Available(
                                render(subject, refetchImages = true, maxLevel, writes),
                                cached = false,
                                stale = false,
                                cacheFailure = writes.failure
                            )
                        }
                    }
                }
            }
            WaniKaniFetch.Unauthorized -> WaniKaniLookup.AuthRejected
            WaniKaniFetch.NotFound -> {
                store.putMissingSubject(id, today())
                WaniKaniLookup.NoEntry
            }
            is WaniKaniFetch.Failed -> fromCacheOrFailure(id, maxLevel, fetch.failure)
        }
    }

    /**
     * The cached copy, when the subscription still allows it. A subject above the granted level is
     * [WaniKaniLookup.Restricted] even when it is sitting in the cache.
     */
    private suspend fun fromCache(cached: DecodedSubject, maxLevel: Int, stale: Boolean): WaniKaniLookup =
        if (cached.level > maxLevel) {
            WaniKaniLookup.Restricted
        } else {
            WaniKaniLookup.Available(
                render(cached, refetchImages = false, maxLevel, CacheWrites()),
                cached = true,
                stale = stale
            )
        }

    /**
     * The cached copy when a request failed - marked stale, and again only if the subscription still
     * allows it - or the failure itself when there is nothing cached to fall back on.
     */
    private suspend fun fromCacheOrFailure(cachedId: Int?, maxLevel: Int, failure: WaniKaniFailure): WaniKaniLookup {
        val cached = cachedId?.let { store.subject(it) }?.let { decodeSubjectResource(it) }
            ?: return WaniKaniLookup.Unreachable(failure)
        return fromCache(cached, maxLevel, stale = true)
    }

    /**
     * The highest level the account may be shown, from the entitlement of the last successful check.
     * No entitlement means no grant: an app whose cache has been cleared shows what a free account
     * may see until the user connects, never more.
     */
    private fun entitlementLevel(): Int =
        store.entitlement()?.maxLevelAt(now()) ?: WaniKaniEntitlement.FREE_LEVEL

    /** The day a not-found answer is stamped with. */
    private fun today(): Long = now() / MILLIS_PER_DAY

    /**
     * Whether a recorded not-found answer is still young enough to answer for. A stamp before the
     * epoch or in the future is not trustworthy - a hand-edited file, a clock that moved - and is
     * treated as no record at all, so the next tap asks WaniKani rather than hiding a subject that
     * may exist by then. WaniKani adds subjects over time, which is the whole reason for the TTL.
     */
    private fun isMissingFresh(epochDay: Long?): Boolean {
        if (epochDay == null) return false
        val today = today()
        return epochDay in 0..today && today - epochDay < MISSING_TTL_DAYS
    }

    /**
     * What `GET /user` says about the token and the subscription it belongs to. Nothing is written
     * here: the two callers decide what to persist, and what a failed write means.
     */
    private suspend fun verify(token: String): Check =
        when (val fetch = api.get("user", emptyList(), token)) {
            is WaniKaniFetch.Body -> {
                val entitlement = decodeEntitlement(fetch.text)
                if (entitlement == null) Check.Unavailable(WaniKaniFailure.MALFORMED) else Check.Ok(entitlement)
            }
            WaniKaniFetch.Unauthorized -> Check.InvalidToken
            WaniKaniFetch.NotFound -> Check.Unavailable(WaniKaniFailure.SERVER)
            is WaniKaniFetch.Failed -> Check.Unavailable(fetch.failure)
        }

    /** The result of checking a token, before anything has been stored. */
    private sealed interface Check {
        data class Ok(val entitlement: WaniKaniEntitlement) : Check
        data object InvalidToken : Check
        data class Unavailable(val failure: WaniKaniFailure) : Check
    }

    /**
     * Stores [decoded] and the character a kanji will be found by next time, reporting whether each
     * write reached the disk.
     *
     * What that means is the caller's decision: a subject that could not be saved is still shown, with
     * [WaniKaniLookup.Available.cacheFailure] set so the UI can say it will not be there offline,
     * while the writes that *are* the answer - the entitlement, on connect and reconnect - are
     * reported as [WaniKaniFailure.STORAGE] rather than served.
     */
    private fun cache(decoded: DecodedSubject, writes: CacheWrites) {
        writes.note(store.saveSubject(decoded.id, decoded.json))
        when (val subject = decoded.subject) {
            is WaniKaniSubject.Kanji -> writes.note(store.putIndex(subject.character, decoded.id))
            is WaniKaniSubject.Vocabulary -> writes.note(store.putVocabularyIndex(subject.characters, decoded.id))
            is WaniKaniSubject.Radical -> Unit
        }
    }

    /**
     * Fetches the component subjects of a freshly fetched kanji in one request, so its composition can
     * be drawn and tapped without a call per radical. Bounded by the kanji's own component ids.
     *
     * On an explicit refresh every component is fetched again - not only the missing ones - since a
     * radical's name or character may have changed since it was cached. Either way the kanji is shown
     * whatever this answers.
     */
    private suspend fun refreshComponents(
        decoded: DecodedSubject,
        token: String,
        writes: CacheWrites,
        refresh: Boolean
    ) {
        val subject = decoded.subject
        val ids = when (subject) {
            is WaniKaniSubject.Kanji -> subject.components.map { it.id }
            is WaniKaniSubject.Vocabulary -> subject.components.map { it.id }
            is WaniKaniSubject.Radical -> return
        }
        val wanted = if (refresh) ids else ids.filter { store.subject(it) == null }
        if (wanted.isEmpty()) return
        val fetch = api.get("subjects", listOf("ids" to wanted.joinToString(",")), token)
        if (fetch !is WaniKaniFetch.Body) return
        for (component in decodeSubjectCollection(fetch.text) ?: return) {
            writes.note(store.saveSubject(component.id, component.json))
        }
    }

    /**
     * The public subject for [decoded]: the image when it has no character to be drawn as, and, for a
     * kanji, its components resolved from the cache into chips.
     *
     * [refetchImages] is true only on the paths that have just talked to WaniKani - a first fetch, or
     * the refresh the user asked for - where an image is fetched again instead of being reused from
     * the cache forever; a failed fetch then keeps the cached copy. A cache read fetches nothing.
     *
     * Every write it makes is noted in [writes], so the answer can say when it could not be saved.
     */
    private suspend fun render(
        decoded: DecodedSubject,
        refetchImages: Boolean,
        maxLevel: Int,
        writes: CacheWrites
    ): WaniKaniSubject =
        when (val subject = decoded.subject) {
            is WaniKaniSubject.Radical ->
                subject.copy(svg = imageOf(subject.character, decoded.imageUrl, refetchImages, writes))
            is WaniKaniSubject.Kanji -> subject.copy(
                components = resolveComponents(subject.components, refetchImages, maxLevel, writes)
            )
            is WaniKaniSubject.Vocabulary -> subject.copy(
                components = resolveComponents(subject.components, refetchImages, maxLevel, writes)
            )
        }

    /** Fills each component in from the cache, keeping the bare id for one the grant does not cover. */
    private suspend fun resolveComponents(
        components: List<WaniKaniComponent>,
        refetchImages: Boolean,
        maxLevel: Int,
        writes: CacheWrites
    ): List<WaniKaniComponent> = components.map { component ->
        val cached = store.subject(component.id)?.let { decodeSubjectResource(it) }
        // A component shows its own level's name, so the subscription is checked against that subject
        // rather than assumed from the kanji or vocabulary that named it: the cache could hold a
        // component the account no longer grants, or a payload whose level differs from the one that
        // referenced it. The bare id is still a chip to tap.
        if (cached == null || cached.level > maxLevel) {
            component
        } else {
            if (refetchImages) prefetchImage(cached, writes)
            WaniKaniComponent(
                id = component.id,
                character = cached.subject.characterOrNull,
                name = cached.subject.primaryMeaning
            )
        }
    }

    /**
     * Caches the image of a component that has no character to be drawn as, while WaniKani is being
     * talked to anyway. Nothing can use the result now - a chip is a glyph and a name - but the
     * drill-down into that radical reads the cache and nothing else, so this is what gives it a
     * picture to draw on the first tap instead of on a refresh.
     */
    private suspend fun prefetchImage(decoded: DecodedSubject, writes: CacheWrites) {
        imageOf(decoded.subject.characterOrNull, decoded.imageUrl, refetch = true, writes)
    }

    /**
     * The SVG of a subject that has no character to be drawn as, or null when it has none, has a
     * character, or is not available.
     *
     * A cache read never touches the network, whatever it finds there: only a path that has just
     * talked to WaniKani may fetch an image, and it fetches to replace the copy it already holds -
     * falling back to that copy when the fetch fails, so a picture is never lost to a bad request.
     * A fetched image is returned whether or not it could be cached.
     */
    private suspend fun imageOf(
        character: String?,
        imageUrl: String?,
        refetch: Boolean,
        writes: CacheWrites
    ): String? {
        if (character != null || imageUrl == null) return null
        val cached = store.image(imageUrl)
        if (!refetch) return cached
        val fetch = api.getImage(imageUrl)
        if (fetch !is WaniKaniFetch.Body) return cached
        writes.note(store.saveImage(imageUrl, fetch.text))
        return fetch.text
    }

    /**
     * Runs [block] on [Dispatchers.IO], holding the one lock every lookup, connect and disconnect
     * passes through. A disconnect therefore waits for the request that is in flight and then clears
     * a cache nothing can write to afterwards; the price is that two taps in a row are answered one
     * after the other, which is what they already look like to a reader.
     */
    private suspend fun <T> serialized(block: suspend () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { block() } }

    private companion object {
        /**
         * One lock for the whole process: the repository builds a client per call, and the cache and
         * the credential they all share are what has to be protected.
         */
        val lock = Mutex()

        /**
         * Held by a pass over the outbox, and by a disconnect: one pass at a time, and no result is
         * written into files a disconnect has just deleted. Deliberately not [lock], so an answer can
         * be queued - and a lookup made - while a send is waiting on the network.
         */
        val drainLock = Mutex()

        const val ASSIGNMENTS = "assignments.json"
        const val OUTBOX = "outbox.json"
        const val LESSON_RESUME = "lesson-resume.json"
        const val LEDGER = "ledger.jsonl"
        const val LEDGER_META = "ledger.jsonl.meta"
        const val SUBJECT_INDEX = "subject-index.tsv"
        /** The account files that are user state, not cache: backed up, and moved out of the cache. */
        val STATE_FILES = listOf(OUTBOX, LEDGER, LEDGER_META, LESSON_RESUME)

        /** Subject chunks read per hold of the client lock, so a kanji page opened meanwhile waits a moment, not a sync. */
        const val CHUNKS_PER_HOLD = 5

        /**
         * How long a "WaniKani has no subject for this" answer is trusted. WaniKani keeps adding
         * subjects, so a not-found answer is a fact about the day it was observed rather than forever;
         * a cached subject never expires, since its content does not change.
         */
        const val MISSING_TTL_DAYS = 7L

        /** Milliseconds in a day: the granularity the not-found answers are stamped with. */
        const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000

        /**
         * How many lessons are taught as one batch: WaniKani's own default, and the number of subjects
         * whose composition and "Used in" words are resolved - and, for the same reason, how many
         * related words a kanji is given.
         */
        const val LESSON_DETAIL_LIMIT = 5
    }
}

/**
 * Whether [text] is a single ideographic character: exactly one code point - which may be outside the
 * basic plane, since 𠮷 is U+20BB7 and two `Char`s - and an ideograph rather than kana, a letter or
 * punctuation. Pure, so what a lookup accepts can be checked without a device.
 */
internal fun isSingleIdeograph(text: String): Boolean {
    if (text.isEmpty() || text.codePointCount(0, text.length) != 1) return false
    return Character.isIdeographic(text.codePointAt(0))
}

/** The character a subject is drawn as, when it has one: only an image-only radical has none. */
private val WaniKaniSubject.characterOrNull: String?
    get() = when (this) {
        is WaniKaniSubject.Kanji -> character
        is WaniKaniSubject.Radical -> character
        is WaniKaniSubject.Vocabulary -> characters
    }

/**
 * Whether every write on one lookup's path reached the disk. The answer carries the result, as
 * [WaniKaniLookup.Available.cacheFailure], so a subject that could not be saved is never promised as
 * available offline - which is the one promise the cache exists to keep.
 */
private class CacheWrites {

    private var failed = false

    fun note(saved: Boolean) {
        if (!saved) failed = true
    }

    val failure: WaniKaniFailure? get() = if (failed) WaniKaniFailure.STORAGE else null
}
