/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app

import android.content.Context
import android.os.Build

/**
 * Whether Google Play installed this app: the gate in front of everything only Play can serve, the
 * `:ppocr` asset pack (ocr/PpOcrPack.kt) and in-app updates (update/InAppUpdates.kt).
 */
object PlayInstall {
    private const val PLAY_PACKAGE = "com.android.vending"

    /**
     * True when the installer of record is Google Play. Read from the package manager rather than
     * asked of Play Core, so a sideloaded build never waits on something that cannot exist. A failed
     * read answers false and is handed to [onFailure], for the caller that wants it logged.
     */
    fun isPlayInstall(context: Context, onFailure: (Exception) -> Unit = {}): Boolean = try {
        val packageManager = context.packageManager
        val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            packageManager.getInstallSourceInfo(context.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            packageManager.getInstallerPackageName(context.packageName)
        }
        installer == PLAY_PACKAGE
    } catch (e: Exception) {
        onFailure(e)
        false
    }
}
