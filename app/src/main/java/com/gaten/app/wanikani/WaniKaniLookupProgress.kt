/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import java.io.File

/**
 * Where a kanji or a word stands on the connected WaniKani account, as the lookup shows it: the same
 * groups the Analytics SRS spread uses (Apprentice 1-4, Guru 5-6, Master 7, Enlightened 8, Burned 9),
 * plus the two states before a first review and the honest "no information".
 *
 * [wire] is what crosses the React Native bridge and [label] is the words a screen reader and the
 * kanji page say. The ladder is ordered by how well known the subject is, which is what the mark's
 * strength follows; the mark is never the only carrier of the meaning, the label always is.
 */
enum class WaniKaniProgress(val wire: String, val label: String) {
    /** No assignment for it in the local copy: not on the account, or not synced yet. No mark. */
    NOT_ON_WANIKANI("none", "Not on WaniKani"),

    /** An assignment exists but the subject is still locked. No mark. */
    LOCKED("locked", "Locked"),

    /** Unlocked, its lesson not started. */
    LESSON("lesson", "Lesson pending"),
    APPRENTICE("apprentice", "Apprentice"),
    GURU("guru", "Guru"),
    MASTER("master", "Master"),
    ENLIGHTENED("enlightened", "Enlightened"),
    BURNED("burned", "Burned")
}

/** The bucket of [status], or [WaniKaniProgress.NOT_ON_WANIKANI] for a subject the copy does not track. */
fun progressOf(status: WaniKaniSubjectStatus?): WaniKaniProgress {
    if (status == null || !status.tracked) return WaniKaniProgress.NOT_ON_WANIKANI
    if (status.burned || status.srsStage >= 9) return WaniKaniProgress.BURNED
    return when {
        status.srsStage >= 8 -> WaniKaniProgress.ENLIGHTENED
        status.srsStage == 7 -> WaniKaniProgress.MASTER
        status.srsStage >= 5 -> WaniKaniProgress.GURU
        status.srsStage >= 1 -> WaniKaniProgress.APPRENTICE
        !status.unlocked -> WaniKaniProgress.LOCKED
        else -> WaniKaniProgress.LESSON
    }
}

/** What a lookup asks about: one kanji tile, or the headword of a vocabulary match. */
enum class LookupSubjectKind { KANJI, WORD }

data class LookupProgressRequest(val kind: LookupSubjectKind, val text: String)

data class LookupProgress(
    val request: LookupProgressRequest,
    /** The WaniKani subject it was matched to, or null when none of the account's subjects is written so. */
    val subjectId: Int?,
    val progress: WaniKaniProgress,
    val srsStage: Int
)

data class LookupProgressResult(
    val items: List<LookupProgress>,
    /** When the local copy was last brought up to date, epoch milliseconds; null when it never was. */
    val syncedAt: Long?,
    /** How long resolving took, for the latency log. Nothing in it is a request: it is all local files. */
    val resolveNanos: Long
)

/** What [WaniKaniClient.syncLookupProgress] answered. */
data class WaniKaniLookupSync(
    val outcome: Outcome,
    /** Subjects the index can resolve now. */
    val indexed: Int,
    /** Subjects an assignment points at that the index still waits to read (the pass hit its cap). */
    val remaining: Int,
    val syncedAt: Long?,
    val failure: WaniKaniFailure? = null,
    val retryAfterSeconds: Long? = null
) {
    enum class Outcome { UP_TO_DATE, SYNCED, PARTIAL, FAILED, AUTH_REJECTED, NEEDS_TOKEN }
}

/**
 * Resolves lookups against the local copy, and remembers the parsed copy between lookups.
 *
 * A lookup must never wait on the network, and should not re-parse a few thousand rows every time the
 * sheet opens either: the parsed assignments and index are kept in memory and reused until one of the
 * two files changes (a sync wrote it, or a disconnect deleted it). The key includes the account's own
 * folder, whose name is the token's digest, so another account never reads this one's rows.
 */
internal object LookupProgressResolver {

    private class Loaded(
        val account: File,
        val assignmentsStamp: String,
        val indexStamp: String,
        val snapshot: AssignmentSnapshot?,
        val index: SubjectIndex
    ) {
        val bySubject: Map<Int, StoredAssignment> by lazy {
            val map = HashMap<Int, StoredAssignment>((snapshot?.assignments?.size ?: 0) * 2)
            snapshot?.assignments?.values?.forEach { if (!it.hidden) map[it.subjectId] = it }
            map
        }
    }

    @Volatile
    private var loaded: Loaded? = null

    fun resolve(
        account: File,
        assignmentsFile: File,
        indexFile: File,
        maxLevel: Int,
        requests: List<LookupProgressRequest>,
        clock: () -> Long = System::nanoTime
    ): LookupProgressResult {
        val started = clock()
        val state = load(account, assignmentsFile, indexFile)
        val items = requests.map { request ->
            val id = when (request.kind) {
                LookupSubjectKind.KANJI -> state.index.kanjiId(request.text)
                LookupSubjectKind.WORD -> state.index.wordId(request.text)
            }
            val assignment = id?.let { state.bySubject[it] }
            if (id == null || assignment == null) {
                LookupProgress(request, id, WaniKaniProgress.NOT_ON_WANIKANI, 0)
            } else {
                val level = assignment.level.takeIf { it > 0 } ?: state.index.subjects[id]?.level ?: 0
                // The same gate as `subjectStatuses`: a restricted entitlement is only answered for a
                // subject whose level is known and granted.
                if (maxLevel < WaniKaniEntitlement.MAX_LEVEL && (level <= 0 || level > maxLevel)) {
                    LookupProgress(request, id, WaniKaniProgress.NOT_ON_WANIKANI, 0)
                } else {
                    val status = WaniKaniSubjectStatus(
                        subjectId = id, tracked = true, srsStage = assignment.srsStage,
                        unlocked = assignment.unlockedAt > 0, started = assignment.startedAt > 0,
                        passed = assignment.passedAt > 0, burned = assignment.burnedAt > 0
                    )
                    LookupProgress(request, id, progressOf(status), assignment.srsStage)
                }
            }
        }
        return LookupProgressResult(items, state.snapshot?.syncedAt?.takeIf { it > 0 }, clock() - started)
    }

    /** Forgets the parsed copy; the next lookup reads the files again. */
    fun forget() {
        loaded = null
    }

    private fun load(account: File, assignmentsFile: File, indexFile: File): Loaded {
        val assignmentsStamp = stamp(assignmentsFile)
        val indexStamp = stamp(indexFile)
        loaded?.let {
            if (it.account == account && it.assignmentsStamp == assignmentsStamp && it.indexStamp == indexStamp) return it
        }
        val fresh = Loaded(
            account, assignmentsStamp, indexStamp,
            WaniKaniAssignmentStore(assignmentsFile).read(), SubjectIndexStore(indexFile).read()
        )
        loaded = fresh
        return fresh
    }

    private fun stamp(file: File): String = if (file.isFile) "${file.lastModified()}:${file.length()}" else "-"
}
