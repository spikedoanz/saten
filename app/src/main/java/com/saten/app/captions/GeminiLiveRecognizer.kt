package com.saten.app.captions

import android.content.Context
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal object GeminiLiveProtocol {
    const val MODEL_ID = "gemini-transcribe-live-1"
    const val WEBSOCKET_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val HEADER_API_KEY = "x-goog-api-key"
    const val AUDIO_MIME_TYPE = "audio/pcm;rate=16000"
    const val LANGUAGE_CODE = "ja-JP"
    const val TRANSCRIPTION_MODE = "VERBATIM"

    sealed interface ServerEvent {
        data object SetupComplete : ServerEvent
        data class InterimTranscript(val text: String) : ServerEvent
        data class FinalTranscript(val text: String) : ServerEvent
        data object TurnComplete : ServerEvent
        data class GoAway(val timeLeft: String?) : ServerEvent
        data class SessionResumptionUpdate(val handle: String, val resumable: Boolean) : ServerEvent
    }

    fun buildSetupMessage(
        modelId: String = MODEL_ID,
        resumptionHandle: String? = null
    ): String {
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("TEXT"))
        val inputAudioTranscription = JSONObject()
            .put("languageCodes", JSONArray().put(LANGUAGE_CODE))
            .put("mode", TRANSCRIPTION_MODE)
        val sessionResumption = JSONObject()
        if (!resumptionHandle.isNullOrBlank()) {
            sessionResumption.put("handle", resumptionHandle)
        }
        val setup = JSONObject()
            .put("model", "models/$modelId")
            .put("generationConfig", generationConfig)
            .put("inputAudioTranscription", inputAudioTranscription)
            .put("sessionResumption", sessionResumption)
        return JSONObject().put("setup", setup).toString()
    }

    fun buildAudioMessage(base64Pcm: String): String {
        val audio = JSONObject()
            .put("data", base64Pcm)
            .put("mimeType", AUDIO_MIME_TYPE)
        val realtimeInput = JSONObject().put("audio", audio)
        return JSONObject().put("realtimeInput", realtimeInput).toString()
    }

    fun buildAudioStreamEndMessage(): String {
        val realtimeInput = JSONObject().put("audioStreamEnd", true)
        return JSONObject().put("realtimeInput", realtimeInput).toString()
    }

    fun parseServerMessage(json: String): List<ServerEvent> {
        val root = try {
            JSONObject(json)
        } catch (_: Exception) {
            return emptyList()
        }
        val events = ArrayList<ServerEvent>(2)
        if (root.has("setupComplete")) {
            events.add(ServerEvent.SetupComplete)
        }
        root.optJSONObject("goAway")?.let { goAway ->
            val timeLeft = goAway.optString("timeLeft").takeIf { it.isNotEmpty() }
            events.add(ServerEvent.GoAway(timeLeft))
        }
        root.optJSONObject("sessionResumptionUpdate")?.let { update ->
            val handle = update.optString("newHandle")
            if (handle.isNotEmpty()) {
                events.add(
                    ServerEvent.SessionResumptionUpdate(
                        handle = handle,
                        resumable = update.optBoolean("resumable", false)
                    )
                )
            }
        }
        root.optJSONObject("serverContent")?.let { content ->
            content.optJSONObject("interimInputTranscription")?.let { interim ->
                val text = interim.optString("text").trim()
                events.add(ServerEvent.InterimTranscript(text))
            }
            content.optJSONObject("inputTranscription")?.let { final ->
                val text = final.optString("text").trim()
                if (text.isNotEmpty()) {
                    events.add(ServerEvent.FinalTranscript(text))
                }
            }
            if (content.optBoolean("turnComplete", false)) {
                events.add(ServerEvent.TurnComplete)
            }
        }
        return events
    }

    fun floatPcmToInt16Le(samples: FloatArray, length: Int = samples.size): ByteArray {
        val count = length.coerceIn(0, samples.size)
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val scaled = (samples[i].coerceIn(-1f, 1f) * 32767f).roundToInt().coerceIn(-32768, 32767)
            out[i * 2] = (scaled and 0xFF).toByte()
            out[i * 2 + 1] = ((scaled ushr 8) and 0xFF).toByte()
        }
        return out
    }
}

internal class GeminiTranscriptAccumulator {
    private var pendingInterim: String = ""

    fun handle(
        event: GeminiLiveProtocol.ServerEvent,
        onInterim: (String) -> Unit,
        onFinal: (String) -> Unit
    ) {
        when (event) {
            is GeminiLiveProtocol.ServerEvent.InterimTranscript -> {
                pendingInterim = event.text
                onInterim(event.text)
            }
            is GeminiLiveProtocol.ServerEvent.FinalTranscript -> {
                pendingInterim = ""
                onFinal(event.text)
            }
            GeminiLiveProtocol.ServerEvent.TurnComplete -> {
                if (pendingInterim.isNotEmpty()) {
                    val flushed = pendingInterim
                    pendingInterim = ""
                    onFinal(flushed)
                }
            }
            else -> Unit
        }
    }

    fun flushPending(onFinal: (String) -> Unit) {
        if (pendingInterim.isNotEmpty()) {
            val flushed = pendingInterim
            pendingInterim = ""
            onFinal(flushed)
        }
    }

    fun reset() {
        pendingInterim = ""
    }
}

internal enum class GeminiCloseAction {
    FAIL_INVALID_KEY,
    FAIL_QUOTA_EXCEEDED,
    RECONNECT,
    RECONNECT_CLEAR_HANDLE,
}

internal object GeminiLivePolicy {
    private val BACKOFF_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)

    fun reconnectDelayMs(attempt: Int): Long? {
        if (attempt < 1 || attempt > BACKOFF_DELAYS_MS.size) return null
        return BACKOFF_DELAYS_MS[attempt - 1]
    }

    fun classifyClose(code: Int, reason: String?): GeminiCloseAction {
        val kind = CaptionFailure.geminiFailureKindForClose(code, reason)
        if (kind == GeminiFailureKind.INVALID_KEY) return GeminiCloseAction.FAIL_INVALID_KEY
        if (kind == GeminiFailureKind.QUOTA_EXCEEDED) return GeminiCloseAction.FAIL_QUOTA_EXCEEDED
        val text = reason?.lowercase().orEmpty()
        if (text.contains("already_exists") || text.contains("already exists")) {
            return GeminiCloseAction.RECONNECT_CLEAR_HANDLE
        }
        return GeminiCloseAction.RECONNECT
    }
}

class GeminiLiveRecognizer(
    context: Context,
    private val credentials: GeminiCredentials = GeminiApiKeyStore(context.applicationContext)
) : CaptionRecognizer {

    override val mode: SpeechMode = SpeechMode.GEMINI
    override val usesExternalPcm: Boolean = true

    private val lock = Any()
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "saten-gemini-live").apply { isDaemon = true }
    }
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .build()

    private val transcript = GeminiTranscriptAccumulator()
    private val audioBuffer = FloatArray(CHUNK_SAMPLES)
    private var audioBufferFill = 0

    private var apiKey: String? = null
    private var webSocket: WebSocket? = null
    private var drainingSocket: WebSocket? = null
    private var socketGeneration = 0
    private var setupComplete = false
    private var released = false
    private var resumptionHandle: String? = null
    private var reconnectAttempts = 0
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var proactiveRefreshFuture: ScheduledFuture<*>? = null
    private var drainingCloseFuture: ScheduledFuture<*>? = null

    @Volatile private var running = false
    @Volatile private var paused = false

    private var onInterim: (String) -> Unit = {}
    private var onFinal: (String) -> Unit = {}
    private var onError: (String) -> Unit = {}

    override fun start(onInterim: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit) {
        this.onInterim = onInterim
        this.onFinal = onFinal
        this.onError = onError
        running = true
        paused = false
        submit {
            val loadedKey = credentials.read()?.trim()
            if (loadedKey.isNullOrEmpty() || !GeminiApiKeyValidator.hasValidCharacters(loadedKey)) {
                running = false
                deliver { onError(CaptionFailure.GEMINI_INVALID_KEY) }
                return@submit
            }
            synchronized(lock) {
                if (released || !running) return@submit
                apiKey = loadedKey
                reconnectAttempts = 0
                resumptionHandle = null
                transcript.reset()
                audioBufferFill = 0
                openSocketLocked()
            }
        }
    }

    override fun acceptPcm16k(samples: FloatArray) {
        if (!running || paused || samples.isEmpty()) return
        val copy = samples.copyOf()
        submit { processAudio(copy) }
    }

    override fun pause() {
        paused = true
        submit {
            synchronized(lock) {
                if (released) return@synchronized
                if (setupComplete) {
                    runCatching { webSocket?.send(GeminiLiveProtocol.buildAudioStreamEndMessage()) }
                }
                // The utterance in flight ends here: hand over what was heard instead of discarding it,
                // unless the session already resumed (the promoted line then stands on its own).
                if (paused) transcript.flushPending { text -> deliver { onFinal(text) } }
                closeSocketLocked(resetSession = false)
            }
        }
    }

    override fun resume() {
        paused = false
        submit {
            synchronized(lock) {
                if (released || !running || paused) return@synchronized
                if (webSocket == null && reconnectFuture == null) {
                    reconnectAttempts = 0
                    openSocketLocked()
                }
            }
        }
    }

    override fun stop() {
        running = false
        paused = false
        submit {
            synchronized(lock) {
                closeSocketLocked(resetSession = true)
            }
        }
    }

    override fun release() {
        running = false
        paused = false
        synchronized(lock) {
            released = true
            closeSocketLocked(resetSession = true, cancel = true)
            apiKey = null
        }
        executor.shutdownNow()
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun processAudio(samples: FloatArray) {
        synchronized(lock) {
            if (released || !running || paused) return
            val socket = webSocket
            if (socket == null || !setupComplete) return
            var offset = 0
            while (offset < samples.size) {
                val count = minOf(CHUNK_SAMPLES - audioBufferFill, samples.size - offset)
                System.arraycopy(samples, offset, audioBuffer, audioBufferFill, count)
                audioBufferFill += count
                offset += count
                if (audioBufferFill == CHUNK_SAMPLES) {
                    audioBufferFill = 0
                    val pcmBytes = GeminiLiveProtocol.floatPcmToInt16Le(audioBuffer, CHUNK_SAMPLES)
                    val encoded = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
                    socket.send(GeminiLiveProtocol.buildAudioMessage(encoded))
                }
            }
        }
    }

    private fun openSocketLocked(gracefulHandoff: Boolean = false) {
        cancelTimersLocked()
        val key = apiKey
        if (key.isNullOrEmpty() || released || !running) return
        val old = webSocket
        val oldReady = setupComplete
        socketGeneration++
        val token = socketGeneration
        setupComplete = false
        webSocket = null
        audioBufferFill = 0
        if (gracefulHandoff && old != null && oldReady) {
            closeDrainingSocketLocked(flushInterim = true)
            runCatching { old.send(GeminiLiveProtocol.buildAudioStreamEndMessage()) }
            drainingSocket = old
            scheduleDrainingCloseLocked()
        } else {
            closeDrainingSocketLocked(flushInterim = false)
            if (!paused) {
                transcript.flushPending { text -> deliver { onFinal(text) } }
            } else {
                transcript.reset()
            }
            if (old != null) {
                runCatching { old.close(NORMAL_CLOSURE_CODE, "Reconnecting") }
            }
        }
        val request = try {
            Request.Builder()
                .url(GeminiLiveProtocol.WEBSOCKET_URL)
                .header(GeminiLiveProtocol.HEADER_API_KEY, key)
                .build()
        } catch (_: IllegalArgumentException) {
            running = false
            deliver { onError(CaptionFailure.GEMINI_INVALID_KEY) }
            return
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                submit {
                    synchronized(lock) {
                        if (released || !running || token != socketGeneration || this@GeminiLiveRecognizer.webSocket !== webSocket) {
                            runCatching { webSocket.close(NORMAL_CLOSURE_CODE, "Stale") }
                            return@synchronized
                        }
                        webSocket.send(GeminiLiveProtocol.buildSetupMessage(GeminiLiveProtocol.MODEL_ID, resumptionHandle))
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                submit { handleServerPayload(token, webSocket, text) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                submit { handleServerPayload(token, webSocket, bytes.utf8()) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(code, reason) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                submit { handleSocketClosed(token, webSocket, code, reason) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val responseCode = response?.code
                submit { handleSocketFailure(token, webSocket, t, responseCode) }
            }
        }
        webSocket = client.newWebSocket(request, listener)
    }

    private fun handleServerPayload(token: Int, ws: WebSocket, payload: String) {
        val events = GeminiLiveProtocol.parseServerMessage(payload)
        if (events.isEmpty()) return
        synchronized(lock) {
            if (released || !running) return
            if (ws === drainingSocket) {
                if (!paused) {
                    for (event in events) {
                        when (event) {
                            is GeminiLiveProtocol.ServerEvent.FinalTranscript -> {
                                transcript.handle(
                                    event = event,
                                    onInterim = {},
                                    onFinal = { text -> deliver { onFinal(text) } }
                                )
                            }
                            GeminiLiveProtocol.ServerEvent.TurnComplete -> {
                                transcript.handle(
                                    event = event,
                                    onInterim = {},
                                    onFinal = { text -> deliver { onFinal(text) } }
                                )
                                closeDrainingSocketLocked(flushInterim = false)
                                return
                            }
                            else -> Unit
                        }
                    }
                }
                return
            }
            if (token != socketGeneration || webSocket !== ws) return
            for (event in events) {
                when (event) {
                    GeminiLiveProtocol.ServerEvent.SetupComplete -> {
                        closeDrainingSocketLocked(flushInterim = true)
                        setupComplete = true
                        reconnectAttempts = 0
                        scheduleProactiveRefreshLocked(token)
                    }
                    is GeminiLiveProtocol.ServerEvent.SessionResumptionUpdate -> {
                        if (event.resumable) {
                            resumptionHandle = event.handle
                        }
                    }
                    is GeminiLiveProtocol.ServerEvent.GoAway -> {
                        if (paused) return
                        reconnectAttempts = 0
                        openSocketLocked(gracefulHandoff = true)
                        return
                    }
                    is GeminiLiveProtocol.ServerEvent.InterimTranscript,
                    is GeminiLiveProtocol.ServerEvent.FinalTranscript,
                    GeminiLiveProtocol.ServerEvent.TurnComplete -> {
                        if (!paused) {
                            transcript.handle(
                                event = event,
                                onInterim = { text -> deliver { onInterim(text) } },
                                onFinal = { text -> deliver { onFinal(text) } }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun handleSocketClosed(token: Int, ws: WebSocket, code: Int, reason: String) {
        synchronized(lock) {
            if (released || !running) return
            if (ws === drainingSocket) {
                closeDrainingSocketLocked(flushInterim = true)
                return
            }
            if (token != socketGeneration || webSocket !== ws) return
            webSocket = null
            setupComplete = false
            cancelTimersLocked()
            if (paused) return
            when (GeminiLivePolicy.classifyClose(code, reason)) {
                GeminiCloseAction.FAIL_INVALID_KEY -> {
                    running = false
                    deliver { onError(CaptionFailure.GEMINI_INVALID_KEY) }
                    return
                }
                GeminiCloseAction.FAIL_QUOTA_EXCEEDED -> {
                    running = false
                    deliver { onError(CaptionFailure.GEMINI_QUOTA_EXCEEDED) }
                    return
                }
                GeminiCloseAction.RECONNECT_CLEAR_HANDLE -> {
                    resumptionHandle = null
                }
                GeminiCloseAction.RECONNECT -> Unit
            }
            if (canReconnectLocked()) {
                scheduleReconnectLocked()
            } else {
                running = false
                deliver { onError(CaptionFailure.geminiMessageForClose(code, reason)) }
            }
        }
    }

    private fun handleSocketFailure(token: Int, ws: WebSocket, error: Throwable, responseCode: Int?) {
        synchronized(lock) {
            if (released || !running) return
            if (ws === drainingSocket) {
                closeDrainingSocketLocked(flushInterim = true)
                return
            }
            if (token != socketGeneration || webSocket !== ws) return
            webSocket = null
            setupComplete = false
            cancelTimersLocked()
            if (paused) return
            if (responseCode != null) {
                val kind = CaptionFailure.geminiFailureKindForHttpCode(responseCode)
                if (kind == GeminiFailureKind.INVALID_KEY || kind == GeminiFailureKind.QUOTA_EXCEEDED) {
                    running = false
                    deliver { onError(CaptionFailure.geminiMessage(kind)) }
                    return
                }
            }
            if (canReconnectLocked()) {
                scheduleReconnectLocked()
            } else {
                running = false
                deliver { onError(CaptionFailure.geminiMessageForFailure(error, responseCode)) }
            }
        }
    }

    private fun canReconnectLocked(): Boolean =
        GeminiLivePolicy.reconnectDelayMs(reconnectAttempts + 1) != null

    private fun scheduleReconnectLocked() {
        reconnectAttempts++
        val delayMs = GeminiLivePolicy.reconnectDelayMs(reconnectAttempts) ?: return
        reconnectFuture?.cancel(false)
        reconnectFuture = try {
            executor.schedule({
                synchronized(lock) {
                    reconnectFuture = null
                    if (!released && running && !paused && webSocket == null) {
                        openSocketLocked()
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    private fun scheduleProactiveRefreshLocked(token: Int) {
        proactiveRefreshFuture?.cancel(false)
        proactiveRefreshFuture = try {
            executor.schedule({
                synchronized(lock) {
                    if (!released && running && !paused && token == socketGeneration && webSocket != null) {
                        reconnectAttempts = 0
                        openSocketLocked(gracefulHandoff = true)
                    }
                }
            }, PROACTIVE_RECONNECT_MS, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    private fun scheduleDrainingCloseLocked() {
        drainingCloseFuture?.cancel(false)
        drainingCloseFuture = try {
            executor.schedule({
                synchronized(lock) {
                    drainingCloseFuture = null
                    closeDrainingSocketLocked(flushInterim = true)
                }
            }, HANDOFF_DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    private fun closeDrainingSocketLocked(flushInterim: Boolean, cancel: Boolean = false) {
        drainingCloseFuture?.cancel(false)
        drainingCloseFuture = null
        val draining = drainingSocket
        drainingSocket = null
        if (draining != null) {
            if (cancel) {
                runCatching { draining.cancel() }
            } else {
                runCatching { draining.close(NORMAL_CLOSURE_CODE, "Handoff complete") }
            }
        }
        if (flushInterim && !paused) {
            transcript.flushPending { text -> deliver { onFinal(text) } }
        }
    }

    private fun closeSocketLocked(resetSession: Boolean, cancel: Boolean = false) {
        socketGeneration++
        setupComplete = false
        audioBufferFill = 0
        transcript.reset()
        cancelTimersLocked()
        closeDrainingSocketLocked(flushInterim = false, cancel = cancel)
        if (resetSession) {
            resumptionHandle = null
            reconnectAttempts = 0
        }
        val current = webSocket
        webSocket = null
        if (current != null) {
            if (cancel) {
                runCatching { current.cancel() }
            } else {
                runCatching { current.close(NORMAL_CLOSURE_CODE, "Stopped") }
            }
        }
    }

    private fun cancelTimersLocked() {
        reconnectFuture?.cancel(false)
        reconnectFuture = null
        proactiveRefreshFuture?.cancel(false)
        proactiveRefreshFuture = null
    }

    private fun submit(task: () -> Unit): Boolean {
        return try {
            executor.execute {
                try {
                    task()
                } catch (t: Throwable) {
                    Log.e(TAG, "Gemini live task failed", t)
                    running = false
                    deliver { onError(CaptionFailure.GEMINI_SERVER_CLOSED) }
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    private inline fun deliver(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "Caption callback failed", t)
        }
    }

    private companion object {
        const val TAG = "GeminiLiveRecognizer"
        const val SAMPLE_RATE = 16000
        const val CHUNK_SAMPLES = SAMPLE_RATE / 10
        const val CONNECT_TIMEOUT_SECONDS = 15L
        const val WRITE_TIMEOUT_SECONDS = 15L
        const val PING_INTERVAL_SECONDS = 25L
        const val NORMAL_CLOSURE_CODE = 1000
        const val PROACTIVE_RECONNECT_MS = 9L * 60L * 1000L
        const val HANDOFF_DRAIN_TIMEOUT_MS = 2_000L
    }
}
