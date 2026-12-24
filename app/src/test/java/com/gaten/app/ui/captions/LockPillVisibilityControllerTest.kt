package com.gaten.app.ui.captions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockPillVisibilityControllerTest {

    private class FakeLockPillTimer : LockPillTimer {
        private data class Entry(
            val triggerAtMs: Long,
            val action: () -> Unit,
            var cancelled: Boolean = false
        )

        var nowMs: Long = 0L
            private set

        private val entries = mutableListOf<Entry>()

        override fun schedule(delayMs: Long, action: () -> Unit): LockPillTimer.Cancellable {
            val entry = Entry(nowMs + delayMs, action)
            entries.add(entry)
            return LockPillTimer.Cancellable { entry.cancelled = true }
        }

        fun advanceBy(deltaMs: Long) {
            nowMs += deltaMs
            while (true) {
                val next = entries
                    .filter { !it.cancelled && it.triggerAtMs <= nowMs }
                    .minByOrNull { it.triggerAtMs }
                    ?: break
                entries.remove(next)
                next.action()
            }
        }

        fun activeCount(): Int = entries.count { !it.cancelled }
    }

    private fun lockedInput(
        activeSession: Boolean = true,
        boxLocked: Boolean = true,
        showLockPill: Boolean = true,
        silenceDetected: Boolean = false,
        touchExplorationEnabled: Boolean = false
    ) = LockPillPolicyInput(
        activeSession = activeSession,
        boxLocked = boxLocked,
        showLockPill = showLockPill,
        silenceDetected = silenceDetected,
        touchExplorationEnabled = touchExplorationEnabled
    )

    @Test
    fun lockingShowsLockPillThenHidesAfterAutoHideDelay() {
        val timer = FakeLockPillTimer()
        val events = mutableListOf<Boolean>()
        val controller = LockPillVisibilityController(timer, onVisibilityChanged = events::add)

        assertFalse(controller.isVisible)

        controller.update(lockedInput())
        assertTrue(controller.isVisible)
        assertEquals(listOf(true), events)

        timer.advanceBy(LockPillAutoHideDelayMs - 1)
        assertTrue(controller.isVisible)

        timer.advanceBy(1)
        assertFalse(controller.isVisible)
        assertEquals(listOf(true, false), events)
    }

    @Test
    fun repeatedLockedUpdatesDoNotResetAutoHideTimer() {
        val timer = FakeLockPillTimer()
        val controller = LockPillVisibilityController(timer)

        controller.update(lockedInput())
        timer.advanceBy(2000L)
        controller.update(lockedInput())
        timer.advanceBy(1000L)

        assertFalse(controller.isVisible)
    }

    @Test
    fun tapWhileHiddenRevealsAndReArmsAutoHideTimer() {
        val timer = FakeLockPillTimer()
        val events = mutableListOf<Boolean>()
        val controller = LockPillVisibilityController(timer, onVisibilityChanged = events::add)

        controller.update(lockedInput())
        timer.advanceBy(LockPillAutoHideDelayMs)
        assertFalse(controller.isVisible)

        controller.onScreenTap()
        assertTrue(controller.isVisible)
        assertEquals(listOf(true, false, true), events)

        timer.advanceBy(LockPillAutoHideDelayMs - 1)
        assertTrue(controller.isVisible)

        timer.advanceBy(1)
        assertFalse(controller.isVisible)
        assertEquals(listOf(true, false, true, false), events)
    }

    @Test
    fun tapWhileVisibleExtendsAutoHideWindowWithoutDuplicateEvents() {
        val timer = FakeLockPillTimer()
        val events = mutableListOf<Boolean>()
        val controller = LockPillVisibilityController(timer, onVisibilityChanged = events::add)

        controller.update(lockedInput())
        timer.advanceBy(2000L)
        controller.onScreenTap()

        timer.advanceBy(2000L)
        assertTrue(controller.isVisible)
        assertEquals(listOf(true), events)

        timer.advanceBy(1000L)
        assertFalse(controller.isVisible)
        assertEquals(listOf(true, false), events)
    }

    @Test
    fun silenceDetectedPinsVisibleAndClearingSilenceStartsTimer() {
        val timer = FakeLockPillTimer()
        val controller = LockPillVisibilityController(timer)

        controller.update(lockedInput())
        timer.advanceBy(LockPillAutoHideDelayMs)
        assertFalse(controller.isVisible)

        controller.update(lockedInput(silenceDetected = true))
        assertTrue(controller.isVisible)
        assertEquals(0, timer.activeCount())

        timer.advanceBy(LockPillAutoHideDelayMs * 5)
        assertTrue(controller.isVisible)

        controller.update(lockedInput(silenceDetected = false))
        assertTrue(controller.isVisible)
        assertEquals(1, timer.activeCount())

        timer.advanceBy(LockPillAutoHideDelayMs)
        assertFalse(controller.isVisible)
    }

    @Test
    fun touchExplorationPinsVisibleAndDisablingItStartsTimer() {
        val timer = FakeLockPillTimer()
        val controller = LockPillVisibilityController(timer)

        controller.update(lockedInput(touchExplorationEnabled = true))
        assertTrue(controller.isVisible)
        assertEquals(0, timer.activeCount())

        timer.advanceBy(LockPillAutoHideDelayMs * 5)
        assertTrue(controller.isVisible)

        controller.onScreenTap()
        assertTrue(controller.isVisible)
        assertEquals(0, timer.activeCount())

        controller.update(lockedInput(touchExplorationEnabled = false))
        assertTrue(controller.isVisible)

        timer.advanceBy(LockPillAutoHideDelayMs)
        assertFalse(controller.isVisible)
    }

    @Test
    fun disabledShowLockPillStaysHiddenAndIgnoresTaps() {
        val timer = FakeLockPillTimer()
        val events = mutableListOf<Boolean>()
        val controller = LockPillVisibilityController(timer, onVisibilityChanged = events::add)

        controller.update(lockedInput(showLockPill = false))
        assertFalse(controller.isVisible)

        controller.onScreenTap()
        assertFalse(controller.isVisible)
        assertTrue(events.isEmpty())
    }

    @Test
    fun unlockingAndRelockingCancelsOldTimerAndStartsFresh() {
        val timer = FakeLockPillTimer()
        val controller = LockPillVisibilityController(timer)

        controller.update(lockedInput())
        timer.advanceBy(2500L)

        controller.update(lockedInput(boxLocked = false))
        assertFalse(controller.isVisible)
        assertEquals(0, timer.activeCount())

        controller.update(lockedInput(boxLocked = true))
        assertTrue(controller.isVisible)

        timer.advanceBy(1000L)
        assertTrue(controller.isVisible)

        timer.advanceBy(2000L)
        assertFalse(controller.isVisible)
    }

    @Test
    fun idleSessionAndResetHideAndCancelPendingTimers() {
        val timer = FakeLockPillTimer()
        val controller = LockPillVisibilityController(timer)

        controller.update(lockedInput())
        assertTrue(controller.isVisible)

        controller.update(lockedInput(activeSession = false))
        assertFalse(controller.isVisible)
        assertEquals(0, timer.activeCount())

        controller.update(lockedInput())
        assertTrue(controller.isVisible)

        controller.reset()
        assertFalse(controller.isVisible)
        assertEquals(0, timer.activeCount())
    }
}
