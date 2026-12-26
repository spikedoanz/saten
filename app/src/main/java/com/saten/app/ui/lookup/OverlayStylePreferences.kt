/*
 * Saten — customizable overlay dim & furigana appearance preferences.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.ui.lookup

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Live appearance settings for the Saten scan overlay.
 *
 * All alpha values live in `[0f, 1f]`:
 * - [wordDimAlpha]: translucent dark square dim over each detected Japanese word region (default 30%).
 * - [furiganaBgAlpha]: translucent dark square backing behind furigana ruby text (default 32%).
 * - [furiganaTextAlpha]: furigana glyph opacity so overlapped game text stays legible (default 78%).
 * - [screenDimAlpha]: optional whole-screen dim on activate (default 0% — off).
 * - [showFurigana]: master toggle for furigana ruby annotations.
 */
data class OverlayStyle(
    val wordDimAlpha: Float = DEFAULT_WORD_DIM_ALPHA,
    val furiganaBgAlpha: Float = DEFAULT_FURIGANA_BG_ALPHA,
    val furiganaTextAlpha: Float = DEFAULT_FURIGANA_TEXT_ALPHA,
    val screenDimAlpha: Float = DEFAULT_SCREEN_DIM_ALPHA,
    val showFurigana: Boolean = DEFAULT_SHOW_FURIGANA
) {
    companion object {
        const val DEFAULT_WORD_DIM_ALPHA = 0.30f
        const val DEFAULT_FURIGANA_BG_ALPHA = 0.32f
        const val DEFAULT_FURIGANA_TEXT_ALPHA = 0.78f
        const val DEFAULT_SCREEN_DIM_ALPHA = 0.00f
        const val DEFAULT_SHOW_FURIGANA = true
    }
}

/**
 * SharedPreferences-backed reactive store for [OverlayStyle]. Changes from the long-press quick
 * settings panel push immediately through [flow] so an active overlay updates live.
 */
object OverlayStylePreferences {
    private const val PREFS_NAME = "saten_overlay_style"
    private const val KEY_WORD_DIM = "word_dim_alpha"
    private const val KEY_FURI_BG = "furigana_bg_alpha"
    private const val KEY_FURI_TEXT = "furigana_text_alpha"
    private const val KEY_SCREEN_DIM = "screen_dim_alpha"
    private const val KEY_SHOW_FURI = "show_furigana"

    private val lock = Any()
    private var loaded = false
    private val _state = MutableStateFlow(OverlayStyle())

    fun flow(context: Context): StateFlow<OverlayStyle> {
        ensureLoaded(context)
        return _state.asStateFlow()
    }

    fun current(context: Context): OverlayStyle {
        ensureLoaded(context)
        return _state.value
    }

    fun update(context: Context, transform: (OverlayStyle) -> OverlayStyle): OverlayStyle {
        ensureLoaded(context)
        val raw = transform(_state.value)
        val clamped = raw.copy(
            wordDimAlpha = raw.wordDimAlpha.coerceIn(0f, 0.75f),
            furiganaBgAlpha = raw.furiganaBgAlpha.coerceIn(0f, 0.85f),
            furiganaTextAlpha = raw.furiganaTextAlpha.coerceIn(0.25f, 1.0f),
            screenDimAlpha = raw.screenDimAlpha.coerceIn(0f, 0.55f)
        )
        synchronized(lock) {
            _state.value = clamped
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putFloat(KEY_WORD_DIM, clamped.wordDimAlpha)
                .putFloat(KEY_FURI_BG, clamped.furiganaBgAlpha)
                .putFloat(KEY_FURI_TEXT, clamped.furiganaTextAlpha)
                .putFloat(KEY_SCREEN_DIM, clamped.screenDimAlpha)
                .putBoolean(KEY_SHOW_FURI, clamped.showFurigana)
                .apply()
        }
        return clamped
    }

    fun reset(context: Context): OverlayStyle = update(context) { OverlayStyle() }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            _state.value = OverlayStyle(
                wordDimAlpha = prefs.getFloat(KEY_WORD_DIM, OverlayStyle.DEFAULT_WORD_DIM_ALPHA)
                    .coerceIn(0f, 0.75f),
                furiganaBgAlpha = prefs.getFloat(KEY_FURI_BG, OverlayStyle.DEFAULT_FURIGANA_BG_ALPHA)
                    .coerceIn(0f, 0.85f),
                furiganaTextAlpha = prefs.getFloat(KEY_FURI_TEXT, OverlayStyle.DEFAULT_FURIGANA_TEXT_ALPHA)
                    .coerceIn(0.25f, 1.0f),
                screenDimAlpha = prefs.getFloat(KEY_SCREEN_DIM, OverlayStyle.DEFAULT_SCREEN_DIM_ALPHA)
                    .coerceIn(0f, 0.55f),
                showFurigana = prefs.getBoolean(KEY_SHOW_FURI, OverlayStyle.DEFAULT_SHOW_FURIGANA)
            )
            loaded = true
        }
    }
}
