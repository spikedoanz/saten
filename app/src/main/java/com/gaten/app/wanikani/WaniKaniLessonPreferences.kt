/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import android.content.Context
import android.content.SharedPreferences

/** Where the lesson and audio settings are kept; an interface so the rules run on a plain JVM. */
internal interface WaniKaniLessonStorage {
    fun getInt(key: String, default: Int): Int
    fun getString(key: String, default: String): String
    fun getBoolean(key: String, default: Boolean): Boolean

    /** Each write answers whether it is on disk afterwards. */
    fun putInt(key: String, value: Int): Boolean
    fun putString(key: String, value: String): Boolean
    fun putBoolean(key: String, value: Boolean): Boolean
}

/**
 * The settings that came with lessons and vocabulary audio, all device-local and never sent to
 * WaniKani:
 *
 *  - **Pause lessons when Apprentice items exceed N** - [APPRENTICE_PAUSE_OFF] (0, the default) or
 *    [MIN_APPRENTICE_PAUSE]..[MAX_APPRENTICE_PAUSE] in steps of [APPRENTICE_PAUSE_STEP].
 *  - **Voice** - [WaniKaniVoice], Female by default.
 *  - **Autoplay** - play a word's recording after a correct reading answer in a review; off by default.
 */
internal class WaniKaniLessonPreferences(private val storage: WaniKaniLessonStorage) {

    constructor(context: Context) : this(
        PreferenceLessonStorage(
            context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        )
    )

    data class Snapshot(val apprenticePause: Int, val voice: WaniKaniVoice, val autoplay: Boolean)

    @Synchronized
    fun read(): Snapshot {
        val stored = storage.getInt(KEY_APPRENTICE_PAUSE, APPRENTICE_PAUSE_OFF)
        return Snapshot(
            // A value outside the offered steps reads as off rather than as an odd threshold.
            apprenticePause = if (isValidApprenticePause(stored)) stored else APPRENTICE_PAUSE_OFF,
            voice = WaniKaniVoice.fromKey(storage.getString(KEY_VOICE, WaniKaniVoice.FEMALE.key)),
            autoplay = storage.getBoolean(KEY_AUTOPLAY, false)
        )
    }

    @Synchronized
    fun setApprenticePause(limit: Int): Snapshot {
        require(isValidApprenticePause(limit)) { "Apprentice pause must be off or 50 to 300 in steps of 25." }
        check(storage.putInt(KEY_APPRENTICE_PAUSE, limit)) { "The Apprentice setting could not be saved." }
        return read()
    }

    @Synchronized
    fun setVoice(voice: WaniKaniVoice): Snapshot {
        check(storage.putString(KEY_VOICE, voice.key)) { "The voice could not be saved." }
        return read()
    }

    @Synchronized
    fun setAutoplay(on: Boolean): Snapshot {
        check(storage.putBoolean(KEY_AUTOPLAY, on)) { "The autoplay setting could not be saved." }
        return read()
    }

    private companion object {
        const val PREFERENCES = "wanikani_lesson_preferences"
        const val KEY_APPRENTICE_PAUSE = "apprentice_pause"
        const val KEY_VOICE = "voice"
        const val KEY_AUTOPLAY = "autoplay"
    }
}

internal const val APPRENTICE_PAUSE_OFF = 0
internal const val MIN_APPRENTICE_PAUSE = 50
internal const val MAX_APPRENTICE_PAUSE = 300
internal const val APPRENTICE_PAUSE_STEP = 25

/** Whether [limit] is one the picker offers: off, or 50 through 300 in steps of 25. */
internal fun isValidApprenticePause(limit: Int): Boolean =
    limit == APPRENTICE_PAUSE_OFF ||
        (limit in MIN_APPRENTICE_PAUSE..MAX_APPRENTICE_PAUSE && (limit - MIN_APPRENTICE_PAUSE) % APPRENTICE_PAUSE_STEP == 0)

private class PreferenceLessonStorage(private val preferences: SharedPreferences) : WaniKaniLessonStorage {
    override fun getInt(key: String, default: Int): Int = preferences.getInt(key, default)
    override fun getString(key: String, default: String): String = preferences.getString(key, default) ?: default
    override fun getBoolean(key: String, default: Boolean): Boolean = preferences.getBoolean(key, default)
    override fun putInt(key: String, value: Int): Boolean = preferences.edit().putInt(key, value).commit()
    override fun putString(key: String, value: String): Boolean = preferences.edit().putString(key, value).commit()
    override fun putBoolean(key: String, value: Boolean): Boolean =
        preferences.edit().putBoolean(key, value).commit()
}
