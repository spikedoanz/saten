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
import com.facebook.react.views.scroll.ReactHorizontalScrollView
import com.facebook.react.views.scroll.ReactHorizontalScrollViewManager

/**
 * [ReactHorizontalScrollViewManager] subclass that serves [GatenHorizontalScrollView] for
 * `AndroidHorizontalScrollView` so taps on horizontal chip rows succeed on the first tap even
 * while scrolling or overscroll stretch is settling.
 */
@ReactModule(name = ReactHorizontalScrollViewManager.REACT_CLASS)
class GatenHorizontalScrollViewManager
@JvmOverloads
constructor(private val gatenFpsListener: FpsListener? = null) :
    ReactHorizontalScrollViewManager(gatenFpsListener) {

    override fun createViewInstance(context: ThemedReactContext): ReactHorizontalScrollView =
        GatenHorizontalScrollView(context, gatenFpsListener)

    override fun prepareToRecycleView(
        reactContext: ThemedReactContext,
        view: ReactHorizontalScrollView,
    ): ReactHorizontalScrollView? {
        if (view is GatenHorizontalScrollView) {
            view.resetTapThroughState()
        }
        return super.prepareToRecycleView(reactContext, view)
    }
}

/**
 * A [ReactHorizontalScrollView] that stops momentum on touch-down and lets the first tap reach
 * child views instead of consuming it to halt horizontal scrolling or overscroll stretch.
 */
class GatenHorizontalScrollView
@JvmOverloads
constructor(
    context: Context,
    fpsListener: FpsListener? = null,
) : ReactHorizontalScrollView(context, fpsListener) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val tapThrough = ScrollTapThroughDelegate(
        object : ScrollTapThroughDelegate.Host<MotionEvent> {
            override val touchSlop: Int
                get() = this@GatenHorizontalScrollView.touchSlop

            override fun abortFlingAnimation() {
                abortAnimation()
                val animator = getFlingAnimator()
                if (animator.isRunning) {
                    animator.cancel()
                }
            }

            override fun callSuperOnInterceptTouchEvent(event: MotionEvent): Boolean =
                this@GatenHorizontalScrollView.callSuperOnInterceptTouchEvent(event)

            override fun cancelSuperTouchDrag(downEvent: MotionEvent) {
                val cancelEvent = MotionEvent.obtain(downEvent)
                cancelEvent.action = MotionEvent.ACTION_CANCEL
                try {
                    this@GatenHorizontalScrollView.callSuperOnInterceptTouchEvent(cancelEvent)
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
                return if (index in 0 until event.pointerCount) event.getX(index) else null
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
