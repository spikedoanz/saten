package com.gaten.app.captions

import com.gaten.app.captions.SpeechRecognizerPolicy as P
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechRecognizerPolicyTest {

    @Test
    fun missingPackOnDeviceIsASpecificFatalState() {
        for (code in listOf(12, 13)) {
            assertEquals(SpeechErrorAction.Fatal(P.MSG_PACK_MISSING), P.onError(code, RecognizerKind.ON_DEVICE))
        }
    }

    @Test
    fun languageNotSupportedFromDefaultServiceKeepsNotAvailableMessage() {
        // The default service does not support ja-JP at all: a dead end, nothing to download.
        assertEquals(SpeechErrorAction.Fatal(P.MSG_NOT_AVAILABLE), P.onError(12, RecognizerKind.DEFAULT))
    }

    @Test
    fun languageUnavailableFromDefaultServiceIsAMissingPack() {
        // Supported but not downloaded (Soda: "Failed to get language pack"): the fixable state.
        assertEquals(SpeechErrorAction.Fatal(P.MSG_PACK_MISSING), P.onError(13, RecognizerKind.DEFAULT))
    }

    @Test
    fun packMissingMessageIsRecognisedAndDistinct() {
        assertTrue(P.isPackMissingMessage(P.MSG_PACK_MISSING))
        assertFalse(P.isPackMissingMessage(P.MSG_NOT_AVAILABLE))
        assertFalse(P.isPackMissingMessage(null))
    }

    @Test
    fun onDeviceLanguageErrorProducesTheMessageThePackFlagKeysOn() {
        for (code in listOf(12, 13)) {
            val action = P.onError(code, RecognizerKind.ON_DEVICE) as SpeechErrorAction.Fatal
            assertTrue(P.isPackMissingMessage(action.message))
        }
        val unsupported = P.onError(12, RecognizerKind.DEFAULT) as SpeechErrorAction.Fatal
        assertFalse(P.isPackMissingMessage(unsupported.message))
    }

    @Test
    fun noMatchAndTimeoutRetryWithoutCountingFailure() {
        for (code in listOf(6, 7)) {
            assertEquals(
                SpeechErrorAction.Retry(P.NO_MATCH_BACKOFF_MS, false),
                P.onError(code, RecognizerKind.ON_DEVICE),
            )
        }
    }

    @Test
    fun permissionIsFatal() {
        assertEquals(SpeechErrorAction.Fatal(P.MSG_PERMISSION), P.onError(9, RecognizerKind.DEFAULT))
    }

    @Test
    fun busyRecreatesAndCountsFailure() {
        assertEquals(SpeechErrorAction.Retry(P.BUSY_BACKOFF_MS, true, true), P.onError(8, RecognizerKind.DEFAULT))
    }

    @Test
    fun clientAndUnknownErrorsRetryAndCount() {
        assertEquals(SpeechErrorAction.Retry(P.NO_MATCH_BACKOFF_MS, true), P.onError(5, RecognizerKind.DEFAULT))
        assertEquals(SpeechErrorAction.Retry(P.ERROR_BACKOFF_MS, true), P.onError(3, RecognizerKind.ON_DEVICE))
    }

    @Test
    fun serviceErrorsAreTheBindAndDisconnectCodes() {
        assertTrue(P.isServiceError(10))
        assertTrue(P.isServiceError(11))
        assertTrue(P.isServiceError(5))
        for (code in listOf(1, 2, 3, 4, 6, 7, 8, 9, 12, 13)) assertFalse(P.isServiceError(code))
    }

    @Test
    fun onDeviceBindFailureBeforeAnyResultFallsBackOnce() {
        for (code in listOf(10, 11)) {
            assertTrue(P.shouldFallBackToDefault(code, RecognizerKind.ON_DEVICE, producedResult = false, alreadyFellBack = false))
        }
    }

    @Test
    fun noFallbackAfterAResultWasProducedOrOnceAlreadyUsed() {
        assertFalse(P.shouldFallBackToDefault(10, RecognizerKind.ON_DEVICE, producedResult = true, alreadyFellBack = false))
        assertFalse(P.shouldFallBackToDefault(10, RecognizerKind.ON_DEVICE, producedResult = false, alreadyFellBack = true))
        assertFalse(P.shouldFallBackToDefault(10, RecognizerKind.DEFAULT, producedResult = false, alreadyFellBack = false))
    }

    @Test
    fun missingPackAndOrdinaryErrorsNeverFallBack() {
        for (code in listOf(12, 13, 6, 7, 8, 9, 3, 2, 1, 4, 5)) {
            assertFalse(P.shouldFallBackToDefault(code, RecognizerKind.ON_DEVICE, producedResult = false, alreadyFellBack = false))
        }
    }

    @Test
    fun exhaustedRetriesNameTheServiceOnlyForServiceErrors() {
        assertEquals(P.MSG_SERVICE_UNAVAILABLE, P.exhaustedMessage(10))
        assertEquals(P.MSG_SERVICE_UNAVAILABLE, P.exhaustedMessage(11))
        assertEquals(P.MSG_KEEPS_FAILING, P.exhaustedMessage(3))
        assertEquals(P.MSG_KEEPS_FAILING, P.exhaustedMessage(null))
    }

    @Test
    fun serviceUnavailableIsNotTheDownloadMessage() {
        assertFalse(P.isPackMissingMessage(P.MSG_SERVICE_UNAVAILABLE))
        assertFalse(P.isPackMissingMessage(P.MSG_KEEPS_FAILING))
    }
}
