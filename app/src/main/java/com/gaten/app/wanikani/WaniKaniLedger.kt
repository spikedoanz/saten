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
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.ZoneId

/**
 * One review WaniKani accepted, as the device remembers it: compact, and built from the response to
 * `POST /reviews`, so it is what WaniKani recorded rather than what was asked.
 */
internal data class LedgerEntry(
    /** WaniKani's id for the review, or null when the response carried none. */
    val reviewId: Int?,
    val assignmentId: Int,
    val subjectId: Int,
    /** SRS stages before and after; -1 when the response did not say. */
    val startingStage: Int,
    val endingStage: Int,
    val incorrectMeaning: Int,
    val incorrectReading: Int,
    /** Epoch milliseconds the review is credited to. */
    val createdAt: Long
)

/** What the ledger holds, and where it was cut. */
internal data class LedgerSnapshot(
    /** At most the cap, oldest first. */
    val entries: List<LedgerEntry>,
    /** `createdAt` of the newest entry that was dropped to stay inside the cap; null if none was. */
    val truncatedThrough: Long?,
    /** How many entries have been dropped so far. */
    val dropped: Long
)

/**
 * The account's review ledger: a line per accepted review, appended and never rewritten, capped at
 * [cap] entries with the oldest dropped.
 *
 * Appending is a one-line write, so sending a long outbox does not rewrite the file for every review;
 * the file is only rewritten (compacted) once it has grown [slack] entries past the cap, and a read
 * shows at most [cap] either way. What was dropped is recorded - [LedgerSnapshot.truncatedThrough] -
 * so a heatmap can say "from here on, complete" instead of silently starting late.
 */
internal class WaniKaniLedger(
    private val file: File,
    private val cap: Int = DEFAULT_CAP,
    private val slack: Int = DEFAULT_CAP / 10
) {

    private val meta get() = File(file.parentFile, "${file.name}.meta")

    fun append(entry: LedgerEntry): Boolean = synchronized(WaniKaniFiles.lock) {
        try {
            file.parentFile?.mkdirs()
            val before = counts[file.absolutePath] ?: countLines()
            FileOutputStream(file, true).use { it.write((encode(entry) + "\n").toByteArray()) }
            // The line count is remembered so an append does not have to parse the file to know whether
            // it has outgrown the cap; a stale count (the file was deleted) only compacts early, and
            // compacting recounts.
            counts[file.absolutePath] = before + 1
            if (before + 1 > cap + slack) counts[file.absolutePath] = compact()
            true
        } catch (e: IOException) {
            false
        }
    }

    fun read(): LedgerSnapshot = synchronized(WaniKaniFiles.lock) {
        val all = lines()
        val (metaThrough, metaDropped) = readMeta()
        val excess = (all.size - cap).coerceAtLeast(0)
        val dropped = all.take(excess)
        val through = maxOf(metaThrough ?: Long.MIN_VALUE, dropped.maxOfOrNull { it.createdAt } ?: Long.MIN_VALUE)
        LedgerSnapshot(
            entries = all.drop(excess),
            truncatedThrough = through.takeIf { it != Long.MIN_VALUE },
            dropped = metaDropped + excess
        )
    }

    /** Reviews per local calendar day, as `YYYY-MM-DD` to count, oldest day first. */
    fun perDay(zone: ZoneId): List<Pair<String, Int>> {
        val counts = java.util.TreeMap<String, Int>()
        for (entry in read().entries) {
            val day = Instant.ofEpochMilli(entry.createdAt).atZone(zone).toLocalDate().toString()
            counts[day] = (counts[day] ?: 0) + 1
        }
        return counts.map { it.key to it.value }
    }

    /** Drops the oldest entries past the cap; returns how many lines the file holds afterwards. */
    private fun compact(): Int {
        val all = lines()
        val excess = (all.size - cap).coerceAtLeast(0)
        if (excess == 0) return all.size
        val (through, droppedBefore) = readMeta()
        val newest = maxOf(through ?: Long.MIN_VALUE, all.take(excess).maxOf { it.createdAt })
        val kept = all.drop(excess).joinToString("\n", postfix = "\n") { encode(it) }
        if (WaniKaniFiles.write(file, kept)) {
            WaniKaniFiles.write(
                meta,
                JSONObject().put("truncatedThrough", newest).put("dropped", droppedBefore + excess).toString()
            )
            return all.size - excess
        }
        return all.size
    }

    private fun countLines(): Int = try {
        if (file.isFile) file.readBytes().count { it == '\n'.code.toByte() } else 0
    } catch (e: IOException) {
        0
    }

    private fun readMeta(): Pair<Long?, Long> {
        val text = WaniKaniFiles.read(meta) ?: return null to 0L
        return try {
            val o = JSONObject(text)
            (if (o.has("truncatedThrough")) o.getLong("truncatedThrough") else null) to o.optLong("dropped", 0L)
        } catch (e: JSONException) {
            null to 0L
        }
    }

    /** Every readable line; a line cut short by a crash is skipped rather than failing the ledger. */
    private fun lines(): List<LedgerEntry> {
        val text = WaniKaniFiles.read(file) ?: return emptyList()
        return text.lineSequence().mapNotNull { decode(it) }.toList()
    }

    private fun encode(e: LedgerEntry): String = JSONArray()
        .put(e.reviewId ?: 0).put(e.assignmentId).put(e.subjectId).put(e.startingStage).put(e.endingStage)
        .put(e.incorrectMeaning).put(e.incorrectReading).put(e.createdAt).toString()

    private fun decode(line: String): LedgerEntry? {
        if (line.isBlank()) return null
        return try {
            val a = JSONArray(line)
            LedgerEntry(
                reviewId = a.getInt(0).takeIf { it > 0 }, assignmentId = a.getInt(1), subjectId = a.getInt(2),
                startingStage = a.getInt(3), endingStage = a.getInt(4), incorrectMeaning = a.getInt(5),
                incorrectReading = a.getInt(6), createdAt = a.getLong(7)
            )
        } catch (e: JSONException) {
            null
        }
    }

    companion object {
        const val DEFAULT_CAP = 20_000
        private val counts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    }
}
