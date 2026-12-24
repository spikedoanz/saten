/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

/** What queueing a finished review answered. */
sealed interface WaniKaniReviewQueued {

    /** The review is on the disk, to be sent when it can be; [pending] rows now wait, this one included. */
    data class Queued(val pending: Int) : WaniKaniReviewQueued

    /** No token is configured, so there is no account to queue the review for. */
    data object NeedsToken : WaniKaniReviewQueued

    /** The review could not be queued: [failure] says why (a bad id, or a disk that refused it). */
    data class Failed(val failure: WaniKaniFailure) : WaniKaniReviewQueued
}

/** A review WaniKani refused for good, for the UI to show until the reader clears it. */
data class WaniKaniRejectedReview(
    val assignmentId: Int,
    val subjectId: Int,
    /** When the subject was finished, epoch milliseconds. */
    val completedAt: Long,
    val message: String
)

/** What the outbox holds right now. */
data class WaniKaniOutboxStatus(
    val pending: Int,
    val rejected: List<WaniKaniRejectedReview>,
    /** True when the last send was refused for the token: the reader has to reconnect. */
    val authRejected: Boolean,
    /** The most recent failure a waiting review is carrying, or null. */
    val lastError: String?
)

/** What one pass over the outbox answered; see [OutboxDrain.Outcome]. */
data class WaniKaniDrainResult(
    val outcome: Outcome,
    val sent: Int,
    val pending: Int,
    val rejected: Int,
    val failure: WaniKaniFailure? = null,
    val retryAfterSeconds: Long? = null
) {
    enum class Outcome { IDLE, DRAINED, WAITING, AUTH_REJECTED, FAILED, NEEDS_TOKEN }
}

/** The review ledger as the UI asks for it. */
data class WaniKaniLedgerSummary(
    /** Reviews the ledger holds. */
    val total: Int,
    /** Reviews per local calendar day, `YYYY-MM-DD` to count, oldest day first. */
    val perDay: List<Pair<String, Int>>,
    /** Reviews credited at or before this instant (epoch ms) may be missing: the cap cut them. Null if none was cut. */
    val truncatedThrough: Long?,
    val dropped: Long
)
