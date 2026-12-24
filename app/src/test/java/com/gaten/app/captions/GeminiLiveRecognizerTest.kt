package com.gaten.app.captions

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveRecognizerTest {

    @Test
    fun setupMessageConfiguresJapaneseVerbatimTextOnlyTranscription() {
        val raw = GeminiLiveProtocol.buildSetupMessage()
        val root = JSONObject(raw)
        val setup = root.getJSONObject("setup")

        assertEquals("models/${GeminiLiveProtocol.MODEL_ID}", setup.getString("model"))
        val modalities = setup.getJSONObject("generationConfig").getJSONArray("responseModalities")
        assertEquals(1, modalities.length())
        assertEquals("TEXT", modalities.getString(0))

        val transcription = setup.getJSONObject("inputAudioTranscription")
        val languages = transcription.getJSONArray("languageCodes")
        assertEquals(1, languages.length())
        assertEquals("ja-JP", languages.getString(0))
        assertEquals("VERBATIM", transcription.getString("mode"))
        assertTrue(setup.has("sessionResumption"))
        assertEquals(0, setup.getJSONObject("sessionResumption").length())
    }

    @Test
    fun setupMessageIncludesResumptionHandleWhenProvided() {
        val raw = GeminiLiveProtocol.buildSetupMessage(resumptionHandle = "handle-abc-123")
        val setup = JSONObject(raw).getJSONObject("setup")
        assertTrue(setup.has("sessionResumption"))
        assertEquals("handle-abc-123", setup.getJSONObject("sessionResumption").getString("handle"))
    }

    @Test
    fun parsesInterimFinalAndTurnCompleteEvents() {
        val interimEvents = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"interimInputTranscription":{"text":"今日は"}}}"""
        )
        assertEquals(listOf(GeminiLiveProtocol.ServerEvent.InterimTranscript("今日は")), interimEvents)

        val finalEvents = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"inputTranscription":{"text":"今日はいい天気ですね。"},"turnComplete":true}}"""
        )
        assertEquals(
            listOf(
                GeminiLiveProtocol.ServerEvent.FinalTranscript("今日はいい天気ですね。"),
                GeminiLiveProtocol.ServerEvent.TurnComplete
            ),
            finalEvents
        )
    }

    @Test
    fun ignoresModelOutputAndOutputTranscription() {
        val events = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"modelTurn":{"parts":[{"text":"ignored reply"}]},"outputTranscription":{"text":"also ignored"}}}"""
        )
        assertTrue(events.isEmpty())
    }

    @Test
    fun parsesControlMessages() {
        assertEquals(
            listOf(GeminiLiveProtocol.ServerEvent.SetupComplete),
            GeminiLiveProtocol.parseServerMessage("""{"setupComplete":{}}""")
        )
        assertEquals(
            listOf(GeminiLiveProtocol.ServerEvent.GoAway("45s")),
            GeminiLiveProtocol.parseServerMessage("""{"goAway":{"timeLeft":"45s"}}""")
        )
        assertEquals(
            listOf(GeminiLiveProtocol.ServerEvent.SessionResumptionUpdate("tok-9", true)),
            GeminiLiveProtocol.parseServerMessage(
                """{"sessionResumptionUpdate":{"newHandle":"tok-9","resumable":true}}"""
            )
        )
    }

    @Test
    fun accumulatorEmitsInterimFinalAndFlushesPendingOnTurnCompleteWithoutDuplicates() {
        val acc = GeminiTranscriptAccumulator()
        val interims = mutableListOf<String>()
        val finals = mutableListOf<String>()

        acc.handle(GeminiLiveProtocol.ServerEvent.InterimTranscript("こんに"), interims::add, finals::add)
        acc.handle(GeminiLiveProtocol.ServerEvent.FinalTranscript("こんにちは"), interims::add, finals::add)
        acc.handle(GeminiLiveProtocol.ServerEvent.TurnComplete, interims::add, finals::add)

        assertEquals(listOf("こんに"), interims)
        assertEquals(listOf("こんにちは"), finals)

        acc.handle(GeminiLiveProtocol.ServerEvent.InterimTranscript("ありがとう"), interims::add, finals::add)
        acc.handle(GeminiLiveProtocol.ServerEvent.TurnComplete, interims::add, finals::add)

        assertEquals(listOf("こんに", "ありがとう"), interims)
        assertEquals(listOf("こんにちは", "ありがとう"), finals)
    }

    @Test
    fun emptyInterimClearsPendingAndEmitsEmptyInterim() {
        val emptyEvents = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"interimInputTranscription":{"text":""}}}"""
        )
        assertEquals(listOf(GeminiLiveProtocol.ServerEvent.InterimTranscript("")), emptyEvents)

        val whitespaceEvents = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"interimInputTranscription":{"text":"   "}}}"""
        )
        assertEquals(listOf(GeminiLiveProtocol.ServerEvent.InterimTranscript("")), whitespaceEvents)

        val acc = GeminiTranscriptAccumulator()
        val interims = mutableListOf<String>()
        val finals = mutableListOf<String>()

        acc.handle(GeminiLiveProtocol.ServerEvent.InterimTranscript("こんに"), interims::add, finals::add)
        acc.handle(GeminiLiveProtocol.ServerEvent.InterimTranscript(""), interims::add, finals::add)
        acc.handle(GeminiLiveProtocol.ServerEvent.TurnComplete, interims::add, finals::add)

        assertEquals(listOf("こんに", ""), interims)
        assertTrue(finals.isEmpty())
    }

    @Test
    fun accumulatorFlushPendingEmitsOnceAndClearsState() {
        val acc = GeminiTranscriptAccumulator()
        val finals = mutableListOf<String>()

        acc.handle(GeminiLiveProtocol.ServerEvent.InterimTranscript("途中"), {}, finals::add)
        acc.flushPending(finals::add)
        acc.flushPending(finals::add)

        assertEquals(listOf("途中"), finals)
    }

    @Test
    fun closeClassificationDistinguishesAuthQuotaAlreadyExistsAndReconnectable() {
        assertEquals(
            GeminiCloseAction.FAIL_INVALID_KEY,
            GeminiLivePolicy.classifyClose(1008, "API key not valid")
        )
        assertEquals(
            GeminiCloseAction.FAIL_INVALID_KEY,
            GeminiLivePolicy.classifyClose(1008, "UNAUTHENTICATED")
        )
        assertEquals(
            GeminiCloseAction.FAIL_QUOTA_EXCEEDED,
            GeminiLivePolicy.classifyClose(1008, "RESOURCE_EXHAUSTED")
        )
        assertEquals(
            GeminiCloseAction.RECONNECT,
            GeminiLivePolicy.classifyClose(1008, "Session closed due to inactivity")
        )
        assertEquals(
            GeminiCloseAction.RECONNECT,
            GeminiLivePolicy.classifyClose(1008, "ABORTED")
        )
        assertEquals(
            GeminiCloseAction.RECONNECT_CLEAR_HANDLE,
            GeminiLivePolicy.classifyClose(1008, "ALREADY_EXISTS: session already open")
        )
        assertEquals(
            GeminiCloseAction.RECONNECT_CLEAR_HANDLE,
            GeminiLivePolicy.classifyClose(1008, "Session already exists")
        )
    }

    @Test
    fun backoffScheduleCapsAtThirtySecondsTotal() {
        val delays = (1..5).map { GeminiLivePolicy.reconnectDelayMs(it) }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L), delays)
        assertEquals(30_000L, delays.filterNotNull().sum())
        assertNull(GeminiLivePolicy.reconnectDelayMs(0))
        assertNull(GeminiLivePolicy.reconnectDelayMs(6))
    }

    @Test
    fun keyCharacterValidationAcceptsPrintableAsciiAndRejectsInvalidChars() {
        assertTrue(GeminiApiKeyValidator.hasValidCharacters("AIzaSyD-123_abc~!"))
        assertFalse(GeminiApiKeyValidator.hasValidCharacters(""))
        assertFalse(GeminiApiKeyValidator.hasValidCharacters("AIza key"))
        assertFalse(GeminiApiKeyValidator.hasValidCharacters("AIza\nkey"))
        assertFalse(GeminiApiKeyValidator.hasValidCharacters("AIza\rkey"))
        assertFalse(GeminiApiKeyValidator.hasValidCharacters("AIza\tkey"))
        assertFalse(GeminiApiKeyValidator.hasValidCharacters("AIza\u001Fkey"))
        assertFalse(GeminiApiKeyValidator.hasValidCharacters("AIza\u007Fkey"))
        assertFalse(GeminiApiKeyValidator.hasValidCharacters("AIza日本語"))

        val invalidKey = "secret-key\nwith-newline"
        val result = GeminiApiKeyValidator.validate(invalidKey)
        assertTrue(result is GeminiKeyValidationResult.Invalid)
        val invalid = result as GeminiKeyValidationResult.Invalid
        assertEquals("GEMINI_KEY_INVALID", invalid.code)
        assertFalse(invalid.message.contains("secret-key"))
    }

    @Test
    fun convertsFloatPcmToLittleEndianInt16WithClamping() {
        val bytes = GeminiLiveProtocol.floatPcmToInt16Le(floatArrayOf(0f, 1f, -1f, 2f))
        assertArrayEquals(
            byteArrayOf(
                0x00, 0x00,
                0xFF.toByte(), 0x7F,
                0x01, 0x80.toByte(),
                0xFF.toByte(), 0x7F
            ),
            bytes
        )
    }
}
