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

/**
 * The rules around one lesson batch that are decisions rather than requests: how big it is, what it
 * holds, whether lessons are paused, and what survives the app being closed half-way through one.
 * Pure and Android-free, so each can be checked on a plain JVM.
 */

/** WaniKani's own default batch, used when the account's preference is unknown. */
internal const val DEFAULT_LESSON_BATCH = 5

/** The largest `preferences.lessons_batch_size` WaniKani offers. */
internal const val MAX_ACCOUNT_LESSON_BATCH = 10

/** No daily budget at all is applied: the account's own batch size decides alone. */
internal const val NO_LESSON_BUDGET = Int.MAX_VALUE

/**
 * How many lessons one batch teaches: the account's `lessons_batch_size` ([accountBatch], falling back
 * to [DEFAULT_LESSON_BATCH] when unknown or out of range), still capped by what is left of the daily
 * goal ([dailyBudget]). Never negative; zero when the day's budget is spent.
 */
internal fun lessonBatchSize(accountBatch: Int?, dailyBudget: Int): Int {
    val batch = accountBatch?.takeIf { it in 1..MAX_ACCOUNT_LESSON_BATCH } ?: DEFAULT_LESSON_BATCH
    return minOf(batch, dailyBudget.coerceAtLeast(0))
}

private fun isRadicalOrKanji(item: WaniKaniLessonItem) = item.type == "radical" || item.type == "kanji"

/**
 * [items] (already in WaniKani's lesson order) arranged so the first [size] - the batch - hold at
 * least one radical or kanji whenever the queue has one to give, instead of a batch of nothing but
 * vocabulary. When the batch already has one, or the queue has none, the order is untouched; otherwise
 * the first radical or kanji further down is brought to the front (where a radical or kanji belongs,
 * ahead of the words built from it) and everything else keeps its order.
 */
internal fun arrangeLessonBatch(items: List<WaniKaniLessonItem>, size: Int): List<WaniKaniLessonItem> {
    if (size <= 0 || size >= items.size) return items
    if (items.take(size).any(::isRadicalOrKanji)) return items
    val promoted = items.drop(size).indexOfFirst(::isRadicalOrKanji)
    if (promoted < 0) return items
    val pick = items[size + promoted]
    return listOf(pick) + items.filterIndexed { index, _ -> index != size + promoted }
}

/** The Apprentice stages: Apprentice I through IV. */
private val APPRENTICE_STAGES = 1..4

/** How many unhidden assignments sit in Apprentice, from the local copy alone. */
internal fun apprenticeCount(assignments: Collection<StoredAssignment>): Int =
    assignments.count { !it.hidden && it.srsStage in APPRENTICE_STAGES }

/**
 * The state of the "pause lessons when Apprentice exceeds N" setting. [limit] is 0 when it is off, in
 * which case lessons are never [paused]; otherwise they are paused while [apprentice] is above it.
 */
data class WaniKaniLessonGate(val apprentice: Int, val limit: Int) {
    val paused: Boolean get() = limit > 0 && apprentice > limit
}

/** What the hub needs to draw the lessons row from the device alone. */
data class WaniKaniLessonOverview(
    val gate: WaniKaniLessonGate,
    /** The account's lesson batch size as last read, or [DEFAULT_LESSON_BATCH]. */
    val batchSize: Int,
    /** The batch left part-way, or null. */
    val saved: WaniKaniSavedLesson?
)

/**
 * A lesson batch in progress, as it is kept on the device: which subjects, and where the reader is.
 * Ids only - the content is read again from the live queue on return - and no typed text.
 */
data class WaniKaniSavedLesson(
    val subjectIds: List<Int>,
    /** `teaching` or `quizzing`. */
    val phase: String,
    val teachIndex: Int,
    val teachStep: Int,
    val quizIndex: Int,
    /** `meaning` or `reading`. */
    val part: String,
    val incorrectMeaning: Int,
    val incorrectReading: Int,
    /** True when the subject at [quizIndex] passed its quiz but its start was not confirmed. */
    val startPending: Boolean,
    /** The quiz prompts still owed, in order; empty in a record written before the quiz had a queue. */
    val queue: List<WaniKaniSavedPrompt> = emptyList(),
    /** The quiz parts already passed. */
    val done: List<WaniKaniSavedPrompt> = emptyList()
)

/** One quiz prompt of a saved batch: a subject, and `meaning` or `reading`. */
data class WaniKaniSavedPrompt(val subjectId: Int, val part: String)

/** A saved batch brought back in line with the live queue. */
data class WaniKaniResumedLesson(
    /** The subjects still waiting, in the saved order. */
    val items: List<WaniKaniLessonItem>,
    val saved: WaniKaniSavedLesson
)

/**
 * [saved] revalidated against [queue], the live lesson queue: a subject no longer waiting - started
 * elsewhere, or started by this batch's own pending start that landed - is dropped, and one that is
 * still there is kept, a pending start included (it is still waiting, so it is sent again). The
 * reader's place moves with what was dropped: positions before it shift down, and a dropped subject
 * under the reader sends them to the start of the next one (or back to the top when none follows). Null when nothing is left to resume.
 */
internal fun reviseSavedLesson(
    saved: WaniKaniSavedLesson,
    queue: List<WaniKaniLessonItem>
): WaniKaniResumedLesson? {
    val bySubject = queue.associateBy { it.subjectId }
    val kept = saved.subjectIds.map { bySubject[it] }
    val items = kept.filterNotNull()
    if (items.isEmpty()) return null
    fun keptBefore(index: Int) = kept.take(index.coerceIn(0, kept.size)).count { it != null }
    fun survives(index: Int) = kept.getOrNull(index) != null

    if (saved.phase == "teaching") {
        val index = keptBefore(saved.teachIndex)
        if (index >= items.size) {
            return WaniKaniResumedLesson(items, fresh(saved, items, phase = "quizzing", quizIndex = 0))
        }
        val step = if (survives(saved.teachIndex)) saved.teachStep else 0
        return WaniKaniResumedLesson(
            items,
            fresh(saved, items, phase = "teaching", teachIndex = index, teachStep = step, quizIndex = 0)
        )
    }
    // Past the last survivor (the subject under the reader landed and nothing after it is left), the
    // ones still waiting are quizzed from the top rather than dropped.
    val index = keptBefore(saved.quizIndex).takeIf { it < items.size } ?: 0
    val current = survives(saved.quizIndex)
    return WaniKaniResumedLesson(
        items,
        fresh(
            saved, items, phase = "quizzing", quizIndex = index,
            part = if (current) saved.part else "meaning",
            incorrectMeaning = if (current) saved.incorrectMeaning else 0,
            incorrectReading = if (current) saved.incorrectReading else 0,
            startPending = current && saved.startPending
        )
    )
}

private fun fresh(
    saved: WaniKaniSavedLesson,
    items: List<WaniKaniLessonItem>,
    phase: String,
    teachIndex: Int = 0,
    teachStep: Int = 0,
    quizIndex: Int,
    part: String = "meaning",
    incorrectMeaning: Int = 0,
    incorrectReading: Int = 0,
    startPending: Boolean = false
) = saved.copy(
    subjectIds = items.map { it.subjectId },
    phase = phase,
    teachIndex = teachIndex,
    teachStep = teachStep,
    quizIndex = quizIndex,
    part = part,
    incorrectMeaning = incorrectMeaning,
    incorrectReading = incorrectReading,
    startPending = startPending,
    queue = saved.queue.filter { prompt -> items.any { it.subjectId == prompt.subjectId } },
    done = saved.done.filter { prompt -> items.any { it.subjectId == prompt.subjectId } }
)

private fun List<WaniKaniSavedPrompt>.toJsonArray(): JSONArray =
    JSONArray(map { JSONObject().put("subject", it.subjectId).put("part", it.part) })

/** The prompts in [array] that name one of [ids] and a part, without repeats; the rest are dropped. */
private fun decodeSavedPrompts(array: JSONArray?, ids: List<Int>): List<WaniKaniSavedPrompt> {
    if (array == null) return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        val entry = array.optJSONObject(index) ?: return@mapNotNull null
        val subject = entry.optInt("subject", 0).takeIf { it in ids } ?: return@mapNotNull null
        val part = entry.optString("part", "").takeIf { it == "meaning" || it == "reading" }
            ?: return@mapNotNull null
        WaniKaniSavedPrompt(subject, part)
    }.distinct()
}

internal fun WaniKaniSavedLesson.toJson(): String = JSONObject()
    .put("v", 1)
    .put("subjects", JSONArray(subjectIds))
    .put("phase", phase)
    .put("teachIndex", teachIndex)
    .put("teachStep", teachStep)
    .put("quizIndex", quizIndex)
    .put("part", part)
    .put("incorrectMeaning", incorrectMeaning)
    .put("incorrectReading", incorrectReading)
    .put("startPending", startPending)
    .put("queue", queue.toJsonArray())
    .put("done", done.toJsonArray())
    .toString()

/** The saved batch in [text], or null when it is not one this build wrote and can trust. */
internal fun decodeSavedLesson(text: String): WaniKaniSavedLesson? {
    val root = try {
        JSONObject(text)
    } catch (e: JSONException) {
        return null
    }
    if (root.optInt("v", 0) != 1) return null
    val array = root.optJSONArray("subjects") ?: return null
    val ids = (0 until array.length()).map { array.optInt(it, 0) }
    if (ids.isEmpty() || ids.any { it <= 0 } || ids.size > MAX_ACCOUNT_LESSON_BATCH || ids.toSet().size != ids.size) {
        return null
    }
    val phase = root.optString("phase", "").takeIf { it == "teaching" || it == "quizzing" } ?: return null
    val part = root.optString("part", "meaning").takeIf { it == "meaning" || it == "reading" } ?: return null
    return WaniKaniSavedLesson(
        subjectIds = ids,
        phase = phase,
        teachIndex = root.optInt("teachIndex", 0).coerceIn(0, ids.size - 1),
        teachStep = root.optInt("teachStep", 0).coerceAtLeast(0),
        quizIndex = root.optInt("quizIndex", 0).coerceIn(0, ids.size - 1),
        part = part,
        incorrectMeaning = root.optInt("incorrectMeaning", 0).coerceAtLeast(0),
        incorrectReading = root.optInt("incorrectReading", 0).coerceAtLeast(0),
        startPending = root.optBoolean("startPending", false),
        queue = decodeSavedPrompts(root.optJSONArray("queue"), ids),
        done = decodeSavedPrompts(root.optJSONArray("done"), ids)
    )
}

/** The one file an account's unfinished lesson batch lives in. */
internal class WaniKaniLessonResumeStore(private val file: File) {

    fun read(): WaniKaniSavedLesson? = WaniKaniFiles.read(file)?.let(::decodeSavedLesson)

    fun write(saved: WaniKaniSavedLesson): Boolean = synchronized(WaniKaniFiles.lock) {
        WaniKaniFiles.write(file, saved.toJson())
    }

    fun clear(): Boolean = synchronized(WaniKaniFiles.lock) { !file.exists() || file.delete() }
}
