package com.gaten.app.captions

interface CaptionRecognizer {
    val mode: SpeechMode
    val usesExternalPcm: Boolean

    fun start(onInterim: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit)

    fun acceptPcm16k(samples: FloatArray)

    fun pause()

    fun resume()

    fun stop()

    fun release()
}
