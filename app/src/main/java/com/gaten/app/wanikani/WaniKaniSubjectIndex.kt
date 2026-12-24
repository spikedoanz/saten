/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import org.json.JSONException
import org.json.JSONObject
import java.io.File

/**
 * Which of WaniKani's subjects a lookup can be matched to. The assignment copy is keyed by subject id,
 * and a lookup only knows a character or a word; this is the bridge between them.
 *
 * It holds one tiny row per subject the account has an assignment for - the id, its kind, its level
 * and, for a kanji or a vocabulary word, the characters - and nothing else: no meaning, reading or
 * mnemonic. It is filled by the sync, never by a lookup: the ids of the assignment copy that the index
 * does not know yet are read with `GET /subjects?ids=`, at most [SUBJECT_CHUNK] to a request and at
 * most [INDEX_FILL_CHUNKS] requests to a pass, so a first sync of a large account is spread over a few
 * passes instead of one long burst. A subject an assignment already pointed at is never read again.
 */
internal enum class IndexedKind(val code: Char) {
    KANJI('k'),
    VOCABULARY('v'),

    /** A radical or a kana-only vocabulary word: recorded so it is not read again, never matched. */
    OTHER('o');

    companion object {
        fun ofCode(code: Char): IndexedKind? = entries.firstOrNull { it.code == code }

        fun ofSubjectType(type: String): IndexedKind = when (type) {
            "kanji" -> KANJI
            "vocabulary" -> VOCABULARY
            else -> OTHER
        }
    }
}

internal data class IndexedSubject(
    val id: Int,
    val kind: IndexedKind,
    val level: Int,
    /** The kanji or the word as written; empty for [IndexedKind.OTHER]. */
    val characters: String
)

/** The most `GET /subjects?ids=` requests one index-filling pass makes. */
internal const val INDEX_FILL_CHUNKS = 30

/** The subjects of one `GET /subjects` page, reduced to what the index keeps; null when it is no collection. */
internal fun decodeIndexedSubjects(text: String): List<IndexedSubject>? {
    val root = try {
        JSONObject(text)
    } catch (e: JSONException) {
        return null
    }
    val items = root.optJSONArray("data") ?: return null
    val subjects = ArrayList<IndexedSubject>(items.length())
    for (index in 0 until items.length()) {
        val item = items.optJSONObject(index) ?: continue
        val id = item.optInt("id", 0)
        if (id <= 0) continue
        val data = item.optJSONObject("data") ?: continue
        val kind = IndexedKind.ofSubjectType(item.optString("object", ""))
        val characters = if (kind == IndexedKind.OTHER || data.isNull("characters")) "" else data.optString("characters", "")
        // A tab or a line break cannot be a character of a word, and would break the file's rows.
        if (kind != IndexedKind.OTHER && (characters.isEmpty() || characters.any { it == '\t' || it == '\n' || it == '\r' })) continue
        subjects.add(IndexedSubject(id, kind, data.optInt("level", 0).coerceAtLeast(0), characters))
    }
    return subjects
}

/** The index of one account: subject id to what is known about it, and the reverse for matching. */
internal class SubjectIndex(val subjects: Map<Int, IndexedSubject>) {

    private val byKanji: Map<String, Int> =
        subjects.values.filter { it.kind == IndexedKind.KANJI }.associate { it.characters to it.id }
    private val byWord: Map<String, Int> =
        subjects.values.filter { it.kind == IndexedKind.VOCABULARY }.associate { it.characters to it.id }

    val size: Int get() = subjects.size

    /** The id of the kanji subject written [character], or null: it is not on the account's WaniKani. */
    fun kanjiId(character: String): Int? = byKanji[character]

    /** The id of the vocabulary subject written [word], or null. Kana-only words are never indexed. */
    fun wordId(word: String): Int? = byWord[word]

    /** Of [ids], the ones the index has no row for yet. */
    fun missing(ids: Collection<Int>): List<Int> = ids.filter { it !in subjects }

    /** This index with [added] merged in by subject id. */
    fun plus(added: List<IndexedSubject>): SubjectIndex {
        if (added.isEmpty()) return this
        val next = LinkedHashMap(subjects)
        for (subject in added) next[subject.id] = subject
        return SubjectIndex(next)
    }

    /** This index without the subjects that no assignment points at any more. */
    fun retaining(ids: Set<Int>): SubjectIndex {
        if (subjects.keys.all { it in ids }) return this
        return SubjectIndex(subjects.filterKeys { it in ids })
    }

    companion object {
        val EMPTY = SubjectIndex(emptyMap())
    }
}

/** The file one account's [SubjectIndex] is kept in: tab-separated rows under a one-line header. */
internal class SubjectIndexStore(private val file: File) {

    /** The stored index; an unreadable or unknown-version file reads as empty, which refills on the next sync. */
    fun read(): SubjectIndex {
        val text = WaniKaniFiles.read(file) ?: return SubjectIndex.EMPTY
        val lines = text.lineSequence().iterator()
        if (!lines.hasNext() || lines.next() != HEADER) return SubjectIndex.EMPTY
        val map = LinkedHashMap<Int, IndexedSubject>()
        while (lines.hasNext()) {
            val parts = lines.next().split('\t')
            if (parts.size < 3) continue
            val id = parts[0].toIntOrNull() ?: continue
            val kind = parts[1].singleOrNull()?.let { IndexedKind.ofCode(it) } ?: continue
            val level = parts[2].toIntOrNull() ?: continue
            map[id] = IndexedSubject(id, kind, level, parts.getOrElse(3) { "" })
        }
        return SubjectIndex(map)
    }

    fun write(index: SubjectIndex): Boolean {
        val text = buildString {
            append(HEADER).append('\n')
            for (s in index.subjects.values) {
                append(s.id).append('\t').append(s.kind.code).append('\t').append(s.level).append('\t').append(s.characters).append('\n')
            }
        }
        return WaniKaniFiles.write(file, text)
    }

    private companion object {
        const val HEADER = "gaten-subject-index 1"
    }
}

/** What one index-filling pass did. */
internal sealed interface IndexFill {
    /** [index] now knows every wanted id, or [remaining] of them wait for the next pass (the pass hit its cap). */
    data class Done(val index: SubjectIndex, val remaining: Int) : IndexFill

    /** The pass stopped early (rate limit, network, malformed body); what it read before that is in [index]. */
    data class Stopped(val index: SubjectIndex, val failure: WaniKaniFailure, val retryAfterSeconds: Long?) : IndexFill

    data object AuthRejected : IndexFill
}

/**
 * Reads the subjects behind [wanted] ids the [index] has no row for, a chunk at a time, keeping every
 * chunk that arrived: a pass cut short by a rate limit has still made progress.
 */
internal suspend fun fillSubjectIndex(
    api: WaniKaniApi,
    token: String,
    index: SubjectIndex,
    wanted: Collection<Int>,
    maxChunks: Int = INDEX_FILL_CHUNKS
): IndexFill {
    var current = index
    val missing = index.missing(wanted)
    val chunks = missing.chunked(SUBJECT_CHUNK)
    for ((n, chunk) in chunks.withIndex()) {
        if (n >= maxChunks) return IndexFill.Done(current, remaining = missing.size - n * SUBJECT_CHUNK)
        when (val read = api.getSubjectsInChunks(chunk, token, ::decodeIndexedSubjects)) {
            is ChunkedRead.Complete -> {
                // An id WaniKani did not answer for is recorded as OTHER, so it is not asked for again.
                val answered = read.items.map { it.id }.toSet()
                val absent = chunk.filter { it !in answered }.map { IndexedSubject(it, IndexedKind.OTHER, 0, "") }
                current = current.plus(read.items + absent)
            }
            ChunkedRead.Unauthorized -> return IndexFill.AuthRejected
            is ChunkedRead.Failed -> return IndexFill.Stopped(current, read.failure, read.retryAfterSeconds)
        }
    }
    return IndexFill.Done(current, remaining = 0)
}
