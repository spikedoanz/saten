/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * A finished review that is on the disk but not yet at WaniKani.
 *
 * It is written here *before* anything is sent, so an app killed with the answer in flight loses
 * nothing. One row per assignment: finishing the same assignment again replaces the row, never adds
 * a second.
 */
internal data class PendingReview(
    val assignmentId: Int,
    val subjectId: Int,
    val incorrectMeaning: Int,
    val incorrectReading: Int,
    /** When the subject was really finished, epoch milliseconds: what `created_at` says. */
    val completedAt: Long,
    /** The assignment's `available_at` when the review was queued; 0 when it was not known. */
    val availableAt: Long,
    val attempts: Int = 0,
    val lastError: String? = null,
    /** Not before this, epoch milliseconds: the backoff after a failed send. */
    val nextAttemptAt: Long = 0L,
    /** Identifies this row, so a result can tell it from a replacement queued while it was in flight. */
    val nonce: String = UUID.randomUUID().toString()
)

/** A review WaniKani refused for good; kept where the reader can see it until they clear it. */
internal data class RejectedReview(
    val assignmentId: Int,
    val subjectId: Int,
    val completedAt: Long,
    val message: String,
    val rejectedAt: Long
)

internal data class OutboxState(
    val pending: List<PendingReview>,
    val rejected: List<RejectedReview>,
    /** True when the last send was refused for the token: the reader has to reconnect. */
    val authRejected: Boolean
)

/**
 * The account's outbox file: pending rows, the rejected list, and the reconnect flag, in one JSON
 * document replaced atomically. Every edit is a read-modify-write under [WaniKaniFiles.lock], which
 * is held only around the file work - never around a request.
 */
internal class WaniKaniOutbox(private val file: File) {

    fun read(): OutboxState = synchronized(WaniKaniFiles.lock) { load() }

    /** Queues [row], replacing the row of the same assignment. False when it did not reach the disk. */
    fun enqueue(row: PendingReview): Boolean = edit { state ->
        state.copy(pending = state.pending.filter { it.assignmentId != row.assignmentId } + row)
    }

    /** Removes the row only if it is still [nonce]'s: a replacement queued mid-flight stays. */
    fun removeIfSame(nonce: String): Boolean = edit { state ->
        state.copy(pending = state.pending.filter { it.nonce != nonce }, authRejected = false)
    }

    /** Notes a send that failed for a reason that may pass; the row stays, its next attempt delayed. */
    fun recordFailure(nonce: String, error: String, nextAttemptAt: Long): Boolean = edit { state ->
        state.copy(
            pending = state.pending.map {
                if (it.nonce == nonce) it.copy(attempts = it.attempts + 1, lastError = error, nextAttemptAt = nextAttemptAt) else it
            }
        )
    }

    /** Moves the row to the rejected list - only if it is still the row that was sent. */
    fun reject(nonce: String, message: String, now: Long): Boolean = edit { state ->
        val row = state.pending.firstOrNull { it.nonce == nonce } ?: return@edit state
        state.copy(
            pending = state.pending.filter { it.nonce != nonce },
            rejected = (state.rejected + RejectedReview(row.assignmentId, row.subjectId, row.completedAt, message, now))
                .takeLast(MAX_REJECTED)
        )
    }

    /** Remembers (or forgets) that the token was refused, and what the row said about it. */
    fun markAuth(nonce: String, rejected: Boolean): Boolean = edit { state ->
        state.copy(
            authRejected = rejected,
            pending = if (rejected) {
                state.pending.map { if (it.nonce == nonce) it.copy(lastError = AUTH_ERROR) else it }
            } else {
                state.pending
            }
        )
    }

    fun clearRejected(): Boolean = edit { it.copy(rejected = emptyList()) }

    private fun edit(change: (OutboxState) -> OutboxState): Boolean = synchronized(WaniKaniFiles.lock) {
        val before = load()
        val after = change(before)
        if (after == before) true else store(after)
    }

    private fun load(): OutboxState {
        val text = WaniKaniFiles.read(file) ?: return EMPTY
        return try {
            val root = JSONObject(text)
            val pending = root.optJSONArray(PENDING)?.let { rows ->
                (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(::pendingOf) }
            } ?: emptyList()
            val rejected = root.optJSONArray(REJECTED)?.let { rows ->
                (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(::rejectedOf) }
            } ?: emptyList()
            OutboxState(pending, rejected, root.optBoolean(AUTH, false))
        } catch (e: JSONException) {
            EMPTY
        }
    }

    private fun store(state: OutboxState): Boolean {
        if (state.pending.isEmpty() && state.rejected.isEmpty() && !state.authRejected) {
            return !file.exists() || file.delete()
        }
        val root = JSONObject()
            .put(AUTH, state.authRejected)
            .put(
                PENDING,
                JSONArray().apply {
                    state.pending.forEach {
                        put(
                            JSONObject()
                                .put("assignmentId", it.assignmentId).put("subjectId", it.subjectId)
                                .put("im", it.incorrectMeaning).put("ir", it.incorrectReading)
                                .put("completedAt", it.completedAt).put("availableAt", it.availableAt)
                                .put("attempts", it.attempts).put("lastError", it.lastError ?: JSONObject.NULL)
                                .put("nextAttemptAt", it.nextAttemptAt).put("nonce", it.nonce)
                        )
                    }
                }
            )
            .put(
                REJECTED,
                JSONArray().apply {
                    state.rejected.forEach {
                        put(
                            JSONObject()
                                .put("assignmentId", it.assignmentId).put("subjectId", it.subjectId)
                                .put("completedAt", it.completedAt).put("message", it.message)
                                .put("rejectedAt", it.rejectedAt)
                        )
                    }
                }
            )
        return WaniKaniFiles.write(file, root.toString())
    }

    private fun pendingOf(o: JSONObject): PendingReview? {
        val assignmentId = o.optInt("assignmentId", 0)
        if (assignmentId <= 0) return null
        return PendingReview(
            assignmentId = assignmentId,
            subjectId = o.optInt("subjectId", 0),
            incorrectMeaning = o.optInt("im", 0),
            incorrectReading = o.optInt("ir", 0),
            completedAt = o.optLong("completedAt", 0L),
            availableAt = o.optLong("availableAt", 0L),
            attempts = o.optInt("attempts", 0),
            lastError = if (o.isNull("lastError")) null else o.optString("lastError"),
            nextAttemptAt = o.optLong("nextAttemptAt", 0L),
            nonce = o.optString("nonce").ifEmpty { UUID.randomUUID().toString() }
        )
    }

    private fun rejectedOf(o: JSONObject): RejectedReview? {
        val assignmentId = o.optInt("assignmentId", 0)
        if (assignmentId <= 0) return null
        return RejectedReview(
            assignmentId, o.optInt("subjectId", 0), o.optLong("completedAt", 0L),
            o.optString("message"), o.optLong("rejectedAt", 0L)
        )
    }

    companion object {
        const val AUTH_ERROR = "UNAUTHORIZED"
        private const val PENDING = "pending"
        private const val REJECTED = "rejected"
        private const val AUTH = "authRejected"
        private const val MAX_REJECTED = 200
        private val EMPTY = OutboxState(emptyList(), emptyList(), false)
    }
}

/** What one pass over the outbox did. */
internal data class OutboxDrain(
    val outcome: Outcome,
    /** Reviews WaniKani accepted during this pass. */
    val sent: Int,
    val pending: Int,
    val rejected: Int,
    val failure: WaniKaniFailure? = null,
    val retryAfterSeconds: Long? = null
) {
    enum class Outcome {
        /** Nothing was waiting. */
        IDLE,

        /** Everything that was due went through (or was refused for good). */
        DRAINED,

        /** Rows are waiting, but all of them are inside their backoff. */
        WAITING,

        /** The token was refused: rows stay, and the reader has to reconnect. */
        AUTH_REJECTED,

        /** A send failed for a reason that may pass: rows stay and are tried again later. */
        FAILED,

        /** No token is configured. */
        NEEDS_TOKEN
    }
}

/**
 * Sends the outbox's rows to WaniKani, one `POST /reviews` each.
 *
 * `created_at` is the time the reader really finished the subject, so a review done on a train and
 * sent at home is credited to the train - but WaniKani refuses one that is not after the assignment's
 * `available_at`, or that is too close to now, so it is only sent when it is strictly after
 * `available_at` and at least [CREATED_AT_MIN_AGE_MS] old; and a 422 that names `created_at` is
 * retried once without it. Any other 422 - or 409, or a vanished assignment - is a review that can
 * never be accepted as sent: it moves to the rejected list the UI shows, never silently dropped.
 *
 * A row is deleted only if it is still the row that was sent, and only after the ledger holds the
 * result; a failed send leaves it with a growing backoff, and a refused token leaves it and flags the
 * outbox so the UI offers Reconnect.
 */
internal class WaniKaniReviewSender(
    private val api: WaniKaniApi,
    private val outbox: WaniKaniOutbox,
    private val ledger: WaniKaniLedger,
    private val now: () -> Long
) {

    suspend fun drain(token: String, force: Boolean): OutboxDrain {
        var sent = 0
        val initial = outbox.read()
        if (initial.pending.isEmpty()) return summary(OutboxDrain.Outcome.IDLE, sent)
        val due = initial.pending.filter { force || it.nextAttemptAt <= now() }.sortedBy { it.completedAt }
        if (due.isEmpty()) return summary(OutboxDrain.Outcome.WAITING, sent)
        for (row in due) {
            when (val result = send(token, row)) {
                SendResult.Sent -> sent++
                SendResult.Rejected -> Unit
                SendResult.AuthRejected -> return summary(OutboxDrain.Outcome.AUTH_REJECTED, sent)
                is SendResult.Failed -> return summary(
                    OutboxDrain.Outcome.FAILED, sent, result.failure, result.retryAfterSeconds
                )
            }
        }
        return summary(OutboxDrain.Outcome.DRAINED, sent)
    }

    private sealed interface SendResult {
        data object Sent : SendResult
        data object Rejected : SendResult
        data object AuthRejected : SendResult
        data class Failed(val failure: WaniKaniFailure, val retryAfterSeconds: Long?) : SendResult
    }

    private suspend fun send(token: String, row: PendingReview): SendResult {
        val withCreatedAt = includeCreatedAt(row)
        var write = api.postReview(body(row, withCreatedAt), token)
        if (write is WaniKaniReviewWrite.Rejected && write.code == HTTP_UNPROCESSABLE && withCreatedAt &&
            write.text.contains("created_at", ignoreCase = true)
        ) {
            write = api.postReview(body(row, false), token)
        }
        return when (write) {
            is WaniKaniReviewWrite.Created -> {
                ledger.append(ledgerEntryOf(write.text, row))
                outbox.removeIfSame(row.nonce)
                SendResult.Sent
            }
            WaniKaniReviewWrite.Unauthorized -> {
                outbox.markAuth(row.nonce, true)
                SendResult.AuthRejected
            }
            WaniKaniReviewWrite.NotFound -> {
                outbox.reject(row.nonce, "WaniKani no longer has this assignment.", now())
                SendResult.Rejected
            }
            is WaniKaniReviewWrite.Rejected -> {
                outbox.reject(row.nonce, rejectionMessage(write), now())
                SendResult.Rejected
            }
            is WaniKaniReviewWrite.Failed -> {
                outbox.recordFailure(row.nonce, write.failure.name, now() + backoffMillis(row.attempts + 1, write.retryAfterSeconds))
                SendResult.Failed(write.failure, write.retryAfterSeconds)
            }
        }
    }

    private fun includeCreatedAt(row: PendingReview): Boolean =
        row.availableAt > 0 && row.completedAt > row.availableAt && now() - row.completedAt >= CREATED_AT_MIN_AGE_MS

    private fun body(row: PendingReview, withCreatedAt: Boolean): String {
        val review = JSONObject()
            .put("assignment_id", row.assignmentId)
            .put("incorrect_meaning_answers", row.incorrectMeaning)
            .put("incorrect_reading_answers", row.incorrectReading)
        if (withCreatedAt) review.put("created_at", java.time.Instant.ofEpochMilli(row.completedAt).toString())
        return JSONObject().put("review", review).toString()
    }

    /** The ledger record of an accepted review, from the response where it says, from the row where not. */
    private fun ledgerEntryOf(text: String, row: PendingReview): LedgerEntry {
        val root = try {
            JSONObject(text)
        } catch (e: JSONException) {
            JSONObject()
        }
        val data = root.optJSONObject("data") ?: JSONObject()
        val updated = root.optJSONObject("resources_updated")?.optJSONObject("assignment")?.optJSONObject("data")
        val ending = data.optInt("ending_srs_stage", updated?.optInt("srs_stage", -1) ?: -1)
        return LedgerEntry(
            reviewId = root.optInt("id", 0).takeIf { it > 0 },
            assignmentId = data.optInt("assignment_id", row.assignmentId).takeIf { it > 0 } ?: row.assignmentId,
            subjectId = data.optInt("subject_id", row.subjectId).takeIf { it > 0 } ?: row.subjectId,
            startingStage = data.optInt("starting_srs_stage", -1),
            endingStage = ending,
            incorrectMeaning = data.optInt("incorrect_meaning_answers", row.incorrectMeaning),
            incorrectReading = data.optInt("incorrect_reading_answers", row.incorrectReading),
            createdAt = parseInstant(data.optString("created_at", "")) ?: row.completedAt
        )
    }

    private fun rejectionMessage(write: WaniKaniReviewWrite.Rejected): String {
        val reason = try {
            JSONObject(write.text).optString("error").takeIf { it.isNotBlank() }
        } catch (e: JSONException) {
            null
        }
        return reason ?: "WaniKani refused this review (HTTP ${write.code})."
    }

    private fun summary(
        outcome: OutboxDrain.Outcome,
        sent: Int,
        failure: WaniKaniFailure? = null,
        retryAfterSeconds: Long? = null
    ): OutboxDrain {
        val state = outbox.read()
        return OutboxDrain(outcome, sent, state.pending.size, state.rejected.size, failure, retryAfterSeconds)
    }

    companion object {
        /** `created_at` must be at least this old to be sent, or WaniKani can refuse it as in the future. */
        const val CREATED_AT_MIN_AGE_MS = 15L * 60 * 1000
        private const val HTTP_UNPROCESSABLE = 422
        private const val BACKOFF_BASE_MS = 30_000L
        private const val BACKOFF_CAP_MS = 15L * 60 * 1000

        /** 30 s, 60 s, 2 min ... capped at 15 min; or WaniKani's own wait when it gave one. */
        fun backoffMillis(attempt: Int, retryAfterSeconds: Long?): Long {
            val own = BACKOFF_BASE_MS shl (attempt - 1).coerceIn(0, 10)
            return maxOf(minOf(own, BACKOFF_CAP_MS), (retryAfterSeconds ?: 0L) * 1000)
        }
    }
}
