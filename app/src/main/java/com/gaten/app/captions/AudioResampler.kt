package com.gaten.app.captions

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

class HighPassFilter(cutoffHz: Float = 80f, sampleRate: Int = 16000) {
    private val alpha: Float
    private var previousInput = 0f
    private var previousOutput = 0f

    init {
        val rc = 1.0 / (2.0 * PI * cutoffHz)
        val dt = 1.0 / sampleRate
        alpha = (rc / (rc + dt)).toFloat()
    }

    fun process(samples: FloatArray): FloatArray {
        for (i in samples.indices) {
            val input = samples[i]
            val output = alpha * (previousOutput + input - previousInput)
            previousInput = input
            previousOutput = output
            samples[i] = output
        }
        return samples
    }

    fun reset() {
        previousInput = 0f
        previousOutput = 0f
    }
}

class LinearDownsampler(private val inputRate: Int, private val outputRate: Int = 16000) {
    private val step = inputRate.toDouble() / outputRate.toDouble()
    private var position = 0.0
    private var lastSample = 0f
    private var primed = false

    init {
        require(inputRate > 0 && outputRate > 0)
    }

    fun process(pcm: ShortArray, count: Int): FloatArray {
        val n = count.coerceIn(0, pcm.size)
        if (n == 0) return FloatArray(0)
        if (inputRate == outputRate) return pcm16ToFloat(pcm, n)
        if (!primed) {
            lastSample = pcm[0] / PCM_SCALE
            position = 0.0
            primed = true
        }
        val capacity = ceil((n - position) / step).toInt().coerceAtLeast(0) + 1
        val out = FloatArray(capacity)
        var written = 0
        while (position < n && written < capacity) {
            val index = floor(position).toInt()
            val fraction = (position - index).toFloat()
            val a = if (index == 0) lastSample else pcm[index - 1] / PCM_SCALE
            val b = pcm[index] / PCM_SCALE
            out[written++] = a + (b - a) * fraction
            position += step
        }
        position -= n
        lastSample = pcm[n - 1] / PCM_SCALE
        return if (written == capacity) out else out.copyOf(written)
    }

    fun reset() {
        position = 0.0
        lastSample = 0f
        primed = false
    }
}

private const val PCM_SCALE = 32768f

fun pcm16ToFloat(pcm: ShortArray, count: Int): FloatArray {
    val n = count.coerceIn(0, pcm.size)
    val out = FloatArray(n)
    for (i in 0 until n) {
        out[i] = pcm[i] / PCM_SCALE
    }
    return out
}

fun peakAmplitude(pcm: ShortArray, count: Int): Int {
    val n = count.coerceIn(0, pcm.size)
    var peak = 0
    for (i in 0 until n) {
        val value = abs(pcm[i].toInt())
        if (value > peak) peak = value
    }
    return peak
}
