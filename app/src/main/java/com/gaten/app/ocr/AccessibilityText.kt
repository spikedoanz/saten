/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import android.accessibilityservice.AccessibilityService
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Reads the text the foreground apps expose in Android's accessibility tree, at the moment a
 * lookup is triggered.
 *
 * Where an app hands over its text, that string is the truth: no recogniser can misread it. OCR is
 * left for what has no text in the tree (images, video, games, manga). This is the Android side —
 * it walks `AccessibilityService.getWindows()` (falling back to `rootInActiveWindow`), adapts each
 * `AccessibilityNodeInfo` to [A11yNodeView] and lets [AccessibilityCollector] apply the filters,
 * limits and time budget; the pure [AccessibilityLines] then turns the nodes into lines.
 *
 * Only the node's `text` is used — never its content description or hint, which describe a control
 * rather than show text — and password fields, nodes Gaten itself owns and nodes under a window
 * drawn above them are skipped. Everything is wrapped so that any failure means `null`, which the
 * caller treats as "no accessibility text": the lookup then runs on OCR alone, as it always did.
 *
 * The pass has no time limit: it ends when the tree is read or the capture is cancelled. Whether
 * what it read still matches the frozen screenshot is checked afterwards against the frame itself
 * ([AccessibilityLines.matchingFrame]), not guessed from how long the walk took.
 */
object AccessibilityText {
    private const val TAG = "GatenA11y"

    /**
     * What the screen's accessibility tree holds right now, or null when it holds nothing usable, it
     * was [isCancelled] before it finished, or retrieving content is unavailable. [width] and
     * [height] are the capture's size (the display's), which is what boxes are clipped to. Blocking:
     * call it off the main thread. Never throws.
     */
    fun collect(
        service: AccessibilityService,
        width: Int,
        height: Int,
        isCancelled: () -> Boolean = { false }
    ): A11yCollection? {
        val started = SystemClock.elapsedRealtime()
        return try {
            val roots = ArrayList<A11yNodeView>()
            val windowBounds = ArrayList<android.graphics.Rect?>()
            val layers = ArrayList<Boolean>()
            val windows = service.windows.orEmpty()
            for (window in windows) {
                val root = window.root ?: continue
                roots.add(NodeAdapter(root))
                val rect = android.graphics.Rect().also { window.getBoundsInScreen(it) }
                windowBounds.add(rect)
                layers.add(window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)
            }
            if (roots.isEmpty()) {
                service.rootInActiveWindow?.let {
                    roots.add(NodeAdapter(it))
                    windowBounds.add(null)
                    layers.add(false)
                }
            }
            if (roots.isEmpty()) {
                Log.d(TAG, "No accessibility windows to read")
                return null
            }
            val collector = AccessibilityCollector(
                service.packageName, width, height, SystemClock::elapsedRealtime,
                isCancelled = isCancelled,
                report = { Log.d(TAG, "Accessibility pass: $it") }
            )
            // `getWindows()` lists the topmost window first: every earlier opaque window can hide this one.
            val result = collector.collect(roots) { index ->
                (0 until index).mapNotNull { above ->
                    val rect = windowBounds[above]
                    val aboveRoot = roots[above]
                    val own = aboveRoot.packageName == service.packageName
                    if (rect == null || !layers[above] || own || rect.isEmpty) null
                    else Box(rect.left, rect.top, rect.right, rect.bottom)
                }
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            if (result == null) {
                Log.d(TAG, "Accessibility pass produced no text in $elapsed ms (${roots.size} windows)")
            } else {
                Log.d(
                    TAG,
                    "Accessibility pass: ${result.nodes.size} text nodes of ${result.visited} visited," +
                        " ${result.withCharRects} with character boxes in $elapsed ms"
                )
            }
            result
        } catch (e: Exception) {
            Log.w(TAG, "Accessibility pass failed; OCR only", e)
            null
        }
    }

    /** [AccessibilityNodeInfo] as the collector sees it. */
    private class NodeAdapter(private val node: AccessibilityNodeInfo) : A11yNodeView {
        override val packageName: String? get() = node.packageName?.toString()

        override val text: String? get() = node.text?.toString()

        override val bounds: Box
            get() {
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                return Box(rect.left, rect.top, rect.right, rect.bottom)
            }

        override val isVisible: Boolean get() = node.isVisibleToUser

        override val isSensitive: Boolean
            get() = node.isPassword || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText)

        override val hasCharacterLocations: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                node.availableExtraData.contains(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)

        override val childCount: Int get() = node.childCount

        override fun child(index: Int): A11yNodeView? = node.getChild(index)?.let { NodeAdapter(it) }

        override fun characterRects(start: Int, length: Int): List<Box?>? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, start)
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, length)
            }
            if (!node.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY, args)) {
                return null
            }
            val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
            val extras = node.extras
            val parcels: Array<out android.os.Parcelable?> = (
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    extras.getParcelableArray(key, RectF::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    extras.getParcelableArray(key)
                }
                ) ?: return null
            return parcels.map { parcel ->
                (parcel as? RectF)?.takeUnless { it.isEmpty }?.let {
                    Box(Math.round(it.left), Math.round(it.top), Math.round(it.right), Math.round(it.bottom))
                }
            }
        }

        @Suppress("DEPRECATION")
        override fun release() {
            // A no-op from API 33; on older platforms the node returns to the pool.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) runCatching { node.recycle() }
        }
    }
}
