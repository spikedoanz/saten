package com.gaten.app.captions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AudioResamplerTest {

    @Test
    fun identityRateConvertsPcm16ToFloat() {
        val resampler = LinearDownsampler(16000, 16000)
        val pcm = shortArrayOf(0, 16384, -16384, Short.MIN_VALUE)
        val out = resampler.process(pcm, pcm.size)
        assertEquals(4, out.size)
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(0.5f, out[1], 1e-4f)
        assertEquals(-0.5f, out[2], 1e-4f)
        assertEquals(-1.0f, out[3], 1e-6f)
    }

    @Test
    fun downsamples48kTo16kAtThreeToOneRatio() {
        val resampler = LinearDownsampler(48000, 16000)
        val input = ShortArray(480) { i ->
            (sin(2.0 * PI * 440.0 * i / 48000.0) * 16000.0).toInt().toShort()
        }
        val output = resampler.process(input, input.size)
        assertEquals(160, output.size)
        val maxVal = output.maxOf { abs(it) }
        assertTrue(maxVal > 0.45f && maxVal < 0.55f)
    }

    @Test
    fun downsamples44100To16kWithExpectedSampleCount() {
        val resampler = LinearDownsampler(44100, 16000)
        val input = ShortArray(4410) { 8192 }
        val output = resampler.process(input, input.size)
        assertTrue(output.size in 1600..1601)
        for (sample in output) {
            assertEquals(0.25f, sample, 1e-4f)
        }
    }

    @Test
    fun chunkedProcessingMatchesSingleBufferForConstantSignal() {
        val resampler = LinearDownsampler(48000, 16000)
        val chunk = ShortArray(150) { 10000 }
        val first = resampler.process(chunk, chunk.size)
        val second = resampler.process(chunk, chunk.size)
        assertEquals(100, first.size + second.size)
        for (sample in first + second) {
            assertEquals(10000f / 32768f, sample, 1e-4f)
        }
    }

    @Test
    fun zeroCountProducesEmptyArray() {
        val resampler = LinearDownsampler(48000, 16000)
        val out = resampler.process(shortArrayOf(100, 200), 0)
        assertEquals(0, out.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonPositiveInputRateThrows() {
        LinearDownsampler(0, 16000)
    }

    @Test
    fun resetClearsDownsamplerPhase() {
        val resampler = LinearDownsampler(48000, 16000)
        resampler.process(ShortArray(100) { 12000 }, 100)
        resampler.reset()
        val afterReset = resampler.process(ShortArray(3) { -16384 }, 3)
        assertEquals(1, afterReset.size)
        assertEquals(-0.5f, afterReset[0], 1e-4f)
    }

    @Test
    fun highPassFilterAttenuatesDcAndPassesHighFrequency() {
        val dcFilter = HighPassFilter(cutoffHz = 80f, sampleRate = 16000)
        val dc = FloatArray(2000) { 0.8f }
        dcFilter.process(dc)
        assertTrue(abs(dc.last()) < 0.01f)

        val acFilter = HighPassFilter(cutoffHz = 80f, sampleRate = 16000)
        val nyquist = FloatArray(100) { i -> if (i % 2 == 0) 0.5f else -0.5f }
        acFilter.process(nyquist)
        assertTrue(abs(nyquist.last()) > 0.45f)
    }

    @Test
    fun highPassFilterResetRestoresInitialResponse() {
        val filter = HighPassFilter(cutoffHz = 80f, sampleRate = 16000)
        val first = filter.process(floatArrayOf(0.5f, 0.5f, 0.5f)).copyOf()
        filter.reset()
        val second = filter.process(floatArrayOf(0.5f, 0.5f, 0.5f))
        assertEquals(first[0], second[0], 1e-6f)
        assertEquals(first[1], second[1], 1e-6f)
        assertEquals(first[2], second[2], 1e-6f)
    }

    @Test
    fun pcm16ToFloatRespectsBounds() {
        val pcm = shortArrayOf(Short.MAX_VALUE, 0, Short.MIN_VALUE, 1000)
        val out = pcm16ToFloat(pcm, 3)
        assertEquals(3, out.size)
        assertEquals(Short.MAX_VALUE / 32768f, out[0], 1e-6f)
        assertEquals(0f, out[1], 1e-6f)
        assertEquals(-1f, out[2], 1e-6f)
        assertEquals(0, pcm16ToFloat(pcm, -5).size)
        assertEquals(4, pcm16ToFloat(pcm, 99).size)
    }

    @Test
    fun peakAmplitudeHandlesMinValueAndCount() {
        val pcm = shortArrayOf(120, -350, Short.MIN_VALUE)
        assertEquals(350, peakAmplitude(pcm, 2))
        assertEquals(32768, peakAmplitude(pcm, 3))
        assertEquals(0, peakAmplitude(pcm, 0))
    }
}
