/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.dict

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import com.gaten.app.data.BundledDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/**
 * One dictionary entry, as stored by the compressed JMdict database bundled in `assets/db`.
 *
 * [primary] is the display form: the first kanji form when the entry has one, otherwise the first
 * kana form. [kanji]/[kana] are the individual forms, [glosses] the first senses' english
 * glosses, [pos] the human-readable parts of speech.
 */
data class DictEntry(
    val id: Int,
    val primary: String,
    val kanji: List<String>,
    val kana: List<String>,
    val glosses: List<String>,
    val pos: List<String>,
    val common: Boolean
)

/**
 * Compact 1 MB power-of-2 Bloom filter (`1 << 23` bits, 4 Kirsch-Mitzenmacher probes over UTF-16
 * chars with zero allocations). Eliminates >99.5% of SQLite miss roundtrips in [WordScanner].
 */
internal class TermBloomFilter(val bits: ByteArray) {
    init {
        require(bits.size == BYTE_SIZE)
    }

    fun add(term: String) {
        val (h1, h2) = hashPair(term)
        for (i in 0 until NUM_HASHES) {
            val bit = (h1 + i * h2) and BIT_MASK
            bits[bit ushr 3] = (bits[bit ushr 3].toInt() or (1 shl (bit and 7))).toByte()
        }
    }

    fun mayContain(term: String): Boolean {
        val (h1, h2) = hashPair(term)
        for (i in 0 until NUM_HASHES) {
            val bit = (h1 + i * h2) and BIT_MASK
            if ((bits[bit ushr 3].toInt() and (1 shl (bit and 7))) == 0) return false
        }
        return true
    }

    private fun hashPair(s: String): Pair<Int, Int> {
        var h1 = 0x811c9dc5.toInt()
        var h2 = 0x9e3779b9.toInt()
        for (i in 0 until s.length) {
            val c = s[i].code
            h1 = (h1 xor c) * 0x01000193
            h2 = ((h2 shl 5) + h2) xor (c * 0x27d4eb2d)
        }
        // Ensure h2 is odd so successive probes cover the full power-of-2 bit table.
        return h1 to (h2 or 1)
    }

    companion object {
        private const val BIT_SHIFT = 23 // 8,388,608 bits = 1.0 MB
        const val BYTE_SIZE = 1 shl (BIT_SHIFT - 3)
        private const val BIT_MASK = (1 shl BIT_SHIFT) - 1
        private const val NUM_HASHES = 4
        private const val CACHE_MAGIC = 0x47424C31 // "GBL1"

        fun loadOrBuild(db: SQLiteDatabase, cacheFile: File?): Pair<TermBloomFilter, TermBloomFilter>? {
            if (cacheFile != null && cacheFile.isFile && cacheFile.length() == (8L + BYTE_SIZE * 2L)) {
                try {
                    val bytes = cacheFile.readBytes()
                    val hdr = ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
                    if (hdr.int == CACHE_MAGIC && hdr.int == BYTE_SIZE) {
                        val terms = TermBloomFilter(bytes.copyOfRange(8, 8 + BYTE_SIZE))
                        val names = TermBloomFilter(bytes.copyOfRange(8 + BYTE_SIZE, 8 + BYTE_SIZE * 2))
                        return terms to names
                    }
                } catch (_: Throwable) {}
            }

            val t0 = SystemClock.elapsedRealtime()
            val terms = TermBloomFilter(ByteArray(BYTE_SIZE))
            val names = TermBloomFilter(ByteArray(BYTE_SIZE))
            db.rawQuery("SELECT term FROM terms", null).use { c ->
                while (c.moveToNext()) {
                    val s = c.getString(0)
                    if (s != null && s.isNotEmpty()) terms.add(s)
                }
            }
            db.rawQuery("SELECT term FROM names", null).use { c ->
                while (c.moveToNext()) {
                    val s = c.getString(0)
                    if (s != null && s.isNotEmpty()) names.add(s)
                }
            }
            Log.d("GatenDict", "Built JMdict Bloom filters (2 MB) in ${SystemClock.elapsedRealtime() - t0} ms")

            if (cacheFile != null) {
                runCatching {
                    val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
                    val hdr = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(CACHE_MAGIC)
                        .putInt(BYTE_SIZE)
                        .array()
                    FileOutputStream(tmp).use { out ->
                        out.write(hdr)
                        out.write(terms.bits)
                        out.write(names.bits)
                    }
                    if (!tmp.renameTo(cacheFile)) {
                        cacheFile.delete()
                        tmp.renameTo(cacheFile)
                    }
                }
            }
            return terms to names
        }
    }
}

/**
 * Read-only access to the JMdict database bundled with the app.
 *
 * The database ships uncompressed as `assets/db/jmdict.sqlite` and is copied once to
 * `filesDir/jmdict.sqlite` on the first [open] by [BundledDatabase], which also keeps the copied
 * file in step with the packaged asset when an update ships a new one.
 *
 * Prefer [shared] for overlay lookups so the SQLite page cache, Bloom filters, and term LRU cache
 * stay warm across scans instead of reopening the 113 MB database on every tap.
 */
class JmdictRepository private constructor(
    private val db: SQLiteDatabase,
    private val persistent: Boolean = false
) {
    private val rwLock = ReentrantReadWriteLock()
    @Volatile
    private var closed = false

    @Volatile
    private var termsBloom: TermBloomFilter? = null

    @Volatile
    private var namesBloom: TermBloomFilter? = null

    private val lookupCache = LruCache<String, List<DictEntry>>(4096)

    val isOpen: Boolean get() = !closed && db.isOpen

    companion object {
        private const val TAG = "GatenDict"
        private const val ASSET_PATH = "db/jmdict.sqlite"
        private const val DB_FILE_NAME = "jmdict.sqlite"
        private const val DEFAULT_LIMIT = 8

        private val sharedMutex = Mutex()
        private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile
        private var sharedInstance: JmdictRepository? = null

        private const val LOOKUP_SQL =
            "SELECT e.id, e.kanji, e.kana, e.gloss, e.pos, e.common " +
                "FROM terms t JOIN entries e ON e.id = t.entry_id " +
                "WHERE t.term = ? ORDER BY t.common DESC, (e.kanji = '') DESC, e.id ASC LIMIT ?"

        private const val PREFIX_SQL =
            "SELECT e.id, e.kanji, e.kana, e.gloss, e.pos, e.common " +
                "FROM terms t JOIN entries e ON e.id = t.entry_id " +
                "WHERE t.term >= ? AND t.term < ? ORDER BY t.term ASC LIMIT ?"

        private const val PREFIX_OVER_READ = 2

        private const val LOOSE_SQL =
            "SELECT e.id, e.kanji, e.kana, e.gloss, e.pos, e.common " +
                "FROM loose l JOIN entries e ON e.id = l.entry_id " +
                "WHERE l.reading = ? ORDER BY l.common DESC, (e.kanji = '') DESC, e.id ASC LIMIT ?"

        private const val ENGLISH_SQL =
            "SELECT e.id, e.kanji, e.kana, e.gloss, e.pos, e.common " +
                "FROM gloss_fts JOIN entries e ON e.id = gloss_fts.docid " +
                "WHERE gloss_fts MATCH ? ORDER BY e.common DESC, LENGTH(e.gloss) ASC, e.id ASC LIMIT ?"

        private const val NAME_LOOKUP_SQL = "SELECT kind, gloss FROM names WHERE term = ?"

        /** Returns the process-wide warm [JmdictRepository] singleton (never closed by overlays). */
        suspend fun shared(context: Context): JmdictRepository {
            sharedInstance?.takeIf { it.isOpen }?.let { return it }
            val appCtx = context.applicationContext
            return sharedMutex.withLock {
                sharedInstance?.takeIf { it.isOpen }?.let { return@withLock it }
                val t0 = SystemClock.elapsedRealtime()
                val db = BundledDatabase.openReadOnly(appCtx, ASSET_PATH, DB_FILE_NAME)
                val repo = JmdictRepository(db, persistent = true)
                sharedInstance = repo
                Log.d(TAG, "Opened shared JMdict in ${SystemClock.elapsedRealtime() - t0} ms")
                preloadScope.launch { repo.warmBloomFilters(appCtx) }
                repo
            }
        }

        /** Warms the shared JMdict database & Bloom filters in the background on service connect. */
        fun preloadAsync(context: Context) {
            val appCtx = context.applicationContext
            preloadScope.launch {
                runCatching {
                    shared(appCtx)
                }.onFailure {
                    Log.w(TAG, "JMdict preload failed", it)
                }
            }
        }

        /** Opens an independent read-only handle (for callers that manage their own [close]). */
        suspend fun open(context: Context): JmdictRepository = JmdictRepository(
            BundledDatabase.openReadOnly(context, ASSET_PATH, DB_FILE_NAME),
            persistent = false
        )
    }

    private fun warmBloomFilters(appContext: Context) {
        if (termsBloom != null && namesBloom != null) return
        val dbFile = File(appContext.filesDir, DB_FILE_NAME)
        val stamp = "${dbFile.length()}_${dbFile.lastModified()}"
        val cacheFile = File(appContext.codeCacheDir, "jmdict_bloom_v1_$stamp.bin")
        rwLock.readLock().withLock {
            if (closed || !db.isOpen) return
            val pair = runCatching { TermBloomFilter.loadOrBuild(db, cacheFile) }
                .onFailure { Log.w(TAG, "Bloom filter load/build failed", it) }
                .getOrNull() ?: return
            termsBloom = pair.first
            namesBloom = pair.second
            Log.d(TAG, "JMdict Bloom filters ready (${cacheFile.name})")
        }
    }

    /**
     * Exact-term lookup over the `terms` index, ordered common-first then by entry id, followed by
     * any JMnedict proper noun with that exact form.
     */
    fun lookup(term: String, limit: Int = DEFAULT_LIMIT): List<DictEntry> {
        if (term.isEmpty() || limit <= 0) return emptyList()
        if (limit == DEFAULT_LIMIT) {
            lookupCache.get(term)?.let { return it }
        }

        val tb = termsBloom
        val nb = namesBloom
        val maybeInTerms = tb == null || tb.mayContain(term)
        val maybeInNames = nb == null || nb.mayContain(term)
        if (!maybeInTerms && !maybeInNames) {
            return emptyList()
        }

        val result = rwLock.readLock().withLock {
            if (closed || !db.isOpen) return emptyList()

            val entries = ArrayList<DictEntry>(minOf(limit, 8))
            val seenIds = HashSet<Int>(8)
            if (maybeInTerms) {
                db.rawQuery(LOOKUP_SQL, arrayOf(term, limit.toString())).use { cursor ->
                    while (cursor.moveToNext()) {
                        val entry = cursor.readEntryFast()
                        if (seenIds.add(entry.id)) entries.add(entry)
                    }
                }
            }

            if (maybeInNames && entries.size < limit) {
                db.rawQuery(NAME_LOOKUP_SQL, arrayOf(term)).use { cursor ->
                    while (cursor.moveToNext() && entries.size < limit) {
                        val kind = cursor.getString(0)
                        val gloss = cursor.getString(1)
                        entries.add(
                            DictEntry(
                                id = -(term + kind).hashCode(),
                                primary = term,
                                kanji = listOf(term),
                                kana = emptyList(),
                                glosses = listOf(gloss),
                                pos = listOf(kind),
                                common = false
                            )
                        )
                    }
                }
            }
            entries
        }
        if (limit == DEFAULT_LIMIT) {
            lookupCache.put(term, result)
        }
        return result
    }

    fun lookupPrefix(prefix: String, limit: Int = 8): List<DictEntry> = rwLock.readLock().withLock {
        if (closed || !db.isOpen || prefix.isEmpty() || limit <= 0) return emptyList()
        val upper = DictionarySearch.prefixUpperBound(prefix)
        if (upper <= prefix) return emptyList()

        val entries = ArrayList<DictEntry>(minOf(limit, 8))
        val seenIds = HashSet<Int>()
        val rows = limit * PREFIX_OVER_READ
        db.rawQuery(PREFIX_SQL, arrayOf(prefix, upper, rows.toString())).use { cursor ->
            while (cursor.moveToNext() && entries.size < limit) {
                val entry = cursor.readEntryFast()
                if (seenIds.add(entry.id)) entries.add(entry)
            }
        }
        return entries
    }

    fun lookupLoose(reading: String, limit: Int = 8): List<DictEntry> = rwLock.readLock().withLock {
        if (closed || !db.isOpen || reading.isEmpty() || limit <= 0) return emptyList()

        val entries = ArrayList<DictEntry>(minOf(limit, 8))
        val seenIds = HashSet<Int>()
        db.rawQuery(LOOSE_SQL, arrayOf(reading, limit.toString())).use { cursor ->
            while (cursor.moveToNext()) {
                val entry = cursor.readEntryFast()
                if (seenIds.add(entry.id)) entries.add(entry)
            }
        }
        return entries
    }

    fun lookupEnglish(query: String, limit: Int = 300): List<DictEntry> = rwLock.readLock().withLock {
        if (closed || !db.isOpen || query.isEmpty() || limit <= 0) return emptyList()
        val tokens = DictionarySearch.extractAsciiTokens(query.lowercase())
        if (tokens.isEmpty()) return emptyList()

        val exactFts = tokens.joinToString(" ") { "\"$it\"" }
        val last = tokens.last()
        val prefixFts = if (last.length >= 2) {
            val head = tokens.dropLast(1).joinToString(" ") { "\"$it\"" }
            if (head.isEmpty()) "$last*" else "$head $last*"
        } else {
            null
        }

        val entries = ArrayList<DictEntry>(minOf(limit, 64))
        val seenIds = HashSet<Int>()
        val exactLimit = if (prefixFts != null && limit > 1) limit - limit / 6 else limit
        db.rawQuery(ENGLISH_SQL, arrayOf(exactFts, exactLimit.toString())).use { cursor ->
            while (cursor.moveToNext() && entries.size < limit) {
                val entry = cursor.readEntryFast()
                if (seenIds.add(entry.id)) entries.add(entry)
            }
        }

        if (prefixFts != null && entries.size < limit) {
            db.rawQuery(ENGLISH_SQL, arrayOf(prefixFts, limit.toString())).use { cursor ->
                while (cursor.moveToNext() && entries.size < limit) {
                    val entry = cursor.readEntryFast()
                    if (seenIds.add(entry.id)) entries.add(entry)
                }
            }
        }
        return entries
    }

    /**
     * Releases the underlying read-only [SQLiteDatabase], waiting for any active read query.
     * A no-op on the process-wide [shared] instance so overlays never throw away the hot page cache.
     */
    fun close() {
        if (persistent) return
        rwLock.writeLock().withLock {
            if (!closed) {
                closed = true
                db.close()
            }
        }
    }
}

/** Reads fixed-order columns `(0:id, 1:kanji, 2:kana, 3:gloss, 4:pos, 5:common)` with zero name lookup. */
private fun Cursor.readEntryFast(): DictEntry {
    val id = getInt(0)
    val kanji = splitJoined(1, " ")
    val kana = splitJoined(2, " ")
    return DictEntry(
        id = id,
        primary = kanji.firstOrNull() ?: kana.firstOrNull() ?: "",
        kanji = kanji,
        kana = kana,
        glosses = splitJoined(3, " | "),
        pos = splitJoined(4, " | "),
        common = getInt(5) != 0
    )
}

private fun Cursor.splitJoined(index: Int, separator: String): List<String> {
    val value = getString(index)
    return if (value.isEmpty()) emptyList() else value.split(separator).filter { it.isNotEmpty() }
}
