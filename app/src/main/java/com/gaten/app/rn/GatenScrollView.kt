/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.rn

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.facebook.react.module.annotations.ReactModule
import com.facebook.react.uimanager.PointerEvents
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.views.scroll.FpsListener
import com.facebook.react.views.scroll.ReactScrollView
import com.facebook.react.views.scroll.ReactScrollViewManager

/**
 * [ReactScrollViewManager] subclass that serves [GatenScrollView] for `RCTScrollView` so taps on
 * controls inside a scrolling or settling sheet (such as "Add to Anki") succeed on the first tap.
 */
@ReactModule(name = ReactScrollViewManager.REACT_CLASS)
class GatenScrollViewManager
@JvmOverloads
constructor(private val gatenFpsListener: FpsListener? = null) :
    ReactScrollViewManager(gatenFpsListener) {

    override fun createViewInstance(context: ThemedReactContext): ReactScrollView =
        GatenScrollView(context, gatenFpsListener)

    override fun prepareToRecycleView(
        reactContext: ThemedReactContext,
        view: ReactScrollView,
    ): ReactScrollView? {
        if (view is GatenScrollView) {
            view.resetTapThroughState()
        }
        return super.prepareToRecycleView(reactContext, view)
    }
}

/**
 * A [ReactScrollView] that stops momentum on touch-down and lets the first tap reach child views
 * instead of consuming it to halt scrolling or settling overscroll stretch.
 */
class GatenScrollView
@JvmOverloads
constructor(
    context: Context,
    fpsListener: FpsListener? = null,
) : ReactScrollView(context, fpsListener) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val tapThrough = ScrollTapThroughDelegate(
        object : ScrollTapThroughDelegate.Host<MotionEvent> {
            override val touchSlop: Int
                get() = this@GatenScrollView.touchSlop

            override fun abortFlingAnimation() {
                abortAnimation()
                val animator = getFlingAnimator()
                if (animator.isRunning) {
                    animator.cancel()
                }
            }

            override fun callSuperOnInterceptTouchEvent(event: MotionEvent): Boolean =
                this@GatenScrollView.callSuperOnInterceptTouchEvent(event)

            override fun cancelSuperTouchDrag(downEvent: MotionEvent) {
                val cancelEvent = MotionEvent.obtain(downEvent)
                cancelEvent.action = MotionEvent.ACTION_CANCEL
                try {
                    this@GatenScrollView.callSuperOnInterceptTouchEvent(cancelEvent)
                } finally {
                    cancelEvent.recycle()
                }
            }

            override fun disallowParentIntercept(disallow: Boolean) {
                parent?.requestDisallowInterceptTouchEvent(disallow)
            }

            override fun copyEvent(event: MotionEvent): MotionEvent = MotionEvent.obtain(event)

            override fun recycleEvent(event: MotionEvent) {
                event.recycle()
            }

            override fun actionOf(event: MotionEvent): ScrollTouchAction =
                touchActionFromMasked(event.actionMasked)

            override fun primaryPointerId(event: MotionEvent): Int =
                if (event.pointerCount > 0) event.getPointerId(0) else MotionEvent.INVALID_POINTER_ID

            override fun pointerIdAtActionIndex(event: MotionEvent): Int {
                val index = event.actionIndex
                return if (index in 0 until event.pointerCount) {
                    event.getPointerId(index)
                } else {
                    MotionEvent.INVALID_POINTER_ID
                }
            }

            override fun axisForPointerId(event: MotionEvent, pointerId: Int): Float? {
                if (pointerId == MotionEvent.INVALID_POINTER_ID) return null
                val index = event.findPointerIndex(pointerId)
                return if (index in 0 until event.pointerCount) event.getY(index) else null
            }
        }
    )

    private fun callSuperOnInterceptTouchEvent(ev: MotionEvent): Boolean =
        super.onInterceptTouchEvent(ev)

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean =
        tapThrough.onInterceptTouchEvent(
            ev,
            scrollEnabled = scrollEnabled,
            canChildrenBeTouchTarget = PointerEvents.canChildrenBeTouchTarget(pointerEvents),
        )

    override fun handleInterceptedTouchEvent(ev: MotionEvent) {
        if (tapThrough.shouldSuppressInterceptedTouchEvent()) {
            return
        }
        super.handleInterceptedTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        tapThrough.onTouchEventAction(touchActionFromMasked(ev.actionMasked))
        return super.onTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        tapThrough.reset()
        super.onDetachedFromWindow()
    }

    internal fun resetTapThroughState() {
        tapThrough.reset()
    }
}
