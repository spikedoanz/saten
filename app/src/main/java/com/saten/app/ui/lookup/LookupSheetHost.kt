/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.ui.lookup

import android.content.Context
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.View
import com.facebook.react.ReactHost
import com.facebook.react.bridge.Arguments
import com.facebook.react.interfaces.fabric.ReactSurface
import com.facebook.react.runtime.ReactSurfaceImpl
import com.saten.app.MainApplication
import com.saten.app.R
import com.saten.app.dict.DictEntry
import com.saten.app.dict.SearchMatch
import com.saten.app.dict.ScannedWord
import com.saten.app.dict.headwordFor
import com.saten.app.rn.SatenLookupSheetModule
import com.saten.app.rn.ReactHostLifecycle
import com.saten.app.ui.theme.AccentThemeOverlay
import org.json.JSONArray
import org.json.JSONObject

/**
 * The React Native side of the lookup overlay.
 *
 * The overlay window stays native — the accessibility service owns it, freezes the capture and
 * draws the selection — but every sheet inside it is the app's own RN UI. One session mounts one
 * [ReactSurface] onto the **application's existing [ReactHost]** ([MainApplication.reactHost]), so
 * the sheet shares the instance, JS bundle, TurboModules and Hermes runtime the main app already
 * runs: no second runtime and no Activity. Each overlay session opens its own surface and stops it
 * on close; the shared host is never touched.
 *
 * All calls are main-thread, like the window they add to. State reaches JS two ways: the first map
 * rides the surface's initial props, and every later map is also emitted as
 * [com.saten.app.rn.SatenBridgeEmitter.LOOKUP_SHEET_STATE], so a late listener can catch up through
 * [SatenLookupSheetModule.getState].
 */
object LookupSheetHost {

    /** An open sheet: its root view and the way to stop it. */
    interface Session {
        val view: View
        fun stop()
    }

    /**
     * The sheet surface the reader can see right now, if an overlay session is open.
     *
     * Haptics are performed through a view that belongs to the window on screen: the overlay is that
     * window while a lookup is up, and the main activity may not even be alive when the lookup was
     * triggered from another app. Read from the modules thread, so it is volatile.
     */
    @Volatile
    private var visible: View? = null

    /** The visible sheet surface, or null when no overlay session is open. */
    fun currentView(): View? = visible

    /** What the sheet can ask the overlay to do. */
    interface Actions {
        fun onClose()
        fun onSelectAgain()
        fun onTextEntryActive(active: Boolean)
        fun onReady()
        /** Open the app's WaniKani settings page (an existing permission flow, not a new route). */
        fun onOpenSettingsPage(page: String)
    }

    const val MODULE_NAME = "SatenLookupSheet"

    /** The state key names the RN root reads. Kept together so both sides agree. */
    const val KEY_SESSION = "sessionId"
    const val KEY_MODE = "mode"
    const val KEY_SOURCE = "source"
    const val KEY_WORDS = "words"
    const val KEY_SELECTED = "selected"
    const val KEY_TOUCHED = "touched"
    const val KEY_QUERY = "query"
    const val KEY_EMPTY_KIND = "emptyKind"
    const val KEY_CROP_TO_SENTENCE = "cropToSentence"
    const val MODE_SHEET = "sheet"
    const val MODE_SEARCH = "search"
    const val MODE_EMPTY = "empty"
    const val MODE_HIDDEN = "hidden"
    const val EMPTY_NO_TEXT = "noText"
    const val EMPTY_NO_MATCHES = "noMatches"

    /** Creates a surface for one overlay session and returns its handle, or null if RN cannot mount. */
    fun open(
        context: Context,
        initialProps: Bundle,
        hostActions: Actions
    ): Session? {
        val app = context.applicationContext as? MainApplication ?: return null
        val reactHost: ReactHost = app.reactHost
        val themedContext = ContextThemeWrapper(context, R.style.Theme_Saten).apply {
            AccentThemeOverlay.apply(this)
        }
        val surface: ReactSurface = reactHost.createSurface(themedContext, MODULE_NAME, initialProps)
        val view = surface.view ?: return null
        // Attach the session's actions and reset the publish/ready handshake BEFORE starting the
        // surface: on a warm ReactHost, JS runs and calls `bridge.ready()` within ~1 ms, which
        // would race with an `attach()` placed after `surface.start()`.
        visible = view
        SatenLookupSheetModule.attach(hostActions)
        // Resume the shared host before starting the surface; this session holds it open until stop.
        ReactHostLifecycle.onSheetSessionOpened(reactHost)
        surface.start()
        return object : Session {
            override val view: View = view
            private var stopped = false
            override fun stop() {
                if (stopped) return
                stopped = true
                if (visible === view) visible = null
                surface.stop()
                ReactHostLifecycle.onSheetSessionClosed()
            }
        }
    }

    /** The surface was stopped and taken down; forget the session's actions. */
    fun close() {
        visible = null
        SatenLookupSheetModule.detach()
    }

    /**
     * Builds and publishes the whole state the RN sheet renders. [words] are the resolved
     * [ScannedWord]s with their actual dictionary entries — the overlay already chose them, so the
     * RN side never re-searches a surface or guesses which entry the reader's selection meant.
     */
    fun publish(
        sessionId: String,
        mode: String,
        source: String,
        words: List<ScannedWord> = emptyList(),
        selected: Int = 0,
        touched: Int? = null,
        searchQuery: String = "",
        emptyKind: String? = null,
        cropToSentence: Boolean = true
    ) {
        val state = Arguments.createMap().apply {
            putString(KEY_SESSION, sessionId)
            putString(KEY_MODE, mode)
            putString(KEY_SOURCE, source)
            putInt(KEY_SELECTED, selected)
            putInt(KEY_TOUCHED, touched ?: -1)
            putString(KEY_QUERY, searchQuery)
            if (emptyKind != null) putString(KEY_EMPTY_KIND, emptyKind)
            putBoolean(KEY_CROP_TO_SENTENCE, cropToSentence)
            putString(KEY_WORDS, wordsToJson(words))
        }
        SatenLookupSheetModule.publish(state)
    }

    fun initialState(
        sessionId: String,
        mode: String,
        source: String,
        words: List<ScannedWord> = emptyList(),
        selected: Int = 0,
        touched: Int? = null,
        searchQuery: String = "",
        emptyKind: String? = null,
        cropToSentence: Boolean = true
    ): Bundle = Bundle().apply {
        putString(KEY_SESSION, sessionId)
        putString(KEY_MODE, mode)
        putString(KEY_SOURCE, source)
        putInt(KEY_SELECTED, selected)
        putInt(KEY_TOUCHED, touched ?: -1)
        putString(KEY_QUERY, searchQuery)
        if (emptyKind != null) putString(KEY_EMPTY_KIND, emptyKind)
        putBoolean(KEY_CROP_TO_SENTENCE, cropToSentence)
        putString(KEY_WORDS, wordsToJson(words))
    }

    /** Serializes the resolved words to the JSON the RN sheet parses. */
    fun wordsToJson(words: List<ScannedWord>): String {
        val array = JSONArray()
        words.forEach { word ->
            array.put(
                JSONObject().apply {
                    put("surface", word.surface)
                    put("baseForm", word.baseForm)
                    put("context", word.context)
                    put("start", word.start)
                    put("end", word.end)
                    put(
                        "sentenceBoxes",
                        JSONArray().apply {
                            word.sentenceBoxes.forEach { box ->
                                put(
                                    JSONObject().apply {
                                        put("left", box.left)
                                        put("top", box.top)
                                        put("right", box.right)
                                        put("bottom", box.bottom)
                                    }
                                )
                            }
                        }
                    )
                    put(
                        "entries",
                        JSONArray().apply {
                            word.entries.forEach { entry ->
                                put(entryToJson(word, entry))
                            }
                        }
                    )
                }
            )
        }
        return array.toString()
    }

    private fun entryToJson(word: ScannedWord, entry: DictEntry): JSONObject = JSONObject().apply {
        put("id", entry.id)
        put("primary", entry.primary)
        put("headword", headwordFor(word, entry))
        put("kanji", JSONArray(entry.kanji))
        put("kana", JSONArray(entry.kana))
        put("glosses", JSONArray(entry.glosses))
        put("pos", JSONArray(entry.pos))
        put("common", entry.common)
        put("match", SearchMatch.EXACT.name)
        put("form", word.surface)
    }
}
