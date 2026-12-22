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
import kotlin.math.max
import kotlin.math.pow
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
     */
    fun tempFromSpeedOfSoundAtFixedXwC(
        targetSpeedMps: Double,
        xw: Double,
        initialGuessC: Double = DEFAULT_REF_TEMP_C,
        pressurePa: Double = DEFAULT_PRESSURE_PA,
        co2MoleFraction: Double = DEFAULT_CO2_MOLE_FRACTION
    ): Double {
        if (!targetSpeedMps.isFinite()) return Double.NaN
        var t = (if (initialGuessC.isFinite()) initialGuessC else DEFAULT_REF_TEMP_C).coerceIn(-20.0, 60.0)
        for (iter in 0 until 4) {
            val c = speedOfSoundAtFixedXwMps(t, xw, pressurePa, co2MoleFraction)
            val dcdt = dcDtAtFixedXw(t, xw, pressurePa, co2MoleFraction)
            if (abs(dcdt) < 1e-9) break
            val step = (targetSpeedMps - c) / dcdt
            t = (t + step).coerceIn(-20.0, 60.0)
            if (abs(step) < 1e-7) break
        }
        return t
    }

    /**
     * Invert Cramer (1993) speed of sound to absolute air temperature (degC) at given RH and pressure.
     */
    fun tempFromSpeedOfSoundC(
        targetSpeedMps: Double,
        rhFraction: Double = DEFAULT_RH_FRACTION,
        pressurePa: Double = DEFAULT_PRESSURE_PA,
        co2MoleFraction: Double = DEFAULT_CO2_MOLE_FRACTION
    ): Double {
        if (!targetSpeedMps.isFinite() || targetSpeedMps !in 280.0..420.0) return Double.NaN
        var t = ((targetSpeedMps - A0) / A1).coerceIn(-20.0, 60.0)
        for (iter in 0 until 5) {
            val c = speedOfSoundMps(t, rhFraction, pressurePa, co2MoleFraction)
            val cPlus = speedOfSoundMps((t + 0.05).coerceAtMost(60.0), rhFraction, pressurePa, co2MoleFraction)
            val cMinus = speedOfSoundMps((t - 0.05).coerceAtLeast(-20.0), rhFraction, pressurePa, co2MoleFraction)
            val dcdt = (cPlus - cMinus) / (((t + 0.05).coerceAtMost(60.0)) - ((t - 0.05).coerceAtLeast(-20.0))).coerceAtLeast(1e-6)
            if (abs(dcdt) < 1e-9) break
            val step = (targetSpeedMps - c) / dcdt
            t = (t + step).coerceIn(-20.0, 60.0)
            if (abs(step) < 1e-6) break
        }
        return t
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
 * Pure-Kotlin probe record for one frequency bin during a dual-mic stepped-frequency carrier sweep.
 */
data class StereoBinProbe(
    val freqHz: Double,
    val leftI: Double,
    val leftQ: Double,
    val rightI: Double,
    val rightQ: Double,
    val snrLeftDb: Double,
    val snrRightDb: Double,
    val effSnrDb: Double,
    val stereoSeparated: Boolean
) {
    val leftMag: Double get() = hypot(leftI, leftQ)
    val rightMag: Double get() = hypot(rightI, rightQ)
    /** Cross-channel phasor C = Z_L * Z_R*. */
    val crossReal: Double get() = leftI * rightI + leftQ * rightQ
    val crossImag: Double get() = leftQ * rightI - leftI * rightQ
}

/**
 * Result of analyzing a multi-frequency dual-mic carrier sweep.
 *
 * Uses stepped-frequency cross-channel group delay (d(arg(Z_L * Z_R*))/df = -2*pi*(d_L - d_R)/c)
 * to unambiguously identify which mic is FAR vs NEAR (independent of OEM L/R wiring and TX phase),
 * detect mono-duplicated stereo HALs, estimate effective acoustic path difference, and select the
 * carrier bin least corrupted by multipath/structure-borne nulls.
 */
data class StereoSweepSummary(
    val stereoConfirmed: Boolean,
    val invertDifferential: Boolean,
    val bestFreqHz: Double,
    val bestSnrDb: Double,
    val groupDelaySec: Double,
    val estimatedPathLengthM: Double,
    val groupDelayCoherence: Double
)

object StereoSweepAnalyzer {

    fun analyze(
        bins: List<StereoBinProbe>,
        soundSpeedMps: Double = 343.985,
        minSnrDb: Double = 14.0
    ): StereoSweepSummary {
        if (bins.isEmpty()) {
            return StereoSweepSummary(
                stereoConfirmed = false,
                invertDifferential = false,
                bestFreqHz = 18_000.0,
                bestSnrDb = -100.0,
                groupDelaySec = Double.NaN,
                estimatedPathLengthM = Double.NaN,
                groupDelayCoherence = 0.0
            )
        }

        val sorted = bins.sortedBy { it.freqHz }
        val lockedBins = sorted.filter { it.effSnrDb.isFinite() && it.effSnrDb >= minSnrDb }
        val usableStereoBins = if (lockedBins.isNotEmpty()) {
            lockedBins
        } else {
            // If transient handling noise dipped effSnrDb briefly below lock during sweep,
            // check moderate-SNR bins (>= 8 dB) before permanently downgrading a real stereo HAL.
            sorted.filter { it.effSnrDb.isFinite() && it.effSnrDb >= 8.0 }
        }
        val separatedCount = usableStereoBins.count { it.stereoSeparated }
        val stereoConfirmed = usableStereoBins.isNotEmpty() && (separatedCount * 2 >= usableStereoBins.size)

        // 1. Stepped-frequency group-delay estimation on contiguous uniform ~500 Hz pairs (e.g. 17.0..20.5 kHz)
        var sumCos = 0.0
        var sumSin = 0.0
        var sumW = 0.0
        var validPairs = 0
        var avgDf = 0.0

        val pairSteps = HashMap<Int, Double>()
        for (i in 0 until sorted.size - 1) {
            val b0 = sorted[i]
            val b1 = sorted[i + 1]
            val df = b1.freqHz - b0.freqHz
            if (df !in 400.0..600.0) continue
            if (!b0.stereoSeparated || !b1.stereoSeparated) continue
            if (b0.effSnrDb < minSnrDb || b1.effSnrDb < minSnrDb) continue

            // U_k = C(f_{k+1}) * C(f_k)*
            val c0r = b0.crossReal
            val c0i = b0.crossImag
            val c1r = b1.crossReal
            val c1i = b1.crossImag
            val ur = c1r * c0r + c1i * c0i
            val ui = c1i * c0r - c1r * c0i
            val uMag = hypot(ur, ui)
            if (uMag <= 1e-18) continue

            val stepAngle = atan2(ui, ur)
            pairSteps[i] = stepAngle
            val w = minOf(b0.effSnrDb, b1.effSnrDb).coerceIn(1.0, 45.0)
            sumCos += w * (ur / uMag)
            sumSin += w * (ui / uMag)
            sumW += w
            avgDf += df
            validPairs++
        }

        val initialCoherence = if (sumW > 1e-9) (hypot(sumCos, sumSin) / sumW).coerceIn(0.0, 1.0) else 0.0
        val initialMeanStep = if (sumW > 1e-9) atan2(sumSin, sumCos) else 0.0

        // Pass 2: Robust inlier refinement so 1-2 multipath-corrupted bins (which perturb two
        // adjacent pairs each) cannot collapse coherence or bias the direct air-borne group delay.
        var inCos = 0.0
        var inSin = 0.0
        var inW = 0.0
        var inlierPairs = 0
        var inlierDfSum = 0.0
        if (validPairs >= 3 && initialCoherence >= 0.35) {
            for ((idx, stepAngle) in pairSteps) {
                val res = abs(CramerAcoustics.wrapPhaseRad(stepAngle - initialMeanStep))
                if (res <= 0.85) {
                    val b0 = sorted[idx]
                    val b1 = sorted[idx + 1]
                    val w = minOf(b0.effSnrDb, b1.effSnrDb).coerceIn(1.0, 45.0)
                    inCos += w * cos(stepAngle)
                    inSin += w * sin(stepAngle)
                    inW += w
                    inlierDfSum += (b1.freqHz - b0.freqHz)
                    inlierPairs++
                }
            }
        }

        val useInliers = inlierPairs >= 3 && (inlierPairs * 2 >= validPairs) && inW > 1e-9
        val coherence = if (useInliers) {
            (hypot(inCos, inSin) / inW).coerceIn(0.0, 1.0)
        } else {
            initialCoherence
        }
        val meanStepRad = if (useInliers) atan2(inSin, inCos) else initialMeanStep
        val meanDf = when {
            useInliers -> inlierDfSum / inlierPairs
            validPairs > 0 -> avgDf / validPairs
            else -> 500.0
        }
        val hasStrongGroupDelay = stereoConfirmed &&
            (if (useInliers) inlierPairs else validPairs) >= 3 &&
            coherence >= 0.65 &&
            abs(meanStepRad) >= 0.15

        // Sign convention: C(f) = Z_L * Z_R* ~ exp(-j * 2*pi*f*(d_L - d_R)/c)
        // If L is FAR (d_L > d_R), step across +df is negative -> invertDifferential = false
        // If R is FAR (d_R > d_L), step across +df is positive -> invertDifferential = true
        val invertDifferential = if (hasStrongGroupDelay) {
            meanStepRad > 0.0
        } else {
            // Fallback: far mic experiences higher spreading loss than near mic
            val lMags = usableStereoBins.map { it.leftMag }.sorted()
            val rMags = usableStereoBins.map { it.rightMag }.sorted()
            if (lMags.isNotEmpty() && rMags.isNotEmpty()) {
                val medL = lMags[lMags.size / 2]
                val medR = rMags[rMags.size / 2]
                medR < medL
            } else {
                false
            }
        }

        val groupDelaySec = if (hasStrongGroupDelay) {
            abs(meanStepRad) / (2.0 * PI * meanDf)
        } else {
            Double.NaN
        }
        val estimatedPathM = if (groupDelaySec.isFinite() && soundSpeedMps.isFinite()) {
            groupDelaySec * soundSpeedMps
        } else {
            Double.NaN
        }

        // 2. Multipath-aware carrier selection: prefer high effective SNR whose local phase slope
        // matches the coherent direct air-borne group delay rather than a structure/multipath anomaly.
        var bestIdx = 0
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in sorted.indices) {
            val b = sorted[i]
            val baseSnr = if (stereoConfirmed) b.effSnrDb else max(b.snrLeftDb, b.snrRightDb)
            var penalty = 0.0
            if (hasStrongGroupDelay) {
                var resSum = 0.0
                var resCnt = 0
                pairSteps[i - 1]?.let { s ->
                    resSum += abs(CramerAcoustics.wrapPhaseRad(s - meanStepRad))
                    resCnt++
                }
                pairSteps[i]?.let { s ->
                    resSum += abs(CramerAcoustics.wrapPhaseRad(s - meanStepRad))
                    resCnt++
                }
                if (resCnt > 0) {
                    val avgRes = resSum / resCnt
                    penalty = (avgRes * 8.0).coerceAtMost(12.0)
                }
            }
            val score = baseSnr - penalty
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }

        val chosen = sorted[bestIdx]
        val chosenSnr = if (stereoConfirmed) chosen.effSnrDb else max(chosen.snrLeftDb, chosen.snrRightDb)
        return StereoSweepSummary(
            stereoConfirmed = stereoConfirmed,
            invertDifferential = invertDifferential,
            bestFreqHz = chosen.freqHz,
            bestSnrDb = chosenSnr,
            groupDelaySec = groupDelaySec,
            estimatedPathLengthM = estimatedPathM,
            groupDelayCoherence = coherence
        )
    }
}

/**
 * Pure-Kotlin coherent I/Q lock-in demodulator for ultrasonic CW interferometry.
 * Supports both single-mic coherent mode and dual-mic differential stereo mode (Z_far * Z_near*),
 * cancelling TX-RX clock skew, AudioTrack buffer slips, and speaker voice-coil phase drift.
 * Uses continuous wrapped Double phase accumulators (immune to long-run floating-point
 * precision loss over 10^8+ samples), a Hann window to suppress spectral leakage, incoherent
 * low-frequency wind buffeting detection, and lock-free AtomicInteger zero-baseline handoff.
 */
class LockInDemodulator(
    private val sampleRateHz: Int = 48_000,
    carrierHz: Double = 18_000.0,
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
        val zeroGen: Int = 0,
        val isDifferential: Boolean = false,
        val stereoSeparated: Boolean = false,
        val windDetected: Boolean = false,
        val windScore: Double = 0.0
    )

    companion object {
        private const val TWO_PI = 2.0 * PI
        private const val WIND_SUBFRAMES = 32
        private const val WIND_RMS_THRESHOLD = 0.025
        private const val WIND_MAX_COHERENCE = 0.45
        private const val STEREO_MIN_REL_DIFF = 0.03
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

    // Pre-allocated PCM conversion & wind-detection work buffers (zero per-block GC churn on audio RX)
    private var pcmWorkBuf: DoubleArray = DoubleArray(0)
    private var leftWorkBuf: DoubleArray = DoubleArray(0)
    private var rightWorkBuf: DoubleArray = DoubleArray(0)
    private val windSubMeanL = DoubleArray(WIND_SUBFRAMES)
    private val windSubMeanR = DoubleArray(WIND_SUBFRAMES)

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
        snrDb: Double,
        isDifferential: Boolean,
        stereoSeparated: Boolean,
        windDetected: Boolean,
        windScore: Double
    ): FrameResult {
        val locked = snrDb.isFinite() && snrDb >= minSnrDb && rawMag > 1e-6

        var glitchRejected = externalGlitchFlag.getAndSet(false)
        val targetZeroGen = pendingZeroGen.get()
        if (locked) {
            val magJump = emaInit && emaMag > 1e-6 && (abs(rawMag - emaMag) / emaMag) > maxRelativeMagJump
            if (magJump) glitchRejected = true

            if (!emaInit || glitchRejected) {
                emaI = rawI
                emaQ = rawQ
                emaMag = if (!emaInit) rawMag else (emaMag + magAlpha * (rawMag - emaMag))
                emaInit = true
            } else {
                emaI += iqAlpha * (rawI - emaI)
                emaQ += iqAlpha * (rawQ - emaQ)
                emaMag += magAlpha * (rawMag - emaMag)
            }
            val wrapped = atan2(emaQ, emaI)
            if (!hasLastPhase) {
                lastWrappedPhase = wrapped
                unwrappedPhase = wrapped
                hasLastPhase = true
            } else {
                val rawDiff = CramerAcoustics.wrapPhaseRad(wrapped - lastWrappedPhase)
                if (glitchRejected || abs(rawDiff) > maxPhaseStepRad) {
                    // Reject underrun/multipath phase discontinuity instead of baking in a permanent step
                    glitchRejected = true
                    lastWrappedPhase = wrapped
                } else {
                    unwrappedPhase += rawDiff
                    lastWrappedPhase = wrapped
                }
            }
            if (appliedZeroGen != targetZeroGen || zeroBaselinePhase.isNaN()) {
                zeroBaselinePhase = unwrappedPhase
                appliedZeroGen = targetZeroGen
            }
        } else {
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
            zeroGen = appliedZeroGen,
            isDifferential = isDifferential,
            stereoSeparated = stereoSeparated,
            windDetected = windDetected,
            windScore = windScore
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
            snrDb = snrDb,
            isDifferential = false,
            stereoSeparated = false,
            windDetected = false,
            windScore = 0.0
        )
    }

    /**
     * Stateless dual-mic probe for a single carrier frequency bin (used during carrier sweeps
     * without disturbing the active phase unwrapper or EMA tracker).
     */
    fun probeStereoBin(
        left: DoubleArray,
        right: DoubleArray,
        length: Int = minOf(left.size, right.size)
    ): StereoBinProbe {
        val n = length.coerceAtMost(minOf(left.size, right.size))
        if (n <= 0) {
            return StereoBinProbe(carrierFreqHz, 0.0, 0.0, 0.0, 0.0, -100.0, -100.0, -100.0, false)
        }

        val win = getHannWindow(n)
        val dOmegaC = TWO_PI * carrierFreqHz / sampleRateHz
        val dOmegaLow = TWO_PI * (carrierFreqHz - noiseOffsetHz) / sampleRateHz
        val dOmegaHigh = TWO_PI * (carrierFreqHz + noiseOffsetHz) / sampleRateHz

        var pC = 0.0
        var pLow = 0.0
        var pHigh = 0.0

        var sumIL = 0.0; var sumQL = 0.0
        var sumIR = 0.0; var sumQR = 0.0
        var sumNLowIL = 0.0; var sumNLowQL = 0.0
        var sumNHighIL = 0.0; var sumNHighQL = 0.0
        var sumNLowIR = 0.0; var sumNLowQR = 0.0
        var sumNHighIR = 0.0; var sumNHighQR = 0.0
        var sumDiffSq = 0.0
        var sumEnergy = 0.0

        for (k in 0 until n) {
            val rl = left[k]
            val rr = right[k]
            val lSafe = if (rl.isFinite()) rl else 0.0
            val rSafe = if (rr.isFinite()) rr else 0.0
            val diff = lSafe - rSafe
            sumDiffSq += diff * diff
            sumEnergy += lSafe * lSafe + rSafe * rSafe

            val w = win[k]
            val xl = lSafe * w
            val xr = rSafe * w
            val cC = 4.0 * cos(pC)
            val sC = -4.0 * sin(pC)
            val cL = 4.0 * cos(pLow)
            val sL = -4.0 * sin(pLow)
            val cH = 4.0 * cos(pHigh)
            val sH = -4.0 * sin(pHigh)

            sumIL += xl * cC; sumQL += xl * sC
            sumIR += xr * cC; sumQR += xr * sC
            sumNLowIL += xl * cL; sumNLowQL += xl * sL
            sumNHighIL += xl * cH; sumNHighQL += xl * sH
            sumNLowIR += xr * cL; sumNLowQR += xr * sL
            sumNHighIR += xr * cH; sumNHighQR += xr * sH

            pC += dOmegaC
            if (pC >= TWO_PI) pC -= TWO_PI * kotlin.math.floor(pC / TWO_PI)
            pLow += dOmegaLow
            if (pLow >= TWO_PI) pLow -= TWO_PI * kotlin.math.floor(pLow / TWO_PI)
            pHigh += dOmegaHigh
            if (pHigh >= TWO_PI) pHigh -= TWO_PI * kotlin.math.floor(pHigh / TWO_PI)
        }

        val invN = 1.0 / n
        val rawIL = sumIL * invN; val rawQL = sumQL * invN
        val rawIR = sumIR * invN; val rawQR = sumQR * invN
        val magL = hypot(rawIL, rawQL)
        val magR = hypot(rawIR, rawQR)

        val nFloorL = (0.5 * (hypot(sumNLowIL * invN, sumNLowQL * invN) + hypot(sumNHighIL * invN, sumNHighQL * invN))).coerceAtLeast(1e-9)
        val nFloorR = (0.5 * (hypot(sumNLowIR * invN, sumNLowQR * invN) + hypot(sumNHighIR * invN, sumNHighQR * invN))).coerceAtLeast(1e-9)
        val snrL = if (magL < 1e-9) -100.0 else 20.0 * (ln(magL / nFloorL) / ln(10.0))
        val snrR = if (magR < 1e-9) -100.0 else 20.0 * (ln(magR / nFloorR) / ln(10.0))
        val effSnr = combineDifferentialSnrDb(snrL, snrR)
        val relDiff = if (sumEnergy > 1e-12) sqrt(2.0 * sumDiffSq / sumEnergy) else 0.0
        val separated = sumEnergy > 1e-10 && relDiff > STEREO_MIN_REL_DIFF

        return StereoBinProbe(
            freqHz = carrierFreqHz,
            leftI = rawIL,
            leftQ = rawQL,
            rightI = rawIR,
            rightQ = rawQR,
            snrLeftDb = snrL,
            snrRightDb = snrR,
            effSnrDb = effSnr,
            stereoSeparated = separated
        )
    }

    /**
     * Process a synchronized dual-mic stereo block (left & right channels in [-1, 1]).
     * Computes cross-channel differential phase arg(Z_far * Z_near*), completely cancelling
     * TX-RX clock drift, AudioTrack buffer slips, and speaker voice-coil phase drift.
     * Also evaluates stereo channel independence and incoherent low-frequency wind buffeting.
     */
    fun processStereoBlock(
        left: DoubleArray,
        right: DoubleArray,
        length: Int = minOf(left.size, right.size),
        invertDifferential: Boolean = false
    ): FrameResult {
        val n = length.coerceAtMost(minOf(left.size, right.size))
        if (n <= 0) {
            return FrameResult(0.0, unwrappedPhase, 0.0, 0.0, -100.0, false, isDifferential = true)
        }

        val win = getHannWindow(n)
        val dOmegaC = TWO_PI * carrierFreqHz / sampleRateHz
        val dOmegaLow = TWO_PI * (carrierFreqHz - noiseOffsetHz) / sampleRateHz
        val dOmegaHigh = TWO_PI * (carrierFreqHz + noiseOffsetHz) / sampleRateHz

        var pC = carrierPhaseRad
        var pLow = noiseLowPhaseRad
        var pHigh = noiseHighPhaseRad

        var sumIL = 0.0; var sumQL = 0.0
        var sumIR = 0.0; var sumQR = 0.0
        var sumNLowIL = 0.0; var sumNLowQL = 0.0
        var sumNHighIL = 0.0; var sumNHighQL = 0.0
        var sumNLowIR = 0.0; var sumNLowQR = 0.0
        var sumNHighIR = 0.0; var sumNHighQR = 0.0
        var sumDiffSq = 0.0
        var sumEnergy = 0.0

        for (k in 0 until n) {
            val rl = left[k]
            val rr = right[k]
            val lSafe = if (rl.isFinite()) rl else 0.0
            val rSafe = if (rr.isFinite()) rr else 0.0
            val diff = lSafe - rSafe
            sumDiffSq += diff * diff
            sumEnergy += lSafe * lSafe + rSafe * rSafe

            val w = win[k]
            val xl = lSafe * w
            val xr = rSafe * w
            val cC = 4.0 * cos(pC)
            val sC = -4.0 * sin(pC)
            val cL = 4.0 * cos(pLow)
            val sL = -4.0 * sin(pLow)
            val cH = 4.0 * cos(pHigh)
            val sH = -4.0 * sin(pHigh)

            sumIL += xl * cC; sumQL += xl * sC
            sumIR += xr * cC; sumQR += xr * sC
            sumNLowIL += xl * cL; sumNLowQL += xl * sL
            sumNHighIL += xl * cH; sumNHighQL += xl * sH
            sumNLowIR += xr * cL; sumNLowQR += xr * sL
            sumNHighIR += xr * cH; sumNHighQR += xr * sH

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
        val rawIL = sumIL * invN; val rawQL = sumQL * invN
        val rawIR = sumIR * invN; val rawQR = sumQR * invN
        val magL = hypot(rawIL, rawQL)
        val magR = hypot(rawIR, rawQR)

        val nFloorL = (0.5 * (hypot(sumNLowIL * invN, sumNLowQL * invN) + hypot(sumNHighIL * invN, sumNHighQL * invN))).coerceAtLeast(1e-9)
        val nFloorR = (0.5 * (hypot(sumNLowIR * invN, sumNLowQR * invN) + hypot(sumNHighIR * invN, sumNHighQR * invN))).coerceAtLeast(1e-9)
        val snrL = if (magL < 1e-9) -100.0 else 20.0 * (ln(magL / nFloorL) / ln(10.0))
        val snrR = if (magR < 1e-9) -100.0 else 20.0 * (ln(magR / nFloorR) / ln(10.0))
        val effSnrDb = combineDifferentialSnrDb(snrL, snrR)

        val relDiff = if (sumEnergy > 1e-12) sqrt(2.0 * sumDiffSq / sumEnergy) else 0.0
        val separated = sumEnergy > 1e-10 && relDiff > STEREO_MIN_REL_DIFF

        // Differential cross-phasor Z_diff = (Z_far * Z_near*) / |Z_near| so |Z_diff| == |Z_far|
        val farI = if (invertDifferential) rawIR else rawIL
        val farQ = if (invertDifferential) rawQR else rawQL
        val nearI = if (invertDifferential) rawIL else rawIR
        val nearQ = if (invertDifferential) rawQL else rawQR
        val nearMag = hypot(nearI, nearQ).coerceAtLeast(1e-12)
        val diffI = (farI * nearI + farQ * nearQ) / nearMag
        val diffQ = (farQ * nearI - farI * nearQ) / nearMag
        val farMag = hypot(farI, farQ)

        val (windDetected, windScore) = detectIncoherentWind(left, right, n, separated)

        return updateTracker(
            rawI = diffI,
            rawQ = diffQ,
            rawMag = farMag,
            snrDb = effSnrDb,
            isDifferential = true,
            stereoSeparated = separated,
            windDetected = windDetected,
            windScore = windScore
        )
    }

    /**
     * Detect turbulent low-frequency (<160 Hz) wind buffeting using dual-mic incoherence.
     * Distant room noise (traffic, HVAC, bass music) arrives in-phase at both mics (corr > 0.7),
     * whereas wind vortices across mic ports produce high low-frequency RMS with low coherence.
     */
    private fun detectIncoherentWind(
        left: DoubleArray,
        right: DoubleArray,
        n: Int,
        stereoSeparated: Boolean
    ): Pair<Boolean, Double> {
        if (!stereoSeparated || n < WIND_SUBFRAMES * 8) return false to 0.0
        val subLen = n / WIND_SUBFRAMES
        val invSub = 1.0 / subLen
        var grandL = 0.0
        var grandR = 0.0
        for (s in 0 until WIND_SUBFRAMES) {
            val base = s * subLen
            var sl = 0.0
            var sr = 0.0
            for (k in 0 until subLen) {
                val vl = left[base + k]
                val vr = right[base + k]
                if (vl.isFinite()) sl += vl
                if (vr.isFinite()) sr += vr
            }
            val ml = sl * invSub
            val mr = sr * invSub
            windSubMeanL[s] = ml
            windSubMeanR[s] = mr
            grandL += ml
            grandR += mr
        }
        grandL /= WIND_SUBFRAMES
        grandR /= WIND_SUBFRAMES

        var varL = 0.0
        var varR = 0.0
        var cov = 0.0
        for (s in 0 until WIND_SUBFRAMES) {
            val dl = windSubMeanL[s] - grandL
            val dr = windSubMeanR[s] - grandR
            varL += dl * dl
            varR += dr * dr
            cov += dl * dr
        }
        val rmsL = sqrt(varL / WIND_SUBFRAMES)
        val rmsR = sqrt(varR / WIND_SUBFRAMES)
        val peakLfRms = max(rmsL, rmsR)
        if (peakLfRms < 1e-6) return false to 0.0

        val denom = sqrt(varL * varR)
        val corr = if (denom > 1e-12) (cov / denom).coerceIn(-1.0, 1.0) else 0.0
        val incoherence = (1.0 - corr).coerceIn(0.0, 1.5)
        val score = (peakLfRms / WIND_RMS_THRESHOLD) * incoherence
        val detected = peakLfRms > WIND_RMS_THRESHOLD && corr < WIND_MAX_COHERENCE
        return detected to score
    }

    private fun combineDifferentialSnrDb(snrLeftDb: Double, snrRightDb: Double): Double {
        if (!snrLeftDb.isFinite() || !snrRightDb.isFinite()) return -100.0
        if (snrLeftDb <= -90.0 || snrRightDb <= -90.0) return -100.0
        val linL = 10.0.pow(snrLeftDb.coerceIn(-40.0, 80.0) / 10.0)
        val linR = 10.0.pow(snrRightDb.coerceIn(-40.0, 80.0) / 10.0)
        val effLin = (linL * linR) / (linL + linR).coerceAtLeast(1e-12)
        return if (effLin <= 1e-10) -100.0 else 10.0 * (ln(effLin) / ln(10.0))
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

    /** De-interleave stereo 16-bit PCM (L, R, L, R...) into pre-allocated work buffers and demodulate differentially. */
    fun processStereoPcm16(
        interleavedPcm: ShortArray,
        sampleCount: Int = interleavedPcm.size,
        invertDifferential: Boolean = false
    ): FrameResult {
        val frames = (sampleCount.coerceAtMost(interleavedPcm.size)) / 2
        if (frames <= 0) {
            return FrameResult(0.0, unwrappedPhase, 0.0, 0.0, -100.0, false, isDifferential = true)
        }
        ensureStereoBuffers(frames)
        val lBuf = leftWorkBuf
        val rBuf = rightWorkBuf
        for (i in 0 until frames) {
            val base = i * 2
            lBuf[i] = interleavedPcm[base].toDouble() / 32768.0
            rBuf[i] = interleavedPcm[base + 1].toDouble() / 32768.0
        }
        return processStereoBlock(lBuf, rBuf, frames, invertDifferential)
    }

    /** Stateless stereo 16-bit PCM carrier-sweep bin probe (zero per-block allocation). */
    fun probeStereoPcm16(
        interleavedPcm: ShortArray,
        sampleCount: Int = interleavedPcm.size
    ): StereoBinProbe {
        val frames = (sampleCount.coerceAtMost(interleavedPcm.size)) / 2
        if (frames <= 0) {
            return StereoBinProbe(carrierFreqHz, 0.0, 0.0, 0.0, 0.0, -100.0, -100.0, -100.0, false)
        }
        ensureStereoBuffers(frames)
        val lBuf = leftWorkBuf
        val rBuf = rightWorkBuf
        for (i in 0 until frames) {
            val base = i * 2
            lBuf[i] = interleavedPcm[base].toDouble() / 32768.0
            rBuf[i] = interleavedPcm[base + 1].toDouble() / 32768.0
        }
        return probeStereoBin(lBuf, rBuf, frames)
    }

    private fun ensureStereoBuffers(frames: Int) {
        if (leftWorkBuf.size < frames) leftWorkBuf = DoubleArray(frames)
        if (rightWorkBuf.size < frames) rightWorkBuf = DoubleArray(frames)
    }
}
