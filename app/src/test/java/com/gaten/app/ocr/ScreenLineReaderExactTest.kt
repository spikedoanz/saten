/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.ocr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** Exact (accessibility) lines never reach the recogniser. */
class ScreenLineReaderExactTest {

    private val asked = Collections.synchronizedList(ArrayList<String>())

    private fun line(text: String, top: Int, source: LineSource): ScreenLine {
        val bounds = Box(0, top, 40 * text.length, top + 60)
        return ScreenLine(text, bounds, false, interpolateCharBoxes(text, bounds, false), source = source)
    }

    private fun reader(screen: ScreenText) = ScreenLineReader(
        screen,
        readLine = { asked.add(it.text); "残蹴る" },
        timeoutMillis = 2_000,
        onLog = {},
        readLineBackground = { asked.add(it.text); "残蹴る" }
    )

    @Test
    fun readAnswersWithTheAppsTextAndNeverCallsTheRecogniser() = runBlocking {
        val screen = ScreenText(listOf(line("躾ける", 0, LineSource.ACCESSIBILITY)), 1080, 2400)
        val reader = reader(screen)
        assertEquals("躾ける", reader.read(0))
        assertTrue(asked.isEmpty())
        assertSame(screen, reader.text.value)
        reader.close()
    }

    @Test
    fun prefetchSkipsExactLinesButReadsTheOcrOnes() = runBlocking {
        val screen = ScreenText(
            listOf(line("躾ける", 0, LineSource.ACCESSIBILITY), line("猫が", 100, LineSource.OCR)),
            1080, 2400
        )
        val reader = reader(screen)
        reader.prefetch(listOf(0, 1))
        assertEquals("残蹴る", reader.read(1))
        assertEquals(listOf("猫が"), asked.toList())
        assertEquals("躾ける", reader.text.value.lines[0].text)
        reader.close()
    }
}
