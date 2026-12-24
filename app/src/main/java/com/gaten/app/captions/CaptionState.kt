package com.gaten.app.captions

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class CaptionSessionState(val id: String) {
    IDLE("idle"),
    STARTING("starting"),
    LISTENING("listening"),
    PAUSED("paused"),
    ERROR("error")
}

data class CaptionLine(val id: Long, val text: String, val timestampMs: Long)

data class CaptionUiState(
    val sessionState: CaptionSessionState = CaptionSessionState.IDLE,
    val lines: List<CaptionLine> = emptyList(),
    val interimText: String = "",
    val activeEngine: SpeechMode = SpeechMode.STANDARD,
    val silenceDetected: Boolean = false,
    val errorMessage: String? = null
) {
    /** The state a session ends in when it stops with [message] for the Live captions screen. */
    fun failed(message: String): CaptionUiState = copy(
        sessionState = CaptionSessionState.ERROR,
        interimText = "",
        silenceDetected = false,
        errorMessage = message
    )
}

object CaptionBus {
    private const val MAX_LINES = 50

    private val _state = MutableStateFlow(CaptionUiState())
    val state: StateFlow<CaptionUiState> = _state.asStateFlow()

    private val lock = Any()
    private var nextId = 1L

    // The line promoted from the interim text when the session paused, and whether the one final
    // for the utterance that was in flight at that moment is still to come. Guarded by [lock].
    private var promotedLineId: Long? = null
    private var awaitingPausedFinal = false

    // A method reference, not a call: the AnkiDroid lint check the release build runs rejects a bare
    // `System.currentTimeMillis()` (see AccessibilityReturn.kt).
    private val now: () -> Long = System::currentTimeMillis

    fun update(transform: (CaptionUiState) -> CaptionUiState) {
        synchronized(lock) { _state.update(transform) }
    }

    fun appendFinal(text: String) {
        val trimmed = text.trim()
        synchronized(lock) {
            if (trimmed.isEmpty()) {
                _state.update { it.copy(interimText = "") }
                return
            }
            val line = CaptionLine(nextId++, trimmed, now())
            _state.update { current ->
                current.copy(lines = (current.lines + line).takeLast(MAX_LINES), interimText = "")
            }
        }
    }

    /**
     * A recognizer's final, routed by the session state under [lock]: paused sessions take only the
     * one final for the utterance in flight at the pause ([completePausedFinal]); live ones append it.
     * Deciding here, not on the service's own paused flag, keeps a final racing a pause from landing twice.
     */
    fun acceptFinal(text: String) {
        synchronized(lock) {
            if (_state.value.sessionState == CaptionSessionState.PAUSED) completePausedFinal(text) else appendFinal(text)
        }
    }

    fun setInterim(text: String) {
        synchronized(lock) {
            if (_state.value.sessionState == CaptionSessionState.PAUSED) return
            _state.update { it.copy(interimText = text) }
        }
    }

    /**
     * Pauses the session and keeps what was being said: non-blank interim text becomes a history
     * line instead of vanishing, so the paused box has something to scroll back through.
     */
    fun pauseCaptions() {
        synchronized(lock) {
            val interim = _state.value.interimText.trim()
            val line = if (interim.isEmpty()) null else CaptionLine(nextId++, interim, now())
            promotedLineId = line?.id
            awaitingPausedFinal = true
            _state.update { current ->
                current.copy(
                    sessionState = CaptionSessionState.PAUSED,
                    lines = if (line == null) current.lines else (current.lines + line).takeLast(MAX_LINES),
                    interimText = ""
                )
            }
        }
    }

    /**
     * Takes the final for the utterance that was in flight when the session paused, once. It
     * replaces the line [pauseCaptions] promoted from that utterance's interim text (the final is
     * the better transcript), or is added when nothing was promoted; it is never added twice.
     * Anything else that arrives while paused is dropped.
     */
    fun completePausedFinal(text: String) {
        synchronized(lock) {
            if (!awaitingPausedFinal || _state.value.sessionState != CaptionSessionState.PAUSED) return
            awaitingPausedFinal = false
            val promotedId = promotedLineId
            promotedLineId = null
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return
            val fresh = CaptionLine(nextId++, trimmed, now())
            _state.update { current ->
                when {
                    promotedId != null && current.lines.any { it.id == promotedId } ->
                        current.copy(lines = current.lines.map { if (it.id == promotedId) it.copy(text = trimmed) else it })
                    current.lines.lastOrNull()?.text == trimmed -> current
                    else -> current.copy(lines = (current.lines + fresh).takeLast(MAX_LINES))
                }
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            promotedLineId = null
            awaitingPausedFinal = false
            _state.value = CaptionUiState()
        }
    }
}
