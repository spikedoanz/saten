package com.gaten.app.captions

import android.content.Context

enum class SpeechMode(
    val id: String,
    val bundled: Boolean = false,
    val recommended: Boolean = false
) {
    STANDARD("standard", bundled = true),
    GEMINI("gemini");

    companion object {
        val DEFAULT = STANDARD

        /**
         * The mode a stored id names. An id no build knows any more — "enhanced", the on-device
         * ReazonSpeech engine earlier builds shipped — resolves to [DEFAULT].
         */
        fun fromId(id: String?): SpeechMode =
            entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

object SpeechPreference {
    private const val PREFS = "speech_recognition"
    private const val KEY_MODE = "speech_mode"

    /** Keys only the removed Enhanced speech engine wrote; dropped by [migrateLegacy]. */
    private val LEGACY_KEYS = listOf("download_auto_select_window", "manual_mode_in_download_window")

    private val lock = Any()

    fun mode(context: Context): SpeechMode =
        SpeechMode.fromId(prefs(context).getString(KEY_MODE, null))

    fun setMode(context: Context, mode: SpeechMode) = synchronized(lock) {
        prefs(context).edit().putString(KEY_MODE, mode.id).apply()
    }

    /**
     * Rewrites a stored mode this build does not know (the removed "enhanced") to the mode it now
     * resolves to, and drops the Enhanced download bookkeeping. Returns true when it changed anything.
     */
    fun migrateLegacy(context: Context): Boolean = synchronized(lock) {
        val prefs = prefs(context)
        val stored = prefs.getString(KEY_MODE, null)
        val editor = prefs.edit()
        var changed = false
        if (SpeechAutoSelect.needsModeRewrite(stored)) {
            editor.putString(KEY_MODE, SpeechMode.fromId(stored).id)
            changed = true
        }
        for (key in LEGACY_KEYS) {
            if (prefs.contains(key)) {
                editor.remove(key)
                changed = true
            }
        }
        if (changed) editor.apply()
        changed
    }

    fun fallbackAfterGeminiKeyRemoval(context: Context): SpeechMode = synchronized(lock) {
        val prefs = prefs(context)
        val previous = SpeechMode.fromId(prefs.getString(KEY_MODE, null))
        val next = SpeechAutoSelect.modeAfterGeminiKeyRemoval(previous)
        if (next != previous) {
            prefs.edit().putString(KEY_MODE, next.id).apply()
        }
        next
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
