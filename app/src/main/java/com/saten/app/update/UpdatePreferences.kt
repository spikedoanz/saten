/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.update

import android.content.Context

internal interface UpdateStore {
    val dismissedVersionCode: Int?
    val dismissedAt: Long
    fun recordDismissal(versionCode: Int, at: Long)
}

internal class UpdatePreferences(context: Context) : UpdateStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override val dismissedVersionCode: Int?
        get() = if (prefs.contains(KEY_DISMISSED_VERSION)) prefs.getInt(KEY_DISMISSED_VERSION, 0) else null

    override val dismissedAt: Long
        get() = prefs.getLong(KEY_DISMISSED_AT, 0L)

    override fun recordDismissal(versionCode: Int, at: Long) {
        prefs.edit().putInt(KEY_DISMISSED_VERSION, versionCode).putLong(KEY_DISMISSED_AT, at).apply()
    }

    private companion object {
        const val PREFS_NAME = "saten_settings"
        const val KEY_DISMISSED_VERSION = "update_dismissed_version"
        const val KEY_DISMISSED_AT = "update_dismissed_at"
    }
}
