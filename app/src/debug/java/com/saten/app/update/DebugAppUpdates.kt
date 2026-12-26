/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.update

import android.app.Activity
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager

private const val EXTRA_FAKE_UPDATE = "saten.debug.fake_update"

private var fake: AppUpdateManager? = null

internal fun hasDebugAppUpdateManager(): Boolean = fake != null

internal fun debugAppUpdateManager(activity: Activity): AppUpdateManager? {
    if (fake == null && activity.intent?.getStringExtra(EXTRA_FAKE_UPDATE) == "available") {
        fake = FakeAppUpdateManager(activity.applicationContext).apply {
            setUpdateAvailable(Int.MAX_VALUE)
        }
    }
    return fake
}
