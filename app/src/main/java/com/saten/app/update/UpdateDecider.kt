/*
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.saten.app.update

enum class UpdateAvailabilityState {
    NONE,
    AVAILABLE,
}

data class UpdateInputs(
    val isPlayInstall: Boolean,
    val availability: UpdateAvailabilityState,
    val availableVersionCode: Int,
    val lastDismissedVersionCode: Int?,
    val lastDismissedAt: Long,
    val now: Long,
)

enum class UpdateAction {
    None,
    PromptUpdate,
}

object UpdateDecider {
    const val DISMISSAL_QUIET_MS = 3L * 24 * 60 * 60 * 1000

    fun decide(inputs: UpdateInputs): UpdateAction = with(inputs) {
        when {
            !isPlayInstall -> UpdateAction.None
            availability != UpdateAvailabilityState.AVAILABLE -> UpdateAction.None
            recentlyDismissed(inputs) -> UpdateAction.None
            else -> UpdateAction.PromptUpdate
        }
    }

    private fun recentlyDismissed(inputs: UpdateInputs): Boolean =
        inputs.lastDismissedVersionCode == inputs.availableVersionCode &&
            inputs.now - inputs.lastDismissedAt in 0 until DISMISSAL_QUIET_MS
}

object UpdateCheckThrottle {
    const val MIN_INTERVAL_MS = 10L * 60 * 1000

    fun shouldCheck(lastCheckAt: Long?, now: Long): Boolean =
        lastCheckAt == null || now - lastCheckAt >= MIN_INTERVAL_MS
}
