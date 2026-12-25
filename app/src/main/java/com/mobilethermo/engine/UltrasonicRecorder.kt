package com.mobilethermo.engine

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Keeps up to [maxSeconds] of the 14-21 kHz microphone signal in memory so that a recording can be studied offline.
 * Everything below 12.5 kHz is removed by 90 dB before a sample is stored, so speech is never kept.
 * All channels pass the same linear-phase filter, which leaves the delay between the microphones unchanged.
 */
class UltrasonicRecorder(
    val sampleRateHz: Int,
    val channels: Int,
    private val maxSeconds: Int = MAX_SECONDS
) {
    companion object {
        const val MAX_SECONDS = 60
        const val PASS_LOW_HZ = 14_000.0
        const val PASS_HIGH_HZ = 21_000.0
        private const val TRANSITION_HZ = 1_500.0
        private const val TAP_COUNT = 193
        private const val KAISER_BETA = 8.96 // 90 dB stop band

        internal fun bandPassTaps(sampleRateHz: Int): FloatArray {
            val lowCut = (PASS_LOW_HZ - TRANSITION_HZ / 2.0) / sampleRateHz
            val highCut = ((PASS_HIGH_HZ + TRANSITION_HZ / 2.0) / sampleRateHz).coerceAtMost(0.5)
            val mid = (TAP_COUNT - 1) / 2
            return FloatArray(TAP_COUNT) { n ->
                val k = n - mid
                val ideal = if (k == 0) {
                    2.0 * (highCut - lowCut)
                } else {
                    (sin(2.0 * PI * highCut * k) - sin(2.0 * PI * lowCut * k)) / (PI * k)
                }
                val r = k.toDouble() / mid
                (ideal * besselI0(KAISER_BETA * sqrt((1.0 - r * r).coerceAtLeast(0.0))) / besselI0(KAISER_BETA)).toFloat()
            }
        }

        private fun besselI0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            var k = 1
            while (abs(term) > 1e-12 * sum) {
                term *= (x / (2.0 * k)) * (x / (2.0 * k))
                sum += term
                k++
            }
            return sum
        }
    }

    private val taps = bandPassTaps(sampleRateHz)
    private val history = Array(channels) { FloatArray(TAP_COUNT) }
    private var historyPos = 0
    private var framesSeen = 0L
    private val blocks = ArrayList<ShortArray>()
    private var framesStored = 0

    /** Wall-clock time of the first stored sample, 0 until something is stored. */
    @Volatile var startedAtEpochMs = 0L
        private set

    @Volatile var isFinished = false
        private set

    val seconds: Double
        @Synchronized get() = framesStored.toDouble() / sampleRateHz

    @Synchronized
    fun push(interleavedPcm: ShortArray, sampleCount: Int, nowEpochMs: Long = System.currentTimeMillis()) {
        if (isFinished) return
        val frames = sampleCount.coerceAtMost(interleavedPcm.size) / channels
        val room = maxSeconds * sampleRateHz - framesStored
        val out = ShortArray(minOf(frames, room) * channels)
        var stored = 0
        for (f in 0 until frames) {
            for (c in 0 until channels) history[c][historyPos] = interleavedPcm[f * channels + c].toFloat()
            historyPos = (historyPos + 1) % TAP_COUNT
            framesSeen++
            // Until the filter is full its abrupt start would let low frequencies through
            if (framesSeen < TAP_COUNT) continue
            if (stored == room) break
            val mid = (TAP_COUNT - 1) / 2
            for (c in 0 until channels) {
                val h = history[c]
                var acc = 0f
                var iLo = historyPos
                var iHi = if (historyPos == 0) TAP_COUNT - 1 else historyPos - 1
                for (k in 0 until mid) {
                    acc += taps[k] * (h[iLo] + h[iHi])
                    if (++iLo == TAP_COUNT) iLo = 0
                    if (--iHi < 0) iHi = TAP_COUNT - 1
                }
                acc += taps[mid] * h[iLo]
                out[stored * channels + c] = Math.round(acc).coerceIn(-32768, 32767).toShort()
            }
            if (startedAtEpochMs == 0L) startedAtEpochMs = nowEpochMs - (frames - f) * 1000L / sampleRateHz
            stored++
        }
        if (stored > 0) {
            blocks.add(if (stored * channels == out.size) out else out.copyOf(stored * channels))
            framesStored += stored
        }
        if (framesStored >= maxSeconds * sampleRateHz) isFinished = true
    }

    @Synchronized
    fun finish() {
        isFinished = true
    }

    /** Writes a standard 16-bit PCM WAV file. */
    @Synchronized
    fun writeWav(out: OutputStream) {
        val dataBytes = framesStored * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort())
        header.putInt(sampleRateHz).putInt(sampleRateHz * channels * 2)
        header.putShort((channels * 2).toShort()).putShort(16)
        header.put("data".toByteArray()).putInt(dataBytes)
        out.write(header.array())
        for (block in blocks) {
            val bytes = ByteBuffer.allocate(block.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asShortBuffer().put(block)
            out.write(bytes.array())
        }
    }
}
