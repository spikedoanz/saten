package com.gaten.app.captions

internal object SpeechAutoSelect {
    /** True when [storedId] is set but names no current mode (the removed "enhanced"). */
    fun needsModeRewrite(storedId: String?): Boolean =
        storedId != null && SpeechMode.entries.none { it.id == storedId }

    fun modeAfterGeminiKeyRemoval(currentMode: SpeechMode): SpeechMode =
        if (currentMode == SpeechMode.GEMINI) SpeechMode.STANDARD else currentMode

    fun resolveEffectiveMode(preferredMode: SpeechMode, hasGeminiKey: Boolean): SpeechMode =
        if (preferredMode == SpeechMode.GEMINI && hasGeminiKey) SpeechMode.GEMINI else SpeechMode.STANDARD

    fun requiresCaptionStopForGeminiKeyRemoval(
        serviceRunning: Boolean,
        sessionState: CaptionSessionState,
        activeEngine: SpeechMode
    ): Boolean = serviceRunning &&
        (activeEngine == SpeechMode.GEMINI || sessionState == CaptionSessionState.STARTING)
}
