/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.data

import android.content.Context
import android.content.SharedPreferences
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * How often the reader looked each dictionary word up, over the last [WINDOW_MS], kept on the device.
 *
 * Every lookup the reader made on purpose — the lookup sheet showing a word, or a word opened from a
 * search result — is one timestamp on that word, with where it came from. Two lookups of the same word
 * within [DEDUPE_MS] are one: the reader re-reading a word is not looking it up again. Timestamps
 * older than the window are dropped on every write, a word left with none goes, and the store never
 * holds more than [MAX_ENTRIES] words — the one looked up longest ago goes first.
 *
 * Each word also keeps the entry snapshot its last lookup carried (the recent-lookups shape), so Home
 * can draw and open it without asking the dictionary again.
 *
 * The reader can hide a word from Home's "Looked up often" for good. The hidden ids live under their
 * own key ([HiddenFrequent]), apart from the tally, so pruning a word's old lookups never brings it
 * back; a hidden word is still counted, and only [top] leaves it out.
 *
 * The rules live in [TallyBook] and [HiddenFrequent], which know nothing of Android, so they are
 * tested on the JVM; this object only reads and writes the preferences keys under one lock.
 */
object LookupTally {
    const val WINDOW_MS = 30L * 24 * 60 * 60 * 1000
    const val DEDUPE_MS = 30L * 60 * 1000
    const val MAX_ENTRIES = 500

    /** Where a lookup came from: the lookup sheet, or a word opened from a search result. */
    val SOURCES = setOf("sheet", "search")

    private const val PREFERENCES = "gaten_lookup_tally"
    private const val KEY = "tally"
    private const val HIDDEN_KEY = "hidden_from_frequent"

    private val mutex = Mutex()

    private fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private fun read(context: Context): TallyBook =
        TallyBook.fromJson(preferences(context).getString(KEY, null))

    /**
     * Records one lookup of [entry] (the recent-lookups JSON snapshot, with its `id`) from [source].
     *
     * @throws IllegalArgumentException when the entry has no id or the source is unknown.
     * @throws IOException when the write did not commit.
     */
    suspend fun record(context: Context, entry: JSONObject, source: String, now: Long) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val book = read(context)
            book.record(entry, source, now)
            if (!preferences(context).edit().putString(KEY, book.toJson().toString()).commit()) {
                throw IOException("The lookup count was not saved")
            }
        }
    }

    private fun readHidden(context: Context): HiddenFrequent =
        HiddenFrequent.fromJson(preferences(context).getString(HIDDEN_KEY, null))

    /**
     * The words looked up at least [minCount] times in the window, most often first, without the ones
     * the reader hid from the frequent list. Hidden words are left out before [limit] is applied, so
     * the list still fills from the words below them.
     */
    suspend fun top(context: Context, now: Long, minCount: Int = 2, limit: Int): List<TallyRow> =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                read(context).top(now, minCount, limit, readHidden(context).ids)
            }
        }

    /** Hides [entryId] from the frequent list for good; its lookups keep being counted. */
    suspend fun hideFromFrequent(context: Context, entryId: Int) =
        updateHidden(context) { it.hide(entryId) }

    /** Shows [entryId] in the frequent list again — the undo of [hideFromFrequent]. */
    suspend fun unhideFromFrequent(context: Context, entryId: Int) =
        updateHidden(context) { it.unhide(entryId) }

    private suspend fun updateHidden(context: Context, change: (HiddenFrequent) -> Unit) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val hidden = readHidden(context)
            change(hidden)
            if (!preferences(context).edit().putString(HIDDEN_KEY, hidden.toJson()).commit()) {
                throw IOException("The hidden word was not saved")
            }
        }
    }

    /** How many times the word [entryId] was looked up in the window. */
    suspend fun count(context: Context, entryId: Int, now: Long): Int =
        mutex.withLock { withContext(Dispatchers.IO) { read(context).count(entryId, now) } }
}

/** One lookup: when, and from where. */
data class Lookup(val at: Long, val source: String)

/** One row of the frequent list: the entry snapshot, its lookups in the window and the last one. */
data class TallyRow(val entry: JSONObject, val count: Int, val lastAt: Long)

/**
 * The tally's rules over plain data. Stored as one JSON object keyed by entry id, each value holding
 * `entry` (the snapshot), `timestamps` (epoch ms, oldest first) and `sources` (one per timestamp).
 */
class TallyBook private constructor(
    private val words: MutableMap<Int, Word>,
) {
    private class Word(var entry: JSONObject, val lookups: MutableList<Lookup>) {
        val latest: Long get() = lookups.maxOfOrNull { it.at } ?: Long.MIN_VALUE
    }

    val size: Int get() = words.size

    /** The lookups kept for [entryId], oldest first. */
    fun lookups(entryId: Int): List<Lookup> = words[entryId]?.lookups?.toList().orEmpty()

    fun record(entry: JSONObject, source: String, now: Long) {
        require(source in LookupTally.SOURCES) { "Unknown lookup source: $source" }
        val id = entry.optInt("id", 0)
        require(id != 0) { "Entry id is missing" }
        val word = words.getOrPut(id) { Word(entry, mutableListOf()) }
        word.entry = entry
        if (word.lookups.isEmpty() || now - word.latest >= LookupTally.DEDUPE_MS) {
            word.lookups.add(Lookup(now, source))
        }
        prune(now)
    }

    fun count(entryId: Int, now: Long): Int =
        words[entryId]?.lookups?.count { inWindow(it.at, now) } ?: 0

    fun top(now: Long, minCount: Int, limit: Int, hidden: Set<Int> = emptySet()): List<TallyRow> =
        words.entries
            .filter { it.key !in hidden }
            .map { (_, word) ->
                val recent = word.lookups.filter { inWindow(it.at, now) }
                TallyRow(word.entry, recent.size, recent.maxOfOrNull { it.at } ?: Long.MIN_VALUE)
            }
            .filter { it.count >= minCount && it.count > 0 }
            .sortedWith(compareByDescending<TallyRow> { it.count }.thenByDescending { it.lastAt })
            .take(limit.coerceAtLeast(0))

    private fun prune(now: Long) {
        val iterator = words.values.iterator()
        while (iterator.hasNext()) {
            val word = iterator.next()
            word.lookups.removeAll { !inWindow(it.at, now) }
            if (word.lookups.isEmpty()) iterator.remove()
        }
        if (words.size > LookupTally.MAX_ENTRIES) {
            val evicted = words.entries
                .sortedBy { it.value.latest }
                .take(words.size - LookupTally.MAX_ENTRIES)
                .map { it.key }
            evicted.forEach(words::remove)
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        for ((id, word) in words) {
            val timestamps = JSONArray()
            val sources = JSONArray()
            for (lookup in word.lookups) {
                timestamps.put(lookup.at)
                sources.put(lookup.source)
            }
            put(
                id.toString(),
                JSONObject()
                    .put("entry", word.entry)
                    .put("timestamps", timestamps)
                    .put("sources", sources),
            )
        }
    }

    companion object {
        /** A lookup at [at] still counts at [now]. A clock set back keeps the lookup rather than losing it. */
        private fun inWindow(at: Long, now: Long): Boolean = now - at < LookupTally.WINDOW_MS

        fun empty(): TallyBook = TallyBook(mutableMapOf())

        /** Reads the stored value; null or blank is an empty book, anything unreadable throws. */
        fun fromJson(stored: String?): TallyBook {
            if (stored.isNullOrBlank()) return empty()
            val root = JSONObject(stored)
            val words = mutableMapOf<Int, Word>()
            for (key in root.keys()) {
                val value = root.getJSONObject(key)
                val timestamps = value.getJSONArray("timestamps")
                val sources = value.optJSONArray("sources") ?: JSONArray()
                val lookups = MutableList(timestamps.length()) { index ->
                    Lookup(timestamps.getLong(index), sources.optString(index, "sheet"))
                }
                lookups.sortBy { it.at }
                words[key.toInt()] = Word(value.getJSONObject("entry"), lookups)
            }
            return TallyBook(words)
        }
    }
}

/**
 * The entry ids the reader hid from Home's "Looked up often", stored as a JSON array of ids. Hiding
 * is for good: nothing prunes this set, and an id stays hidden whether or not the word is still in
 * the tally.
 */
class HiddenFrequent private constructor(private val hidden: MutableSet<Int>) {
    val ids: Set<Int> get() = hidden.toSet()

    operator fun contains(entryId: Int): Boolean = entryId in hidden

    fun hide(entryId: Int) {
        require(entryId != 0) { "Entry id is missing" }
        hidden.add(entryId)
    }

    fun unhide(entryId: Int) {
        hidden.remove(entryId)
    }

    fun toJson(): String = JSONArray().apply { hidden.sorted().forEach { put(it) } }.toString()

    companion object {
        fun empty(): HiddenFrequent = HiddenFrequent(mutableSetOf())

        /** Reads the stored value; null or blank is an empty set, anything unreadable throws. */
        fun fromJson(stored: String?): HiddenFrequent {
            if (stored.isNullOrBlank()) return empty()
            val array = JSONArray(stored)
            return HiddenFrequent(MutableList(array.length()) { array.getInt(it) }.toMutableSet())
        }
    }
}
