package com.gaten.app.anki

import com.gaten.app.ocr.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceScreenshotTest {

    @Test
    fun landscapeReturnsFullFrame() {
        val boxes = listOf(Box(200, 800, 1400, 900))
        val crop = SentenceScreenshot.computeCropRect(1920, 1080, boxes)
        assertEquals(Box(0, 0, 1920, 1080), crop)
    }

    @Test
    fun emptyBoxesReturnFullFrameInPortrait() {
        val crop = SentenceScreenshot.computeCropRect(1080, 2400, emptyList())
        assertEquals(Box(0, 0, 1080, 2400), crop)
    }

    @Test
    fun portraitCentersComfortableWindowAroundSentenceBoxes() {
        val boxes = listOf(
            Box(100, 1100, 980, 1160),
            Box(100, 1170, 620, 1230)
        )
        val crop = SentenceScreenshot.computeCropRect(1080, 2400, boxes)
        assertEquals(0, crop.left)
        assertEquals(1080, crop.right)
        assertEquals(810, crop.height)
        assertTrue(crop.top <= 1100)
        assertTrue(crop.bottom >= 1230)
        assertTrue(crop.top > 0)
        assertTrue(crop.bottom < 2400)
    }

    @Test
    fun portraitClampsToTopEdge() {
        val boxes = listOf(Box(80, 20, 900, 80))
        val crop = SentenceScreenshot.computeCropRect(1080, 2400, boxes)
        assertEquals(0, crop.left)
        assertEquals(1080, crop.right)
        assertEquals(0, crop.top)
        assertEquals(810, crop.bottom)
    }

    @Test
    fun portraitClampsToBottomEdge() {
        val boxes = listOf(Box(80, 2300, 900, 2360))
        val crop = SentenceScreenshot.computeCropRect(1080, 2400, boxes)
        assertEquals(0, crop.left)
        assertEquals(1080, crop.right)
        assertEquals(2400 - 810, crop.top)
        assertEquals(2400, crop.bottom)
    }

    @Test
    fun portraitExpandsHeightWhenSentenceExceedsTargetAspect() {
        val boxes = listOf(Box(50, 400, 1030, 1400))
        val crop = SentenceScreenshot.computeCropRect(1080, 2400, boxes)
        assertEquals(0, crop.left)
        assertEquals(1080, crop.right)
        assertTrue(crop.height > 1000)
        assertTrue(crop.top <= 400)
        assertTrue(crop.bottom >= 1400)
    }

    @Test
    fun portraitWithoutCropAndWithSpotlightKeepsFullFrameAndAppliesCutout() {
        val captionBox = Box(80, 1900, 1000, 2120)
        val plan = SentenceScreenshot.computeRenderPlan(
            width = 1080,
            height = 2400,
            sentenceBoxes = listOf(captionBox),
            spotlight = true,
            maxDimension = 1080,
            cropToSentence = false
        )
        assertEquals(Box(0, 0, 1080, 2400), plan.crop)
        assertEquals(486, plan.outWidth)
        assertEquals(1080, plan.outHeight)
        assertTrue(plan.applySpotlight)
        assertEquals(1, plan.cutouts.size)
        val cutout = plan.cutouts.single()
        assertTrue(cutout.left <= captionBox.left * plan.scale)
        assertTrue(cutout.top <= captionBox.top * plan.scale)
        assertTrue(cutout.right >= captionBox.right * plan.scale)
        assertTrue(cutout.bottom >= captionBox.bottom * plan.scale)
    }

    @Test
    fun portraitWithoutCropAndWithoutSpotlightKeepsFullFrameWithoutScrim() {
        val captionBox = Box(80, 1900, 1000, 2120)
        val plan = SentenceScreenshot.computeRenderPlan(
            width = 1080,
            height = 2400,
            sentenceBoxes = listOf(captionBox),
            spotlight = false,
            maxDimension = 1080,
            cropToSentence = false
        )
        assertEquals(Box(0, 0, 1080, 2400), plan.crop)
        assertEquals(486, plan.outWidth)
        assertEquals(1080, plan.outHeight)
        assertFalse(plan.applySpotlight)
        assertTrue(plan.cutouts.isEmpty())
    }

    @Test
    fun portraitWithDefaultCropStillCropsAroundSentence() {
        val sentenceBox = Box(80, 1900, 1000, 2000)
        val plan = SentenceScreenshot.computeRenderPlan(
            width = 1080,
            height = 2400,
            sentenceBoxes = listOf(sentenceBox),
            spotlight = true,
            maxDimension = 1080
        )
        assertTrue(plan.crop.top > 0)
        assertTrue(plan.crop.height < 2400)
        assertTrue(plan.applySpotlight)
        assertEquals(1, plan.cutouts.size)
    }

    @Test
    fun landscapeWithoutCropWithSpotlightKeepsFullFrameAndAppliesCutout() {
        val captionBox = Box(200, 780, 2200, 980)
        val plan = SentenceScreenshot.computeRenderPlan(
            width = 2400,
            height = 1080,
            sentenceBoxes = listOf(captionBox),
            spotlight = true,
            maxDimension = 1080,
            cropToSentence = false
        )
        assertEquals(Box(0, 0, 2400, 1080), plan.crop)
        assertEquals(1080, plan.outWidth)
        assertEquals(486, plan.outHeight)
        assertTrue(plan.applySpotlight)
        assertEquals(1, plan.cutouts.size)
    }
}
