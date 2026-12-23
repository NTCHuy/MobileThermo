package com.mobilethermo.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin

class UltrasonicRecorderTest {

    private val rate = 48_000

    /** Records one second (stereo) of the given signals in uneven blocks and returns the WAV samples. */
    private fun record(recorder: UltrasonicRecorder, seconds: Double, left: (Double) -> Double, right: (Double) -> Double): ShortArray {
        val total = (seconds * rate).toInt()
        var n = 0
        while (n < total) {
            val frames = minOf(4_096, total - n)
            val block = ShortArray(frames * 2)
            for (i in 0 until frames) {
                val t = (n + i).toDouble() / rate
                block[i * 2] = Math.round(left(t) * 32_767.0).toInt().toShort()
                block[i * 2 + 1] = Math.round(right(t) * 32_767.0).toInt().toShort()
            }
            recorder.push(block, block.size, nowEpochMs = 1_000_000L)
            n += frames
        }
        val wav = ByteArrayOutputStream().also { recorder.writeWav(it) }.toByteArray()
        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("data size", wav.size - 44, buf.getInt(40))
        assertEquals("sample rate", rate, buf.getInt(24))
        return ShortArray((wav.size - 44) / 2) { buf.getShort(44 + it * 2) }
    }

    /** Amplitude and phase of [freqHz] in one channel. */
    private fun tone(pcm: ShortArray, channel: Int, freqHz: Double): Pair<Double, Double> {
        var re = 0.0
        var im = 0.0
        val frames = pcm.size / 2
        for (i in 0 until frames) {
            val x = pcm[i * 2 + channel] / 32_767.0
            re += x * cos(2.0 * PI * freqHz * i / rate)
            im -= x * sin(2.0 * PI * freqHz * i / rate)
        }
        return 2.0 * hypot(re, im) / frames to atan2(im, re)
    }

    @Test
    fun loudSpeechBandIsNeverStored() {
        // Everything a voice carries, at nearly full scale and starting abruptly
        val voice = { t: Double -> 0.9 * sin(2.0 * PI * 220.0 * t + 1.0) }
        val vowels = { t: Double -> 0.3 * (sin(2.0 * PI * 900.0 * t) + cos(2.0 * PI * 3_400.0 * t) + cos(2.0 * PI * 8_000.0 * t)) }
        val pcm = record(UltrasonicRecorder(rate, 2), 1.0, voice, vowels)
        val peak = pcm.maxOf { abs(it.toInt()) }
        assertTrue("speech left a residue of $peak out of 32767", peak <= 2)
        for (hz in listOf(1_000.0, 5_000.0, 10_000.0, 12_500.0)) {
            var gain = 0.0
            var quadrature = 0.0
            UltrasonicRecorder.bandPassTaps(rate).forEachIndexed { k, h ->
                gain += h * cos(2.0 * PI * hz * k / rate)
                quadrature += h * sin(2.0 * PI * hz * k / rate)
            }
            assertTrue("$hz Hz", 20.0 * log10(hypot(gain, quadrature)) < -85.0)
        }
    }

    @Test
    fun chirpBandKeepsLevelAndDelayBetweenMicrophones() {
        for (hz in listOf(14_000.0, 17_500.0, 21_000.0)) {
            val delaySec = 437e-6
            val pcm = record(
                UltrasonicRecorder(rate, 2), 1.0,
                { t -> 0.2 * sin(2.0 * PI * hz * t) + 0.5 * sin(2.0 * PI * 300.0 * t) },
                { t -> 0.05 * sin(2.0 * PI * hz * (t - delaySec)) }
            )
            val near = tone(pcm, 0, hz)
            val far = tone(pcm, 1, hz)
            assertEquals("near level at $hz", 0.2, near.first, 0.002)
            assertEquals("far level at $hz", 0.05, far.first, 0.0005)
            val expected = -2.0 * PI * hz * delaySec
            val error = Math.IEEEremainder(far.second - near.second - expected, 2.0 * PI)
            assertEquals("phase between microphones at $hz", 0.0, error, 0.002)
        }
    }

    @Test
    fun recordingStopsByItselfAndIgnoresLaterSound() {
        val recorder = UltrasonicRecorder(rate, 2, maxSeconds = 1)
        val pcm = record(recorder, 1.5, { t -> 0.1 * sin(2.0 * PI * 17_000.0 * t) }, { 0.0 })
        assertTrue(recorder.isFinished)
        assertEquals(1.0, recorder.seconds, 1e-9)
        assertEquals(rate * 2, pcm.size)
        assertTrue(recorder.startedAtEpochMs in 999_900L..1_000_000L)

        val stopped = UltrasonicRecorder(rate, 2)
        stopped.finish()
        assertEquals(0, record(stopped, 0.2, { 0.5 }, { 0.5 }).size)
    }
}
