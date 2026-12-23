package com.mobilethermo.physics

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tracks the change in inter-microphone air delay of an exactly periodic chirp, without time sync,
 * equalization or phase unwrapping.
 *
 * Both microphones are sampled by one ADC clock and the TX repeats every [periodSamples], so the
 * far x conj(near) cross-spectrum does not depend on playback latency. A temperature change only
 * multiplies it by exp(-j*2*pi*f*dTau), which is fitted against a stored reference with every
 * in-band bin weighted by its own measured noise.
 *
 * - Noise: over a window of two periods the chirp occupies only even FFT bins, so odd bins measure
 *   in-band noise in the same frame. Claps, fan noise and buffer slips raise it and de-weight the frame.
 * - Echoes: the reference is gated around the direct-path lag, and strong bins are whitened, so
 *   arrivals further than about one resolution cell (c / bandwidth) are suppressed.
 * - Recovery: dTau is always measured from the reference, never accumulated, so a change that
 *   happened while a frame was rejected is still visible once good frames return.
 */
class CrossSpectrumDelayTracker(
    private val sampleRateHz: Int,
    private val periodSamples: Int,
    fMinHz: Double,
    fMaxHz: Double
) {
    data class Estimate(
        /** Smoothed change of the far-minus-near delay since the reference (seconds, <0 when warmer). */
        val deltaTauSec: Double,
        /** 1-sigma random error of [deltaTauSec] (seconds). */
        val sigmaTauSec: Double,
        /** Post-integration SNR of this frame. */
        val snrDb: Double,
        val rightIsFar: Boolean,
        val isTracking: Boolean,
        /** Echo pattern no longer matches the reference (moving person, hand, phone relocated). */
        val sceneDisturbed: Boolean,
        /** Incremented when a persistent scene change forced a new reference. */
        val referenceGen: Int
    )

    companion object {
        private const val TWO_PI = 2.0 * PI
        private const val REFERENCE_FRAMES = 6
        private const val REFERENCE_RESTART_FRAMES = 40
        private const val MIN_REFERENCE_SNR = 16.0
        private const val REFERENCE_MAX_FRAMES = 150
        private const val CLUTTER_REL_POWER = 0.03
        private const val NOISE_SMOOTH_BINS = 12
        private const val MIN_TRACK_SNR_DB = 12.0
        private const val DISTURBED_REL_POWER = 0.06
        private const val REREFERENCE_FRAMES = 60
        private const val MAX_ABS_DTAU_CYCLES = 0.48
        private const val DELAY_PER_KELVIN = 0.00172 // -(dTau/dT)/tau of air near room temperature
        private const val WALK_K_PER_SQRT_S = 0.12
        private const val FAST_WALK_GAIN = 40.0
        private const val GATE_HALF_WIDTH_CELLS = 1.6
        private const val SCENE_CHANGE_SIGMA_K = 0.7 // typical echo bias shift when the surroundings change
        private const val COARSE_STEPS = 24
        private const val TRANSIENT_NOISE_JUMP = 1.6
        private const val TRANSIENT_WEIGHT = 4.0
    }

    private val fftLen = periodSamples * 2
    private val binHz = sampleRateHz.toDouble() / periodSamples
    private val firstBin = (fMinHz / binHz).toInt().coerceIn(2, periodSamples / 2 - 4)
    private val lastBin = (fMaxHz / binHz).toInt().coerceIn(firstBin + 8, periodSamples / 2 - 2)
    private val bins = lastBin - firstBin + 1
    private val bandwidthHz = bins * binHz
    private val frameSec = periodSamples.toDouble() / sampleRateHz
    val centerFreqHz: Double = 0.5 * (fMinHz + fMaxHz)

    private val zRe = DoubleArray(fftLen)
    private val zIm = DoubleArray(fftLen)
    private val taper = DoubleArray(bins) { sin(PI * (it + 0.5) / bins) }
    private val omega = DoubleArray(bins) { TWO_PI * (firstBin + it) * binHz }

    // Current frame, right x conj(left)
    private val curRe = DoubleArray(bins)
    private val curIm = DoubleArray(bins)
    private val varC = DoubleArray(bins)
    private val powL = DoubleArray(bins)
    private val powR = DoubleArray(bins)
    private val noiseRawL = DoubleArray(bins)
    private val noiseRawR = DoubleArray(bins)
    private val noiseL = DoubleArray(bins)
    private val noiseR = DoubleArray(bins)

    // Reference: full (all echoes) and gated around the direct path
    private val refRe = DoubleArray(bins)
    private val refIm = DoubleArray(bins)
    private val gateRe = DoubleArray(bins)
    private val gateIm = DoubleArray(bins)
    private val weight = DoubleArray(bins)
    private val projRe = DoubleArray(bins)
    private val projIm = DoubleArray(bins)
    private var refFrames = 0
    private var referenceReady = false
    private var referenceGen = 0
    private var directLagSec = Double.NaN
    private var rightIsFar = true

    // Candidate reference collected while the scene is disturbed
    private val candRe = DoubleArray(bins)
    private val candIm = DoubleArray(bins)
    private var candFrames = 0

    private val lagRe = DoubleArray(Radix2Fft.nextPow2(bins * 4))
    private val lagIm = DoubleArray(lagRe.size)

    private var tau = 0.0
    private var tauVar = 0.0
    private var innovationEma = 0.0
    private var disturbanceEma = 0.0
    private var tauOffset = 0.0
    private var sceneVar = 0.0
    private var noiseRatioEma = Double.NaN
    private var hasState = false

    fun reset() {
        refRe.fill(0.0); refIm.fill(0.0)
        refFrames = 0
        referenceReady = false
        candFrames = 0
        directLagSec = Double.NaN
        tau = 0.0; tauVar = 0.0; tauOffset = 0.0; sceneVar = 0.0
        innovationEma = 0.0; disturbanceEma = 0.0
        hasState = false
        noiseRatioEma = Double.NaN
    }

    /** The caller re-zeroed: uncertainty carried over from earlier scene changes no longer applies. */
    fun onZeroed() {
        sceneVar = 0.0
    }

    /**
     * Process the newest two chirp periods. [left]/[right] hold at least 2 * periodSamples samples;
     * alignment to the chirp start is not required.
     */
    fun push(left: DoubleArray, right: DoubleArray, nominalPathM: Double, speedMps: Double): Estimate {
        loadCrossSpectrum(left, right)

        if (!referenceReady) {
            // Noise-only audio (muted speaker, chirp not started yet) never yields a usable reference
            if (refFrames >= REFERENCE_RESTART_FRAMES) refFrames = 0
            accumulate(refRe, refIm, refFrames, 0.0)
            refFrames++
            referenceReady = refFrames >= REFERENCE_FRAMES &&
                buildGate(nominalPathM, speedMps) &&
                gatedReferenceSnr() >= MIN_REFERENCE_SNR
            if (!referenceReady) {
                directLagSec = Double.NaN
                return estimate(-100.0, tracking = false, disturbed = false)
            }
        }

        // Weights: measured noise plus clutter proportional to the reference, so strong bins are whitened
        for (i in 0 until bins) {
            val g2 = gateRe[i] * gateRe[i] + gateIm[i] * gateIm[i]
            weight[i] = taper[i] / (varC[i] + CLUTTER_REL_POWER * g2 + 1e-300)
        }
        // The echoes outside the gate shift the fit slightly even at zero change. Solving the reference
        // against itself with the same weights measures that shift; without it, refining the reference drifts.
        val selfBias = solveDelay(refRe, refIm)
        val local = solveDelay(curRe, curIm) - selfBias
        val snrDb = lastSnrDb
        if (!(snrDb >= MIN_TRACK_SNR_DB)) {
            tauVar += processNoise(nominalPathM, speedMps, 1.0)
            return estimate(snrDb, tracking = false, disturbed = false)
        }

        // Unexplained energy against the full reference = moving echoes / relocated phone
        val excess = excessResidual(local)
        disturbanceEma += 0.25 * (excess - disturbanceEma)
        val disturbed = disturbanceEma > DISTURBED_REL_POWER

        updateFilter(local + tauOffset, lastSigmaTau, excess, transientPhaseVar(), nominalPathM, speedMps)

        if (!disturbed) {
            candFrames = 0
            if (refFrames < REFERENCE_MAX_FRAMES) {
                accumulate(refRe, refIm, refFrames, local)
                refFrames++
                if (refFrames % 8 == 0) buildGate(nominalPathM, speedMps)
            }
        } else {
            trackSceneChange(nominalPathM, speedMps)
        }
        return estimate(snrDb, tracking = true, disturbed = disturbed)
    }

    private fun estimate(snrDb: Double, tracking: Boolean, disturbed: Boolean) = Estimate(
        deltaTauSec = if (rightIsFar) tau else -tau,
        sigmaTauSec = sqrt(tauVar + sceneVar),
        snrDb = snrDb,
        rightIsFar = rightIsFar,
        isTracking = tracking,
        sceneDisturbed = disturbed,
        referenceGen = referenceGen
    )

    private fun loadCrossSpectrum(left: DoubleArray, right: DoubleArray) {
        System.arraycopy(left, 0, zRe, 0, fftLen)
        System.arraycopy(right, 0, zIm, 0, fftLen)
        Radix2Fft.transform(zRe, zIm, inverse = false)
        for (i in 0 until bins) {
            val m = 2 * (firstBin + i)
            // Unpack the two real channels from one complex FFT
            val a = zRe[m]; val b = zIm[m]
            val c = zRe[fftLen - m]; val d = zIm[fftLen - m]
            val lr = 0.5 * (a + c); val li = 0.5 * (b - d)
            val rr = 0.5 * (b + d); val ri = 0.5 * (c - a)
            curRe[i] = rr * lr + ri * li
            curIm[i] = ri * lr - rr * li
            powL[i] = lr * lr + li * li
            powR[i] = rr * rr + ri * ri
            val o = m + 1
            val oa = zRe[o]; val ob = zIm[o]
            val oc = zRe[fftLen - o]; val od = zIm[fftLen - o]
            val olr = 0.5 * (oa + oc); val oli = 0.5 * (ob - od)
            val orr = 0.5 * (ob + od); val ori = 0.5 * (oc - oa)
            noiseRawL[i] = olr * olr + oli * oli
            noiseRawR[i] = orr * orr + ori * ori
        }
        smooth(noiseRawL, noiseL)
        smooth(noiseRawR, noiseR)
        for (i in 0 until bins) {
            // Var|C| = Nl*|Sr|^2 + Nr*|Sl|^2 + Nl*Nr with |S|^2 debiased from the measured power
            val sl = max(powL[i] - noiseL[i], 0.0)
            val sr = max(powR[i] - noiseR[i], 0.0)
            varC[i] = noiseL[i] * sr + noiseR[i] * sl + noiseL[i] * noiseR[i]
        }
    }

    private fun smooth(src: DoubleArray, dst: DoubleArray) {
        var sum = 0.0
        var lo = 0
        var hi = -1
        for (i in 0 until bins) {
            val wantLo = max(0, i - NOISE_SMOOTH_BINS)
            val wantHi = min(bins - 1, i + NOISE_SMOOTH_BINS)
            while (hi < wantHi) { hi++; sum += src[hi] }
            while (lo < wantLo) { sum -= src[lo]; lo++ }
            dst[i] = max(sum / (hi - lo + 1), 1e-300)
        }
    }

    /** Running mean of the cross-spectrum after removing the delay change [dTau] already explained. */
    private fun accumulate(re: DoubleArray, im: DoubleArray, frames: Int, dTau: Double) {
        val k = 1.0 / (frames + 1)
        for (i in 0 until bins) {
            val c = cos(omega[i] * dTau)
            val s = sin(omega[i] * dTau)
            val x = curRe[i] * c - curIm[i] * s
            val y = curIm[i] * c + curRe[i] * s
            if (frames == 0) { re[i] = x; im[i] = y } else { re[i] += k * (x - re[i]); im[i] += k * (y - im[i]) }
        }
    }

    /** Locate the direct arrival in the lag domain and keep only the reference energy around it. */
    private fun buildGate(nominalPathM: Double, speedMps: Double): Boolean {
        val n = lagRe.size
        lagRe.fill(0.0); lagIm.fill(0.0)
        var meanPow = 0.0
        for (i in 0 until bins) meanPow += refRe[i] * refRe[i] + refIm[i] * refIm[i]
        meanPow /= bins
        if (!(meanPow > 0.0)) return false
        for (i in 0 until bins) {
            lagRe[i] = refRe[i]
            lagIm[i] = refIm[i]
        }
        Radix2Fft.transform(lagRe, lagIm, inverse = true)
        val lagStep = 1.0 / (n * binHz)
        if (directLagSec.isNaN()) {
            // Search on a tapered, partly whitened copy so chassis leakage at zero lag has low skirts
            val sRe = DoubleArray(n)
            val sIm = DoubleArray(n)
            for (i in 0 until bins) {
                val p = refRe[i] * refRe[i] + refIm[i] * refIm[i]
                val g = taper[i] * taper[i] / sqrt(p + 0.05 * meanPow)
                sRe[i] = refRe[i] * g
                sIm[i] = refIm[i] * g
            }
            Radix2Fft.transform(sRe, sIm, inverse = true)
            val expected = nominalPathM / speedMps
            val lo = max(1, (0.55 * expected / lagStep).toInt())
            val hi = min(n / 2 - 2, (1.45 * expected / lagStep).toInt())
            if (hi <= lo + 1) return false
            var best = -1.0
            var bestLag = 0
            for (sign in intArrayOf(1, -1)) {
                for (j in lo..hi) {
                    val idx = if (sign > 0) j else n - j
                    val p = sRe[idx] * sRe[idx] + sIm[idx] * sIm[idx]
                    if (p > best) { best = p; bestLag = sign * j }
                }
            }
            directLagSec = bestLag * lagStep
            rightIsFar = bestLag > 0
        }
        val half = GATE_HALF_WIDTH_CELLS / bandwidthHz
        for (j in 0 until n) {
            var lag = (if (j < n / 2) j else j - n) * lagStep
            lag -= directLagSec
            val g = if (abs(lag) >= half) 0.0 else 0.5 * (1.0 + cos(PI * lag / half))
            lagRe[j] *= g
            lagIm[j] *= g
        }
        Radix2Fft.transform(lagRe, lagIm, inverse = false)
        for (i in 0 until bins) {
            gateRe[i] = lagRe[i]
            gateIm[i] = lagIm[i]
        }
        return true
    }

    /** Gated reference power over the noise power expected inside the same lag gate. */
    private fun gatedReferenceSnr(): Double {
        var signal = 0.0
        var noise = 0.0
        for (i in 0 until bins) {
            signal += (gateRe[i] * gateRe[i] + gateIm[i] * gateIm[i]) / varC[i]
            noise += 1.0
        }
        // Mean power of a raised-cosine gate is 3/8 of its full width; frames overlap by one period
        val gateFraction = 0.375 * (2.0 * GATE_HALF_WIDTH_CELLS / bandwidthHz) * binHz
        val independentFrames = max(1.0, refFrames * 0.5)
        return signal * independentFrames / max(noise * gateFraction, 1e-300)
    }

    private var lastSnrDb = -100.0
    private var lastSigmaTau = Double.POSITIVE_INFINITY

    /** Maximum-likelihood delay change of a cross-spectrum against the gated reference. */
    private fun solveDelay(re: DoubleArray, im: DoubleArray): Double {
        for (i in 0 until bins) {
            projRe[i] = weight[i] * (re[i] * gateRe[i] + im[i] * gateIm[i])
            projIm[i] = weight[i] * (im[i] * gateRe[i] - re[i] * gateIm[i])
        }
        // Coarse search over less than one carrier cycle: unique, so no unwrapping is ever needed
        val span = MAX_ABS_DTAU_CYCLES / centerFreqHz
        var best = Double.NEGATIVE_INFINITY
        var x = 0.0
        for (j in 0..COARSE_STEPS) {
            val t = -span + 2.0 * span * j / COARSE_STEPS
            var v = 0.0
            var i = 0
            while (i < bins) { // every 4th bin is enough here
                v += projRe[i] * cos(omega[i] * t) - projIm[i] * sin(omega[i] * t)
                i += 4
            }
            if (v > best) { best = v; x = t }
        }
        repeat(4) {
            var num = 0.0
            var den = 0.0
            for (i in 0 until bins) {
                val c = cos(omega[i] * x)
                val s = sin(omega[i] * x)
                num -= omega[i] * (projIm[i] * c + projRe[i] * s)
                den += omega[i] * omega[i] * (projRe[i] * c - projIm[i] * s)
            }
            if (den > 0.0) x = (x + num / den).coerceIn(-span, span)
        }
        var signal = 0.0
        var slope = 0.0
        var noise = 0.0
        var slopeNoise = 0.0
        for (i in 0 until bins) {
            val v = projRe[i] * cos(omega[i] * x) - projIm[i] * sin(omega[i] * x)
            signal += v
            slope += omega[i] * omega[i] * v
            val g2 = gateRe[i] * gateRe[i] + gateIm[i] * gateIm[i]
            val n = 0.5 * weight[i] * weight[i] * g2 * varC[i]
            noise += n
            slopeNoise += n * omega[i] * omega[i]
        }
        if (signal <= 0.0 || slope <= 0.0) {
            lastSnrDb = -100.0
            lastSigmaTau = Double.POSITIVE_INFINITY
        } else {
            lastSnrDb = 10.0 * log10(signal * signal / max(noise, 1e-300) + 1e-10)
            lastSigmaTau = sqrt(slopeNoise) / slope
        }
        return x
    }

    /** Fraction of energy not explained by the delayed full reference, after subtracting measured noise. */
    private fun excessResidual(dTau: Double): Double {
        var cross = 0.0
        var refPow = 0.0
        var curPow = 0.0
        var noisePow = 0.0
        for (i in 0 until bins) {
            val w = weight[i]
            val c = cos(omega[i] * dTau)
            val s = sin(omega[i] * dTau)
            val x = curRe[i] * c - curIm[i] * s
            val y = curIm[i] * c + curRe[i] * s
            cross += w * (x * refRe[i] + y * refIm[i])
            val r2 = refRe[i] * refRe[i] + refIm[i] * refIm[i]
            refPow += w * max(r2 - varC[i] / refFrames, 0.0)
            curPow += w * (x * x + y * y)
            noisePow += w * varC[i]
        }
        val signalPow = curPow - noisePow
        if (signalPow <= 0.0 || refPow <= 0.0) return 0.0
        val coherence = (cross * cross) / (refPow * signalPow)
        // Uncertainty of the subtraction itself when noise dominates
        val margin = 3.0 * noisePow / sqrt(bins.toDouble()) / signalPow
        return (1.0 - coherence - margin).coerceIn(0.0, 1.0)
    }

    private fun tauPerKelvin(nominalPathM: Double, speedMps: Double): Double =
        DELAY_PER_KELVIN * nominalPathM / speedMps

    private fun processNoise(nominalPathM: Double, speedMps: Double, gain: Double): Double {
        val q = WALK_K_PER_SQRT_S * tauPerKelvin(nominalPathM, speedMps)
        return q * q * frameSec * gain
    }

    /**
     * A bump, clap or path jump inside the window leaks chirp energy into the odd bins. Unlike noise that error
     * is the same in every bin, so averaging over the band does not reduce it. Returns its phase variance.
     */
    private fun transientPhaseVar(): Double {
        var noise = 0.0
        var signal = 0.0
        for (i in 0 until bins) {
            noise += taper[i] * (noiseL[i] / max(powL[i], 1e-300) + noiseR[i] / max(powR[i], 1e-300)).coerceAtMost(2.0)
            signal += taper[i]
        }
        val ratio = noise / signal
        if (noiseRatioEma.isNaN()) noiseRatioEma = ratio
        val excess = max(0.0, ratio - TRANSIENT_NOISE_JUMP * noiseRatioEma - 1e-4)
        noiseRatioEma += (if (excess > 0.0) 0.01 else 0.10) * (ratio - noiseRatioEma)
        return excess
    }

    private fun updateFilter(
        z: Double,
        sigma: Double,
        excess: Double,
        transientPhaseVar: Double,
        nominalPathM: Double,
        speedMps: Double
    ) {
        val floor = 0.02 * tauPerKelvin(nominalPathM, speedMps)
        // Consecutive frames share one period, so their noise is correlated (factor 2)
        val clutterPhase = 0.5 * excess / (TWO_PI * centerFreqHz)
        val transient = TRANSIENT_WEIGHT * transientPhaseVar / (TWO_PI * centerFreqHz).let { it * it }
        val r = 2.0 * sigma * sigma + floor * floor + clutterPhase * clutterPhase + transient
        if (!hasState) {
            tau = z; tauVar = r; hasState = true
            return
        }
        val innovation = z - tau
        // A run of same-sign innovations is a real change (breath, door): open the filter up
        innovationEma += 0.25 * (innovation / sqrt(tauVar + r) - innovationEma)
        val gain = if (abs(innovationEma) > 1.0) FAST_WALK_GAIN else 1.0
        val prior = tauVar + processNoise(nominalPathM, speedMps, gain)
        val k = prior / (prior + r)
        tau += k * innovation
        tauVar = (1.0 - k) * prior
    }

    /** After a persistent, self-consistent new echo pattern, adopt it while keeping dTau continuous. */
    private fun trackSceneChange(nominalPathM: Double, speedMps: Double) {
        accumulate(candRe, candIm, candFrames, 0.0)
        candFrames++
        if (candFrames < REREFERENCE_FRAMES) return
        System.arraycopy(candRe, 0, refRe, 0, bins)
        System.arraycopy(candIm, 0, refIm, 0, bins)
        refFrames = candFrames
        candFrames = 0
        directLagSec = Double.NaN
        buildGate(nominalPathM, speedMps)
        tauOffset = tau
        val sceneSigma = SCENE_CHANGE_SIGMA_K * tauPerKelvin(nominalPathM, speedMps)
        sceneVar += sceneSigma * sceneSigma
        disturbanceEma = 0.0
        referenceGen++
    }
}
