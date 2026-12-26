package com.saten.app.captions

/** Which Android recognizer the Standard engine is talking to. */
internal enum class RecognizerKind {
    /** `createOnDeviceSpeechRecognizer`: offline, needs the Japanese language pack installed. */
    ON_DEVICE,

    /** `createSpeechRecognizer`: the system default service. */
    DEFAULT,
}

/** What the engine should do after the recognizer reports an error. */
internal sealed interface SpeechErrorAction {
    /** Transient: restart listening, counting it as a failure only when [countFailure]. */
    data class Retry(val delayMs: Long, val countFailure: Boolean, val recreate: Boolean = false) : SpeechErrorAction

    /** Stop the session and show [message]. */
    data class Fatal(val message: String) : SpeechErrorAction
}

/** Pure error-code decisions for [SystemSpeechRecognizer]; no Android types so it runs on the JVM. */
internal object SpeechRecognizerPolicy {
    // Values of the matching SpeechRecognizer.ERROR_* constants (12 and 13 need API 31).
    const val ERROR_CLIENT = 5
    const val ERROR_SPEECH_TIMEOUT = 6
    const val ERROR_NO_MATCH = 7
    const val ERROR_RECOGNIZER_BUSY = 8
    const val ERROR_INSUFFICIENT_PERMISSIONS = 9
    const val ERROR_TOO_MANY_REQUESTS = 10
    const val ERROR_SERVER_DISCONNECTED = 11
    const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
    const val ERROR_LANGUAGE_UNAVAILABLE = 13

    const val NO_MATCH_BACKOFF_MS = 150L
    const val BUSY_BACKOFF_MS = 300L
    const val ERROR_BACKOFF_MS = 500L

    const val MSG_NOT_AVAILABLE = "Japanese speech recognition is not available on this device"

    /** The Live captions screen shows its "Download Japanese speech" action for exactly this message. */
    const val MSG_PACK_MISSING = "Japanese offline speech isn't downloaded"
    const val MSG_PERMISSION = "Microphone permission is required for speech recognition"

    /** Neither the on-device nor the default Android recognizer could be reached. Not a missing pack. */
    const val MSG_SERVICE_UNAVAILABLE =
        "Android's speech recognition service could not be started. " +
            "Turn on Google or Android System Intelligence speech services, or switch to Gemini."
    const val MSG_KEEPS_FAILING = "Speech recognition keeps failing"

    fun isLanguageError(code: Int): Boolean =
        code == ERROR_LANGUAGE_NOT_SUPPORTED || code == ERROR_LANGUAGE_UNAVAILABLE

    fun isPackMissingMessage(message: String?): Boolean = message == MSG_PACK_MISSING

    /** Codes a recognizer reports when its service could not be bound or went away, not for a bad utterance. */
    fun isServiceError(code: Int): Boolean =
        code == ERROR_TOO_MANY_REQUESTS || code == ERROR_SERVER_DISCONNECTED || code == ERROR_CLIENT

    /**
     * Whether to give up on the on-device recognizer for the session and use the default one:
     * its service failed to bind (or disconnected) before it produced anything, and the default
     * recognizer has not been tried yet. A missing language pack is not this; it keeps its own message.
     */
    fun shouldFallBackToDefault(
        code: Int,
        kind: RecognizerKind,
        producedResult: Boolean,
        alreadyFellBack: Boolean,
    ): Boolean = kind == RecognizerKind.ON_DEVICE && !producedResult && !alreadyFellBack &&
        (code == ERROR_TOO_MANY_REQUESTS || code == ERROR_SERVER_DISCONNECTED)

    /** What to tell the reader once retries ran out, given the last error code the recognizer reported. */
    fun exhaustedMessage(lastCode: Int?): String =
        if (lastCode != null && isServiceError(lastCode)) MSG_SERVICE_UNAVAILABLE else MSG_KEEPS_FAILING

    fun onError(code: Int, kind: RecognizerKind): SpeechErrorAction = when {
        code == ERROR_NO_MATCH || code == ERROR_SPEECH_TIMEOUT ->
            SpeechErrorAction.Retry(NO_MATCH_BACKOFF_MS, countFailure = false)
        code == ERROR_INSUFFICIENT_PERMISSIONS -> SpeechErrorAction.Fatal(MSG_PERMISSION)
        isLanguageError(code) -> SpeechErrorAction.Fatal(
            // On-device refusing ja-JP means the pack is missing and can be fetched. The default
            // service says "unavailable" (13) for a language it supports but has not downloaded,
            // which is the same fixable state; "not supported" (12) from it is a dead end.
            if (kind == RecognizerKind.ON_DEVICE || code == ERROR_LANGUAGE_UNAVAILABLE) {
                MSG_PACK_MISSING
            } else {
                MSG_NOT_AVAILABLE
            }
        )
        code == ERROR_RECOGNIZER_BUSY -> SpeechErrorAction.Retry(BUSY_BACKOFF_MS, countFailure = true, recreate = true)
        code == ERROR_CLIENT -> SpeechErrorAction.Retry(NO_MATCH_BACKOFF_MS, countFailure = true)
        else -> SpeechErrorAction.Retry(ERROR_BACKOFF_MS, countFailure = true)
    }
}

/**
 * Process-wide note that the on-device recognizer's service could not be bound, so the pack
 * download goes through the default recognizer instead of asking one that cannot answer.
 */
internal object OnDeviceRecognizerState {
    @Volatile var unusable: Boolean = false
}
