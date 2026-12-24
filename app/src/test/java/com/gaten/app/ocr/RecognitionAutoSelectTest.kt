package com.gaten.app.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecognitionAutoSelectTest {

    @Test
    fun enhancedFallsBackToStandardAfterRemoval() {
        assertEquals(
            RecognitionMode.ML_KIT,
            RecognitionAutoSelect.modeAfterEnhancedRemoval(RecognitionMode.PP_MEDIUM)
        )
    }

    @Test
    fun standardStaysStandardAfterRemoval() {
        assertEquals(
            RecognitionMode.ML_KIT,
            RecognitionAutoSelect.modeAfterEnhancedRemoval(RecognitionMode.ML_KIT)
        )
    }

    @Test
    fun autoSelectsEnhancedWhenWindowOpenWithoutManualChoice() {
        assertTrue(
            RecognitionAutoSelect.shouldSelectEnhanced(
                downloadCompleted = true,
                downloadWindowOpen = true,
                manualChoiceSinceDownloadBegan = false,
                currentMode = RecognitionMode.ML_KIT
            )
        )
        assertFalse(
            RecognitionAutoSelect.shouldSelectEnhanced(
                downloadCompleted = true,
                downloadWindowOpen = false,
                manualChoiceSinceDownloadBegan = false,
                currentMode = RecognitionMode.ML_KIT
            )
        )
    }
}
