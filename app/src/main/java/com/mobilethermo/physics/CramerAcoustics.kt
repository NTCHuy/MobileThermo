package com.mobilethermo.physics

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Exact moist-air acoustic speed and phase-interferometry physics per:
 * - Owen Cramer (1993), "The variation of the specific heat ratio and the speed of sound
 *   in air with temperature, pressure, humidity, and CO2 concentration,"
 *   J. Acoust. Soc. Am. 93(5), 2510-2516. DOI: 10.1121/1.405827
 * - Richard S. Davis (1992), CIPM-81/91 saturation vapor pressure & enhancement factor.
 */
object CramerAcoustics {

    const val DEFAULT_REF_TEMP_C = 20.0
    const val DEFAULT_RH_FRACTION = 0.50
    const val DEFAULT_PRESSURE_PA = 101_325.0
    const val DEFAULT_CO2_MOLE_FRACTION = 0.00042

    // Cramer (1993) Table I polynomial coefficients a0..a15 (valid 0..30 C, 75..102 kPa)
    private const val A0 = 331.5024
    private const val A1 = 0.603055
    private const val A2 = -0.000528
    private const val A3 = 51.471935
    private const val A4 = 0.1495874
    private const val A5 = -0.000782
    private const val A6 = -1.82e-7
    private const val A7 = 3.73e-8
    private const val A8 = -2.93e-10
    private const val A9 = -85.20931
    private const val A10 = -0.228525
    private const val A11 = 5.91e-5
    private const val A12 = -2.835149
    private const val A13 = -2.15e-13
    private const val A14 = 29.179762
    private const val A15 = 0.000486

    /** Water vapor mole fraction x_w via Davis (1992) CIPM-81/91 equation. */
    fun waterVaporMoleFraction(
        tempC: Double,
        rhFraction: Double,
        pressurePa: Double = DEFAULT_PRESSURE_PA
    ): Double {
        val tC = (if (tempC.isFinite()) tempC else DEFAULT_REF_TEMP_C).coerceIn(-20.0, 60.0)
        val rh = (if (rhFraction.isFinite()) rhFraction else DEFAULT_RH_FRACTION).coerceIn(0.0, 1.0)
        val p = (if (pressurePa.isFinite()) pressurePa else DEFAULT_PRESSURE_PA).coerceIn(60_000.0, 110_000.0)
        val tK = tC + 273.15
        val pSv = exp(
            1.2378847e-5 * tK * tK -
                1.9121316e-2 * tK +
                33.93711047 -
                6.3431645e3 / tK
        )
        val fEnh = 1.00062 + 3.14e-8 * p + 5.6e-7 * tC * tC
        return (rh * fEnh * pSv / p).coerceIn(0.0, 0.25)
    }

    /** Speed of sound c (m/s) at explicit water-vapor mole fraction x_w (constant composition). */
    fun speedOfSoundAtFixedXwMps(
        tempC: Double,
        xw: Double,
        pressurePa: Double = DEFAULT_PRESSURE_PA,
        co2MoleFraction: Double = DEFAULT_CO2_MOLE_FRACTION
    ): Double {
        val t = (if (tempC.isFinite()) tempC else DEFAULT_REF_TEMP_C).coerceIn(-20.0, 60.0)
        val p = (if (pressurePa.isFinite()) pressurePa else DEFAULT_PRESSURE_PA).coerceIn(60_000.0, 110_000.0)
        val xc = (if (co2MoleFraction.isFinite()) co2MoleFraction else DEFAULT_CO2_MOLE_FRACTION).coerceIn(0.0, 0.01)
        val xwSafe = (if (xw.isFinite()) xw else 0.0).coerceIn(0.0, 0.25)
        return A0 +
            A1 * t +
            A2 * t * t +
            (A3 + A4 * t + A5 * t * t) * xwSafe +
            (A6 + A7 * t + A8 * t * t) * p +
            (A9 + A10 * t + A11 * t * t) * xc +
            A12 * xwSafe * xwSafe +
            A13 * p * p +
            A14 * xc * xc +
            A15 * xwSafe * p * xc
    }

    /** Speed of sound c (m/s) in moist air using Cramer (1993) 16-term equation. */
    fun speedOfSoundMps(
        tempC: Double,
        rhFraction: Double = DEFAULT_RH_FRACTION,
        pressurePa: Double = DEFAULT_PRESSURE_PA,
        co2MoleFraction: Double = DEFAULT_CO2_MOLE_FRACTION
    ): Double {
        val xw = waterVaporMoleFraction(tempC, rhFraction, pressurePa)
        return speedOfSoundAtFixedXwMps(tempC, xw, pressurePa, co2MoleFraction)
    }

    /**
     * Exact partial derivative (dc/dT) at fixed water-vapor mole fraction x_w (constant mixing ratio).
     * At 20 C, 50% RH, 101325 Pa, 420 ppm CO2: 0.585803 m/(s*K).
     */
    fun dcDtAtFixedXw(
        tempC: Double,
        xw: Double,
        pressurePa: Double = DEFAULT_PRESSURE_PA,
        co2MoleFraction: Double = DEFAULT_CO2_MOLE_FRACTION
    ): Double {
        val t = (if (tempC.isFinite()) tempC else DEFAULT_REF_TEMP_C).coerceIn(-20.0, 60.0)
        val p = (if (pressurePa.isFinite()) pressurePa else DEFAULT_PRESSURE_PA).coerceIn(60_000.0, 110_000.0)
        val xc = (if (co2MoleFraction.isFinite()) co2MoleFraction else DEFAULT_CO2_MOLE_FRACTION).coerceIn(0.0, 0.01)
        val xwSafe = (if (xw.isFinite()) xw else 0.0).coerceIn(0.0, 0.25)
        return A1 + 2.0 * A2 * t +
            (A4 + 2.0 * A5 * t) * xwSafe +
            (A7 + 2.0 * A8 * t) * p +
            (A10 + 2.0 * A11 * t) * xc
    }

    /**
     * Exact partial derivative (dc/dT) at fixed water-vapor mole fraction x_w (constant mixing ratio).
     * At 20 C, 50% RH, 101325 Pa, 420 ppm CO2: 0.585803 m/(s*K).
     */
    fun dcDtConstantComposition(
        tempC: Double,
        rhFraction: Double = DEFAULT_RH_FRACTION,
        pressurePa: Double = DEFAULT_PRESSURE_PA,
        co2MoleFraction: Double = DEFAULT_CO2_MOLE_FRACTION
    ): Double {
        val t = (if (tempC.isFinite()) tempC else DEFAULT_REF_TEMP_C).coerceIn(-20.0, 60.0)
        val p = (if (pressurePa.isFinite()) pressurePa else DEFAULT_PRESSURE_PA).coerceIn(60_000.0, 110_000.0)
        val xw = waterVaporMoleFraction(t, rhFraction, p)
        return dcDtAtFixedXw(t, xw, p, co2MoleFraction)
    }

    /**
     * Invert Cramer (1993) at fixed water-vapor mole fraction x_w via Newton-Raphson (exact to <1e-7 K).
     * Returns [Double.NaN] if [targetSpeedMps] lies outside the [-20, 60] degC domain or fails to converge.
     */
    fun tempFromSpeedOfSoundAtFixedXwC(
        targetSpeedMps: Double,
        xw: Double,
        initialGuessC: Double = DEFAULT_REF_TEMP_C,
        pressurePa: Double = DEFAULT_PRESSURE_PA,
        co2MoleFraction: Double = DEFAULT_CO2_MOLE_FRACTION
    ): Double {
        if (!targetSpeedMps.isFinite()) return Double.NaN
        val cMin = speedOfSoundAtFixedXwMps(-20.0, xw, pressurePa, co2MoleFraction)
        val cMax = speedOfSoundAtFixedXwMps(60.0, xw, pressurePa, co2MoleFraction)
        if (!cMin.isFinite() || !cMax.isFinite() || targetSpeedMps < cMin || targetSpeedMps > cMax) {
            return Double.NaN
        }
        var t = (if (initialGuessC.isFinite()) initialGuessC else DEFAULT_REF_TEMP_C).coerceIn(-20.0, 60.0)
        for (iter in 0 until 6) {
            val c = speedOfSoundAtFixedXwMps(t, xw, pressurePa, co2MoleFraction)
            val dcdt = dcDtAtFixedXw(t, xw, pressurePa, co2MoleFraction)
            if (!c.isFinite() || !dcdt.isFinite() || abs(dcdt) < 1e-9) return Double.NaN
            val step = (targetSpeedMps - c) / dcdt
            val next = t + step
            if (!next.isFinite()) return Double.NaN
            t = next.coerceIn(-20.0, 60.0)
            if (abs(step) < 1e-7) break
        }
        val residual = abs(speedOfSoundAtFixedXwMps(t, xw, pressurePa, co2MoleFraction) - targetSpeedMps)
        return if (t.isFinite() && t in -20.0..60.0 && residual <= 0.05) t else Double.NaN
    }

    /**
     * Invert Cramer (1993) speed of sound to absolute air temperature (degC) at given RH and pressure.
     * Returns [Double.NaN] if [targetSpeedMps] lies outside the [-20, 60] degC domain or fails to converge.
     */
    fun tempFromSpeedOfSoundC(
        targetSpeedMps: Double,
        rhFraction: Double = DEFAULT_RH_FRACTION,
        pressurePa: Double = DEFAULT_PRESSURE_PA,
        co2MoleFraction: Double = DEFAULT_CO2_MOLE_FRACTION
    ): Double {
        if (!targetSpeedMps.isFinite()) return Double.NaN
        val cMin = speedOfSoundMps(-20.0, rhFraction, pressurePa, co2MoleFraction)
        val cMax = speedOfSoundMps(60.0, rhFraction, pressurePa, co2MoleFraction)
        if (!cMin.isFinite() || !cMax.isFinite() || targetSpeedMps < cMin || targetSpeedMps > cMax) {
            return Double.NaN
        }
        var t = ((targetSpeedMps - A0) / A1).coerceIn(-20.0, 60.0)
        for (iter in 0 until 6) {
            val c = speedOfSoundMps(t, rhFraction, pressurePa, co2MoleFraction)
            val tPlus = (t + 0.05).coerceAtMost(60.0)
            val tMinus = (t - 0.05).coerceAtLeast(-20.0)
            val cPlus = speedOfSoundMps(tPlus, rhFraction, pressurePa, co2MoleFraction)
            val cMinus = speedOfSoundMps(tMinus, rhFraction, pressurePa, co2MoleFraction)
            val dcdt = (cPlus - cMinus) / (tPlus - tMinus).coerceAtLeast(1e-6)
            if (!c.isFinite() || !dcdt.isFinite() || abs(dcdt) < 1e-9) return Double.NaN
            val step = (targetSpeedMps - c) / dcdt
            val next = t + step
            if (!next.isFinite()) return Double.NaN
            t = next.coerceIn(-20.0, 60.0)
            if (abs(step) < 1e-6) break
        }
        val residual = abs(speedOfSoundMps(t, rhFraction, pressurePa, co2MoleFraction) - targetSpeedMps)
        return if (t.isFinite() && t in -20.0..60.0 && residual <= 0.05) t else Double.NaN
    }

    /**
     * Phase sensitivity S_phi = |dphi/dT| (rad/K) for path length L (m) and carrier frequency f0 (Hz).
     * For L = 0.14 m, f0 = 18.0 kHz, T0 = 20 C, 50% RH: S_phi = 0.07839 rad/K (4.49 deg/K).
     */
    fun phaseSensitivityRadPerK(
        pathLengthM: Double,
        freqHz: Double,
        refTempC: Double = DEFAULT_REF_TEMP_C,
        rhFraction: Double = DEFAULT_RH_FRACTION,
        pressurePa: Double = DEFAULT_PRESSURE_PA
    ): Double {
        if (!pathLengthM.isFinite() || !freqHz.isFinite() || pathLengthM <= 0.0 || freqHz <= 0.0) return 0.0
        val c0 = speedOfSoundMps(refTempC, rhFraction, pressurePa)
        val dcdt = dcDtConstantComposition(refTempC, rhFraction, pressurePa)
        return (2.0 * PI * freqHz * pathLengthM / (c0 * c0)) * dcdt
    }

    /** Unambiguous 2*pi phase-wrap temperature span (K). */
    fun unambiguousSpanK(
        pathLengthM: Double,
        freqHz: Double,
        refTempC: Double = DEFAULT_REF_TEMP_C,
        rhFraction: Double = DEFAULT_RH_FRACTION,
        pressurePa: Double = DEFAULT_PRESSURE_PA
    ): Double {
        val s = phaseSensitivityRadPerK(pathLengthM, freqHz, refTempC, rhFraction, pressurePa)
        return if (s > 1e-12) (2.0 * PI) / s else Double.POSITIVE_INFINITY
    }

    /**
     * Convert unwrapped phase shift deltaPhi (rad) to relative temperature change deltaT (K)
     * using exact nonlinear inversion of deltaPhi = 2*pi*f0*L*(1/c0 - 1/c(T0 + deltaT)) at
     * constant air composition (fixed x_w), falling back to linearized S_phi only if out of bounds.
     */
    fun deltaTFromPhaseShiftRad(
        deltaPhiRad: Double,
        pathLengthM: Double,
        freqHz: Double,
        refTempC: Double = DEFAULT_REF_TEMP_C,
        rhFraction: Double = DEFAULT_RH_FRACTION,
        pressurePa: Double = DEFAULT_PRESSURE_PA
    ): Double {
        if (!deltaPhiRad.isFinite() || !pathLengthM.isFinite() || !freqHz.isFinite() ||
            pathLengthM <= 1e-6 || freqHz <= 1.0
        ) {
            return 0.0
        }
        val safeRefT = (if (refTempC.isFinite()) refTempC else DEFAULT_REF_TEMP_C).coerceIn(-20.0, 60.0)
        val xw = waterVaporMoleFraction(safeRefT, rhFraction, pressurePa)
        val c0 = speedOfSoundAtFixedXwMps(safeRefT, xw, pressurePa)
        val denom = 2.0 * PI * freqHz * pathLengthM
        val invC1 = (1.0 / c0) - (deltaPhiRad / denom)
        if (invC1 > 1.0 / 420.0 && invC1 < 1.0 / 280.0) {
            val c1 = 1.0 / invC1
            val s = phaseSensitivityRadPerK(pathLengthM, freqHz, safeRefT, rhFraction, pressurePa)
            val guess = if (s > 1e-12) safeRefT + deltaPhiRad / s else safeRefT
            val t1 = tempFromSpeedOfSoundAtFixedXwC(c1, xw, guess, pressurePa)
            if (t1.isFinite() && t1 > -19.99 && t1 < 59.99) {
                return t1 - safeRefT
            }
        }
        val s = phaseSensitivityRadPerK(pathLengthM, freqHz, safeRefT, rhFraction, pressurePa)
        return if (s > 1e-12) deltaPhiRad / s else 0.0
    }

    /**
     * Expected phase shift (rad) for a temperature change deltaT (K) at constant air composition
     * (fixed water-vapor mole fraction x_w, matching sensible heating/cooling without moisture injection).
     */
    fun expectedPhaseShiftRad(
        deltaTC: Double,
        pathLengthM: Double,
        freqHz: Double,
        refTempC: Double = DEFAULT_REF_TEMP_C,
        rhFraction: Double = DEFAULT_RH_FRACTION,
        pressurePa: Double = DEFAULT_PRESSURE_PA
    ): Double {
        if (!deltaTC.isFinite() || !pathLengthM.isFinite() || !freqHz.isFinite()) return 0.0
        val safeRefT = (if (refTempC.isFinite()) refTempC else DEFAULT_REF_TEMP_C).coerceIn(-20.0, 60.0)
        val xw = waterVaporMoleFraction(safeRefT, rhFraction, pressurePa)
        val c0 = speedOfSoundAtFixedXwMps(safeRefT, xw, pressurePa)
        val c1 = speedOfSoundAtFixedXwMps(safeRefT + deltaTC, xw, pressurePa)
        return 2.0 * PI * freqHz * pathLengthM * (1.0 / c0 - 1.0 / c1)
    }

    /** Wrap angle strictly into (-pi, pi]. */
    fun wrapPhaseRad(angleRad: Double): Double {
        if (!angleRad.isFinite()) return 0.0
        var a = (angleRad + PI) % (2.0 * PI)
        if (a <= 0.0) a += 2.0 * PI
        return a - PI
    }
}

/**
 * Pure-Kotlin coherent I/Q lock-in demodulator for single-mic ultrasonic CW interferometry.
 * Used as the automatic mono fallback when dual-mic stereo capture is unavailable or duplicated.
 * Uses continuous wrapped Double phase accumulators (immune to long-run floating-point
 * precision loss over 10^8+ samples), a Hann window to suppress spectral leakage,
 * and lock-free AtomicInteger zero-baseline handoff.
 */
class LockInDemodulator(
    private val sampleRateHz: Int = 48_000,
    carrierHz: Double = 19_000.0,
    private val noiseOffsetHz: Double = 250.0,
    private val minSnrDb: Double = 14.0,
    private val maxPhaseStepRad: Double = 1.5
) {
    data class FrameResult(
        val phaseRad: Double,
        val unwrappedPhaseRad: Double,
        val deltaPhaseFromZeroRad: Double,
        val magnitude: Double,
        val snrDb: Double,
        val isLocked: Boolean,
        val glitchRejected: Boolean = false,
        val zeroGen: Int = 0
    )

    companion object {
        private const val TWO_PI = 2.0 * PI
        private const val PERSISTENT_GLITCH_REANCHOR_FRAMES = 5
    }

    var carrierFreqHz: Double = carrierHz
        private set

    // Wrapped Double phase accumulators in [0, 2*pi) for long-run precision stability
    private var carrierPhaseRad: Double = 0.0
    private var noiseLowPhaseRad: Double = 0.0
    private var noiseHighPhaseRad: Double = 0.0

    // Cached Hann window for standard block sizes
    private var cachedWindowSize: Int = 0
    private var hannWindow: DoubleArray = DoubleArray(0)

    // Pre-allocated PCM conversion work buffer (zero per-block GC churn on audio RX)
    private var pcmWorkBuf: DoubleArray = DoubleArray(0)

    private var hasLastPhase = false
    private var lastWrappedPhase = 0.0
    private var unwrappedPhase = 0.0
    private var zeroBaselinePhase = Double.NaN

    // Lock-free UI -> RX thread handoff with monotonic generation counter (eliminates zero-race step jumps)
    private val pendingZeroGen = AtomicInteger(0)
    private var appliedZeroGen: Int = 0
    private val externalGlitchFlag = AtomicBoolean(false)

    // Exponential moving average on I/Q and carrier magnitude to reject impulse/multipath glitches
    private var emaI = 0.0
    private var emaQ = 0.0
    private var emaMag = 0.0
    private var emaInit = false
    private val iqAlpha = 0.35
    private val magAlpha = 0.15
    private val maxRelativeMagJump = 0.35
    private var consecutiveTransientGlitches = 0

    fun setCarrierFreq(freqHz: Double) {
        carrierFreqHz = freqHz
        reset()
    }

    /**
     * Thread-safe: may be called from UI thread while RX thread processes blocks.
     * Returns the monotonic zero-generation ID that will appear in [FrameResult.zeroGen] once applied.
     */
    fun zeroBaseline(): Int = pendingZeroGen.incrementAndGet()

    /** Advance pending zero generation to at least [targetGen] (monotonic across mode switches). */
    fun zeroBaseline(targetGen: Int): Int =
        pendingZeroGen.updateAndGet { prev -> maxOf(prev + 1, targetGen) }

    /** Flag an external audio glitch (e.g., AudioTrack underrun) so the next block re-anchors without a step jump. */
    fun markExternalGlitch() {
        externalGlitchFlag.set(true)
    }

    fun reset() {
        carrierPhaseRad = 0.0
        noiseLowPhaseRad = 0.0
        noiseHighPhaseRad = 0.0
        hasLastPhase = false
        lastWrappedPhase = 0.0
        unwrappedPhase = 0.0
        zeroBaselinePhase = Double.NaN
        appliedZeroGen = pendingZeroGen.get()
        externalGlitchFlag.set(false)
        emaI = 0.0
        emaQ = 0.0
        emaMag = 0.0
        emaInit = false
        consecutiveTransientGlitches = 0
    }

    private fun getHannWindow(n: Int): DoubleArray {
        if (n != cachedWindowSize) {
            val w = DoubleArray(n)
            val denom = (n - 1).coerceAtLeast(1).toDouble()
            for (k in 0 until n) {
                w[k] = 0.5 * (1.0 - cos(TWO_PI * k / denom))
            }
            hannWindow = w
            cachedWindowSize = n
        }
        return hannWindow
    }

    private fun updateTracker(
        rawI: Double,
        rawQ: Double,
        rawMag: Double,
        snrDb: Double
    ): FrameResult {
        val locked = snrDb.isFinite() && snrDb >= minSnrDb && rawMag > 1e-6

        var glitchRejected = false
        val targetZeroGen = pendingZeroGen.get()
        if (locked) {
            val extGlitch = externalGlitchFlag.getAndSet(false)
            glitchRejected = extGlitch
            val magJump = !extGlitch && emaInit && emaMag > 1e-6 &&
                (abs(rawMag - emaMag) / emaMag) > maxRelativeMagJump

            if (extGlitch || !emaInit) {
                // First locked frame or permanent clock shift (AudioTrack underrun): re-anchor immediately
                consecutiveTransientGlitches = 0
                emaI = rawI
                emaQ = rawQ
                emaMag = if (!emaInit) rawMag else (emaMag + magAlpha * (rawMag - emaMag))
                emaInit = true
                val wrapped = atan2(emaQ, emaI)
                if (!hasLastPhase) {
                    lastWrappedPhase = wrapped
                    unwrappedPhase = wrapped
                    hasLastPhase = true
                } else {
                    lastWrappedPhase = wrapped
                }
            } else {
                val candI = emaI + iqAlpha * (rawI - emaI)
                val candQ = emaQ + iqAlpha * (rawQ - emaQ)
                val candWrapped = atan2(candQ, candI)
                val rawDiff = if (hasLastPhase) CramerAcoustics.wrapPhaseRad(candWrapped - lastWrappedPhase) else 0.0
                val phaseJump = hasLastPhase && abs(rawDiff) > maxPhaseStepRad

                if (magJump || phaseJump) {
                    glitchRejected = true
                    consecutiveTransientGlitches++
                    if (consecutiveTransientGlitches >= PERSISTENT_GLITCH_REANCHOR_FRAMES) {
                        // Sustained environment/volume change: adopt new baseline cleanly without stepping phase
                        consecutiveTransientGlitches = 0
                        emaI = rawI
                        emaQ = rawQ
                        emaMag = rawMag
                        lastWrappedPhase = atan2(emaQ, emaI)
                    }
                    // Transient multipath/amplitude glitch (< 5 frames): hold emaI/emaQ/emaMag and
                    // lastWrappedPhase unchanged so recovery to the clean carrier adds zero permanent bias.
                } else {
                    consecutiveTransientGlitches = 0
                    emaI = candI
                    emaQ = candQ
                    emaMag += magAlpha * (rawMag - emaMag)
                    if (!hasLastPhase) {
                        lastWrappedPhase = candWrapped
                        unwrappedPhase = candWrapped
                        hasLastPhase = true
                    } else {
                        unwrappedPhase += rawDiff
                        lastWrappedPhase = candWrapped
                    }
                }
            }
            if (appliedZeroGen != targetZeroGen || zeroBaselinePhase.isNaN()) {
                zeroBaselinePhase = unwrappedPhase
                appliedZeroGen = targetZeroGen
            }
        } else {
            consecutiveTransientGlitches = 0
            if (appliedZeroGen != targetZeroGen) {
                zeroBaselinePhase = Double.NaN
                appliedZeroGen = targetZeroGen
            }
        }

        val deltaZero = if (zeroBaselinePhase.isNaN()) 0.0 else (unwrappedPhase - zeroBaselinePhase)
        return FrameResult(
            phaseRad = lastWrappedPhase,
            unwrappedPhaseRad = unwrappedPhase,
            deltaPhaseFromZeroRad = deltaZero,
            magnitude = rawMag,
            snrDb = snrDb,
            isLocked = locked,
            glitchRejected = glitchRejected,
            zeroGen = appliedZeroGen
        )
    }

    /**
     * Process a contiguous mono block of normalized PCM samples in [-1, 1].
     * Returns demodulated phase, unwrapped phase, SNR, and lock status.
     */
    fun processBlock(samples: DoubleArray, length: Int = samples.size): FrameResult {
        val n = length.coerceAtMost(samples.size)
        if (n <= 0) {
            return FrameResult(0.0, unwrappedPhase, 0.0, 0.0, -100.0, false)
        }

        val win = getHannWindow(n)
        val dOmegaC = TWO_PI * carrierFreqHz / sampleRateHz
        val dOmegaLow = TWO_PI * (carrierFreqHz - noiseOffsetHz) / sampleRateHz
        val dOmegaHigh = TWO_PI * (carrierFreqHz + noiseOffsetHz) / sampleRateHz

        var pC = carrierPhaseRad
        var pLow = noiseLowPhaseRad
        var pHigh = noiseHighPhaseRad

        var sumI = 0.0
        var sumQ = 0.0
        var sumNLowI = 0.0
        var sumNLowQ = 0.0
        var sumNHighI = 0.0
        var sumNHighQ = 0.0

        for (k in 0 until n) {
            val raw = samples[k]
            val x = if (raw.isFinite()) raw * win[k] else 0.0

            sumI += 4.0 * x * cos(pC)
            sumQ += -4.0 * x * sin(pC)

            sumNLowI += 4.0 * x * cos(pLow)
            sumNLowQ += -4.0 * x * sin(pLow)

            sumNHighI += 4.0 * x * cos(pHigh)
            sumNHighQ += -4.0 * x * sin(pHigh)

            pC += dOmegaC
            if (pC >= TWO_PI) pC -= TWO_PI * kotlin.math.floor(pC / TWO_PI)
            pLow += dOmegaLow
            if (pLow >= TWO_PI) pLow -= TWO_PI * kotlin.math.floor(pLow / TWO_PI)
            pHigh += dOmegaHigh
            if (pHigh >= TWO_PI) pHigh -= TWO_PI * kotlin.math.floor(pHigh / TWO_PI)
        }

        carrierPhaseRad = pC
        noiseLowPhaseRad = pLow
        noiseHighPhaseRad = pHigh

        val invN = 1.0 / n
        val rawI = sumI * invN
        val rawQ = sumQ * invN
        val rawMag = hypot(rawI, rawQ)

        val nLowMag = hypot(sumNLowI * invN, sumNLowQ * invN)
        val nHighMag = hypot(sumNHighI * invN, sumNHighQ * invN)
        val noiseFloor = (0.5 * (nLowMag + nHighMag)).coerceAtLeast(1e-9)

        val snrDb = if (rawMag < 1e-9) {
            -100.0
        } else {
            20.0 * (ln(rawMag / noiseFloor) / ln(10.0))
        }

        return updateTracker(
            rawI = rawI,
            rawQ = rawQ,
            rawMag = rawMag,
            snrDb = snrDb
        )
    }

    /** Convenience overload for 16-bit mono PCM buffers from Android AudioRecord (zero per-block allocation). */
    fun processPcm16(pcm: ShortArray, length: Int = pcm.size): FrameResult {
        val n = length.coerceAtMost(pcm.size)
        if (pcmWorkBuf.size < n) {
            pcmWorkBuf = DoubleArray(n)
        }
        val norm = pcmWorkBuf
        for (i in 0 until n) {
            norm[i] = pcm[i].toDouble() / 32768.0
        }
        return processBlock(norm, n)
    }
}
