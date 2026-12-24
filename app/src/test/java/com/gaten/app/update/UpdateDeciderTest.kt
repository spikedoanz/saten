/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateDeciderTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_000 * day

    private val offer = UpdateInputs(
        isPlayInstall = true,
        availability = UpdateAvailabilityState.AVAILABLE,
        availableVersionCode = 42,
        lastDismissedVersionCode = null,
        lastDismissedAt = 0L,
        now = now,
    )

    private fun assertAction(expected: UpdateAction, inputs: UpdateInputs) =
        assertEquals(expected, UpdateDecider.decide(inputs))

    @Test
    fun `an install Play did not make is never offered anything`() {
        assertAction(UpdateAction.None, offer.copy(isPlayInstall = false))
    }

    @Test
    fun `no update means no action`() {
        assertAction(UpdateAction.None, offer.copy(availability = UpdateAvailabilityState.NONE))
    }

    @Test
    fun `an available update prompts`() {
        assertAction(UpdateAction.PromptUpdate, offer)
    }

    @Test
    fun `a dismissed version stays quiet for three days`() {
        val dismissed = offer.copy(lastDismissedVersionCode = 42, lastDismissedAt = now - 3 * day + 1)
        assertAction(UpdateAction.None, dismissed)
        assertAction(UpdateAction.None, dismissed.copy(lastDismissedAt = now))
    }

    @Test
    fun `a dismissed version is offered again after three days`() {
        assertAction(
            UpdateAction.PromptUpdate,
            offer.copy(lastDismissedVersionCode = 42, lastDismissedAt = now - 3 * day),
        )
    }

    @Test
    fun `a newer version is offered straight after a dismissal`() {
        assertAction(
            UpdateAction.PromptUpdate,
            offer.copy(availableVersionCode = 43, lastDismissedVersionCode = 42, lastDismissedAt = now),
        )
    }

    @Test
    fun `a clock set back does not silence a dismissed version`() {
        assertAction(
            UpdateAction.PromptUpdate,
            offer.copy(lastDismissedVersionCode = 42, lastDismissedAt = now + 30 * day),
        )
    }

    @Test
    fun `rapid resumes are throttled until the interval elapses`() {
        val interval = UpdateCheckThrottle.MIN_INTERVAL_MS
        assertTrue(UpdateCheckThrottle.shouldCheck(null, 5L))
        assertFalse(UpdateCheckThrottle.shouldCheck(5L, 5L + interval - 1))
        assertTrue(UpdateCheckThrottle.shouldCheck(5L, 5L + interval))
    }
}
