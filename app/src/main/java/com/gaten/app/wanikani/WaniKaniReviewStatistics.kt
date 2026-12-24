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
 * One subject's running totals from `GET /review_statistics`, kept as the account's own local copy.
 *
 * The four counters are the ones every accuracy figure is a sum of; the percentage is what the
 * difficult subjects are ranked by. A record that did not carry one is [UNKNOWN_PERCENTAGE], and is
 * counted in the totals but left out of that ranking.
 */
internal data class ReviewStatistic(
    /** WaniKani's id for the statistic itself: what a delta merges by. */
    val id: Int,
    val subjectId: Int,
    val subjectType: String,
    val readingCorrect: Int,
    val readingIncorrect: Int,
    val meaningCorrect: Int,
    val meaningIncorrect: Int,
    val percentage: Int
) {
    /** Every answer to the subject, reading and meaning together. */
    val attempts: Int get() = readingCorrect + readingIncorrect + meaningCorrect + meaningIncorrect

    internal companion object {
        const val UNKNOWN_PERCENTAGE = -1
    }
}

/** One record of a `review_statistics` page, read: a statistic to keep, or one that is now hidden. */
internal sealed interface StatisticRow {
    class Kept(val statistic: ReviewStatistic) : StatisticRow
    class Hidden(val id: Int) : StatisticRow
}

/**
 * A resource of `GET /review_statistics`, or null when this client cannot total it: no id, no
 * subject type, or a counter that is missing or not a count. A record that is hidden is its own
 * answer, because a delta has to be able to take a subject back out of the copy.
 */
internal fun readReviewStatistic(resource: JSONObject): StatisticRow? {
    val data = resource.optJSONObject("data") ?: return null
    val id = resource.optInt("id", 0)
    if (id <= 0) return null
    if (data.optBoolean("hidden", false)) return StatisticRow.Hidden(id)
    val counts = IntArray(WaniKaniStats.RECALL_COUNTERS.size)
    for (index in counts.indices) {
        val name = WaniKaniStats.RECALL_COUNTERS[index]
        if (!data.has(name)) return null
        val value = data.optInt(name, -1)
        if (value < 0) return null
        counts[index] = value
    }
    val subjectType = data.optString("subject_type").takeIf { it.isNotEmpty() } ?: return null
    return StatisticRow.Kept(
        ReviewStatistic(
            id = id,
            subjectId = data.optInt("subject_id", 0),
            subjectType = subjectType,
            readingCorrect = counts[0],
            readingIncorrect = counts[1],
            meaningCorrect = counts[2],
            meaningIncorrect = counts[3],
            percentage = data.optInt("percentage_correct", ReviewStatistic.UNKNOWN_PERCENTAGE)
        )
    )
}

/**
 * The account's review statistics as last synced: the records by id, the point a delta asks after, and
 * when the last full read was made (which is what bounds how long a delta may be trusted).
 */
internal class ReviewStatisticsCopy(
    /** The newest `data_updated_at` seen; null when nothing has been, which makes the copy unusable. */
    val cursor: Instant?,
    /** Epoch milliseconds of the full read the copy descends from. */
    val syncedAt: Long,
    val records: Map<Int, ReviewStatistic>
)

internal fun encodeReviewStatisticsCopy(tokenDigest: String, copy: ReviewStatisticsCopy): String =
    JSONObject().apply {
        put("tokenDigest", tokenDigest)
        put("version", COPY_VERSION)
        put("cursor", copy.cursor?.toString() ?: JSONObject.NULL)
        put("syncedAt", copy.syncedAt)
        // One array per record: a few thousand of them, so the field names are not repeated.
        put("records", JSONArray().apply {
            copy.records.values.forEach { r ->
                put(JSONArray().apply {
                    put(r.id); put(r.subjectId); put(r.subjectType)
                    put(r.readingCorrect); put(r.readingIncorrect)
                    put(r.meaningCorrect); put(r.meaningIncorrect)
                    put(r.percentage)
                })
            }
        })
    }.toString()

/** The copy in [text], or null when it is corrupt, another account's, or from another layout. */
internal fun decodeReviewStatisticsCopy(text: String, tokenDigest: String): ReviewStatisticsCopy? {
    val root = try {
        JSONObject(text)
    } catch (e: JSONException) {
        return null
    }
    if (root.optString("tokenDigest") != tokenDigest) return null
    if (root.optInt("version", 0) != COPY_VERSION) return null
    val cursor = if (root.isNull("cursor")) {
        null
    } else {
        try {
            Instant.parse(root.optString("cursor"))
        } catch (e: DateTimeParseException) {
            return null
        }
    }
    val syncedAt = root.optLong("syncedAt", 0L).takeIf { it > 0 } ?: return null
    val rows = root.optJSONArray("records") ?: return null
    val records = LinkedHashMap<Int, ReviewStatistic>(rows.length() * 2)
    for (index in 0 until rows.length()) {
        val row = rows.optJSONArray(index) ?: return null
        if (row.length() != COPY_FIELDS) return null
        val statistic = ReviewStatistic(
            id = row.optInt(0, 0),
            subjectId = row.optInt(1, 0),
            subjectType = row.optString(2),
            readingCorrect = row.optInt(3, -1),
            readingIncorrect = row.optInt(4, -1),
            meaningCorrect = row.optInt(5, -1),
            meaningIncorrect = row.optInt(6, -1),
            percentage = row.optInt(7, ReviewStatistic.UNKNOWN_PERCENTAGE)
        )
        if (statistic.id <= 0 || statistic.subjectType.isEmpty() ||
            statistic.readingCorrect < 0 || statistic.readingIncorrect < 0 ||
            statistic.meaningCorrect < 0 || statistic.meaningIncorrect < 0
        ) {
            return null
        }
        records[statistic.id] = statistic
    }
    return ReviewStatisticsCopy(cursor, syncedAt, records)
}

private const val COPY_VERSION = 1
private const val COPY_FIELDS = 8

/** Where one account's copy lives: beside the stats snapshot, inside the cache root `disconnect` deletes. */
internal fun reviewStatisticsFile(dir: File, key: String): File = File(File(dir, "review-statistics"), "$key.json")

/** Writes [text] to [file] through a temp file, so a crash never leaves half a copy to be merged into. */
internal fun writeAtomically(file: File, text: String): Boolean = try {
    file.parentFile?.mkdirs()
    val temp = File(file.parentFile, file.name + ".part")
    temp.writeText(text)
    if (!temp.renameTo(file)) {
        temp.delete()
        false
    } else {
        true
    }
} catch (e: java.io.IOException) {
    false
}

/** The totals every accuracy figure of the recall section is, summed over [records] — never averaged. */
internal fun recallOf(records: Collection<ReviewStatistic>, difficult: List<WaniKaniDifficultSubject>): WaniKaniRecall {
    var readingCorrect = 0
    var readingIncorrect = 0
    var meaningCorrect = 0
    var meaningIncorrect = 0
    val byType = HashMap<String, IntArray>(RECALL_TYPES.size)
    for (r in records) {
        readingCorrect += r.readingCorrect
        readingIncorrect += r.readingIncorrect
        meaningCorrect += r.meaningCorrect
        meaningIncorrect += r.meaningIncorrect
        // A subject type this client does not know is in the overall totals and in no kind's row:
        // guessing which kind it was would put a number in a column that does not mean it.
        recallTypeOf(r.subjectType)?.let { key ->
            val type = byType.getOrPut(key) { IntArray(2) }
            type[0] += r.readingCorrect + r.meaningCorrect
            type[1] += r.attempts
        }
    }
    return WaniKaniRecall(
        reading = recallSideOf(readingCorrect, readingIncorrect),
        meaning = recallSideOf(meaningCorrect, meaningIncorrect),
        bySubject = RECALL_TYPES.map { type ->
            val counts = byType[type.key]
            WaniKaniRecallType(type.key, type.label, counts?.get(0) ?: 0, counts?.get(1) ?: 0)
        },
        difficult = difficult
    )
}

/** The key of the recall row a `subject_type` belongs to; kana vocabulary counts as vocabulary. */
internal fun recallTypeOf(subjectType: String): String? =
    RECALL_TYPES.firstOrNull { subjectType in it.subjectTypes }?.key

private fun recallSideOf(correct: Int, incorrect: Int): WaniKaniRecallSide? {
    val total = correct + incorrect
    return if (total <= 0) null else WaniKaniRecallSide(correct, total)
}

/** A full read is made again once the copy is this old, so a statistic WaniKani removed cannot linger. */
internal const val FULL_SYNC_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
