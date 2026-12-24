package com.gaten.app.captions

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.gaten.app.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

class LiveCaptionService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var captureThread: CaptureThread? = null
    @Volatile private var recognizer: CaptionRecognizer? = null
    @Volatile private var paused = false
    private var generation = 0
    private var foregroundStarted = false

    private var projectionCallback: MediaProjection.Callback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _running.value = true
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            dispatch(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "Live captions command failed", t)
            failAndStop(CaptionFailure.startMessage(t))
        }
        return START_NOT_STICKY
    }

    private fun dispatch(intent: Intent?) {
        when (intent?.action) {
            ACTION_START_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                if (data == null) {
                    failAndStop("Screen capture permission was not granted")
                } else {
                    startSession(resultCode, data)
                }
            }
            ACTION_PAUSE -> pauseSession()
            ACTION_RESUME -> resumeSession()
            ACTION_STOP -> {
                val reason = intent.getStringExtra(EXTRA_ERROR_MESSAGE)
                shutdown(if (reason == null) CaptionSessionState.IDLE else CaptionSessionState.ERROR, reason)
            }
            else -> if (!foregroundStarted) shutdown(CaptionSessionState.IDLE, null)
        }
    }

    override fun onDestroy() {
        tearDownSession()
        _running.value = false
        super.onDestroy()
    }

    private fun startSession(resultCode: Int, data: Intent) {
        tearDownSession()
        paused = false
        generation++
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            foregroundStarted = true
        } catch (t: Throwable) {
            Log.e(TAG, "Could not enter the foreground", t)
            failAndStop(CaptionFailure.startMessage(t))
            return
        }
        CaptionBus.update {
            it.copy(
                sessionState = CaptionSessionState.STARTING,
                interimText = "",
                silenceDetected = false,
                errorMessage = null
            )
        }
        val stateAfterStart = CaptionBus.state.value
        if (stateAfterStart.sessionState == CaptionSessionState.ERROR) {
            shutdown(CaptionSessionState.ERROR, stateAfterStart.errorMessage)
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        val created = try {
            manager?.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            Log.e(TAG, "Could not obtain media projection", t)
            null
        }
        if (created == null) {
            failAndStop("Device audio capture is unavailable")
            return
        }
        // An old projection's stop can already be queued when a new session starts.
        val session = generation
        val callback = object : MediaProjection.Callback() {
            override fun onStop() = handleProjectionStopped(session)
        }
        created.registerCallback(callback, mainHandler)
        projectionCallback = callback
        projection = created
        val engine = createRecognizer()
        installRecognizer(engine)
        CaptionBus.update {
            it.copy(sessionState = CaptionSessionState.LISTENING, activeEngine = engine.mode)
        }
        refreshNotification()
        startCapture(created)
    }

    private fun createRecognizer(): CaptionRecognizer {
        val effectiveMode = SpeechAutoSelect.resolveEffectiveMode(
            preferredMode = SpeechPreference.mode(this),
            hasGeminiKey = GeminiApiKeyStore(this).hasKey()
        )
        if (effectiveMode == SpeechMode.GEMINI) {
            return GeminiLiveRecognizer(this)
        }
        return SystemSpeechRecognizer(this)
    }

    private fun installRecognizer(engine: CaptionRecognizer) {
        val token = generation
        recognizer = engine
        engine.start(
            onInterim = { text ->
                if (token == generation && recognizer === engine && !paused) CaptionBus.setInterim(text)
            },
            onFinal = { text ->
                // The utterance in flight when the session paused still lands, once, in the history.
                if (token == generation && recognizer === engine) CaptionBus.acceptFinal(text)
            },
            onError = { message ->
                mainHandler.post {
                    if (token == generation && recognizer === engine) shutdown(CaptionSessionState.ERROR, message)
                }
            }
        )
    }

    private fun startCapture(activeProjection: MediaProjection) {
        stopCapture()
        val thread = CaptureThread(activeProjection, generation)
        captureThread = thread
        thread.start()
    }

    private fun stopCapture() {
        val thread = captureThread ?: return
        captureThread = null
        thread.halt()
        if (Thread.currentThread() !== thread) {
            runCatching { thread.join(CAPTURE_JOIN_TIMEOUT_MS) }
        }
    }

    private fun pauseSession() {
        if (recognizer == null || paused) return
        paused = true
        // Before the recognizer pauses: the interim text is promoted to a history line first, so a
        // final the recognizer flushes while pausing finds that line and replaces it.
        CaptionBus.pauseCaptions()
        recognizer?.pause()
        refreshNotification()
    }

    private fun resumeSession() {
        if (recognizer == null || !paused) return
        paused = false
        recognizer?.resume()
        CaptionBus.update { it.copy(sessionState = CaptionSessionState.LISTENING) }
        refreshNotification()
    }

    private fun handleProjectionStopped(token: Int) {
        if (token != generation || projection == null) return
        // Our own stops unregister this callback first, so reaching it means Android (or the
        // sharing indicator) ended the capture: say so instead of quietly switching captions off.
        shutdown(CaptionSessionState.ERROR, CaptionFailure.PROJECTION_STOPPED_MESSAGE)
    }

    private fun handleCaptureFailure(token: Int, message: String) {
        if (token != generation) return
        shutdown(CaptionSessionState.ERROR, message)
    }

    private fun handleSilenceChanged(token: Int, silent: Boolean) {
        if (token != generation) return
        CaptionBus.update { it.copy(silenceDetected = silent) }
        refreshNotification()
    }

    private fun tearDownSession() {
        generation++
        stopCapture()
        val engine = recognizer
        recognizer = null
        if (engine != null) {
            runCatching { engine.stop() }
            runCatching { engine.release() }
        }
        val current = projection
        projection = null
        if (current != null) {
            projectionCallback?.let { callback -> runCatching { current.unregisterCallback(callback) } }
            projectionCallback = null
            runCatching { current.stop() }
        }
        paused = false
    }

    private fun shutdown(state: CaptionSessionState, message: String?) {
        tearDownSession()
        CaptionBus.update {
            it.copy(
                sessionState = state,
                interimText = "",
                silenceDetected = false,
                errorMessage = message
            )
        }
        if (foregroundStarted) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        stopSelf()
    }

    private fun failAndStop(message: String) {
        shutdown(CaptionSessionState.ERROR, message)
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Live captions",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows while Gaten is captioning Japanese speech"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun refreshNotification() {
        if (!foregroundStarted) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification()) }
    }

    private fun buildNotification(): Notification {
        val state = CaptionBus.state.value
        val text = when {
            paused -> "Paused"
            state.silenceDetected -> "No audio detected. Some apps block captions."
            else -> "Captioning device audio"
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("Live captions")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            builder.setContentIntent(
                PendingIntent.getActivity(this, REQUEST_CONTENT, launch, PENDING_FLAGS)
            )
        }
        if (paused) {
            builder.addAction(0, "Resume", servicePendingIntent(ACTION_RESUME, REQUEST_RESUME))
        } else {
            builder.addAction(0, "Pause", servicePendingIntent(ACTION_PAUSE, REQUEST_PAUSE))
        }
        builder.addAction(0, "Stop", servicePendingIntent(ACTION_STOP, REQUEST_STOP))
        return builder.build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, LiveCaptionService::class.java).setAction(action),
            PENDING_FLAGS
        )

    private inner class CaptureThread(
        private val activeProjection: MediaProjection,
        private val token: Int
    ) : Thread("gaten-caption-capture") {

        @Volatile private var active = true
        @Volatile private var record: AudioRecord? = null

        fun halt() {
            active = false
            record?.let { current -> runCatching { current.stop() } }
        }

        override fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val opened = openRecord()
            if (opened == null) {
                if (active) mainHandler.post { handleCaptureFailure(token, "Could not open the audio source") }
                return
            }
            val (audioRecord, sampleRate) = opened
            record = audioRecord
            try {
                if (!active) return
                audioRecord.startRecording()
                if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    if (active) mainHandler.post { handleCaptureFailure(token, "Audio capture could not start") }
                    return
                }
                loop(audioRecord, sampleRate)
            } catch (t: Throwable) {
                Log.e(TAG, "Audio capture failed", t)
                if (active) mainHandler.post { handleCaptureFailure(token, "Audio capture stopped unexpectedly") }
            } finally {
                record = null
                runCatching { audioRecord.stop() }
                runCatching { audioRecord.release() }
            }
        }

        private fun loop(audioRecord: AudioRecord, sampleRate: Int) {
            val audioManager = getSystemService(AudioManager::class.java)
            val downsampler = LinearDownsampler(sampleRate, TARGET_SAMPLE_RATE)
            val filter = HighPassFilter(HIGH_PASS_CUTOFF_HZ, TARGET_SAMPLE_RATE)
            val buffer = ShortArray(sampleRate / READS_PER_SECOND)
            var zeroSince = 0L
            var silent = false
            while (active) {
                val count = audioRecord.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (!active) break
                if (count < 0) {
                    if (count == AudioRecord.ERROR_DEAD_OBJECT || count == AudioRecord.ERROR_INVALID_OPERATION) {
                        mainHandler.post { handleCaptureFailure(token, "Audio capture was interrupted") }
                        break
                    }
                    continue
                }
                if (count == 0) continue
                val peak = peakAmplitude(buffer, count)
                if (peak > 0) {
                    zeroSince = 0L
                    if (silent) {
                        silent = false
                        mainHandler.post { handleSilenceChanged(token, false) }
                    }
                } else if (paused || audioManager?.isMusicActive != true) {
                    zeroSince = 0L
                } else {
                    val now = SystemClock.elapsedRealtime()
                    if (zeroSince == 0L) zeroSince = now
                    if (!silent && now - zeroSince >= SILENCE_THRESHOLD_MS) {
                        silent = true
                        mainHandler.post { handleSilenceChanged(token, true) }
                    }
                }
                if (paused) continue
                val engine = recognizer ?: continue
                if (!engine.usesExternalPcm) continue
                val samples = filter.process(downsampler.process(buffer, count))
                if (samples.isNotEmpty()) engine.acceptPcm16k(samples)
            }
        }

        @SuppressLint("MissingPermission")
        private fun openRecord(): Pair<AudioRecord, Int>? {
            if (ContextCompat.checkSelfPermission(this@LiveCaptionService, android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                return null
            }
            val config = try {
                AudioPlaybackCaptureConfiguration.Builder(activeProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
            } catch (t: Throwable) {
                Log.e(TAG, "Playback capture configuration failed", t)
                return null
            }
            return PLAYBACK_SAMPLE_RATES.firstNotNullOfOrNull { rate ->
                if (!active) return null
                buildRecord(rate) { builder -> builder.setAudioPlaybackCaptureConfig(config) }
                    ?.let { it to rate }
            }
        }

        @SuppressLint("MissingPermission")
        private inline fun buildRecord(
            sampleRate: Int,
            configure: (AudioRecord.Builder) -> AudioRecord.Builder
        ): AudioRecord? {
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) return null
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val bufferBytes = maxOf(minBuffer * 2, sampleRate * 2 / 5)
            val created = try {
                configure(AudioRecord.Builder())
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                    .build()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord at $sampleRate Hz failed", t)
                return null
            }
            if (created.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { created.release() }
                return null
            }
            return created
        }
    }

    companion object {
        private const val TAG = "LiveCaptionService"
        private const val CHANNEL_ID = "gaten_live_captions"
        private const val NOTIFICATION_ID = 0x6A70

        private const val ACTION_START_PROJECTION = "com.gaten.app.captions.action.START_PROJECTION"
        private const val ACTION_PAUSE = "com.gaten.app.captions.action.PAUSE"
        private const val ACTION_RESUME = "com.gaten.app.captions.action.RESUME"
        private const val ACTION_STOP = "com.gaten.app.captions.action.STOP"
        private const val EXTRA_RESULT_CODE = "com.gaten.app.captions.extra.RESULT_CODE"
        private const val EXTRA_ERROR_MESSAGE = "com.gaten.app.captions.extra.ERROR_MESSAGE"
        private const val EXTRA_RESULT_DATA = "com.gaten.app.captions.extra.RESULT_DATA"

        private const val REQUEST_CONTENT = 1
        private const val REQUEST_PAUSE = 2
        private const val REQUEST_RESUME = 3
        private const val REQUEST_STOP = 5
        private const val PENDING_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        private const val TARGET_SAMPLE_RATE = 16000
        private const val HIGH_PASS_CUTOFF_HZ = 80f
        private const val READS_PER_SECOND = 20
        private const val SILENCE_THRESHOLD_MS = 3500L
        private const val CAPTURE_JOIN_TIMEOUT_MS = 500L
        private const val STOP_AWAIT_TIMEOUT_MS = 5_000L
        private val PLAYBACK_SAMPLE_RATES = intArrayOf(16000, 48000, 44100).toList()

        private val _running = MutableStateFlow(false)

        fun isRunning(): Boolean = _running.value

        suspend fun stopAndAwaitRelease(context: Context, timeoutMs: Long = STOP_AWAIT_TIMEOUT_MS): Boolean {
            if (!_running.value) return true
            stop(context)
            return withTimeoutOrNull(timeoutMs) {
                _running.first { !it }
                true
            } ?: !_running.value
        }

        fun startMediaProjection(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, LiveCaptionService::class.java)
                .setAction(ACTION_START_PROJECTION)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            if (!_running.value) {
                CaptionBus.update {
                    it.copy(
                        sessionState = CaptionSessionState.IDLE,
                        interimText = "",
                        silenceDetected = false,
                        errorMessage = null
                    )
                }
                return
            }
            send(context, ACTION_STOP)
        }

        /** Ends the session and leaves [message] where the Live captions screen shows it. */
        fun stopWithError(context: Context, message: String) {
            if (!_running.value) {
                publishError(message)
                return
            }
            val intent = Intent(context, LiveCaptionService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_ERROR_MESSAGE, message)
            runCatching { context.startService(intent) }
                .onFailure {
                    Log.w(TAG, "Could not deliver the stop request", it)
                    publishError(message)
                }
        }

        private fun publishError(message: String) {
            CaptionBus.update { it.failed(message) }
        }

        fun pause(context: Context) {
            if (_running.value) send(context, ACTION_PAUSE)
        }

        fun resume(context: Context) {
            if (_running.value) send(context, ACTION_RESUME)
        }

        private fun send(context: Context, action: String) {
            val intent = Intent(context, LiveCaptionService::class.java).setAction(action)
            runCatching { context.startService(intent) }
                .onFailure { Log.w(TAG, "Could not deliver $action", it) }
        }
    }
}
