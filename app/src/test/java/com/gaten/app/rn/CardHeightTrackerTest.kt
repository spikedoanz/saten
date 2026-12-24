package com.gaten.app.rn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardHeightTrackerTest {

    @Test
    fun `ignores height before document commits`() {
        val tracker = CardHeightTracker()
        tracker.onDocumentChanged()

        assertFalse(tracker.shouldScheduleCheck(180f, isCardMode = true, released = false, checkPosted = false))
        assertNull(tracker.consumeHeight(180f, isCardMode = true, released = false))
    }

    @Test
    fun `emits real height when image finishes laying out after initial 1dp report`() {
        val tracker = CardHeightTracker()
        tracker.onDocumentChanged()
        tracker.onDocumentCommitted()

        assertNull(tracker.consumeHeight(0f, isCardMode = true, released = false))
        assertEquals(1f, tracker.consumeHeight(1f, isCardMode = true, released = false))

        assertTrue(tracker.shouldScheduleCheck(212f, isCardMode = true, released = false, checkPosted = false))
        assertFalse(tracker.shouldScheduleCheck(212f, isCardMode = true, released = false, checkPosted = true))
        assertEquals(212f, tracker.consumeHeight(212f, isCardMode = true, released = false))
        assertFalse(tracker.shouldScheduleCheck(212.5f, isCardMode = true, released = false, checkPosted = false))
        assertNull(tracker.consumeHeight(212.5f, isCardMode = true, released = false))
    }

    @Test
    fun `document change resets reported height and invalidates previous generation`() {
        val tracker = CardHeightTracker()
        tracker.onDocumentChanged()
        val firstGen = tracker.loadGeneration
        tracker.onDocumentCommitted()
        assertEquals(200f, tracker.consumeHeight(200f, isCardMode = true, released = false))

        tracker.onDocumentChanged()
        assertFalse(tracker.isCurrentGeneration(firstGen, released = false))
        assertTrue(tracker.isCurrentGeneration(tracker.loadGeneration, released = false))
        assertNull(tracker.consumeHeight(200f, isCardMode = true, released = false))

        tracker.onDocumentCommitted()
        assertEquals(200f, tracker.consumeHeight(200f, isCardMode = true, released = false))
    }

    @Test
    fun `svg mode and released views never schedule or emit heights`() {
        val tracker = CardHeightTracker()
        tracker.onDocumentChanged()
        tracker.onDocumentCommitted()

        assertFalse(tracker.shouldScheduleCheck(200f, isCardMode = false, released = false, checkPosted = false))
        assertNull(tracker.consumeHeight(200f, isCardMode = false, released = false))

        assertFalse(tracker.shouldScheduleCheck(200f, isCardMode = true, released = true, checkPosted = false))
        assertNull(tracker.consumeHeight(200f, isCardMode = true, released = true))
        assertFalse(tracker.isCurrentGeneration(tracker.loadGeneration, released = true))
    }
}
