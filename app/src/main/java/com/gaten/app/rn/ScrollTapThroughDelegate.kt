/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.rn

import android.view.MotionEvent
import kotlin.math.abs

internal enum class ScrollTouchAction {
    DOWN,
    MOVE,
    POINTER_UP,
    UP,
    CANCEL,
    OTHER,
}

internal fun touchActionFromMasked(actionMasked: Int): ScrollTouchAction =
    when (actionMasked) {
        MotionEvent.ACTION_DOWN -> ScrollTouchAction.DOWN
        MotionEvent.ACTION_MOVE -> ScrollTouchAction.MOVE
        MotionEvent.ACTION_POINTER_UP -> ScrollTouchAction.POINTER_UP
        MotionEvent.ACTION_UP -> ScrollTouchAction.UP
        MotionEvent.ACTION_CANCEL -> ScrollTouchAction.CANCEL
        else -> ScrollTouchAction.OTHER
    }

/**
 * Lets the first tap inside a [com.facebook.react.views.scroll.ReactScrollView] or
 * [com.facebook.react.views.scroll.ReactHorizontalScrollView] reach child controls immediately,
 * even while a fling animation or overscroll edge stretch is still settling.
 *
 * AOSP `ScrollView` / `HorizontalScrollView` sets `mIsBeingDragged = true` on `ACTION_DOWN`
 * whenever `!mScroller.isFinished() || !mEdgeGlowTop.isFinished() || !mEdgeGlowBottom.isFinished()`,
 * which causes React Native's `ReactScrollView` to call `notifyNativeGestureStarted` and cancel
 * child touches in `JSTouchDispatcher` — eating the first tap (e.g. "Add to Anki") until the
 * animation finishes.
 *
 * On `ACTION_DOWN`, this delegate aborts any active fling animation and probes
 * `super.onInterceptTouchEvent` with `handleInterceptedTouchEvent` suppressed. If overscroll edge
 * effects still make `ScrollView` claim the touch on `ACTION_DOWN`, it resets `ScrollView`'s drag
 * state and defers interception until the pointer moves beyond `touchSlop`, so taps always pass
 * through while real drags still scroll smoothly.
 */
internal class ScrollTapThroughDelegate<E>(
    private val host: Host<E>,
) {
    internal interface Host<E> {
        val touchSlop: Int

        fun abortFlingAnimation()

        fun callSuperOnInterceptTouchEvent(event: E): Boolean

        fun cancelSuperTouchDrag(downEvent: E)

        fun disallowParentIntercept(disallow: Boolean)

        fun copyEvent(event: E): E

        fun recycleEvent(event: E)

        fun actionOf(event: E): ScrollTouchAction

        fun primaryPointerId(event: E): Int

        fun pointerIdAtActionIndex(event: E): Int

        fun axisForPointerId(event: E, pointerId: Int): Float?
    }

    private var checkingActionDown = false
    private var deferredDownEvent: E? = null
    private var deferredPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var deferredDownAxis: Float = 0f

    fun shouldSuppressInterceptedTouchEvent(): Boolean = checkingActionDown

    fun onInterceptTouchEvent(
        event: E,
        scrollEnabled: Boolean,
        canChildrenBeTouchTarget: Boolean,
    ): Boolean {
        if (!scrollEnabled) {
            clearDeferred()
            return false
        }

        if (!canChildrenBeTouchTarget) {
            clearDeferred()
            return true
        }

        return when (host.actionOf(event)) {
            ScrollTouchAction.DOWN -> handleActionDown(event)
            ScrollTouchAction.MOVE -> handleActionMove(event)
            ScrollTouchAction.POINTER_UP -> {
                if (deferredDownEvent != null && host.pointerIdAtActionIndex(event) == deferredPointerId) {
                    clearDeferred()
                }
                host.callSuperOnInterceptTouchEvent(event)
            }
            ScrollTouchAction.UP,
            ScrollTouchAction.CANCEL -> {
                clearDeferred()
                host.callSuperOnInterceptTouchEvent(event)
            }
            ScrollTouchAction.OTHER -> host.callSuperOnInterceptTouchEvent(event)
        }
    }

    fun onTouchEventAction(action: ScrollTouchAction) {
        if (action == ScrollTouchAction.DOWN ||
            action == ScrollTouchAction.UP ||
            action == ScrollTouchAction.CANCEL
        ) {
            clearDeferred()
        }
    }

    fun reset() {
        checkingActionDown = false
        clearDeferred()
    }

    private fun handleActionDown(event: E): Boolean {
        clearDeferred()
        host.abortFlingAnimation()

        checkingActionDown = true
        val superIntercepted = try {
            host.callSuperOnInterceptTouchEvent(event)
        } finally {
            checkingActionDown = false
        }

        if (!superIntercepted) {
            return false
        }

        // EdgeEffect overscroll was still settling, so ScrollView intercepted ACTION_DOWN. Save a
        // copy in case this touch turns into a drag, reset ScrollView's internal drag flag, and let
        // ACTION_DOWN reach the child button cleanly.
        val pointerId = host.primaryPointerId(event)
        val downAxis = host.axisForPointerId(event, pointerId)
        if (downAxis != null) {
            deferredDownEvent = host.copyEvent(event)
            deferredPointerId = pointerId
            deferredDownAxis = downAxis
        }

        checkingActionDown = true
        try {
            host.cancelSuperTouchDrag(event)
        } finally {
            checkingActionDown = false
        }
        host.disallowParentIntercept(false)
        return false
    }

    private fun handleActionMove(event: E): Boolean {
        val deferred = deferredDownEvent ?: return host.callSuperOnInterceptTouchEvent(event)

        val currentAxis = host.axisForPointerId(event, deferredPointerId)
        if (currentAxis == null) {
            clearDeferred()
            return host.callSuperOnInterceptTouchEvent(event)
        }

        if (abs(currentAxis - deferredDownAxis) <= host.touchSlop) {
            return false
        }

        // User dragged past touchSlop: replay the deferred DOWN and this MOVE to ScrollView with
        // handleInterceptedTouchEvent suppression off so normal drag-scrolling takes over.
        deferredDownEvent = null
        deferredPointerId = MotionEvent.INVALID_POINTER_ID
        deferredDownAxis = 0f

        return try {
            host.callSuperOnInterceptTouchEvent(deferred) || host.callSuperOnInterceptTouchEvent(event)
        } finally {
            host.recycleEvent(deferred)
        }
    }

    private fun clearDeferred() {
        val deferred = deferredDownEvent
        deferredDownEvent = null
        deferredPointerId = MotionEvent.INVALID_POINTER_ID
        deferredDownAxis = 0f
        if (deferred != null) {
            host.recycleEvent(deferred)
        }
    }
}
