/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import android.content.Context

/**
 * "Show WaniKani progress in lookups": whether the lookup sheet and the word page mark a kanji or a
 * word with where it stands on the connected account. On by default - it only does anything while a
 * token is connected - and device-local; the value is never sent anywhere.
 */
internal class WaniKaniLookupPreferences(private val storage: WaniKaniReviewStorage) {

    constructor(context: Context) : this(
        object : WaniKaniReviewStorage {
            private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            override fun getInt(key: String, default: Int): Int = preferences.getInt(key, default)
            override fun getBoolean(key: String, default: Boolean): Boolean = preferences.getBoolean(key, default)
            override fun putInt(key: String, value: Int): Boolean = preferences.edit().putInt(key, value).commit()
            override fun putBoolean(key: String, value: Boolean): Boolean =
                preferences.edit().putBoolean(key, value).commit()
        }
    )

    fun showProgress(): Boolean = storage.getBoolean(KEY_SHOW_PROGRESS, true)

    /** Stores the choice and answers what is on disk afterwards, so a write that did not take reads back as it is. */
    fun setShowProgress(on: Boolean): Boolean {
        storage.putBoolean(KEY_SHOW_PROGRESS, on)
        return showProgress()
    }

    private companion object {
        const val PREFERENCES = "wanikani_lookup_preferences"
        const val KEY_SHOW_PROGRESS = "show_progress"
    }
}
