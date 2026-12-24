/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * One recording of a vocabulary word, as a subject's `pronunciation_audios` lists it.
 *
 * Only what choosing and playing one needs: where it is, what it is encoded as, which voice it is
 * and which reading it pronounces. The voice actor's name and the rest of the metadata are not kept.
 */
data class WaniKaniAudio(
    val url: String,
    /** `audio/mpeg`, `audio/ogg` or `audio/webm`, lowercased. */
    val contentType: String,
    /** `female`, `male`, or null when WaniKani gave none. */
    val gender: String?,
    /** The reading this recording says, folded to hiragana; null when WaniKani gave none. */
    val pronunciation: String?
)

/** Which of WaniKani's voices the reader wants to hear. Device-wide; never sent anywhere. */
enum class WaniKaniVoice(val key: String) {
    FEMALE("female"),
    MALE("male"),

    /** One voice for one word and the other for the next, so both are heard over a session. */
    ALTERNATE("alternate");

    companion object {
        fun fromKey(key: String?): WaniKaniVoice = entries.firstOrNull { it.key == key } ?: FEMALE
    }
}

private val AUDIO_TYPE_RANK = mapOf("audio/mpeg" to 0, "audio/ogg" to 1, "audio/webm" to 2)

/**
 * The audios of a `pronunciation_audios` array that Gaten could play: an allow-listed https url
 * ([WaniKaniPolicy.isAllowedAudio]) and an encoding Android's player reads. Anything else is dropped
 * here, so no url that was not checked ever reaches the player.
 */
internal fun decodePronunciationAudios(array: JSONArray?): List<WaniKaniAudio> {
    if (array == null) return emptyList()
    val audios = ArrayList<WaniKaniAudio>(array.length())
    for (index in 0 until array.length()) {
        val entry = array.optJSONObject(index) ?: continue
        val url = entry.optString("url", "").takeIf { it.isNotEmpty() && !entry.isNull("url") } ?: continue
        if (!WaniKaniPolicy.isAllowedAudio(url)) continue
        val type = entry.optString("content_type", "").lowercase()
        if (type !in AUDIO_TYPE_RANK) continue
        val metadata: JSONObject? = entry.optJSONObject("metadata")
        val gender = metadata?.optString("gender", "")?.lowercase()?.takeIf { it == "female" || it == "male" }
        val pronunciation = metadata?.optString("pronunciation", "")?.takeIf { it.isNotEmpty() }
            ?.let(::readingAnswerHiragana)
        audios.add(WaniKaniAudio(url, type, gender, pronunciation))
    }
    return audios
}

/**
 * The recording to play for a word, or null when there is none.
 *
 *  - A recording that says [reading] is preferred to one that says another reading of the same word;
 *    with no [reading], or none matching, every recording is a candidate.
 *  - The voice picks the gender when the word has it: [WaniKaniVoice.ALTERNATE] gives women to even
 *    subject ids and men to odd ones, so a session hears both and the same word always sounds the same.
 *    A word with only the other voice plays that one rather than nothing.
 *  - `audio/mpeg` is preferred to the other encodings; ties keep WaniKani's own order.
 *
 * A url that is not allow-listed is never chosen, whatever the caller handed in.
 */
fun selectAudio(
    audios: List<WaniKaniAudio>,
    voice: WaniKaniVoice,
    subjectId: Int,
    reading: String?
): WaniKaniAudio? {
    var pool = audios.filter { it.contentType in AUDIO_TYPE_RANK && WaniKaniPolicy.isAllowedAudio(it.url) }
    if (pool.isEmpty()) return null
    val folded = reading?.takeIf { it.isNotEmpty() }?.let(::readingAnswerHiragana)
    if (folded != null) {
        val matching = pool.filter { it.pronunciation == folded }
        if (matching.isNotEmpty()) pool = matching
    }
    val wanted = when (voice) {
        WaniKaniVoice.FEMALE -> "female"
        WaniKaniVoice.MALE -> "male"
        WaniKaniVoice.ALTERNATE -> if (subjectId % 2 == 0) "female" else "male"
    }
    val voiced = pool.filter { it.gender == wanted }.ifEmpty { pool }
    return voiced.minByOrNull { AUDIO_TYPE_RANK.getValue(it.contentType) }
}

/**
 * The audio files kept on the device, under a byte budget: least recently used goes first.
 *
 * One file per url, named by the digest of the url so a url never becomes a path. A hit refreshes the
 * file's time ([clock]); a write trims the folder back under [budgetBytes], oldest first, and never
 * evicts the file just written even if it alone is over budget (it is bounded at download anyway).
 */
internal class WaniKaniAudioCache(
    private val dir: File,
    private val budgetBytes: Long = DEFAULT_BUDGET_BYTES,
    private val clock: () -> Long = System::currentTimeMillis
) {

    /** The cached file for [url], with its use recorded; null when it is not cached. */
    @Synchronized
    fun get(url: String): File? {
        val file = fileFor(url)
        if (!file.isFile || file.length() == 0L) return null
        file.setLastModified(clock())
        return file
    }

    /** Stores [bytes] for [url] and trims the folder; the stored file, or null when it could not be written. */
    @Synchronized
    fun put(url: String, bytes: ByteArray): File? {
        if (bytes.isEmpty()) return null
        return try {
            dir.mkdirs()
            val file = fileFor(url)
            val temp = File.createTempFile("audio", ".part", dir)
            try {
                temp.writeBytes(bytes)
                if (!temp.renameTo(file)) {
                    file.delete()
                    if (!temp.renameTo(file)) return null
                }
            } finally {
                temp.delete()
            }
            file.setLastModified(clock())
            trim(keep = file)
            file
        } catch (e: java.io.IOException) {
            null
        }
    }

    /** Bytes currently held. */
    @Synchronized
    fun size(): Long = files().sumOf { it.length() }

    /** Deletes every cached audio. */
    @Synchronized
    fun clear(): Boolean = files().all { it.delete() }

    private fun trim(keep: File) {
        var total = size()
        if (total <= budgetBytes) return
        for (file in files().filter { it != keep }.sortedBy { it.lastModified() }) {
            if (total <= budgetBytes) break
            total -= file.length()
            file.delete()
        }
    }

    private fun files(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(EXTENSION) }?.toList() ?: emptyList()

    private fun fileFor(url: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(dir, digest + EXTENSION)
    }

    companion object {
        const val DEFAULT_BUDGET_BYTES = 50L * 1024 * 1024
        private const val EXTENSION = ".audio"
    }
}
