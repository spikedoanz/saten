/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/*
 * Gaten's own display copies of the images it sends to AnkiDroid.
 *
 * AnkiDroid keeps the real card image; Gaten keeps a smaller copy so a card can show its picture
 * without asking AnkiDroid, and so the copy survives an uninstall through Android Auto Backup. The
 * backup quota is 25 MB per app and Android drops the whole backup when it is exceeded, so the
 * store is built around that budget:
 *
 * - Copies are re-encoded to WebP (long edge 720 px) and content-addressed by the SHA-256 of the
 *   bytes Gaten handed to AnkiDroid, so the same picture sent twice is stored once.
 * - The newest blobs, up to [MEDIA_BACKUP_BUDGET_BYTES], sit in `filesDir/anki_media/` (backed up);
 *   older ones move to `noBackupFilesDir/anki_media/`, still on the phone but outside the backup.
 * - Blobs older than [MEDIA_AGING_THRESHOLD_MS] are shrunk once more to 480 px.
 * - Only beyond [MEDIA_SAFETY_CAP_BYTES] on the device are the oldest blobs deleted.
 *
 * Everything that decides (index format, tier split, aging, eviction, migration) is plain JVM code
 * here so unit tests cover it; the Android bitmap work is behind [MediaTranscoder].
 */

package com.gaten.app.anki

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLConnection
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val MEDIA_LEVEL_720 = 720
internal const val MEDIA_LEVEL_480 = 480
internal const val MEDIA_QUALITY_720 = 75
internal const val MEDIA_QUALITY_480 = 70
internal const val MEDIA_BACKUP_BUDGET_BYTES = 18L * 1024L * 1024L
internal const val MEDIA_AGING_THRESHOLD_MS = 90L * 24L * 60L * 60L * 1000L
internal const val MEDIA_SAFETY_CAP_BYTES = 300L * 1024L * 1024L
internal const val MEDIA_INDEX_FILENAME = "index.json"
private const val MEDIA_INDEX_VERSION = 1

/** One AnkiDroid media filename: the blob it shows and when Gaten last stored it. */
internal data class MediaNameEntry(
    val hash: String,
    val createdAt: Long
)

/**
 * One stored blob. [level] is the long-edge bound it was encoded to ([MEDIA_LEVEL_720] or
 * [MEDIA_LEVEL_480]); [createdAt] is its newest use, which orders the tiers and the cap.
 */
internal data class MediaBlobEntry(
    val size: Long,
    val level: Int,
    val createdAt: Long
)

/**
 * Lives in the backed-up tier and records every blob whichever tier holds it, so after a restore the
 * blobs that stayed behind on the old phone are known to be missing and are pruned lazily.
 */
internal data class MediaIndex(
    val names: Map<String, MediaNameEntry> = emptyMap(),
    val blobs: Map<String, MediaBlobEntry> = emptyMap()
)

internal data class TierPlan(
    val backedUp: Set<String>,
    val localOnly: Set<String>
)

internal data class LegacyMediaFile(
    val name: String,
    val lastModified: Long
)

internal sealed interface MediaReencodeResult {
    data class Encoded(val bytes: ByteArray, val level: Int) : MediaReencodeResult
    data object Unchanged : MediaReencodeResult
    data object Failed : MediaReencodeResult
}

/** The bitmap work, kept out of the engine so it runs on the JVM in tests. */
internal interface MediaTranscoder {
    /** The display copy of [originalBytes], or null when it cannot be decoded or encoded. */
    fun encodeInitial(originalBytes: ByteArray, maxEdgePx: Int, quality: Int): ByteArray?
    /** Shrinks an aged blob; [MediaReencodeResult.Unchanged] when it is already small enough. */
    fun reencodeAged(blobBytes: ByteArray, maxEdgePx: Int, quality: Int): MediaReencodeResult
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

internal fun safeMediaFilenameOrNull(filename: String): String? {
    if (filename.isBlank()) return null
    val name = File(filename).name
    if (name.isBlank() || name == "." || name == "..") return null
    return name
}

internal fun encodeMediaIndex(index: MediaIndex): String {
    val namesObj = JSONObject()
    for ((name, entry) in index.names.toSortedMap()) {
        namesObj.put(
            name,
            JSONObject()
                .put("hash", entry.hash)
                .put("createdAt", entry.createdAt)
        )
    }
    val blobsObj = JSONObject()
    for ((hash, entry) in index.blobs.toSortedMap()) {
        blobsObj.put(
            hash,
            JSONObject()
                .put("size", entry.size)
                .put("level", entry.level)
                .put("createdAt", entry.createdAt)
        )
    }
    return JSONObject()
        .put("version", MEDIA_INDEX_VERSION)
        .put("names", namesObj)
        .put("blobs", blobsObj)
        .toString()
}

/** Missing, blank or corrupt JSON reads as an empty index: the store then starts over, never crashes. */
internal fun decodeMediaIndex(text: String?): MediaIndex {
    if (text.isNullOrBlank()) return MediaIndex()
    return try {
        val root = JSONObject(text)
        val names = LinkedHashMap<String, MediaNameEntry>()
        val namesObj = root.optJSONObject("names")
        if (namesObj != null) {
            val keys = namesObj.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val obj = namesObj.optJSONObject(name) ?: continue
                val hash = obj.optString("hash", "")
                if (hash.isBlank()) continue
                val createdAt = obj.optLong("createdAt", -1L)
                if (createdAt < 0L) continue
                names[name] = MediaNameEntry(hash = hash, createdAt = createdAt)
            }
        }
        val blobs = LinkedHashMap<String, MediaBlobEntry>()
        val blobsObj = root.optJSONObject("blobs")
        if (blobsObj != null) {
            val keys = blobsObj.keys()
            while (keys.hasNext()) {
                val hash = keys.next()
                if (hash.isBlank()) continue
                val obj = blobsObj.optJSONObject(hash) ?: continue
                val size = obj.optLong("size", -1L)
                val level = obj.optInt("level", -1)
                val createdAt = obj.optLong("createdAt", -1L)
                if (size < 0L || createdAt < 0L) continue
                if (level != MEDIA_LEVEL_720 && level != MEDIA_LEVEL_480) continue
                blobs[hash] = MediaBlobEntry(size = size, level = level, createdAt = createdAt)
            }
        }
        MediaIndex(names = names, blobs = blobs)
    } catch (_: JSONException) {
        MediaIndex()
    }
}

/**
 * Newest first, blobs stay backed up while the running total fits [budgetBytes]; from the first one
 * that does not fit, everything older is local-only, so the backed-up tier is always "the newest N".
 */
internal fun planTiers(
    blobs: Map<String, MediaBlobEntry>,
    budgetBytes: Long = MEDIA_BACKUP_BUDGET_BYTES
): TierPlan {
    val sorted = blobs.entries.sortedWith(
        compareByDescending<Map.Entry<String, MediaBlobEntry>> { it.value.createdAt }
            .thenBy { it.key }
    )
    val backedUp = LinkedHashSet<String>()
    val localOnly = LinkedHashSet<String>()
    var used = 0L
    var overflowed = false
    for ((hash, entry) in sorted) {
        if (!overflowed && used + entry.size <= budgetBytes) {
            backedUp.add(hash)
            used += entry.size
        } else {
            overflowed = true
            localOnly.add(hash)
        }
    }
    return TierPlan(backedUp = backedUp, localOnly = localOnly)
}

/** The 720-level blobs whose newest use is more than [maxAgeMs] before [nowMs], oldest first. */
internal fun selectAgingCandidates(
    blobs: Map<String, MediaBlobEntry>,
    nowMs: Long,
    maxAgeMs: Long = MEDIA_AGING_THRESHOLD_MS
): List<String> = blobs.entries
    .filter { (_, entry) -> entry.level == MEDIA_LEVEL_720 && nowMs - entry.createdAt > maxAgeMs }
    .sortedWith(
        compareBy<Map.Entry<String, MediaBlobEntry>> { it.value.createdAt }
            .thenBy { it.key }
    )
    .map { it.key }

/** The oldest blobs to delete so the on-device total is back under [capBytes]. */
internal fun selectCapEvictions(
    blobs: Map<String, MediaBlobEntry>,
    capBytes: Long = MEDIA_SAFETY_CAP_BYTES
): List<String> {
    var total = blobs.values.sumOf { it.size }
    if (total <= capBytes) return emptyList()
    val sorted = blobs.entries.sortedWith(
        compareBy<Map.Entry<String, MediaBlobEntry>> { it.value.createdAt }
            .thenBy { it.key }
    )
    val evict = ArrayList<String>()
    for ((hash, entry) in sorted) {
        if (total <= capBytes) break
        evict.add(hash)
        total -= entry.size
    }
    return evict
}

/** The old `anki_media_cache/` files not in the store yet, oldest first. */
internal fun planMigration(
    legacyFiles: List<LegacyMediaFile>,
    existingNames: Set<String>
): List<LegacyMediaFile> = legacyFiles
    .mapNotNull { file ->
        val safe = safeMediaFilenameOrNull(file.name) ?: return@mapNotNull null
        if (safe in existingNames) return@mapNotNull null
        file.copy(name = safe)
    }
    .sortedWith(compareBy<LegacyMediaFile> { it.lastModified }.thenBy { it.name })

/**
 * The image type from the file's magic bytes. The card asks for AnkiDroid's `.jpg` name while the
 * blob is usually WebP, so the name is only the fallback.
 */
internal fun sniffImageMimeType(
    header: ByteArray,
    length: Int,
    fallbackFilename: String?
): String {
    if (length >= 12 &&
        header[0] == 'R'.code.toByte() &&
        header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() &&
        header[3] == 'F'.code.toByte() &&
        header[8] == 'W'.code.toByte() &&
        header[9] == 'E'.code.toByte() &&
        header[10] == 'B'.code.toByte() &&
        header[11] == 'P'.code.toByte()
    ) {
        return "image/webp"
    }
    if (length >= 3 &&
        header[0] == 0xFF.toByte() &&
        header[1] == 0xD8.toByte() &&
        header[2] == 0xFF.toByte()
    ) {
        return "image/jpeg"
    }
    if (length >= 4 &&
        header[0] == 0x89.toByte() &&
        header[1] == 0x50.toByte() &&
        header[2] == 0x4E.toByte() &&
        header[3] == 0x47.toByte()
    ) {
        return "image/png"
    }
    if (length >= 4 &&
        header[0] == 'G'.code.toByte() &&
        header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() &&
        header[3] == '8'.code.toByte()
    ) {
        return "image/gif"
    }
    return fallbackFilename?.let { URLConnection.guessContentTypeFromName(it) } ?: "image/jpeg"
}

/**
 * The store over its two directories. Every file move, index write and lookup holds [lock], so a
 * card being drawn never sees a blob half-way between tiers. Saves and lookups are cheap; the slow
 * work (migrating the old cache, aging, tiering, the cap) is [runMaintenance], which the caller runs
 * on a background thread.
 */
internal class AnkiMediaEngine(
    private val backedUpDir: File,
    private val localOnlyDir: File,
    private val legacyDir: File,
    private val transcoder: MediaTranscoder,
    private val clock: () -> Long,
    private val backupBudgetBytes: Long = MEDIA_BACKUP_BUDGET_BYTES,
    private val agingThresholdMs: Long = MEDIA_AGING_THRESHOLD_MS,
    private val safetyCapBytes: Long = MEDIA_SAFETY_CAP_BYTES,
    private val onCapEvicted: (evictedCount: Int, beforeBytes: Long, afterBytes: Long) -> Unit = { _, _, _ -> }
) {
    private val lock = ReentrantLock()
    private val indexFile: File get() = File(backedUpDir, MEDIA_INDEX_FILENAME)
    private var loaded = false
    private var index = MediaIndex()
    /** False when index.json exists but did not parse: its blobs are then unknown, not orphans. */
    private var indexParsed = true

    fun save(filename: String, originalBytes: ByteArray, createdAtMs: Long = clock()): File {
        val safeName = safeMediaFilenameOrNull(filename) ?: "gaten_${UUID.randomUUID()}.jpg"
        val hash = sha256Hex(originalBytes)
        return lock.withLock {
            ensureReadyLocked()
            saveLocked(safeName, hash, originalBytes, createdAtMs)
        }
    }

    fun lookup(filename: String): File? {
        val safeName = safeMediaFilenameOrNull(filename) ?: return null
        return lock.withLock {
            ensureReadyLocked()
            lookupLocked(safeName)
        }
    }

    fun hasAll(filenames: List<String>): Boolean = lock.withLock {
        ensureReadyLocked()
        filenames.all { name ->
            val safe = safeMediaFilenameOrNull(name) ?: return@all false
            lookupLocked(safe) != null
        }
    }

    /** Migration of the old cache, then aging → tiering → cap. Slow; call it off the main thread. */
    fun runMaintenance() {
        migrateLegacy()

        val agingCandidates = lock.withLock {
            ensureReadyLocked()
            pruneMissingLocked()
            selectAgingCandidates(index.blobs, clock(), agingThresholdMs)
        }

        for (hash in agingCandidates) {
            val currentBytes = lock.withLock {
                val entry = index.blobs[hash] ?: return@withLock null
                if (entry.level != MEDIA_LEVEL_720) return@withLock null
                val file = findBlobFile(hash) ?: return@withLock null
                runCatching { file.readBytes() }.getOrNull()
            } ?: continue

            val result = transcoder.reencodeAged(currentBytes, MEDIA_LEVEL_480, MEDIA_QUALITY_480)

            lock.withLock {
                val entry = index.blobs[hash] ?: return@withLock
                if (entry.level != MEDIA_LEVEL_720) return@withLock
                val file = findBlobFile(hash) ?: return@withLock
                val updated = when (result) {
                    is MediaReencodeResult.Encoded -> {
                        try {
                            writeBytesAtomically(file, result.bytes)
                        } catch (error: IOException) {
                            android.util.Log.w("Gaten", "Keeping original Anki image after resize failed", error)
                            return@withLock
                        }
                        entry.copy(size = result.bytes.size.toLong(), level = result.level)
                    }
                    MediaReencodeResult.Unchanged, MediaReencodeResult.Failed -> {
                        entry.copy(size = file.length(), level = MEDIA_LEVEL_480)
                    }
                }
                val newBlobs = index.blobs.toMutableMap()
                newBlobs[hash] = updated
                index = index.copy(blobs = newBlobs)
                persistIndexLocked()
            }
        }

        lock.withLock {
            pruneMissingLocked()
            applyTierPlanLocked()
            applySafetyCapLocked()
            deleteOrphansLocked()
        }
    }

    private fun ensureReadyLocked() {
        if (!loaded) {
            val text = if (indexFile.isFile) runCatching { indexFile.readText() }.getOrNull() else null
            index = decodeMediaIndex(text)
            indexParsed = text.isNullOrBlank() || runCatching { JSONObject(text) }.isSuccess
            loaded = true
        }
    }

    /**
     * Moves the old `files/anki_media_cache/` (full-size JPEGs, deleted at 80 MB) into the store, one
     * file per hold of [lock] so cards keep drawing meanwhile. Each file is deleted only after the
     * index that names it is written, so an interruption at any point is finished by the next run:
     * a name already in the store just has its old file removed.
     */
    private fun migrateLegacy() {
        if (!legacyDir.exists()) return
        val legacyByName = (legacyDir.listFiles()?.filter { it.isFile } ?: emptyList())
            .mapNotNull { file -> safeMediaFilenameOrNull(file.name)?.let { it to file } }
            .toMap()
        val pending = lock.withLock {
            ensureReadyLocked()
            val present = index.names.entries
                .filter { (_, entry) -> findBlobFile(entry.hash) != null }
                .mapTo(HashSet()) { it.key }
            for ((name, file) in legacyByName) {
                if (name in present) file.delete()
            }
            planMigration(
                legacyByName.filterKeys { it !in present }.map { (name, file) ->
                    LegacyMediaFile(name = name, lastModified = file.lastModified().takeIf { it > 0L } ?: clock())
                },
                present
            )
        }
        for (item in pending) {
            val file = legacyByName[item.name] ?: continue
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            lock.withLock {
                if (index.names[item.name]?.let { findBlobFile(it.hash) } == null) {
                    saveLocked(item.name, sha256Hex(bytes), bytes, item.lastModified)
                }
                file.delete()
            }
        }
        val remaining = legacyDir.listFiles()
        if (remaining == null || remaining.isEmpty()) {
            legacyDir.delete()
        }
    }

    private fun saveLocked(
        safeName: String,
        hash: String,
        originalBytes: ByteArray,
        createdAtMs: Long
    ): File {
        val existingFile = findBlobFile(hash)
        val existingBlob = index.blobs[hash]
        val names = index.names.toMutableMap()
        val blobs = index.blobs.toMutableMap()

        val targetFile = if (existingFile != null && existingBlob != null) {
            names[safeName] = MediaNameEntry(hash = hash, createdAt = createdAtMs)
            blobs[hash] = existingBlob.copy(
                size = existingFile.length(),
                createdAt = maxOf(existingBlob.createdAt, createdAtMs)
            )
            existingFile
        } else {
            val encoded = transcoder.encodeInitial(originalBytes, MEDIA_LEVEL_720, MEDIA_QUALITY_720)
            val bytesToWrite = encoded ?: originalBytes
            // Bytes Android could not decode now will not decode at 90 days either, so a fallback
            // blob is marked as already aged and never re-read.
            val level = if (encoded != null) MEDIA_LEVEL_720 else MEDIA_LEVEL_480
            val dst = File(backedUpDir, hash)
            writeBytesAtomically(dst, bytesToWrite)
            names[safeName] = MediaNameEntry(hash = hash, createdAt = createdAtMs)
            blobs[hash] = MediaBlobEntry(
                size = bytesToWrite.size.toLong(),
                level = level,
                createdAt = maxOf(existingBlob?.createdAt ?: 0L, createdAtMs)
            )
            dst
        }

        index = MediaIndex(names = names, blobs = blobs)
        persistIndexLocked()
        // A backup can start between legacy imports, before the maintenance pass finishes.
        applyTierPlanLocked()
        return findBlobFile(hash) ?: targetFile
    }

    private fun lookupLocked(safeName: String): File? {
        val nameEntry = index.names[safeName]
            // Not migrated yet: the old cache file still shows the card until maintenance moves it.
            ?: return File(legacyDir, safeName).takeIf { it.isFile }
        val file = findBlobFile(nameEntry.hash)
        if (file != null) return file

        val names = index.names.toMutableMap()
        names.remove(safeName)
        val blobs = index.blobs.toMutableMap()
        val stillReferenced = names.values.any { it.hash == nameEntry.hash }
        if (!stillReferenced) {
            blobs.remove(nameEntry.hash)
        }
        index = MediaIndex(names = names, blobs = blobs)
        persistIndexLocked()
        return null
    }

    private fun pruneMissingLocked() {
        val names = index.names.toMutableMap()
        val blobs = index.blobs.toMutableMap()
        var changed = false

        val missingHashes = blobs.keys.filter { findBlobFile(it) == null }
        for (hash in missingHashes) {
            blobs.remove(hash)
            changed = true
        }

        val nameIter = names.entries.iterator()
        while (nameIter.hasNext()) {
            val (_, entry) = nameIter.next()
            if (entry.hash !in blobs || findBlobFile(entry.hash) == null) {
                nameIter.remove()
                changed = true
            }
        }

        val referencedHashes = names.values.mapTo(HashSet()) { it.hash }
        val unreferencedHashes = blobs.keys.filter { it !in referencedHashes }
        for (hash in unreferencedHashes) {
            blobs.remove(hash)
            File(backedUpDir, hash).delete()
            File(localOnlyDir, hash).delete()
            changed = true
        }

        if (changed) {
            index = MediaIndex(names = names, blobs = blobs)
            persistIndexLocked()
        }
    }

    private fun applyTierPlanLocked() {
        val plan = planTiers(index.blobs, backupBudgetBytes)
        for (hash in plan.backedUp) {
            val local = File(localOnlyDir, hash)
            val backed = File(backedUpDir, hash)
            if (local.isFile && !backed.isFile) {
                moveFileAtomically(local, backed)
            } else if (local.isFile && backed.isFile) {
                local.delete()
            }
        }
        for (hash in plan.localOnly) {
            val backed = File(backedUpDir, hash)
            val local = File(localOnlyDir, hash)
            if (backed.isFile && !local.isFile) {
                moveFileAtomically(backed, local)
            } else if (backed.isFile && local.isFile) {
                backed.delete()
            }
        }
    }

    private fun applySafetyCapLocked() {
        val evictions = selectCapEvictions(index.blobs, safetyCapBytes)
        if (evictions.isEmpty()) return
        val beforeBytes = index.blobs.values.sumOf { it.size }
        val evictedSet = evictions.toHashSet()
        val blobs = index.blobs.toMutableMap()
        for (hash in evictedSet) {
            File(backedUpDir, hash).delete()
            File(localOnlyDir, hash).delete()
            blobs.remove(hash)
        }
        val names = index.names.filterValues { it.hash !in evictedSet }
        val afterBytes = blobs.values.sumOf { it.size }
        index = MediaIndex(names = names, blobs = blobs)
        persistIndexLocked()
        onCapEvicted(evictions.size, beforeBytes, afterBytes)
    }

    /**
     * Files in either tier that the index does not name: a blob written before a crash kept its index
     * entry from being saved, or a leftover temp file. Nothing can show them, so they only take space.
     */
    private fun deleteOrphansLocked() {
        if (!indexParsed) return
        for (dir in listOf(backedUpDir, localOnlyDir)) {
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (!file.isFile) continue
                if (dir == backedUpDir && file.name == MEDIA_INDEX_FILENAME) continue
                if (file.name !in index.blobs) file.delete()
            }
        }
    }

    private fun findBlobFile(hash: String): File? {
        val backed = File(backedUpDir, hash)
        if (backed.isFile) return backed
        val local = File(localOnlyDir, hash)
        if (local.isFile) return local
        return null
    }

    private fun persistIndexLocked() {
        writeBytesAtomically(indexFile, encodeMediaIndex(index).toByteArray())
        indexParsed = true
    }

    private fun writeBytesAtomically(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            if (!temp.renameTo(file)) {
                file.delete()
                if (!temp.renameTo(file)) {
                    throw IOException("Could not replace ${file.name}")
                }
            }
        } finally {
            if (temp.exists()) {
                temp.delete()
            }
        }
    }

    private fun moveFileAtomically(src: File, dst: File): Boolean {
        dst.parentFile?.mkdirs()
        if (src.renameTo(dst)) return true
        val bytes = runCatching { src.readBytes() }.getOrNull() ?: return false
        return try {
            writeBytesAtomically(dst, bytes)
            src.delete()
            true
        } catch (_: IOException) {
            false
        }
    }
}
