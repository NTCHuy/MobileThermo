package com.mobilethermo.physics

import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

enum class CalibrationDepth(val label: String, val durationSec: Int) {
    MIN_1("1m", 60),
    MIN_5("5m", 300),
    MIN_10("10m", 600),
    MIN_30("30m", 1_800),
    HOUR_1("1h", 3_600)
}

data class CalibrationResult(
    val depth: CalibrationDepth,
    val driftRateCPerSec: Double,
    val residualSigmaC: Double,
    val sampleCount: Int,
    val acousticMode: Boolean
) {
    /**
     * Smoothly tapered drift increment (degC) over [dtSec] at [elapsedSinceCalSec] after calibration.
     * Exponentially decays the learned slope with time constant tau = max(depth.durationSec, 300 s)
     * so a short thermal-soak slope cannot extrapolate linearly forever into a fake warming ramp.
     */
    fun taperedDriftStepC(dtSec: Double, elapsedSinceCalSec: Double): Double {
        if (!dtSec.isFinite() || !elapsedSinceCalSec.isFinite() || dtSec <= 0.0) return 0.0
        val tauSec = max(depth.durationSec.toDouble(), 300.0)
        val t = elapsedSinceCalSec.coerceAtLeast(0.0)
        return driftRateCPerSec * exp(-t / tauSec) * dtSec
    }

    /**
     * Smoothly tapered cumulative drift offset (degC) at [elapsedSinceCalSec] after calibration:
     * integral_0^t driftRate * exp(-u / tau) du = driftRate * tau * (1 - exp(-t / tau)).
     */
    fun taperedCumulativeOffsetC(elapsedSinceCalSec: Double): Double {
        if (!elapsedSinceCalSec.isFinite()) return 0.0
        val tauSec = max(depth.durationSec.toDouble(), 300.0)
        val t = elapsedSinceCalSec.coerceAtLeast(0.0)
        return driftRateCPerSec * tauSec * (1.0 - exp(-t / tauSec))
    }
}

/**
 * Pure-Kotlin stationary linear-drift calibrator using shifted-origin Ordinary Least Squares (OLS).
 *
 * Collects stationary temperature samples over a user-selected calibration soak window
 * (1m, 5m, 10m, 30m, 1h), estimates the steady linear drift slope (degC/s) and residual
 * noise floor (degC), and provides real-time drift compensation without synthetic data.
 */
class DriftCalibrator(
    private val minSamplesForSlope: Int = 10,
    private val maxAbsDriftCPerSec: Double = 0.02
) {
    var isRunning: Boolean = false
        private set
    var activeDepth: CalibrationDepth? = null
        private set
    var activeAcousticMode: Boolean = false
        private set
    var completedResult: CalibrationResult? = null
        private set

    private var startElapsedMs: Long = 0L
    private var lastElapsedMs: Long = 0L

    // Shifted-origin running sums for OLS y(t) = a + m*t
    private var n: Int = 0
    private var sumT: Double = 0.0
    private var sumY: Double = 0.0
    private var sumTT: Double = 0.0
    private var sumTY: Double = 0.0
    private var sumYY: Double = 0.0

    fun start(depth: CalibrationDepth, nowElapsedMs: Long, acousticMode: Boolean) {
        isRunning = true
        activeDepth = depth
        activeAcousticMode = acousticMode
        startElapsedMs = nowElapsedMs
        lastElapsedMs = nowElapsedMs
        resetAccumulators()
    }

    fun cancel() {
        isRunning = false
        activeDepth = null
        resetAccumulators()
    }

    fun clearApplied() {
        isRunning = false
        activeDepth = null
        completedResult = null
        resetAccumulators()
    }

    /**
     * Record a stationary sample during an active calibration window.
     * Returns the completed [CalibrationResult] on the tick the window finishes, or null while in progress.
     */
    fun recordTick(
        nowElapsedMs: Long,
        sampleValueC: Double,
        isStationary: Boolean
    ): CalibrationResult? {
        val depth = activeDepth ?: return null
        if (!isRunning) return null

        lastElapsedMs = max(nowElapsedMs, startElapsedMs)
        val elapsedSec = (lastElapsedMs - startElapsedMs) / 1000.0

        if (isStationary && sampleValueC.isFinite()) {
            n++
            sumT += elapsedSec
            sumY += sampleValueC
            sumTT += elapsedSec * elapsedSec
            sumTY += elapsedSec * sampleValueC
            sumYY += sampleValueC * sampleValueC
        }

        if (elapsedSec >= depth.durationSec.toDouble()) {
            return finish()
        }
        return null
    }

    fun remainingSec(nowElapsedMs: Long): Int {
        val depth = activeDepth ?: return 0
        if (!isRunning) return 0
        val elapsedSec = ((max(nowElapsedMs, startElapsedMs) - startElapsedMs) / 1000.0)
        return max(0, (depth.durationSec - elapsedSec).toInt())
    }

    fun progressFraction(nowElapsedMs: Long): Float {
        val depth = activeDepth ?: return 0f
        if (!isRunning || depth.durationSec <= 0) return 0f
        val elapsedSec = (max(nowElapsedMs, startElapsedMs) - startElapsedMs) / 1000.0
        return (elapsedSec / depth.durationSec.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    fun finish(): CalibrationResult? {
        val depth = activeDepth ?: return null
        val fit = computeOlsFit()
        val count = n
        isRunning = false
        activeDepth = null
        resetAccumulators()
        if (fit == null) {
            return null
        }
        val (slope, sigma) = fit
        val result = CalibrationResult(
            depth = depth,
            driftRateCPerSec = slope,
            residualSigmaC = sigma,
            sampleCount = count,
            acousticMode = activeAcousticMode
        )
        completedResult = result
        return result
    }

    private fun computeOlsFit(): Pair<Double, Double>? {
        if (n < minSamplesForSlope) return null
        val nd = n.toDouble()
        val meanT = sumT / nd
        val meanY = sumY / nd
        val sTT = sumTT - nd * meanT * meanT
        val sTY = sumTY - nd * meanT * meanY
        val sYY = sumYY - nd * meanY * meanY

        if (sTT <= 1.0) return null

        val rawSlope = sTY / sTT
        val clampedSlope = if (rawSlope.isFinite()) {
            rawSlope.coerceIn(-maxAbsDriftCPerSec, maxAbsDriftCPerSec)
        } else {
            0.0
        }
        // Residual sum of squares SSE = sYY - 2*m*sTY + m^2*sTT
        val sse = (sYY - 2.0 * clampedSlope * sTY + clampedSlope * clampedSlope * sTT)
            .coerceAtLeast(0.0)
        val dof = (n - 2).coerceAtLeast(1)
        val sigma = sqrt(sse / dof.toDouble())
        val finalSlope = if (abs(clampedSlope) < 1e-7) 0.0 else clampedSlope
        return finalSlope to sigma
    }

    private fun resetAccumulators() {
        n = 0
        sumT = 0.0
        sumY = 0.0
        sumTT = 0.0
        sumTY = 0.0
        sumYY = 0.0
    }

    companion object {
        fun formatRemaining(remainingSec: Int): String {
            val safe = remainingSec.coerceAtLeast(0)
            val mins = safe / 60
            val secs = safe % 60
            return String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }
}
