package com.gaten.app.captions

internal enum class GeminiFailureKind {
    INVALID_KEY,
    QUOTA_EXCEEDED,
    NETWORK,
    SERVER_CLOSED,
}

internal object CaptionFailure {
    const val OVERLAY_MESSAGE = "Gaten could not show the caption box. Turn captions off and on again."
    const val PROJECTION_STOPPED_MESSAGE =
        "Screen audio capture stopped. Start captions again."
    const val BACKGROUND_START_MESSAGE =
        "Android would not let Gaten start captions from the background. Open Gaten and try again."
    const val GEMINI_INVALID_KEY =
        "Your Gemini API key was rejected. Check your key in Live captions settings."
    const val GEMINI_QUOTA_EXCEEDED =
        "Gemini quota or rate limit reached. Try again later or check your API plan."
    const val GEMINI_NETWORK_ERROR =
        "Could not reach Gemini. Check your internet connection and try again."
    const val GEMINI_SERVER_CLOSED =
        "Gemini closed the caption session. Start live captions to reconnect."

    fun startMessage(error: Throwable): String = when {
        isBackgroundStartDenied(error) -> BACKGROUND_START_MESSAGE
        error is SecurityException ->
            "Android blocked device audio capture. Start captions again and accept the screen sharing prompt."
        else -> "Live captions could not start (${error.javaClass.simpleName})."
    }

    fun geminiMessage(kind: GeminiFailureKind): String = when (kind) {
        GeminiFailureKind.INVALID_KEY -> GEMINI_INVALID_KEY
        GeminiFailureKind.QUOTA_EXCEEDED -> GEMINI_QUOTA_EXCEEDED
        GeminiFailureKind.NETWORK -> GEMINI_NETWORK_ERROR
        GeminiFailureKind.SERVER_CLOSED -> GEMINI_SERVER_CLOSED
    }

    fun geminiFailureKindForHttpCode(statusCode: Int): GeminiFailureKind = when (statusCode) {
        400, 401, 403 -> GeminiFailureKind.INVALID_KEY
        429 -> GeminiFailureKind.QUOTA_EXCEEDED
        else -> GeminiFailureKind.SERVER_CLOSED
    }

    fun geminiMessageForHttpCode(statusCode: Int): String =
        geminiMessage(geminiFailureKindForHttpCode(statusCode))

    fun geminiFailureKindForClose(code: Int, reason: String?): GeminiFailureKind {
        val text = reason?.lowercase().orEmpty()
        return when {
            text.contains("api key") ||
                text.contains("api_key") ||
                text.contains("invalid key") ||
                text.contains("unauthenticated") ||
                text.contains("permission") ||
                text.contains("unauthorized") ||
                text.contains("401") ||
                text.contains("403") -> GeminiFailureKind.INVALID_KEY
            text.contains("quota") ||
                text.contains("rate limit") ||
                text.contains("resource_exhausted") ||
                text.contains("resource exhausted") ||
                text.contains("429") -> GeminiFailureKind.QUOTA_EXCEEDED
            else -> GeminiFailureKind.SERVER_CLOSED
        }
    }

    fun geminiMessageForClose(code: Int, reason: String?): String =
        geminiMessage(geminiFailureKindForClose(code, reason))

    fun geminiMessageForFailure(error: Throwable?, responseCode: Int? = null): String {
        if (responseCode != null) return geminiMessageForHttpCode(responseCode)
        val isNetwork = error != null && generateSequence(error) { it.cause }.any {
            it is java.io.IOException
        }
        return geminiMessage(if (isNetwork) GeminiFailureKind.NETWORK else GeminiFailureKind.SERVER_CLOSED)
    }

    private fun isBackgroundStartDenied(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any {
            it.javaClass.simpleName == "ForegroundServiceStartNotAllowedException"
        }
}
