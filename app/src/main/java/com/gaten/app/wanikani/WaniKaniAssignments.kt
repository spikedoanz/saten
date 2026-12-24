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
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * The account's assignments as the device keeps them: one small record per assignment, merged by
 * assignment id, brought up to date with `updated_after` instead of being read again in full.
 *
 * What a record keeps is what a queue and a status need and nothing else - the ids, the SRS stage and
 * the timestamps that say whether the subject is unlocked, started, passed, burned or due - never a
 * subject's content. The first sync is a full read; every later one asks only for what changed since
 * the newest `data_updated_at` the last one saw, and a changed assignment replaces its old record.
 */
internal data class StoredAssignment(
    val id: Int,
    val subjectId: Int,
    val srsStage: Int,
    /** When the assignment comes up for review, epoch milliseconds; 0 when it has no time. */
    val availableAt: Long,
    /** Epoch milliseconds, or 0 when the event has not happened. */
    val unlockedAt: Long,
    val startedAt: Long,
    val passedAt: Long,
    val burnedAt: Long,
    val hidden: Boolean,
    /** The subject's level, learned when a queue was built from it; 0 until then. Gates what is shown. */
    val level: Int = 0
) {
    /** True when a review of it can be done at [now]: started, not burned, not hidden, and due. */
    fun dueForReview(now: Long): Boolean =
        !hidden && startedAt > 0 && burnedAt == 0L && availableAt in 1..now

    /** True when its lesson is waiting: unlocked, not started, not hidden. */
    fun waitingForLesson(): Boolean = !hidden && unlockedAt > 0 && startedAt == 0L && burnedAt == 0L
}

/** One page of `GET /assignments`, decoded. */
internal data class AssignmentPage(
    val assignments: List<StoredAssignment>,
    /** The newest `data_updated_at` the page mentions (collection or item), as WaniKani wrote it. */
    val newestUpdate: String?
)

/**
 * The assignments of one `GET /assignments` page, hidden ones included (a record that has just become
 * hidden must replace the one that was not). Null when the body is not a collection at all.
 */
internal fun decodeAssignmentPage(text: String): AssignmentPage? {
    val root = try {
        JSONObject(text)
    } catch (e: JSONException) {
        return null
    }
    val items = root.optJSONArray("data") ?: return null
    val newest = NewestInstant()
    newest.note(root.optString("data_updated_at", ""))
    val assignments = ArrayList<StoredAssignment>(items.length())
    for (index in 0 until items.length()) {
        val item = items.optJSONObject(index) ?: continue
        newest.note(item.optString("data_updated_at", ""))
        decodeAssignmentResource(item)?.let { assignments.add(it) }
    }
    return AssignmentPage(assignments, newest.raw)
}

/** One assignment resource (a collection item, or `resources_updated.assignment`); null when it has no ids. */
internal fun decodeAssignmentResource(item: JSONObject): StoredAssignment? {
    val data = item.optJSONObject("data") ?: return null
    val id = item.optInt("id", 0)
    val subjectId = data.optInt("subject_id", 0)
    if (id <= 0 || subjectId <= 0) return null
    return StoredAssignment(
        id = id,
        subjectId = subjectId,
        srsStage = data.optInt("srs_stage", 0).coerceAtLeast(0),
        availableAt = millis(data, "available_at"),
        unlockedAt = millis(data, "unlocked_at"),
        startedAt = millis(data, "started_at"),
        passedAt = millis(data, "passed_at"),
        burnedAt = millis(data, "burned_at"),
        hidden = data.optBoolean("hidden", false)
    )
}

private fun millis(data: JSONObject, name: String): Long {
    if (data.isNull(name)) return 0L
    return parseInstant(data.optString(name, "")) ?: 0L
}

internal fun parseInstant(text: String): Long? = try {
    if (text.isEmpty()) null else Instant.parse(text).toEpochMilli()
} catch (e: DateTimeParseException) {
    null
}

/** Tracks the newest of several ISO timestamps, keeping WaniKani's own spelling of it. */
private class NewestInstant {
    var raw: String? = null
        private set
    private var millis = Long.MIN_VALUE

    fun note(candidate: String) {
        val at = parseInstant(candidate) ?: return
        // The microseconds matter to `updated_after`, so the text is kept as sent; the comparison
        // uses millis, and a tie keeps the first.
        if (at > millis) {
            millis = at
            raw = candidate
        }
    }
}

/** What the store holds for one account. */
internal data class AssignmentSnapshot(
    /** The `updated_after` the next sync asks from; null before the first complete sync. */
    val updatedAfter: String?,
    /** When the last complete sync finished, epoch milliseconds; 0 if none has. */
    val syncedAt: Long,
    /** Insertion-ordered by id. */
    val assignments: Map<Int, StoredAssignment>
) {
    /** The snapshot after merging [changed] in by assignment id, with the sync's own bookkeeping. */
    fun merged(changed: List<StoredAssignment>, newestUpdate: String?, syncedAt: Long): AssignmentSnapshot {
        val next = LinkedHashMap(assignments)
        for (assignment in changed) {
            // A level learned earlier survives the record being replaced: the assignment resource
            // does not carry one.
            next[assignment.id] = assignment.copy(level = assignment.level.takeIf { it > 0 } ?: next[assignment.id]?.level ?: 0)
        }
        val marker = laterOf(updatedAfter, newestUpdate)
        return AssignmentSnapshot(marker, syncedAt, next)
    }

    private fun laterOf(a: String?, b: String?): String? {
        if (a == null) return b
        if (b == null) return a
        return if ((parseInstant(b) ?: 0L) > (parseInstant(a) ?: 0L)) b else a
    }
}

/** The file one account's assignments are kept in. */
internal class WaniKaniAssignmentStore(private val file: File) {

    /** The stored snapshot, or null when there is none or it cannot be read - which is a first sync. */
    fun read(): AssignmentSnapshot? {
        val text = WaniKaniFiles.read(file) ?: return null
        return try {
            val root = JSONObject(text)
            if (root.optInt(VERSION_FIELD, 0) != VERSION) return null
            val items = root.getJSONArray(ITEMS)
            val map = LinkedHashMap<Int, StoredAssignment>(items.length() * 2)
            for (index in 0 until items.length()) {
                val row = items.getJSONArray(index)
                val assignment = StoredAssignment(
                    id = row.getInt(0),
                    subjectId = row.getInt(1),
                    srsStage = row.getInt(2),
                    availableAt = row.getLong(3),
                    unlockedAt = row.getLong(4),
                    startedAt = row.getLong(5),
                    passedAt = row.getLong(6),
                    burnedAt = row.getLong(7),
                    hidden = row.getInt(8) != 0,
                    level = row.optInt(9, 0)
                )
                map[assignment.id] = assignment
            }
            AssignmentSnapshot(
                updatedAfter = if (root.isNull(UPDATED_AFTER)) null else root.optString(UPDATED_AFTER).takeIf { it.isNotEmpty() },
                syncedAt = root.optLong(SYNCED_AT, 0L),
                assignments = map
            )
        } catch (e: JSONException) {
            null
        }
    }

    fun write(snapshot: AssignmentSnapshot): Boolean {
        val rows = JSONArray()
        for (a in snapshot.assignments.values) {
            rows.put(
                JSONArray()
                    .put(a.id).put(a.subjectId).put(a.srsStage).put(a.availableAt).put(a.unlockedAt)
                    .put(a.startedAt).put(a.passedAt).put(a.burnedAt).put(if (a.hidden) 1 else 0).put(a.level)
            )
        }
        val root = JSONObject()
            .put(VERSION_FIELD, VERSION)
            .put(UPDATED_AFTER, snapshot.updatedAfter ?: JSONObject.NULL)
            .put(SYNCED_AT, snapshot.syncedAt)
            .put(ITEMS, rows)
        return WaniKaniFiles.write(file, root.toString())
    }

    private companion object {
        const val VERSION = 1
        const val VERSION_FIELD = "v"
        const val UPDATED_AFTER = "updatedAfter"
        const val SYNCED_AT = "syncedAt"
        const val ITEMS = "items"
    }
}

/** How one subject stands on the account: what the lookup overlay colours a word by. */
data class WaniKaniSubjectStatus(
    val subjectId: Int,
    /** False when the account has no assignment for the subject in the local copy (yet). */
    val tracked: Boolean,
    /** WaniKani's SRS stage, 0 (lesson not done) to 9 (burned); 0 when untracked. */
    val srsStage: Int,
    val unlocked: Boolean,
    val started: Boolean,
    val passed: Boolean,
    val burned: Boolean
)

/** What the local copy answers about a list of subjects. */
data class WaniKaniSubjectStatuses(
    val statuses: List<WaniKaniSubjectStatus>,
    /** When the copy was last brought up to date, epoch milliseconds; null when it never was. */
    val syncedAt: Long?
)
