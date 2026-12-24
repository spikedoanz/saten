package com.gaten.app.captions

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class SystemSpeechRecognizer(
    context: Context,
) : CaptionRecognizer {
    override val mode: SpeechMode = SpeechMode.STANDARD
    override val usesExternalPcm: Boolean = Build.VERSION.SDK_INT >= 33

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writer: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "gaten-speech-pipe").apply { isDaemon = true }
    }
    private val pendingWrites = AtomicInteger(0)

    private var recognizer: SpeechRecognizer? = null
    private var recognizerKind = RecognizerKind.DEFAULT

    // Set when the on-device service could not bind: the rest of the session uses the default recognizer.
    private var forceDefault = false
    private var producedResult = false
    private var lastErrorCode: Int? = null
    private var readSide: ParcelFileDescriptor? = null
    @Volatile private var output: OutputStream? = null

    @Volatile private var active = false
    @Volatile private var paused = false
    private var consecutiveFailures = 0

    private var onInterim: (String) -> Unit = {}
    private var onFinal: (String) -> Unit = {}
    private var onError: (String) -> Unit = {}

    private val restartRunnable = Runnable { beginListening() }

    override fun start(onInterim: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit) {
        this.onInterim = onInterim
        this.onFinal = onFinal
        this.onError = onError
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                fail("Speech recognition is not available on this device")
                return@post
            }
            active = true
            paused = false
            consecutiveFailures = 0
            forceDefault = false
            producedResult = false
            lastErrorCode = null
            OnDeviceRecognizerState.unusable = false
            beginListening()
        }
    }

    override fun acceptPcm16k(samples: FloatArray) {
        if (!usesExternalPcm || !active || paused || samples.isEmpty()) return
        if (output == null) return
        if (pendingWrites.get() > MAX_PENDING_WRITES) return
        val bytes = floatToPcm16Bytes(samples)
        pendingWrites.incrementAndGet()
        try {
            writer.execute {
                try {
                    output?.write(bytes)
                } catch (_: IOException) {
                } finally {
                    pendingWrites.decrementAndGet()
                }
            }
        } catch (_: RejectedExecutionException) {
            pendingWrites.decrementAndGet()
        }
    }

    override fun pause() {
        paused = true
        mainHandler.post {
            mainHandler.removeCallbacks(restartRunnable)
            recognizer?.cancel()
            closePipe()
        }
    }

    override fun resume() {
        mainHandler.post {
            if (!active) return@post
            paused = false
            consecutiveFailures = 0
            beginListening()
        }
    }

    override fun stop() {
        active = false
        mainHandler.post { tearDown() }
    }

    override fun release() {
        active = false
        paused = false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            tearDown()
        } else {
            mainHandler.post { tearDown() }
        }
        writer.shutdownNow()
    }

    private fun tearDown() {
        mainHandler.removeCallbacks(restartRunnable)
        recognizer?.let { current ->
            runCatching { current.cancel() }
            runCatching { current.destroy() }
        }
        recognizer = null
        closePipe()
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        recognizer?.let { return it }
        val created = try {
            if (!forceDefault && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
                recognizerKind = RecognizerKind.ON_DEVICE
                SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
            } else {
                recognizerKind = RecognizerKind.DEFAULT
                SpeechRecognizer.createSpeechRecognizer(appContext)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Could not create speech recognizer", t)
            null
        } ?: return null
        created.setRecognitionListener(Listener(created))
        recognizer = created
        return created
    }

    private fun beginListening() {
        mainHandler.removeCallbacks(restartRunnable)
        if (!active || paused) return
        val current = ensureRecognizer()
        if (current == null) {
            fail("Could not start speech recognition")
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, LANGUAGE)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
        }
        if (usesExternalPcm && Build.VERSION.SDK_INT >= 33) {
            closePipe()
            val pipe = try {
                ParcelFileDescriptor.createPipe()
            } catch (e: IOException) {
                Log.e(TAG, "Could not create audio pipe", e)
                fail("Could not route device audio to speech recognition")
                return
            }
            readSide = pipe[0]
            output = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
            intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        }
        try {
            current.startListening(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "startListening failed", t)
            lastErrorCode = null
            scheduleRestart(ERROR_BACKOFF_MS, countFailure = true)
        }
    }

    private fun closePipe() {
        val stream = output
        output = null
        val read = readSide
        readSide = null
        runCatching { stream?.close() }
        runCatching { read?.close() }
    }

    private fun scheduleRestart(delayMs: Long, countFailure: Boolean) {
        if (!active) return
        if (countFailure) {
            consecutiveFailures++
            if (consecutiveFailures > MAX_CONSECUTIVE_FAILURES) {
                fail(SpeechRecognizerPolicy.exhaustedMessage(lastErrorCode))
                return
            }
        }
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun recreateAndRestart(delayMs: Long) {
        recognizer?.let { current ->
            runCatching { current.destroy() }
        }
        recognizer = null
        scheduleRestart(delayMs, countFailure = true)
    }

    private fun fail(message: String) {
        active = false
        tearDown()
        try {
            onError(message)
        } catch (t: Throwable) {
            Log.w(TAG, "Error callback failed", t)
        }
    }

    private fun firstResult(bundle: Bundle?): String? {
        val results = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return null
        return results.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private inner class Listener(private val owner: SpeechRecognizer) : RecognitionListener {
        private fun isCurrent(): Boolean = active && recognizer === owner

        override fun onReadyForSpeech(params: Bundle?) {}

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {}

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {}

        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (!isCurrent() || paused) return
            val text = firstResult(partialResults) ?: return
            producedResult = true
            onInterim(text)
        }

        override fun onResults(results: Bundle?) {
            if (!isCurrent()) return
            consecutiveFailures = 0
            producedResult = true
            lastErrorCode = null
            val text = firstResult(results)
            // Delivered even when paused: the service keeps the final for the utterance that was in
            // flight when the pause began, and drops anything else.
            if (text != null) onFinal(text)
            // A paused recognizer stays idle; resume() starts the next listen.
            if (!paused) scheduleRestart(RESULT_RESTART_MS, countFailure = false)
        }

        override fun onError(error: Int) {
            if (!isCurrent() || paused) return
            Log.w(TAG, "Recognition error $error on $recognizerKind recognizer")
            lastErrorCode = error
            if (SpeechRecognizerPolicy.shouldFallBackToDefault(error, recognizerKind, producedResult, forceDefault)) {
                Log.w(TAG, "On-device recognizer is unavailable; falling back to the default recognizer")
                forceDefault = true
                OnDeviceRecognizerState.unusable = true
                consecutiveFailures = 0
                lastErrorCode = null
                recognizer?.let { current -> runCatching { current.destroy() } }
                recognizer = null
                scheduleRestart(0L, countFailure = false)
                return
            }
            when (val action = SpeechRecognizerPolicy.onError(error, recognizerKind)) {
                is SpeechErrorAction.Fatal -> fail(action.message)
                is SpeechErrorAction.Retry -> {
                    if (!action.countFailure) consecutiveFailures = 0
                    if (action.recreate) {
                        recreateAndRestart(action.delayMs)
                    } else {
                        scheduleRestart(action.delayMs, countFailure = action.countFailure)
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "SystemSpeech"
        const val LANGUAGE = "ja-JP"
        const val SAMPLE_RATE = 16000
        const val RESULT_RESTART_MS = 0L
        const val ERROR_BACKOFF_MS = 500L
        const val MAX_CONSECUTIVE_FAILURES = 8
        const val MAX_PENDING_WRITES = 64

        fun floatToPcm16Bytes(samples: FloatArray): ByteArray {
            val bytes = ByteArray(samples.size * 2)
            for (i in samples.indices) {
                val value = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt()
                bytes[i * 2] = (value and 0xFF).toByte()
                bytes[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
            }
            return bytes
        }
    }
}
