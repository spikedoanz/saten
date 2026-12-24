/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.FloatBuffer

/** Geometry, CTC decoding, the dictionary layout, and the pack's file catalogue. */
class PpOcrTest {

    // ---- PpOcrGeometry: the crop is turned when tall; width is ratio-preserving, padded and bounded. ----
    // Fixtures are square-pixel (height 48) where convenient, so natural width == source width.

    @Test
    fun aWideCropKeepsItsAspectAndIsPaddedUpToTheOfficialMinimum() {
        val plan = PpOcrGeometry.plan(sourceWidth = 240, sourceHeight = 48)
        assertFalse(plan.rotated)
        assertEquals(320, plan.width)
        assertEquals(240, plan.resizedWidth)
    }

    @Test
    fun aSquareCropIsPaddedRatherThanSquashedUp() {
        val plan = PpOcrGeometry.plan(sourceWidth = 48, sourceHeight = 48)
        assertFalse(plan.rotated)
        assertEquals(320, plan.width)
        assertEquals(48, plan.resizedWidth)
    }

    @Test
    fun aTallCropIsTurnedAndUsesTheTurnedAspect() {
        // 20 wide, 100 tall -> turned; the turned crop is 100 wide, 20 tall.
        val plan = PpOcrGeometry.plan(sourceWidth = 20, sourceHeight = 100)
        assertTrue(plan.rotated)
        assertEquals(320, plan.width)
        assertEquals(240, plan.resizedWidth)
    }

    @Test
    fun aTurnedCropWiderThanTheMinimumUsesItsOwnTurnedWidth() {
        // 48 wide, 200 tall -> turned; the turned crop is 200 wide, 48 tall.
        val plan = PpOcrGeometry.plan(sourceWidth = 48, sourceHeight = 200)
        assertTrue(plan.rotated)
        assertEquals(320, plan.width)
        assertEquals(200, plan.resizedWidth)
    }

    @Test
    fun aCropBetweenTheBoundsKeepsItsOwnWidth() {
        val plan = PpOcrGeometry.plan(sourceWidth = 480, sourceHeight = 48)
        assertEquals(480, plan.width)
        assertEquals(480, plan.resizedWidth)
    }

    @Test
    fun aLineAtTheUpperBoundIsNotSqueezed() {
        val plan = PpOcrGeometry.plan(sourceWidth = 1280, sourceHeight = 48)
        assertEquals(PpOcrGeometry.MAX_WIDTH, plan.width)
        assertEquals(PpOcrGeometry.MAX_WIDTH, plan.resizedWidth)
    }

    @Test
    fun aLinePastTheUpperBoundIsSqueezedIntoIt() {
        val plan = PpOcrGeometry.plan(sourceWidth = 2000, sourceHeight = 48)
        assertEquals(PpOcrGeometry.MAX_WIDTH, plan.width)
        assertEquals(PpOcrGeometry.MAX_WIDTH, plan.resizedWidth)
    }

    // ---- PpOcrCtc: blanks dropped, runs collapsed, spaces kept. ----

    @Test
    fun blankAndDuplicateClassesAreCollapsed() {
        // a a _ a b ' '  ->  "aab "
        val logits = scores(intArrayOf(1, 1, 0, 1, 2, 3), classes = 4)
        val text = PpOcrCtc.decode(logits, steps = 6, classes = 4, vocab = listOf("blank", "a", "b", " "))
        assertEquals("aab ", text)
    }

    @Test
    fun aClassRepeatedAcrossABlankSurvives() {
        // a _ a  ->  "aa"
        val logits = scores(intArrayOf(1, 0, 1), classes = 3)
        val text = PpOcrCtc.decode(logits, steps = 3, classes = 3, vocab = listOf("blank", "a", "b"))
        assertEquals("aa", text)
    }

    @Test
    fun anAllBlankRunDecodesToNothing() {
        val logits = scores(intArrayOf(0, 0, 0), classes = 2)
        assertEquals("", PpOcrCtc.decode(logits, steps = 3, classes = 2, vocab = listOf("blank", "a")))
    }

    @Test
    fun ctcCharBoxesPlaceGlyphsAtSpikesAndPreserveMissingKanjiGaps() {
        // 48 px tall horizontal crop at x=[100, 484] (width 384, scale=1 at height 48, 8 px/step).
        // Spikes for 教 (t=6), 室 (t=12), [gap over dropped kanji], 案 (t=24), 内 (t=30).
        val spans = listOf(
            CtcCharSpan("教", 6, 6),
            CtcCharSpan("室", 12, 12),
            CtcCharSpan("案", 24, 24),
            CtcCharSpan("内", 30, 30)
        )
        val crop = Box(100, 200, 484, 248)
        val bounds = Box(105, 204, 479, 244)
        val plan = PpOcrGeometry.plan(crop.width, crop.height)

        val boxes = PpOcrCtc.buildCharBoxes(
            spans = spans,
            cropBox = crop,
            lineBounds = bounds,
            plan = plan,
            stepWidth = 8.0,
            vertical = false,
            bitmapWidth = 1920,
            bitmapHeight = 1080
        )!!

        assertEquals(4, boxes.size)
        // Expected centers: 100 + (t + 0.25) * 8 -> 150, 198, 294, 342
        assertEquals(150, boxes[0].centreX)
        assertEquals(198, boxes[1].centreX)
        assertEquals(294, boxes[2].centreX)
        assertEquals(342, boxes[3].centreX)
        // Contiguous pairs touch; the dropped-kanji gap between 室 and 案 stays open!
        assertEquals(boxes[0].right, boxes[1].left)
        assertTrue("gap over dropped kanji must stay open", boxes[2].left - boxes[1].right >= 30)
        assertEquals(boxes[2].right, boxes[3].left)
    }

    @Test
    fun ctcCharBoxesSupportVerticalTategakiLines() {
        val spans = listOf(
            CtcCharSpan("縦", 6, 6),
            CtcCharSpan("書", 12, 12)
        )
        val crop = Box(500, 100, 548, 340) // 48 wide x 240 tall -> rotated
        val bounds = Box(504, 104, 544, 336)
        val plan = PpOcrGeometry.plan(crop.width, crop.height)
        assertTrue(plan.rotated)

        val boxes = PpOcrCtc.buildCharBoxes(
            spans = spans,
            cropBox = crop,
            lineBounds = bounds,
            plan = plan,
            stepWidth = 8.0,
            vertical = true,
            bitmapWidth = 1920,
            bitmapHeight = 1080
        )!!

        assertEquals(2, boxes.size)
        assertEquals(150, boxes[0].centreY)
        assertEquals(198, boxes[1].centreY)
        assertEquals(bounds.left, boxes[0].left)
        assertEquals(bounds.right, boxes[0].right)
    }

    private fun scores(best: IntArray, classes: Int): FloatBuffer {
        val buffer = FloatArray(best.size * classes)
        for (step in best.indices) buffer[step * classes + best[step]] = 1f
        return FloatBuffer.wrap(buffer)
    }

    // ---- PpOcrVocabulary: blank at 0, a space last, symbols from line 1. ----

    @Test
    fun theVocabularyIsBlankThenTheLinesThenASpace() {
        val file = File.createTempFile("dict", ".txt").apply {
            writeText("A\nB\n")
            deleteOnExit()
        }
        assertEquals(listOf("blank", "A", "B", " "), PpOcrVocabulary.load(file))
    }

    // ---- The pack catalogue: what Gaten reads out of Google Play's asset pack. ----

    @Test
    fun theCatalogPinsThePackFileNamesAndTheirExactSizes() {
        val files = PpOcrModel.files

        // The names are the paths PpOcrEngine opens inside the pack; the sizes are what
        // PpOcrPack.completeDir checks, so a wrong number would either read a half-delivered pack as
        // installed or never accept a complete one.
        assertEquals(listOf("rec.onnx", "dict.txt"), files.map { it.name })
        assertEquals(76_757_745L, files.first { it.name == PpOcrModel.MODEL_FILE }.size)
        assertEquals(75_943L, files.first { it.name == PpOcrModel.DICT_FILE }.size)

        // And the size the settings screen advertises as the download is exactly their sum.
        assertEquals(PpOcrModel.Engine.MEDIUM.approximateDownloadBytes, files.sumOf { it.size })
    }
}
