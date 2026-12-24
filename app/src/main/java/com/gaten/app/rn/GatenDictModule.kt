/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.rn

import android.content.SharedPreferences
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.ReadableType
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.WritableArray
import com.gaten.app.data.LookupTally
import com.gaten.app.data.SearchHistory
import com.gaten.app.dict.DictionarySearch
import com.gaten.app.dict.SearchHit
import com.gaten.app.dict.SentenceFurigana
import com.gaten.app.dict.searchHeadwordFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * The dictionary search, for the RN screens.
 *
 * Everything is [DictionarySearch]'s and [JmdictRepository]'s own work — the ranking, the folding,
 * the deinflection and the bounds the Compose search screen shows. The repository arrives from
 * [GatenDictStore], whose first open copies the bundled database to filesDir, so the cost sits
 * behind the first query and not behind the module.
 *
 * There is no dictionary entry-by-id read: [JmdictRepository] answers surfaces, not ids. Recent
 * history reuses the search results the screen already has, so reopening one needs no new dictionary
 * query.
 */
class GatenDictModule(
    reactContext: com.facebook.react.bridge.ReactApplicationContext,
) : ReactContextBaseJavaModule(reactContext) {
    private val scope = bridgeScope()
    private val historyMutex = Mutex()

    /**
     * Wall-clock time behind one seam, as [com.gaten.app.support.SupportPreferences] keeps its own:
     * the AnkiDroid lint check the release build runs rejects a bare `System.currentTimeMillis()`,
     * and React Native builds this module, so there is no constructor to take a clock through.
     */
    private val now: () -> Long = System::currentTimeMillis

    init {
        GatenBridgeEmitter.attach(reactContext)
    }

    override fun getName(): String = NAME

    override fun invalidate() {
        scope.cancel()
    }

    /**
     * The results for [query], most likely first — [DictionarySearch.search]'s own rows, with the
     * entry's fields and the match that reached it.
     *
     * Rejects with `E_DICT_OPEN` when the repository could not be opened (the asset is missing or
     * the copy could not be installed); a query the dictionary cannot answer is not an error, it is
     * an empty list.
     */
    @ReactMethod
    fun search(query: String, promise: Promise) {
        scope.launch {
            try {
                val repository = GatenDictStore.repository(reactApplicationContext)
                val hits = DictionarySearch.search(
                    query,
                    repository::lookup,
                    repository::lookupPrefix,
                    repository::lookupLoose,
                    repository::lookupEnglish,
                )
                promise.resolve(hits.toJsArray())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_OPEN_FAILED, "Could not open the dictionary: ${e.message}", e)
            }
        }
    }

    /**
     * Up to three example sentences for [term], shortest first, read from the bundled Tanaka
     * Corpus with no network at all. [term] is the card's dictionary form; an empty list means the
     * corpus has no sentence for it, which is not an error.
     */
    @ReactMethod
    fun examples(term: String, promise: Promise) {
        scope.launch {
            try {
                val repository = GatenDictStore.examples(reactApplicationContext)
                val examples = repository.lookup(term.trim(), 3)
                promise.resolve(Arguments.createArray().apply {
                    for (example in examples) {
                        pushMap(Arguments.createMap().apply {
                            putString("japanese", example.japanese)
                            putString("english", example.english)
                        })
                    }
                })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_EXAMPLES, "Could not read examples: ${e.message}", e)
            }
        }
    }

    @ReactMethod
    fun furigana(sentence: String, promise: Promise) {
        scope.launch {
            try {
                val repository = GatenDictStore.repository(reactApplicationContext)
                val spans = withContext(Dispatchers.Default) {
                    SentenceFurigana.annotate(sentence, repository::lookup)
                }
                promise.resolve(Arguments.createArray().apply {
                    for (span in spans) {
                        pushMap(Arguments.createMap().apply {
                            putInt("start", span.start)
                            putInt("end", span.end)
                            putString("reading", span.reading)
                        })
                    }
                })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_OPEN_FAILED, "Could not compute furigana: ${e.message}", e)
            }
        }
    }

    /**
     * True when [query] is something the search can be asked about — Japanese, or romaji the
     * converter reads in full ([DictionarySearch.isSearchable]). The screen uses this to tell a
     * query it has no answer for from one it has not looked up yet.
     */
    @ReactMethod
    fun isSearchable(query: String, promise: Promise) {
        promise.resolve(DictionarySearch.isSearchable(query))
    }

    /** The most recently opened dictionary entries, in the order they were opened. */
    @ReactMethod
    fun recentLookups(promise: Promise) {
        scope.launch {
            try {
                val entries = historyMutex.withLock {
                    withContext(Dispatchers.IO) {
                        preferences().getString(KEY_RECENT_LOOKUPS, "[]")?.let(::JSONArray)
                            ?: JSONArray()
                    }
                }
                promise.resolve(entries.toJsArray())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_HISTORY, "Could not read recent lookups", e)
            }
        }
    }

    /** Saves the entry the reader opened in word detail, keeping the latest twelve unique ids. */
    @ReactMethod
    fun rememberLookup(entry: ReadableMap, promise: Promise) {
        scope.launch {
            try {
                val value = entry.toHistoryJson()
                historyMutex.withLock {
                    withContext(Dispatchers.IO) {
                        val preferences = preferences()
                        val old = preferences.getString(KEY_RECENT_LOOKUPS, "[]")?.let(::JSONArray)
                            ?: JSONArray()
                        val updated = JSONArray().put(value)
                        for (index in 0 until old.length()) {
                            val prior = old.getJSONObject(index)
                            if (prior.getInt("id") != value.getInt("id") &&
                                updated.length() < MAX_RECENT_LOOKUPS
                            ) {
                                updated.put(prior)
                            }
                        }
                        if (!preferences.edit().putString(KEY_RECENT_LOOKUPS, updated.toString()).commit()) {
                            throw IOException("Recent lookup history was not saved")
                        }
                    }
                }
                promise.resolve(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                promise.reject(CODE_HISTORY_INPUT, e.message, e)
            } catch (e: Exception) {
                promise.reject(CODE_HISTORY, "Could not save recent lookup", e)
            }
        }
    }

    /**
     * Counts one lookup of [entry] from [source] (`sheet` or `search`) towards how often the reader
     * looks the word up. A second lookup within half an hour is the same one; see [LookupTally].
     */
    @ReactMethod
    fun recordLookup(entry: ReadableMap, source: String, promise: Promise) {
        scope.launch {
            try {
                LookupTally.record(reactApplicationContext, entry.toHistoryJson(), source, now())
                promise.resolve(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                promise.reject(CODE_HISTORY_INPUT, e.message, e)
            } catch (e: Exception) {
                promise.reject(CODE_HISTORY, "Could not count the lookup", e)
            }
        }
    }

    /**
     * The words looked up at least twice in the last 30 days, most often first, at most [limit]:
     * each `{entry, count, lastAt}`.
     */
    @ReactMethod
    fun frequentLookups(limit: Double, promise: Promise) {
        scope.launch {
            try {
                val rows = LookupTally.top(
                    reactApplicationContext,
                    now(),
                    limit = limit.toInt(),
                )
                promise.resolve(Arguments.createArray().apply {
                    for (row in rows) {
                        pushMap(Arguments.createMap().apply {
                            putMap("entry", row.entry.toJsMap())
                            putInt("count", row.count)
                            putDouble("lastAt", row.lastAt.toDouble())
                        })
                    }
                })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_HISTORY, "Could not read the words looked up often", e)
            }
        }
    }

    /**
     * Hides the word [entryId] from Home's "Looked up often" for good. It is still counted — only the
     * frequent list leaves it out.
     */
    @ReactMethod
    fun hideFromFrequent(entryId: Double, promise: Promise) {
        scope.launch {
            try {
                LookupTally.hideFromFrequent(reactApplicationContext, entryId.toInt())
                promise.resolve(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                promise.reject(CODE_HISTORY_INPUT, e.message, e)
            } catch (e: Exception) {
                promise.reject(CODE_HISTORY, "Could not hide the word", e)
            }
        }
    }

    /** Shows the word [entryId] in "Looked up often" again: the undo of [hideFromFrequent]. */
    @ReactMethod
    fun unhideFromFrequent(entryId: Double, promise: Promise) {
        scope.launch {
            try {
                LookupTally.unhideFromFrequent(reactApplicationContext, entryId.toInt())
                promise.resolve(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_HISTORY, "Could not show the word again", e)
            }
        }
    }

    /** How many times the word [entryId] was looked up in the last 30 days. */
    @ReactMethod
    fun lookupCount(entryId: Double, promise: Promise) {
        scope.launch {
            try {
                promise.resolve(
                    LookupTally.count(reactApplicationContext, entryId.toInt(), now()),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_HISTORY, "Could not read the lookup count", e)
            }
        }
    }

    /** The queries the reader has run, most recent first. */
    @ReactMethod
    fun recentSearches(promise: Promise) {
        scope.launch {
            try {
                val queries = SearchHistory.recents(reactApplicationContext)
                promise.resolve(Arguments.createArray().apply {
                    for (query in queries) {
                        pushString(query)
                    }
                })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                promise.reject(CODE_HISTORY, "Could not read recent searches", e)
            }
        }
    }

    /**
     * Saves a query the reader searched with, keeping the latest [SearchHistory.LIMIT] unique
     * queries. The screen's own debounce asks about text the reader is still typing, so only the
     * queries they acted on reach here.
     */
    @ReactMethod
    fun rememberSearch(query: String, promise: Promise) {
        scope.launch {
            try {
                SearchHistory.remember(reactApplicationContext, query)
                promise.resolve(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                promise.reject(CODE_HISTORY_INPUT, e.message, e)
            } catch (e: Exception) {
                promise.reject(CODE_HISTORY, "Could not save recent search", e)
            }
        }
    }

    private fun List<SearchHit>.toJsArray(): WritableArray =
        Arguments.createArray().apply {
            forEach { hit -> pushMap(hit.toJsMap()) }
        }

    private fun SearchHit.toJsMap() = Arguments.createMap().apply {
        putInt("id", entry.id)
        putString("primary", entry.primary)
        putString("headword", searchHeadwordFor(this@toJsMap))
        putArray("kanji", entry.kanji.toJsStrings())
        putArray("kana", entry.kana.toJsStrings())
        putArray("glosses", entry.glosses.toJsStrings())
        putArray("pos", entry.pos.toJsStrings())
        putBoolean("common", entry.common)
        putString("match", match.name)
        putString("form", form)
        if (matchedSense != null) putInt("matchedSense", matchedSense)
    }

    private fun List<String>.toJsStrings(): WritableArray =
        Arguments.createArray().apply { forEach { pushString(it) } }

    private fun JSONArray.toJsArray(): WritableArray = Arguments.createArray().apply {
        for (index in 0 until length()) {
            pushMap(getJSONObject(index).toJsMap())
        }
    }

    // Qualify JSON reads: the React Native output map and arrays also expose getters.
    private fun JSONObject.toJsMap() = Arguments.createMap().apply {
        putInt("id", this@toJsMap.getInt("id"))
        putString("primary", this@toJsMap.getString("primary"))
        val headword = if (this@toJsMap.has("headword") && !this@toJsMap.isNull("headword")) {
            this@toJsMap.optString("headword").trim()
        } else {
            ""
        }
        if (headword.isNotEmpty()) putString("headword", headword)
        putArray("kanji", this@toJsMap.getJSONArray("kanji").toJsStrings())
        putArray("kana", this@toJsMap.getJSONArray("kana").toJsStrings())
        putArray("glosses", this@toJsMap.getJSONArray("glosses").toJsStrings())
        putArray("pos", this@toJsMap.getJSONArray("pos").toJsStrings())
        putBoolean("common", this@toJsMap.getBoolean("common"))
        putString("match", this@toJsMap.getString("match"))
        putString("form", this@toJsMap.getString("form"))
        if (this@toJsMap.has("matchedSense") && !this@toJsMap.isNull("matchedSense")) {
            putInt("matchedSense", this@toJsMap.getInt("matchedSense"))
        }
    }

    private fun JSONArray.toJsStrings(): WritableArray = Arguments.createArray().apply {
        for (index in 0 until length()) pushString(this@toJsStrings.getString(index))
    }

    private fun ReadableMap.toHistoryJson(): JSONObject {
        val id = if (hasKey("id") && !isNull("id")) getInt("id") else 0
        val primary = if (hasKey("primary") && !isNull("primary")) getString("primary")?.trim() else null
        val headword = if (hasKey("headword") && !isNull("headword")) {
            getString("headword")?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val match = if (hasKey("match") && !isNull("match")) getString("match") else null
        val form = if (hasKey("form") && !isNull("form")) getString("form") else null
        require(id != 0) { "Entry id is missing" }
        require(!primary.isNullOrEmpty()) { "Entry spelling is missing" }
        require(match != null && match in MATCHES) { "Entry match type is invalid" }
        require(!form.isNullOrEmpty()) { "Entry search form is missing" }

        return JSONObject()
            .put("id", id)
            .put("primary", primary)
            .apply { if (headword != null) put("headword", headword) }
            .put("kanji", getStringList("kanji"))
            .put("kana", getStringList("kana"))
            .put("glosses", getStringList("glosses"))
            .put("pos", getStringList("pos"))
            .put("common", hasKey("common") && !isNull("common") && getBoolean("common"))
            .put("match", match)
            .put("form", form)
            .apply {
                if (hasKey("matchedSense") && !isNull("matchedSense")) {
                    put("matchedSense", getInt("matchedSense"))
                }
            }
    }

    private fun ReadableMap.getStringList(name: String): JSONArray {
        val values = if (hasKey(name) && !isNull(name)) getArray(name) else null
        return JSONArray().apply {
            if (values != null) {
                for (index in 0 until values.size()) {
                    require(values.getType(index) == ReadableType.String) { "$name contains a non-string value" }
                    put(values.getString(index).orEmpty())
                }
            }
        }
    }

    private fun preferences(): SharedPreferences = SearchHistory.preferences(reactApplicationContext)

    companion object {
        const val NAME = "GatenDict"

        /** The only failure the search can produce: the repository never opened. */
        const val CODE_OPEN_FAILED = "E_DICT_OPEN"
        const val CODE_HISTORY = "E_DICT_HISTORY"
        const val CODE_EXAMPLES = "E_DICT_EXAMPLES"
        const val CODE_HISTORY_INPUT = "E_DICT_HISTORY_INPUT"

        private const val KEY_RECENT_LOOKUPS = "recent_lookups"
        private const val MAX_RECENT_LOOKUPS = 12

        private val MATCHES = setOf("EXACT", "NORMALIZED", "LOOSE", "PREFIX", "ENGLISH")
    }
}
