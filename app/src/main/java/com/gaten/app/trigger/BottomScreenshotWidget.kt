/*
 * Saten — bottom-screen floating screenshot-to-paste widget for dual-screen handhelds (AYN Thor).
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.trigger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Minimal, strictly square, draggable floating screenshot button anchored on the secondary
 * (bottom) display of dual-screen devices such as the AYN Thor.
 *
 * Uses `TYPE_ACCESSIBILITY_OVERLAY` + `FLAG_NOT_FOCUSABLE` so tapping it never steals keyboard or
 * input focus from Gemini or any other chat/text box on the bottom screen.
 *
 * Flow on tap: captures the top display (`Display.DEFAULT_DISPLAY`), copies the PNG content URI to
 * the clipboard, grants read permission to the active bottom-screen app, and pastes / attaches it
 * directly into the currently focused textbox.
 */
class BottomScreenshotWidget(
    private val serviceContext: Context,
    private val display: Display,
    private val onSnap: (displayId: Int, onDone: (Boolean) -> Unit) -> Unit
) {
    private val displayContext = serviceContext.createDisplayContext(display)
    private val windowManager = displayContext.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = serviceContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val density = displayContext.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(displayContext).scaledTouchSlop.toFloat()

    private val buttonSizePx = (BUTTON_DP * density).roundToInt()
    private val edgeMarginPx = (EDGE_MARGIN_DP * density).roundToInt()

    private var rootView: SnapButtonView? = null
    private var params: WindowManager.LayoutParams? = null
    private var busy = false

    val displayId: Int get() = display.displayId
    val isShowing: Boolean get() = rootView != null

    fun show() {
        if (rootView != null) return
        val bounds = windowManager.maximumWindowMetrics.bounds
        val defaultX = (bounds.width() - buttonSizePx - edgeMarginPx).coerceAtLeast(0)
        val defaultY = ((bounds.height() * 0.42f).roundToInt())
            .coerceIn(edgeMarginPx, (bounds.height() - buttonSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx))

        val savedX = prefs.getInt(KEY_X, defaultX)
            .coerceIn(edgeMarginPx, (bounds.width() - buttonSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx))
        val savedY = prefs.getInt(KEY_Y, defaultY)
            .coerceIn(edgeMarginPx, (bounds.height() - buttonSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx))

        val lp = WindowManager.LayoutParams(
            buttonSizePx,
            buttonSizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX
            y = savedY
            title = "SatenBottomSnap"
        }

        val view = SnapButtonView(displayContext).apply {
            contentDescription = "Screenshot top screen and paste"
            setOnTouchListener(DragAndTapListener(lp))
        }

        try {
            windowManager.addView(view, lp)
            rootView = view
            params = lp
            Log.d(TAG, "Bottom screenshot widget attached on display ${display.displayId} at ($savedX, $savedY)")
        } catch (e: Exception) {
            Log.w(TAG, "Could not attach bottom screenshot widget on display ${display.displayId}", e)
        }
    }

    fun hide() {
        val view = rootView ?: return
        rootView = null
        params = null
        mainHandler.removeCallbacksAndMessages(null)
        try {
            windowManager.removeViewImmediate(view)
        } catch (e: Exception) {
            Log.w(TAG, "Could not remove bottom screenshot widget", e)
        }
    }

    private fun triggerSnap() {
        if (busy) return
        val view = rootView ?: return
        busy = true
        view.setState(SnapVisualState.CAPTURING)
        onSnap(display.displayId) { ok ->
            mainHandler.post {
                busy = false
                rootView?.setState(if (ok) SnapVisualState.DONE else SnapVisualState.ERROR)
                mainHandler.postDelayed({
                    rootView?.setState(SnapVisualState.IDLE)
                }, 900L)
            }
        }
    }

    private inner class DragAndTapListener(
        private val lp: WindowManager.LayoutParams
    ) : View.OnTouchListener {
        private var startRawX = 0f
        private var startRawY = 0f
        private var startWinX = 0
        private var startWinY = 0
        private var dragging = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startWinX = lp.x
                    startWinY = lp.y
                    dragging = false
                    v.alpha = 0.95f
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        val bounds = windowManager.maximumWindowMetrics.bounds
                        lp.x = (startWinX + dx.roundToInt())
                            .coerceIn(0, (bounds.width() - buttonSizePx).coerceAtLeast(0))
                        lp.y = (startWinY + dy.roundToInt())
                            .coerceIn(0, (bounds.height() - buttonSizePx).coerceAtLeast(0))
                        try {
                            windowManager.updateViewLayout(v, lp)
                        } catch (_: Exception) {
                        }
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    v.alpha = 1f
                    if (dragging) {
                        // Snap horizontally to the nearest side edge and persist position.
                        val bounds = windowManager.maximumWindowMetrics.bounds
                        val maxX = (bounds.width() - buttonSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
                        lp.x = if (lp.x + buttonSizePx / 2 < bounds.width() / 2) edgeMarginPx else maxX
                        lp.y = lp.y.coerceIn(
                            edgeMarginPx,
                            (bounds.height() - buttonSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
                        )
                        try {
                            windowManager.updateViewLayout(v, lp)
                        } catch (_: Exception) {
                        }
                        prefs.edit().putInt(KEY_X, lp.x).putInt(KEY_Y, lp.y).apply()
                    } else {
                        triggerSnap()
                    }
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 1f
                    dragging = false
                    return true
                }
            }
            return false
        }
    }

    private enum class SnapVisualState { IDLE, CAPTURING, DONE, ERROR }

    /** Strictly square translucent monochrome screenshot icon with crisp state feedback. */
    private class SnapButtonView(context: Context) : View(context) {
        private var state = SnapVisualState.IDLE
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.SQUARE
            strokeJoin = Paint.Join.MITER
        }
        private val rect = RectF()

        fun setState(next: SnapVisualState) {
            if (state == next) return
            state = next
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val d = resources.displayMetrics.density

            fillPaint.color = when (state) {
                SnapVisualState.IDLE -> Color.argb(148, 18, 20, 26)
                SnapVisualState.CAPTURING -> Color.argb(215, 24, 30, 44)
                SnapVisualState.DONE -> Color.argb(215, 22, 42, 32)
                SnapVisualState.ERROR -> Color.argb(215, 52, 22, 24)
            }
            strokePaint.strokeWidth = 1.25f * d
            strokePaint.color = when (state) {
                SnapVisualState.IDLE -> Color.argb(115, 235, 240, 250)
                SnapVisualState.CAPTURING -> Color.argb(230, 148, 178, 255)
                SnapVisualState.DONE -> Color.argb(230, 128, 232, 172)
                SnapVisualState.ERROR -> Color.argb(230, 244, 128, 128)
            }

            val inset = strokePaint.strokeWidth / 2f
            rect.set(inset, inset, w - inset, h - inset)
            canvas.drawRect(rect, fillPaint)
            canvas.drawRect(rect, strokePaint)

            iconPaint.strokeWidth = 1.8f * d
            iconPaint.color = when (state) {
                SnapVisualState.IDLE -> Color.argb(205, 242, 246, 255)
                SnapVisualState.CAPTURING -> Color.argb(255, 168, 194, 255)
                SnapVisualState.DONE -> Color.argb(255, 140, 242, 182)
                SnapVisualState.ERROR -> Color.argb(255, 255, 150, 150)
            }

            if (state == SnapVisualState.DONE) {
                // Crisp checkmark
                val cx = w * 0.5f
                val cy = h * 0.52f
                val s = w * 0.20f
                canvas.drawLine(cx - s, cy, cx - s * 0.2f, cy + s * 0.8f, iconPaint)
                canvas.drawLine(cx - s * 0.2f, cy + s * 0.8f, cx + s * 1.05f, cy - s * 0.75f, iconPaint)
                return
            }

            // Minimalist strictly square viewfinder + lens icon (top-screen snap)
            val pad = w * 0.26f
            val bodyTop = pad + h * 0.06f
            val bodyBottom = h - pad
            rect.set(pad, bodyTop, w - pad, bodyBottom)
            canvas.drawRect(rect, iconPaint)
            // Top camera bump
            val bumpW = w * 0.16f
            canvas.drawRect(
                w * 0.5f - bumpW / 2f,
                bodyTop - h * 0.08f,
                w * 0.5f + bumpW / 2f,
                bodyTop,
                iconPaint
            )
            // Center lens square/circle
            val lensR = w * 0.10f
            canvas.drawCircle(w * 0.5f, (bodyTop + bodyBottom) * 0.5f, lensR, iconPaint)
        }
    }

    companion object {
        private const val TAG = "Gaten"
        private const val PREFS_NAME = "saten_bottom_widget"
        private const val KEY_X = "pos_x"
        private const val KEY_Y = "pos_y"
        private const val BUTTON_DP = 44
        private const val EDGE_MARGIN_DP = 8
    }
}
