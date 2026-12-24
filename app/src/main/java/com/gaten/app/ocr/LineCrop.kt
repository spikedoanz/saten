/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The line box to feed a recogniser, cut out of the bitmap that holds it.
 *
 * A detector's line box is tight around the ink — a stroke touching the edge is otherwise cut off
 * when the crop is taken — so the box is grown by ~10% of its height and clamped into the bitmap
 * before it is used. Pure Kotlin so padding, clamping, and ML Kit upscaling geometry are
 * unit-tested on the JVM.
 */
object LineCrop {

    /** Padding around the line box, as a fraction of its height. */
    private const val PAD_FRACTION = 0.1f

    /**
     * Minimum width and height (px) handed to ML Kit.
     *
     * ML Kit rejects any input smaller than 32 px on either side and degrades on small glyph strokes
     * around 20-35 px. Upscaling small crops so the shorter side reaches 48 px gives a 1.5x margin
     * over the 32 px floor and matches PP-OCR's 48 px line height while leaving normal lines untouched.
     */
    const val MIN_MLKIT_SIDE_PX = 48

    /** Upper cap on either scaled side so degenerate thin strips cannot trigger an OOM allocation. */
    private const val MAX_SCALED_SIDE_PX = 8192

    /** Target dimensions and scale ratios to bring a crop up to [MIN_MLKIT_SIDE_PX]. */
    data class ScalePlan(
        val width: Int,
        val height: Int,
        val scaleX: Float,
        val scaleY: Float
    ) {
        val isScaled: Boolean get() = scaleX != 1f || scaleY != 1f
    }

    /**
     * The padded, clamped crop of [box] within a [bitmapWidth] x [bitmapHeight] bitmap. Never
     * returns an empty rectangle, whatever the box says.
     */
    fun cropFor(box: Box, bitmapWidth: Int, bitmapHeight: Int): Box {
        val pad = max(1, (box.height * PAD_FRACTION).roundToInt())
        val left = (box.left - pad).coerceIn(0, bitmapWidth - 1)
        val top = (box.top - pad).coerceIn(0, bitmapHeight - 1)
        val right = (box.right + pad).coerceIn(left + 1, bitmapWidth)
        val bottom = (box.bottom + pad).coerceIn(top + 1, bitmapHeight)
        return Box(left, top, right, bottom)
    }

    /**
     * Computes an aspect-preserving upscale plan for a [width] x [height] crop going to ML Kit,
     * ensuring the shorter side is at least [MIN_MLKIT_SIDE_PX] (subject to [MAX_SCALED_SIDE_PX]).
     */
    fun mlKitScalePlan(width: Int, height: Int): ScalePlan {
        if (width <= 0 || height <= 0) return ScalePlan(width, height, 1f, 1f)
        val minSide = minOf(width, height)
        if (minSide >= MIN_MLKIT_SIDE_PX) return ScalePlan(width, height, 1f, 1f)
        val maxSide = maxOf(width, height)
        val desiredScale = MIN_MLKIT_SIDE_PX.toDouble() / minSide
        val maxScale = MAX_SCALED_SIDE_PX.toDouble() / maxSide
        val scale = minOf(desiredScale, maxScale)
        if (scale <= 1.0) return ScalePlan(width, height, 1f, 1f)
        val scaledWidth = if (width <= height && desiredScale <= maxScale) {
            MIN_MLKIT_SIDE_PX
        } else {
            (width * scale).roundToInt().coerceAtLeast(1)
        }
        val scaledHeight = if (height <= width && desiredScale <= maxScale) {
            MIN_MLKIT_SIDE_PX
        } else {
            (height * scale).roundToInt().coerceAtLeast(1)
        }
        return ScalePlan(
            width = scaledWidth,
            height = scaledHeight,
            scaleX = scaledWidth.toFloat() / width,
            scaleY = scaledHeight.toFloat() / height
        )
    }

    /**
     * Maps a bounding [box] returned in [plan]'s scaled coordinates back to the original
     * [originalWidth] x [originalHeight] bitmap coordinates, clamping to valid bounds.
     */
    fun unscaleBox(box: Box, plan: ScalePlan, originalWidth: Int, originalHeight: Int): Box {
        if (originalWidth <= 0 || originalHeight <= 0) return box
        if (!plan.isScaled) {
            val left = box.left.coerceIn(0, originalWidth - 1)
            val top = box.top.coerceIn(0, originalHeight - 1)
            val right = box.right.coerceIn(left + 1, originalWidth)
            val bottom = box.bottom.coerceIn(top + 1, originalHeight)
            return Box(left, top, right, bottom)
        }
        val left = floor(box.left / plan.scaleX).toInt().coerceIn(0, originalWidth - 1)
        val top = floor(box.top / plan.scaleY).toInt().coerceIn(0, originalHeight - 1)
        val right = ceil(box.right / plan.scaleX).toInt().coerceIn(left + 1, originalWidth)
        val bottom = ceil(box.bottom / plan.scaleY).toInt().coerceIn(top + 1, originalHeight)
        return Box(left, top, right, bottom)
    }
}
