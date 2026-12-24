/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.update

import android.app.Activity
import com.google.android.play.core.appupdate.AppUpdateManager

/** Release builds have no stand-in for Play; the debug source set holds the fake. */
internal fun hasDebugAppUpdateManager(): Boolean = false

@Suppress("UNUSED_PARAMETER")
internal fun debugAppUpdateManager(activity: Activity): AppUpdateManager? = null
