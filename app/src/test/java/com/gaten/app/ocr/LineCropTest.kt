/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LineCropTest {

    @Test
    fun theBoxIsGrownByTenPercentOfItsHeight() {
        // 40 px tall, so 4 px of padding on every side.
        val crop = LineCrop.cropFor(Box(100, 100, 300, 140), 1000, 1000)

        assertEquals(96, crop.left)
        assertEquals(96, crop.top)
        assertEquals(208, crop.width)
        assertEquals(48, crop.height)
    }

    @Test
    fun paddingIsClampedToTheBitmap() {
        // The box touches the top left corner, so there is nothing to pad into.
        val crop = LineCrop.cropFor(Box(0, 0, 50, 20), 1000, 1000)

        assertEquals(0, crop.left)
        assertEquals(0, crop.top)
        assertEquals(52, crop.width)
        assertEquals(22, crop.height)
    }

    @Test
    fun anEmptyBoxStillYieldsACrop() {
        // A degenerate box (a zero-width selection, say) must not produce a zero-sized rectangle.
        val crop = LineCrop.cropFor(Box(5, 5, 5, 5), 1000, 1000)

        assertEquals(2, crop.width)
        assertEquals(2, crop.height)
    }

    @Test
    fun aCropReadWithItsOwnBoundsCannotGrowPastTheCrop() {
        // A circle reads the exact rectangle it cut out: the crop is passed as the bitmap and its
        // own bounds as the box, so the 10% padding is clamped to the crop's edge and the read can
        // never reach the lines beside the selection.
        val crop = LineCrop.cropFor(Box(0, 0, 200, 100), 200, 100)

        assertEquals(0, crop.left)
        assertEquals(0, crop.top)
        assertEquals(200, crop.width)
        assertEquals(100, crop.height)
    }

    @Test
    fun aBoxOutsideTheBitmapStillYieldsACrop() {
        val crop = LineCrop.cropFor(Box(5000, 5000, 5100, 5100), 100, 100)

        assertTrue(crop.width >= 1)
        assertTrue(crop.height >= 1)
    }

    @Test
    fun smallCropUpscalesBothSidesToAtLeastMinMlKitSidePreservingAspect() {
        // Portrait subtitle line (~20 px tall after 10% padding -> 24 px) scales to 48 px tall.
        val plan = LineCrop.mlKitScalePlan(width = 360, height = 24)

        assertTrue(plan.isScaled)
        assertEquals(720, plan.width)
        assertEquals(48, plan.height)
        assertTrue(plan.width >= LineCrop.MIN_MLKIT_SIDE_PX)
        assertTrue(plan.height >= LineCrop.MIN_MLKIT_SIDE_PX)
    }

    @Test
    fun tinySquareCircleCropUpscalesAboveMlKitMinimum() {
        val plan = LineCrop.mlKitScalePlan(width = 25, height = 25)

        assertTrue(plan.isScaled)
        assertEquals(48, plan.width)
        assertEquals(48, plan.height)
    }

    @Test
    fun normalSizedCropIsNotScaled() {
        val plan = LineCrop.mlKitScalePlan(width = 400, height = 60)

        assertEquals(400, plan.width)
        assertEquals(60, plan.height)
        assertEquals(false, plan.isScaled)
    }

    @Test
    fun extremeThinStripRespectsMaxScaledSideCap() {
        val plan = LineCrop.mlKitScalePlan(width = 5000, height = 1)

        assertTrue(plan.width <= 8192)
    }

    @Test
    fun returnedGeometryUnscalesBackToOriginalCoordinates() {
        val plan = LineCrop.mlKitScalePlan(width = 360, height = 24)
        val unscaled = LineCrop.unscaleBox(Box(20, 4, 700, 44), plan, 360, 24)

        assertEquals(Box(10, 2, 350, 22), unscaled)
    }
}
