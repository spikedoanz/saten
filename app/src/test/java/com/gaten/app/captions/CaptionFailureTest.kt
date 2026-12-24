package com.gaten.app.captions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionFailureTest {

    private class ForegroundServiceStartNotAllowedException(message: String) : IllegalStateException(message)

    @Test
    fun securityExceptionNamesScreenSharing() {
        val message = CaptionFailure.startMessage(SecurityException("denied"))
        assertTrue(message, message.contains("screen sharing"))
    }

    @Test
    fun backgroundStartDenialIsRecognisedEvenWhenWrapped() {
        val wrapped = RuntimeException("outer", ForegroundServiceStartNotAllowedException("bg"))
        assertEquals(
            CaptionFailure.BACKGROUND_START_MESSAGE,
            CaptionFailure.startMessage(wrapped)
        )
    }

    @Test
    fun projectionStoppedMessageSaysCaptionsStoppedAndHowToRestart() {
        val message = CaptionFailure.PROJECTION_STOPPED_MESSAGE
        assertTrue(message, message.contains("capture stopped"))
        assertTrue(message, message.contains("Start captions again"))
    }

    @Test
    fun unknownFailureStillGivesAReadableMessage() {
        val message = CaptionFailure.startMessage(IllegalArgumentException("x"))
        assertEquals("Live captions could not start (IllegalArgumentException).", message)
    }

    @Test
    fun geminiHttpErrorsMapToReadableMessages() {
        assertEquals(CaptionFailure.GEMINI_INVALID_KEY, CaptionFailure.geminiMessageForHttpCode(400))
        assertEquals(CaptionFailure.GEMINI_INVALID_KEY, CaptionFailure.geminiMessageForHttpCode(401))
        assertEquals(CaptionFailure.GEMINI_INVALID_KEY, CaptionFailure.geminiMessageForHttpCode(403))
        assertEquals(CaptionFailure.GEMINI_QUOTA_EXCEEDED, CaptionFailure.geminiMessageForHttpCode(429))
        assertEquals(CaptionFailure.GEMINI_SERVER_CLOSED, CaptionFailure.geminiMessageForHttpCode(503))
    }

    @Test
    fun geminiNetworkAndCloseErrorsMapToReadableMessages() {
        assertEquals(
            CaptionFailure.GEMINI_NETWORK_ERROR,
            CaptionFailure.geminiMessageForFailure(java.net.UnknownHostException("offline"))
        )
        assertEquals(
            CaptionFailure.GEMINI_INVALID_KEY,
            CaptionFailure.geminiMessageForClose(1008, "API key not valid")
        )
        assertEquals(
            CaptionFailure.GEMINI_QUOTA_EXCEEDED,
            CaptionFailure.geminiMessageForClose(1011, "RESOURCE_EXHAUSTED: quota exceeded")
        )
        assertEquals(
            CaptionFailure.GEMINI_SERVER_CLOSED,
            CaptionFailure.geminiMessageForClose(1006, "")
        )
    }

    @Test
    fun gemini1008ClassifiesAuthSeparatelyFromInactivityAndAborted() {
        assertEquals(
            GeminiFailureKind.SERVER_CLOSED,
            CaptionFailure.geminiFailureKindForClose(1008, "Session closed due to inactivity")
        )
        assertEquals(
            GeminiFailureKind.SERVER_CLOSED,
            CaptionFailure.geminiFailureKindForClose(1008, "ABORTED: stream interrupted")
        )
        assertEquals(
            GeminiFailureKind.SERVER_CLOSED,
            CaptionFailure.geminiFailureKindForClose(1008, "ALREADY_EXISTS: session active")
        )
        assertEquals(
            GeminiFailureKind.INVALID_KEY,
            CaptionFailure.geminiFailureKindForClose(1008, "API key not valid")
        )
        assertEquals(
            GeminiFailureKind.INVALID_KEY,
            CaptionFailure.geminiFailureKindForClose(1008, "UNAUTHENTICATED")
        )
        assertEquals(
            GeminiFailureKind.INVALID_KEY,
            CaptionFailure.geminiFailureKindForClose(1008, "PERMISSION_DENIED")
        )
        assertEquals(
            GeminiFailureKind.QUOTA_EXCEEDED,
            CaptionFailure.geminiFailureKindForClose(1008, "RESOURCE_EXHAUSTED")
        )
    }
}
