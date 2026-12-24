/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.rn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Verifies [ScrollTapThroughDelegate] stops flings on touch-down, lets first taps reach child
 * buttons even while overscroll edge effects are still settling, hands drags back to the scroll
 * view once the pointer moves past touch slop, and never leaks copied events.
 */
class ScrollTapThroughDelegateTest {

    private data class FakeEvent(
        val id: Int,
        val action: ScrollTouchAction,
        val axis: Float,
        val pointerId: Int = 0,
        val missingPointer: Boolean = false,
        val isCopy: Boolean = false,
    )

    /**
     * Models AOSP `ScrollView` + `ReactScrollView` interception state:
     * - Intercepts `DOWN` iff `!scrollerFinished || !edgeGlowFinished`.
     * - Calls `handleInterceptedTouchEvent` whenever `super.onInterceptTouchEvent` returns `true`
     *   (suppressed if the delegate is currently probing `DOWN`).
     * - Intercepts `MOVE` if already dragging or `abs(axis - lastMotionAxis) > touchSlop`.
     */
    private class FakeScrollHost(
        override val touchSlop: Int = 12,
        var scrollerFinished: Boolean = true,
        var edgeGlowFinished: Boolean = true,
    ) : ScrollTapThroughDelegate.Host<FakeEvent> {
        lateinit var delegate: ScrollTapThroughDelegate<FakeEvent>

        var abortedCount = 0
        var nativeGestureStartedCount = 0
        var parentDisallowIntercept = false
        var activeDrag = false
        var hasLastMotion = false
        var lastMotionAxis = 0f

        var copiedCount = 0
        val recycledIds = mutableSetOf<Int>()
        private var nextCopyId = 1000

        override fun abortFlingAnimation() {
            abortedCount++
            scrollerFinished = true
        }

        override fun callSuperOnInterceptTouchEvent(event: FakeEvent): Boolean {
            val intercepted = when (event.action) {
                ScrollTouchAction.DOWN -> {
                    hasLastMotion = true
                    lastMotionAxis = event.axis
                    activeDrag = !scrollerFinished || !edgeGlowFinished
                    if (activeDrag) {
                        parentDisallowIntercept = true
                    }
                    activeDrag
                }
                ScrollTouchAction.MOVE -> {
                    if (activeDrag) {
                        true
                    } else if (hasLastMotion && abs(event.axis - lastMotionAxis) > touchSlop) {
                        activeDrag = true
                        parentDisallowIntercept = true
                        true
                    } else {
                        false
                    }
                }
                ScrollTouchAction.UP,
                ScrollTouchAction.CANCEL -> {
                    activeDrag = false
                    hasLastMotion = false
                    false
                }
                ScrollTouchAction.POINTER_UP,
                ScrollTouchAction.OTHER -> activeDrag
            }

            if (intercepted && !delegate.shouldSuppressInterceptedTouchEvent()) {
                nativeGestureStartedCount++
            }
            return intercepted
        }

        override fun cancelSuperTouchDrag(downEvent: FakeEvent) {
            callSuperOnInterceptTouchEvent(downEvent.copy(action = ScrollTouchAction.CANCEL))
        }

        override fun disallowParentIntercept(disallow: Boolean) {
            parentDisallowIntercept = disallow
        }

        override fun copyEvent(event: FakeEvent): FakeEvent {
            copiedCount++
            return event.copy(id = nextCopyId++, isCopy = true)
        }

        override fun recycleEvent(event: FakeEvent) {
            if (event.isCopy) {
                recycledIds.add(event.id)
            }
        }

        override fun actionOf(event: FakeEvent): ScrollTouchAction = event.action

        override fun primaryPointerId(event: FakeEvent): Int = event.pointerId

        override fun pointerIdAtActionIndex(event: FakeEvent): Int = event.pointerId

        override fun axisForPointerId(event: FakeEvent, pointerId: Int): Float? =
            if (event.missingPointer || event.pointerId != pointerId) null else event.axis

        fun intercept(event: FakeEvent, scrollEnabled: Boolean = true, canChildrenBeTouchTarget: Boolean = true): Boolean =
            delegate.onInterceptTouchEvent(event, scrollEnabled, canChildrenBeTouchTarget)
    }

    private fun hostWith(
        scrollerFinished: Boolean = true,
        edgeGlowFinished: Boolean = true,
    ): FakeScrollHost {
        val host = FakeScrollHost(
            scrollerFinished = scrollerFinished,
            edgeGlowFinished = edgeGlowFinished,
        )
        host.delegate = ScrollTapThroughDelegate(host)
        return host
    }

    @Test
    fun `tap during active fling aborts momentum and reaches child on first tap`() {
        val host = hostWith(scrollerFinished = false, edgeGlowFinished = true)

        assertFalse(host.intercept(FakeEvent(1, ScrollTouchAction.DOWN, axis = 500f)))
        assertEquals(1, host.abortedCount)
        assertTrue(host.scrollerFinished)
        assertEquals(0, host.nativeGestureStartedCount)

        assertFalse(host.intercept(FakeEvent(2, ScrollTouchAction.MOVE, axis = 504f)))
        assertFalse(host.intercept(FakeEvent(3, ScrollTouchAction.UP, axis = 504f)))
        assertEquals(0, host.nativeGestureStartedCount)
        assertEquals(0, host.copiedCount)
    }

    @Test
    fun `tap while overscroll edge glow is settling suppresses interception and reaches child on first tap`() {
        val host = hostWith(scrollerFinished = false, edgeGlowFinished = false)

        // DOWN stops fling, probes super (which sees active edge glow), suppresses
        // handleInterceptedTouchEvent, resets super drag state, and yields to child.
        assertFalse(host.intercept(FakeEvent(1, ScrollTouchAction.DOWN, axis = 500f)))
        assertEquals(1, host.abortedCount)
        assertEquals(0, host.nativeGestureStartedCount)
        assertFalse("ScrollView drag state must be reset so child wobble does not intercept", host.activeDrag)
        assertFalse("Parent intercept must not stay blocked for a tap", host.parentDisallowIntercept)
        assertEquals(1, host.copiedCount)

        // Small finger jitter within touchSlop does not steal the tap.
        assertFalse(host.intercept(FakeEvent(2, ScrollTouchAction.MOVE, axis = 508f)))
        assertEquals(0, host.nativeGestureStartedCount)

        // UP arrives at child button; deferred event is cleaned up and recycled.
        assertFalse(host.intercept(FakeEvent(3, ScrollTouchAction.UP, axis = 508f)))
        assertEquals(0, host.nativeGestureStartedCount)
        assertEquals(1, host.recycledIds.size)
    }

    @Test
    fun `drag past touch slop while overscroll edge glow is active hands scroll back to ScrollView`() {
        val host = hostWith(scrollerFinished = true, edgeGlowFinished = false)

        assertFalse(host.intercept(FakeEvent(1, ScrollTouchAction.DOWN, axis = 500f)))
        assertEquals(0, host.nativeGestureStartedCount)

        // Move within slop keeps touch on child.
        assertFalse(host.intercept(FakeEvent(2, ScrollTouchAction.MOVE, axis = 492f)))
        assertEquals(0, host.nativeGestureStartedCount)

        // Move past slop replays deferred DOWN, triggers native gesture started, and intercepts.
        assertTrue(host.intercept(FakeEvent(3, ScrollTouchAction.MOVE, axis = 480f)))
        assertEquals(1, host.nativeGestureStartedCount)
        assertTrue(host.activeDrag)
        assertEquals(1, host.recycledIds.size)
    }

    @Test
    fun `drag past touch slop when edge glow finishes before move still starts scroll`() {
        val host = hostWith(scrollerFinished = true, edgeGlowFinished = false)

        assertFalse(host.intercept(FakeEvent(1, ScrollTouchAction.DOWN, axis = 500f)))

        // Edge effect finishes before the finger moves past slop.
        host.edgeGlowFinished = true

        assertTrue(host.intercept(FakeEvent(2, ScrollTouchAction.MOVE, axis = 480f)))
        assertEquals(1, host.nativeGestureStartedCount)
        assertTrue(host.activeDrag)
        assertEquals(1, host.recycledIds.size)
    }

    @Test
    fun `drag past touch slop after aborting mid-list fling intercepts normally`() {
        val host = hostWith(scrollerFinished = false, edgeGlowFinished = true)

        assertFalse(host.intercept(FakeEvent(1, ScrollTouchAction.DOWN, axis = 500f)))
        assertTrue(host.intercept(FakeEvent(2, ScrollTouchAction.MOVE, axis = 470f)))
        assertEquals(1, host.nativeGestureStartedCount)
        assertTrue(host.activeDrag)
    }

    @Test
    fun `disabled scroll or non-targetable children clears deferred down`() {
        val host = hostWith(scrollerFinished = true, edgeGlowFinished = false)

        assertFalse(host.intercept(FakeEvent(1, ScrollTouchAction.DOWN, axis = 500f)))
        assertEquals(1, host.copiedCount)

        assertFalse(host.intercept(FakeEvent(2, ScrollTouchAction.MOVE, axis = 470f), scrollEnabled = false))
        assertEquals(1, host.recycledIds.size)

        // Next DOWN when children cannot be touch targets returns true and keeps deferred empty.
        assertTrue(host.intercept(FakeEvent(3, ScrollTouchAction.DOWN, axis = 500f), canChildrenBeTouchTarget = false))
        assertEquals(1, host.copiedCount)
    }

    @Test
    fun `pointer up on deferred pointer or fallback onTouchEvent clears deferred event`() {
        val host = hostWith(scrollerFinished = true, edgeGlowFinished = false)

        assertFalse(host.intercept(FakeEvent(1, ScrollTouchAction.DOWN, axis = 500f, pointerId = 7)))
        assertFalse(host.intercept(FakeEvent(2, ScrollTouchAction.POINTER_UP, axis = 500f, pointerId = 7)))
        assertEquals(1, host.recycledIds.size)

        assertFalse(host.intercept(FakeEvent(3, ScrollTouchAction.DOWN, axis = 500f, pointerId = 3)))
        host.delegate.onTouchEventAction(ScrollTouchAction.DOWN)
        assertEquals(2, host.recycledIds.size)

        assertFalse(host.intercept(FakeEvent(4, ScrollTouchAction.DOWN, axis = 500f, pointerId = 3)))
        host.delegate.reset()
        assertEquals(3, host.recycledIds.size)
        assertFalse(host.delegate.shouldSuppressInterceptedTouchEvent())
    }
}
