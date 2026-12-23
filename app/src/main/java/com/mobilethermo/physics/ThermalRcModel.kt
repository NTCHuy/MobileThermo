package com.mobilethermo.physics

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

enum class BatteryChargeState { DISCHARGING, CHARGING, FULL, UNKNOWN }

enum class DeviceMotionRegime { STATIONARY_FLAT, HELD_IN_HAND, IN_MOTION }

enum class BatteryStability { OFF, SETTLING, LOCKED }

/**
 * Orders battery-temperature broadcasts and detects when an earlier one was wrong.
 *
 * Android 15 can keep two stored battery broadcasts and delivers both when an app registers. One of them can be
 * hours old: a Redmi Note 13 always delivers 35.8 C first and the true 26.3 C right after it. The newest reading
 * therefore always wins, whatever it says. If it is too far from the previous one for a real battery, the previous
 * one was wrong and everything built on it must restart.
 */
class BatteryReadingGuard {
    enum class Verdict {
        ACCEPT,

        /** Accept this reading, but discard every estimate derived from earlier ones. */
        RESTART,

        /** This broadcast is older than the one already in use. */
        OUTDATED
    }

    companion object {
        const val NO_SEQUENCE = -1
        private const val CONFIRM_AFTER_SEC = 5.0
    }

    private var lastC = Double.NaN
    private var lastSec = Double.NaN
    private var lastSequence = NO_SEQUENCE
    private var confirmed = false

    fun reset() {
        lastC = Double.NaN
        lastSec = Double.NaN
        lastSequence = NO_SEQUENCE
        confirmed = false
    }

    /** [sequence] is Android's running number of battery updates, or [NO_SEQUENCE] when the phone does not send it. */
    fun check(elapsedSec: Double, tempC: Double, sequence: Int = NO_SEQUENCE): Verdict {
        if (sequence != NO_SEQUENCE && lastSequence != NO_SEQUENCE && sequence < lastSequence) return Verdict.OUTDATED
        val dt = (elapsedSec - lastSec).coerceIn(0.0, 600.0)
        // Until a later update confirms the first reading, even a small jump is a reason to start over
        val allowed = if (confirmed) 1.5 + 0.05 * dt else 0.3 + 0.03 * dt.coerceAtMost(120.0)
        val isFirst = lastC.isNaN()
        val verdict = if (isFirst || abs(tempC - lastC) <= allowed) Verdict.ACCEPT else Verdict.RESTART
        if (verdict == Verdict.RESTART) {
            confirmed = false
        } else if (!isFirst && dt >= CONFIRM_AFTER_SEC) {
            confirmed = true
        }
        lastC = tempC
        lastSec = elapsedSec
        if (sequence != NO_SEQUENCE) lastSequence = sequence
        return verdict
    }
}

/**
 * Pure-Kotlin sliding-window OLS slope tracker determining when T_batt has thermally flattened
 * while discharging and stationary (SETTLE -> LOCKED) so the user knows at a glance when the
 * battery Thermal-RC baseline is equilibrated and trustworthy.
 *
 * Phones refresh the battery temperature only every 10-60 s and repeat the old value in between. Only real
 * updates are fitted, otherwise the wait between two updates looks like a perfectly flat temperature.
 */
class BatteryEquilibriumTracker(
    private val windowSec: Double = 240.0,
    private val minSpanSec: Double = 110.0,
    private val minUpdates: Int = 3,
    private val lockSlopeMaxCPerSec: Double = 0.0025, // <= 0.15 C/min
    private val unlockSlopeCPerSec: Double = 0.0040,  // > 0.24 C/min breaks lock
    private val flatDwellSec: Double = 10.0
) {
    data class StabilityResult(
        val stability: BatteryStability,
        val slopeCPerSec: Double
    )

    private companion object {
        const val MIN_SAMPLE_GAP_SEC = 5.0
        // Android stays silent when nothing changed, so after this long the held value counts as confirmed
        const val SILENCE_IS_UPDATE_SEC = 120.0
    }

    private val capacity = 64
    private val times = DoubleArray(capacity)
    private val temps = DoubleArray(capacity)
    private var head = 0
    private var count = 0
    private var locked = false
    private var flatSinceSec = Double.NaN
    private var lastSeq = Long.MIN_VALUE
    private var lastTickSec = Double.NaN

    fun reset() {
        head = 0
        count = 0
        locked = false
        flatSinceSec = Double.NaN
        lastSeq = Long.MIN_VALUE
        lastTickSec = Double.NaN
    }

    /** [updateSeq] increases with every battery broadcast; repeated calls with the same value add nothing. */
    fun update(
        elapsedSec: Double,
        tbC: Double,
        updateSeq: Long,
        isDischarging: Boolean,
        isStillFlat: Boolean,
        isAdpfThrottled: Boolean
    ): StabilityResult {
        if (!elapsedSec.isFinite() || !tbC.isFinite()) {
            locked = false
            flatSinceSec = Double.NaN
            return StabilityResult(BatteryStability.SETTLING, Double.NaN)
        }
        if (elapsedSec < lastTickSec) reset()
        lastTickSec = elapsedSec

        val sinceLast = if (count > 0) elapsedSec - times[(head + count - 1) % capacity] else Double.POSITIVE_INFINITY
        val isNewUpdate = updateSeq != lastSeq && sinceLast >= MIN_SAMPLE_GAP_SEC
        if (isNewUpdate || sinceLast >= SILENCE_IS_UPDATE_SEC) {
            lastSeq = updateSeq
            val writeIdx = (head + count) % capacity
            if (count == capacity) {
                head = (head + 1) % capacity
            } else {
                count++
            }
            times[writeIdx] = elapsedSec
            temps[writeIdx] = tbC
            while (count > minUpdates && times[head] < elapsedSec - windowSec) {
                head = (head + 1) % capacity
                count--
            }
        }

        val oldestT = times[head]
        val span = times[(head + count - 1) % capacity] - oldestT
        val slope = computeOlsSlope(oldestT)

        if (!isDischarging || !isStillFlat || isAdpfThrottled) {
            locked = false
            flatSinceSec = Double.NaN
            return StabilityResult(BatteryStability.SETTLING, slope)
        }

        if (span >= minSpanSec && count >= minUpdates && slope.isFinite()) {
            val absSlope = abs(slope)
            if (!locked) {
                if (absSlope <= lockSlopeMaxCPerSec) {
                    if (flatSinceSec.isNaN()) {
                        flatSinceSec = elapsedSec
                    } else if ((elapsedSec - flatSinceSec) >= flatDwellSec) {
                        locked = true
                    }
                } else {
                    flatSinceSec = Double.NaN
                }
            } else if (absSlope > unlockSlopeCPerSec) {
                locked = false
                flatSinceSec = Double.NaN
            }
        } else {
            locked = false
            flatSinceSec = Double.NaN
        }

        val state = if (locked) BatteryStability.LOCKED else BatteryStability.SETTLING
        return StabilityResult(state, slope)
    }

    private fun computeOlsSlope(t0: Double): Double {
        if (count < 3) return Double.NaN
        var sumT = 0.0
        var sumY = 0.0
        var sumTT = 0.0
        var sumTY = 0.0
        for (i in 0 until count) {
            val idx = (head + i) % capacity
            val t = times[idx] - t0
            val y = temps[idx]
            sumT += t
            sumY += y
            sumTT += t * t
            sumTY += t * y
        }
        val n = count.toDouble()
        val meanT = sumT / n
        val meanY = sumY / n
        val sTT = sumTT - n * meanT * meanT
        if (sTT <= 1.0) return Double.NaN
        val sTY = sumTY - n * meanT * meanY
        return sTY / sTT
    }
}

/**
 * Normalizes Android BATTERY_PROPERTY_CURRENT_NOW across OEM sign and unit quirks.
 * AOSP specifies microamps (uA) on API 21+, while a small set of legacy OEMs report milliamps (mA).
 * Uses a 4,500 threshold (above practical smartphone single-cell discharge mA, so 5,000 uA = 5 mA
 * is never misclassified as 5 A) plus optional sticky session override.
 */
object BatteryCurrentNormalizer {
    private const val MICRO_AMP_THRESHOLD = 4_500.0

    data class NormalizedCurrent(
        val dischargeMa: Double,
        val absCurrentMa: Double,
        val detectedMicroAmps: Boolean
    )

    fun normalizeToDischargeMa(
        rawValue: Long,
        chargeState: BatteryChargeState,
        forceMicroAmps: Boolean? = null
    ): NormalizedCurrent? {
        if (rawValue == Int.MIN_VALUE.toLong() || rawValue == Long.MIN_VALUE) return null
        val absRaw = abs(rawValue.toDouble())
        if (absRaw == 0.0) {
            return NormalizedCurrent(
                dischargeMa = 0.0,
                absCurrentMa = 0.0,
                detectedMicroAmps = forceMicroAmps ?: true
            )
        }
        val isMicro = forceMicroAmps ?: (absRaw >= MICRO_AMP_THRESHOLD)
        val magMa = if (isMicro) absRaw / 1000.0 else absRaw
        val signedDischargeMa = when (chargeState) {
            BatteryChargeState.DISCHARGING -> magMa
            BatteryChargeState.CHARGING -> -magMa
            BatteryChargeState.FULL -> 0.0
            BatteryChargeState.UNKNOWN -> magMa
        }
        return NormalizedCurrent(
            dischargeMa = signedDischargeMa,
            absCurrentMa = magMa,
            detectedMicroAmps = isMicro
        )
    }
}

/**
 * Exact Zero-Order Hold (ZOH) 2-state Thermal-RC Kalman Filter estimating ambient temperature
 * from battery thermistor telemetry and electrical self-heating power.
 *
 * State: x = [T_b, T_amb]^T
 * Dynamics: C_th * dT_b/dt = -(T_b - T_amb)/R_th + P_self
 *           dT_amb/dt = w_amb (random walk)
 * Measurement: y = T_b + v
 * Uses Joseph-form covariance update for guaranteed positive semi-definiteness.
 */
class ThermalRcKalmanEstimator(
    private var nominalRthKPerW: Double = 4.2,
    private var nominalTauSec: Double = 900.0,
    private val processNoiseTbC2PerSec: Double = 5e-4,
    private val processNoiseTambC2PerSec: Double = 6e-5,
    private val measNoiseBaseC2: Double = 0.16
) {
    var tbEstC: Double = Double.NaN
        private set
    var tAmbEstC: Double = Double.NaN
        private set
    var filteredDerivCPerS: Double = 0.0
        private set
    var varianceAmbC2: Double = 9.0
        private set

    private var p00 = 1.0
    private var p01 = 0.0
    private var p11 = 9.0
    private var lastTbMeas = Double.NaN

    private var seedElapsedSec = 0.0
    private val seedPowerW = ArrayList<Double>(SEED_MAX_SAMPLES)

    private companion object {
        const val TRACKED_WALK_SCALE = 0.02
        const val SEED_WINDOW_SEC = 3.0
        const val SEED_MAX_SAMPLES = 16
    }

    fun configureThermalParameters(rThKPerW: Double, tauSec: Double) {
        if (rThKPerW.isFinite()) nominalRthKPerW = rThKPerW.coerceIn(1.5, 10.0)
        if (tauSec.isFinite()) nominalTauSec = tauSec.coerceIn(120.0, 3600.0)
        reset()
    }

    fun reset() {
        tbEstC = Double.NaN
        tAmbEstC = Double.NaN
        filteredDerivCPerS = 0.0
        varianceAmbC2 = 9.0
        p00 = 1.0
        p01 = 0.0
        p11 = 9.0
        lastTbMeas = Double.NaN
        seedElapsedSec = 0.0
        seedPowerW.clear()
    }

    /**
     * [knownAmbientStepC] is an ambient change already measured by a faster sensor (acoustics). Feeding it
     * in as a control input keeps the slow battery from contradicting, and later erasing, a real change.
     * [ambientTracked] tells the filter that further ambient drift will be reported the same way.
     */
    fun update(
        tbMeasC: Double,
        pSelfW: Double,
        dtSec: Double,
        isCharging: Boolean,
        motionRegime: DeviceMotionRegime,
        knownAmbientStepC: Double = 0.0,
        ambientTracked: Boolean = false
    ): Double {
        if (!tbMeasC.isFinite()) return tAmbEstC
        if (!dtSec.isFinite()) return tAmbEstC
        val dt = dtSec.coerceIn(0.05, 120.0)
        val pSafe = if (pSelfW.isFinite()) pSelfW.coerceIn(0.0, 25.0) else 0.0

        // Hand contact conducts ~34 C heat INTO the chassis rather than improving ambient air cooling;
        // only IN_MOTION airflow increases convective coupling to ambient air.
        val rTh = when (motionRegime) {
            DeviceMotionRegime.STATIONARY_FLAT -> nominalRthKPerW
            DeviceMotionRegime.HELD_IN_HAND -> nominalRthKPerW
            DeviceMotionRegime.IN_MOTION -> nominalRthKPerW * 0.80
        }
        val tau = when (motionRegime) {
            DeviceMotionRegime.STATIONARY_FLAT -> nominalTauSec
            DeviceMotionRegime.HELD_IN_HAND -> nominalTauSec
            DeviceMotionRegime.IN_MOTION -> nominalTauSec * 0.80
        }

        // The starting guess assumes the battery is in balance with its own heat. Launching the app causes a
        // short power spike, so use the median power of the first seconds instead of one sample.
        val isFirst = tbEstC.isNaN()
        if (isFirst || (seedElapsedSec + dt <= SEED_WINDOW_SEC && seedPowerW.size < SEED_MAX_SAMPLES)) {
            if (!isFirst) seedElapsedSec += dt
            seedPowerW.add(pSafe)
            val typicalPowerW = seedPowerW.sorted().let { 0.5 * (it[(it.size - 1) / 2] + it[it.size / 2]) }
            tbEstC = tbMeasC
            // Bound initial steady-state subtraction so cold-start during fast charging cannot underflow T_amb
            val maxInitOffset = if (isCharging) 6.0 else 10.0
            tAmbEstC = tbMeasC - (rTh * typicalPowerW).coerceIn(0.0, maxInitOffset)
            lastTbMeas = tbMeasC
            p00 = 0.25
            p01 = 0.05
            p11 = if (isCharging) 9.0 else 6.25
            varianceAmbC2 = p11
            return tAmbEstC
        }

        val rawDeriv = (tbMeasC - lastTbMeas) / dt
        filteredDerivCPerS += 0.2 * (rawDeriv - filteredDerivCPerS)
        lastTbMeas = tbMeasC

        // Exact ZOH transition
        val a = exp(-dt / tau)
        val b = 1.0 - a
        val tambPred = tAmbEstC + (if (knownAmbientStepC.isFinite()) knownAmbientStepC else 0.0)
        val tbPred = a * tbEstC + b * tambPred + b * rTh * pSafe

        // Covariance predict: P^- = F P F^T + Q
        val q0 = processNoiseTbC2PerSec * dt
        val q1Scale = when {
            isCharging -> 3.0
            motionRegime == DeviceMotionRegime.HELD_IN_HAND -> 2.0
            else -> 1.0
        }
        val q1 = processNoiseTambC2PerSec * dt * q1Scale * (if (ambientTracked) TRACKED_WALK_SCALE else 1.0)
        val pp00 = a * a * p00 + 2.0 * a * b * p01 + b * b * p11 + q0
        val pp01 = a * p01 + b * p11
        val pp11 = (p11 + q1).coerceAtMost(25.0)

        // Measurement noise scaled by battery-broadcast correlation time (~5 s) to prevent
        // covariance collapse from polling quantized 0.1 C battery telemetry at 2 Hz,
        // plus inflation during charging or hand contact.
        var rMeas = measNoiseBaseC2 * (5.0 / dt).coerceAtLeast(1.0)
        if (isCharging) rMeas *= 6.0
        if (motionRegime == DeviceMotionRegime.HELD_IN_HAND) rMeas *= 4.0

        // Kalman gain for H = [1, 0]
        val s = (pp00 + rMeas).coerceAtLeast(1e-9)
        val k0 = pp00 / s
        val k1 = pp01 / s

        val innov = tbMeasC - tbPred
        tbEstC = tbPred + k0 * innov
        tAmbEstC = tambPred + k1 * innov

        // Joseph-form covariance update: P = (I - K H) P^- (I - K H)^T + K R K^T
        val omk0 = 1.0 - k0
        val newP00 = omk0 * omk0 * pp00 + k0 * k0 * rMeas
        val newP01 = omk0 * (-k1 * pp00 + pp01) + k0 * k1 * rMeas
        val newP11 = k1 * k1 * pp00 - 2.0 * k1 * pp01 + pp11 + k1 * k1 * rMeas

        // Enforce strict positive semi-definiteness and variance ceiling
        p00 = newP00.coerceAtLeast(1e-6)
        p11 = newP11.coerceIn(1e-6, 25.0)
        val maxOffDiag = 0.999999 * sqrt(p00 * p11)
        p01 = newP01.coerceIn(-maxOffDiag, maxOffDiag)
        // Include irreducible uncalibrated R_th / P_self model variance (~0.75 K 1-sigma -> 0.56 K^2)
        varianceAmbC2 = (p11 + 0.56).coerceAtMost(25.0)

        return tAmbEstC
    }
}

/**
 * Complementary Sensor Fusion Filter combining:
 * 1. Fast Acoustic Phase Interferometry deltaT steps (high-pass transient authority)
 * 2. Slow Thermal-RC Kalman ambient estimate (low-frequency drift anchor)
 * 3. Optional Hardware Ambient Thermistor (TYPE_AMBIENT_TEMPERATURE)
 *
 * Includes relock re-anchoring and smooth effectiveR blending to eliminate step discontinuities
 * across acoustic unlock/relock transitions.
 */
class SensorFusionFilter {

    data class FusionOutput(
        val deltaTC: Double,
        val ambientEstimateC: Double,
        val uncertainty95C: Double,
        val confidence0to100: Int,
        val acousticActive: Boolean,
        val hardwareThermistorActive: Boolean,
        val thermalRcActive: Boolean,
        val sensorConflict: Boolean = false,
        val multipathDetected: Boolean = false
    )

    private var initialized = false
    private var fusedAmbC = Double.NaN
    private var baselineAmbC = Double.NaN
    private var pAmb = 4.0
    private var wasAcousticActive = false
    private var acousticBlend = 0.0
    private var acousticOnlyDeltaC = 0.0
    private var acousticOnlyVarC2 = 0.04
    private var ambAtDropoutC = Double.NaN

    // How far the ambient may really have moved since the zero without being measured (C^2)
    private var unseenChangeVarC2 = 0.0
    private var unseenAtDropoutC2 = 0.0

    private companion object {
        const val RC_SETTLED_VAR_C2 = 1.0 // battery-model variance after roughly 15 minutes
        const val UNSEEN_CHANGE_C2_PER_SEC = 0.002 // about 1.1 K in 10 minutes without acoustics
        const val WIND_SIGMA_C = 1.20 // ~0.7 m/s of airflow along the acoustic path
        const val DRIFT_FREE_WALK_C2_PER_SEC = 1e-5
        const val PATH_GAIN_REL_SIGMA = 0.10 // uncalibrated mic spacing scales every deltaT
    }

    /**
     * Pull the absolute estimate towards [targetC]. The gap has two possible causes: the ambient really moved since
     * the zero, or the starting level was wrong. Each gets a share of the correction in proportion to its variance,
     * so learning the correct starting level does not show up as a temperature change.
     */
    private fun correctLevel(gain: Double, targetC: Double, changeVarC2: Double, levelVarC2: Double) {
        val correction = gain * (targetC - fusedAmbC)
        fusedAmbC += correction
        baselineAmbC += correction * (levelVarC2 / (levelVarC2 + changeVarC2).coerceAtLeast(1e-9))
    }

    private fun gainVarC2(deltaC: Double): Double =
        if (deltaC.isFinite()) (PATH_GAIN_REL_SIGMA * deltaC).let { it * it } else 0.0

    /** Ambient change to apply this tick; a drift-free step may cover the time the channel was closed. */
    private fun acousticStep(stepC: Double, driftFree: Boolean, spansGap: Boolean): Double = when {
        driftFree && (wasAcousticActive || spansGap) -> stepC.coerceIn(-30.0, 30.0)
        !wasAcousticActive -> 0.0 // first valid frame after unlock: re-anchor without a jump
        else -> stepC.coerceIn(-1.6, 1.6)
    }

    fun reset() {
        initialized = false
        fusedAmbC = Double.NaN
        baselineAmbC = Double.NaN
        pAmb = 4.0
        wasAcousticActive = false
        acousticBlend = 0.0
        acousticOnlyDeltaC = 0.0
        acousticOnlyVarC2 = 0.04
        ambAtDropoutC = Double.NaN
        unseenChangeVarC2 = 0.0
        unseenAtDropoutC2 = 0.0
    }

    /** Zero the relative deltaT baseline at the current fused ambient estimate. */
    fun zeroDeltaT() {
        if (initialized && fusedAmbC.isFinite()) {
            baselineAmbC = fusedAmbC
        }
        acousticOnlyDeltaC = 0.0
        acousticOnlyVarC2 = 0.04
        ambAtDropoutC = Double.NaN
        unseenChangeVarC2 = 0.0
        unseenAtDropoutC2 = 0.0
    }

    /** Anchor absolute ambient estimate to a user-provided reference thermometer reading. */
    fun anchorToReference(refTempC: Double) {
        if (!refTempC.isFinite()) return
        val clamped = refTempC.coerceIn(-20.0, 60.0)
        fusedAmbC = clamped
        baselineAmbC = clamped
        pAmb = 0.25
        initialized = true
        wasAcousticActive = false
        acousticOnlyDeltaC = 0.0
        acousticOnlyVarC2 = 0.04
        ambAtDropoutC = Double.NaN
        unseenChangeVarC2 = 0.0
        unseenAtDropoutC2 = 0.0
    }

    fun update(
        dtSec: Double,
        rcAmbientC: Double,
        rcVarianceC2: Double,
        acousticDeltaStepC: Double,
        acousticSnrDb: Double,
        acousticGateOpen: Boolean,
        hwAmbientC: Double?,
        isCharging: Boolean,
        motionRegime: DeviceMotionRegime,
        minutesSinceCal: Double,
        isDualMicDifferential: Boolean = false,
        windDetected: Boolean = false,
        referenceAnchored: Boolean = false,
        acousticAbsoluteC: Double = Double.NaN,
        acousticAbsVarianceC2: Double = 0.64,
        multipathDetected: Boolean = false,
        hasHwHumidity: Boolean = false,
        batteryCrossCheckAmbC: Double = Double.NaN,
        /**
         * 1-sigma random error of a drift-free acoustic deltaT (dual-mic delay tracker). When finite,
         * [acousticDeltaStepC] is trusted across gaps and during wind; NaN keeps the mono CW behaviour.
         */
        acousticSigmaC: Double = Double.NaN,
        /** [acousticDeltaStepC] is measured from the last reading before the acoustic channel dropped out. */
        acousticStepSpansGap: Boolean = false
    ): FusionOutput {
        val driftFree = acousticSigmaC.isFinite()
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.05, 60.0) else 0.5
        val rcValid = rcAmbientC.isFinite()
        val hwValid = hwAmbientC != null && hwAmbientC.isFinite()
        val minAcousticSnr = if (isDualMicDifferential) 10.0 else 14.0
        val acousticUsable = acousticGateOpen &&
            (!windDetected || driftFree) &&
            acousticDeltaStepC.isFinite() &&
            acousticSnrDb.isFinite() &&
            acousticSnrDb >= minAcousticSnr
        val acAbsRailed = acousticUsable &&
            acousticAbsoluteC.isFinite() &&
            (acousticAbsoluteC <= -19.5 || acousticAbsoluteC >= 55.0)
        val acAbsCandidate = acousticUsable &&
            !multipathDetected &&
            acousticAbsoluteC.isFinite() &&
            acousticAbsoluteC > -19.5 &&
            acousticAbsoluteC < 55.0

        val baseAcVar = if (acousticAbsVarianceC2.isFinite()) acousticAbsVarianceC2.coerceIn(0.25, 6.0) else 0.64
        val rRcSafe = if (rcVarianceC2.isFinite()) rcVarianceC2.coerceIn(0.56, 16.0) else 4.0

        val crossCheckRef = when {
            hwValid -> hwAmbientC!!
            rcValid -> rcAmbientC
            batteryCrossCheckAmbC.isFinite() -> batteryCrossCheckAmbC
            else -> Double.NaN
        }
        val crossCheckTol = when {
            hwValid -> 2.5
            rcValid -> maxOf(4.5, 2.5 * sqrt(rRcSafe + baseAcVar))
            else -> 6.0
        }

        var sensorConflict = false
        var conflictDeltaC = 0.0
        var acAbsValid = acAbsCandidate
        if (acAbsRailed) {
            sensorConflict = true
            conflictDeltaC = maxOf(conflictDeltaC, 8.0)
            acAbsValid = false
        }
        if (acAbsValid && crossCheckRef.isFinite()) {
            val diff = abs(acousticAbsoluteC - crossCheckRef)
            if (diff > crossCheckTol) {
                sensorConflict = true
                conflictDeltaC = maxOf(conflictDeltaC, diff)
                acAbsValid = false
            }
        }
        if (acAbsValid && initialized && fusedAmbC.isFinite()) {
            val priorTol = maxOf(4.5, 3.0 * sqrt(pAmb + baseAcVar))
            val diff = abs(acousticAbsoluteC - fusedAmbC)
            if (diff > priorTol) {
                sensorConflict = true
                conflictDeltaC = maxOf(conflictDeltaC, diff)
                acAbsValid = false
            }
        }

        if (!initialized) {
            val seed = when {
                hwValid -> hwAmbientC!!
                acAbsValid -> acousticAbsoluteC
                rcValid -> rcAmbientC
                else -> Double.NaN
            }
            if (seed.isFinite()) {
                fusedAmbC = seed
                baselineAmbC = seed
                pAmb = when {
                    hwValid -> 0.25
                    acAbsValid -> baseAcVar
                    else -> rRcSafe.coerceIn(0.25, 9.0)
                }
                initialized = true
            }
        }

        if (!initialized) {
            // Pure Acoustic Relative-DeltaT mode (e.g., when Battery Thermal-RC is switched OFF)
            if (acousticUsable) {
                val safeStep = acousticStep(acousticDeltaStepC, driftFree, acousticStepSpansGap)
                acousticOnlyDeltaC += safeStep
                acousticOnlyVarC2 = if (driftFree) {
                    0.01 + acousticSigmaC * acousticSigmaC + gainVarC2(acousticOnlyDeltaC)
                } else {
                    val snrLin = Math.pow(10.0, (acousticSnrDb.coerceIn(minAcousticSnr, 45.0)) / 10.0)
                    val acousticNoiseVar = (0.04 / snrLin).coerceAtLeast(1e-4)
                    (acousticOnlyVarC2 + 0.002 * dt + acousticNoiseVar).coerceAtMost(4.0)
                }
                wasAcousticActive = true
                acousticBlend = 1.0
                val safeMin = if (minutesSinceCal.isFinite()) minutesSinceCal.coerceAtLeast(0.0) else 0.0
                val sigmaCal = if (isDualMicDifferential) {
                    (0.006 * safeMin).coerceAtMost(0.35)
                } else {
                    (0.015 * safeMin).coerceAtMost(0.80)
                }
                val sigmaHumidity = if (!hasHwHumidity) 0.25 else 0.0
                val sigmaMultipath = if (multipathDetected) 1.50 else 0.0
                val sigmaWind = if (windDetected) WIND_SIGMA_C else 0.0
                val sigmaConflict = if (sensorConflict) (0.35 * conflictDeltaC).coerceIn(1.5, 6.0) else 0.0
                val u95 = (1.96 * sqrt(
                    acousticOnlyVarC2 +
                        sigmaCal * sigmaCal +
                        sigmaHumidity * sigmaHumidity +
                        sigmaMultipath * sigmaMultipath +
                        sigmaWind * sigmaWind +
                        sigmaConflict * sigmaConflict
                )).coerceIn(0.15, 12.0)
                var conf = (100.0 - u95 * 14.0 + 12.0).toInt()
                if (multipathDetected) conf -= 25
                if (sensorConflict) conf -= 30
                val maxConf = if (sensorConflict || multipathDetected) 45 else 98
                conf = conf.coerceIn(5, maxConf)
                return FusionOutput(
                    deltaTC = acousticOnlyDeltaC,
                    ambientEstimateC = Double.NaN,
                    uncertainty95C = u95,
                    confidence0to100 = conf,
                    acousticActive = true,
                    hardwareThermistorActive = false,
                    thermalRcActive = false,
                    sensorConflict = sensorConflict,
                    multipathDetected = multipathDetected
                )
            }
            wasAcousticActive = false
            acousticBlend = 0.0
            return FusionOutput(
                deltaTC = Double.NaN,
                ambientEstimateC = Double.NaN,
                uncertainty95C = Double.NaN,
                confidence0to100 = 0,
                acousticActive = false,
                hardwareThermistorActive = false,
                thermalRcActive = false,
                sensorConflict = sensorConflict,
                multipathDetected = multipathDetected
            )
        }

        // Smooth blend factor [0, 1] avoids single-tick jumps on acoustic unlock/relock
        val targetBlend = if (acousticUsable) 1.0 else 0.0
        acousticBlend += 0.30 * (targetBlend - acousticBlend)

        // 1. Acoustic fast-transient prediction with relock re-anchor
        if (acousticUsable) {
            if (!wasAcousticActive && driftFree && acousticStepSpansGap && ambAtDropoutC.isFinite()) {
                // The gap step already contains whatever the battery channel inferred meanwhile
                fusedAmbC = ambAtDropoutC
                unseenChangeVarC2 = unseenAtDropoutC2
            }
            fusedAmbC += acousticStep(acousticDeltaStepC, driftFree, acousticStepSpansGap)
            if (driftFree) {
                pAmb += DRIFT_FREE_WALK_C2_PER_SEC * dt
                unseenChangeVarC2 += DRIFT_FREE_WALK_C2_PER_SEC * dt
            } else {
                val snrLin = Math.pow(10.0, (acousticSnrDb.coerceIn(minAcousticSnr, 45.0)) / 10.0)
                val acousticNoiseVar = (0.04 / snrLin).coerceAtLeast(1e-4)
                pAmb += (0.002 * dt) + acousticNoiseVar
                unseenChangeVarC2 += (0.002 * dt) + acousticNoiseVar
            }
            ambAtDropoutC = Double.NaN
        } else {
            if (wasAcousticActive) {
                ambAtDropoutC = fusedAmbC
                unseenAtDropoutC2 = unseenChangeVarC2
            }
            unseenChangeVarC2 += UNSEEN_CHANGE_C2_PER_SEC * dt
            // Smooth process-noise growth proportional to (1 - acousticBlend)
            pAmb += (0.002 + 0.013 * (1.0 - acousticBlend)) * dt
        }
        wasAcousticActive = acousticUsable
        val changeVarC2 = unseenChangeVarC2 + if (acousticUsable && driftFree) {
            acousticSigmaC * acousticSigmaC + gainVarC2(fusedAmbC - baselineAmbC)
        } else {
            0.0
        }

        // 2. Direct calibrated FMCW absolute acoustic T_amb update (gated against multipath, rails, RC & prior)
        if (acAbsValid) {
            val rAcAbs = baseAcVar * (2.5 / dt).coerceAtLeast(1.0)
            val k = pAmb / (pAmb + rAcAbs)
            correctLevel(k, acousticAbsoluteC, changeVarC2, baseAcVar)
            val absFloor = baseAcVar.coerceIn(0.25, 0.64)
            pAmb = ((1.0 - k) * pAmb).coerceAtLeast(absFloor)
        }

        // 3. Slow Thermal-RC measurement update (scaled by 10 s correlation time to prevent 2 Hz covariance collapse)
        if (rcValid) {
            val corrScale = (10.0 / dt).coerceAtLeast(1.0)
            val rcDivergence = if (fusedAmbC.isFinite()) abs(fusedAmbC - rcAmbientC) else 0.0
            // Drift-free acoustics already told the battery model about every change, so its level can be followed
            // directly. Mono phase does not, and needs protection from the lagging battery.
            val baseTrust = if (driftFree) 1.0 else 1.0 + 5.0 * acousticBlend
            val acousticTrustScale = when {
                acAbsValid -> 12.0
                rcDivergence > 4.0 -> {
                    val decay = ((rcDivergence - 4.0) / 4.0).coerceIn(0.0, 1.0)
                    baseTrust + decay * (2.0 - baseTrust)
                }
                else -> baseTrust
            }
            val effectiveR = rRcSafe * corrScale * acousticTrustScale
            val k = pAmb / (pAmb + effectiveR)
            // Without acoustics the battery is the only witness of a real change, so once its model has settled every
            // further correction counts as one.
            val levelVarC2 = if (acousticUsable && driftFree) rRcSafe else (rRcSafe - RC_SETTLED_VAR_C2).coerceAtLeast(0.0)
            correctLevel(k, rcAmbientC, changeVarC2, levelVarC2)
            val anchorFresh = referenceAnchored && rcDivergence <= 2.5
            val rcFloor = when {
                acAbsValid -> 0.25
                anchorFresh -> 0.25
                hwValid -> 0.49
                else -> rRcSafe // nothing else knows the level, so it cannot be better known than this
            }
            pAmb = ((1.0 - k) * pAmb).coerceAtLeast(rcFloor)
        }

        // 4. Optional Hardware Ambient Thermistor anchor (scaled by 2 s correlation time)
        if (hwValid) {
            val rHw = 0.16 * (2.0 / dt).coerceAtLeast(1.0) // ~0.4 K 1-sigma typical MEMS ambient sensor
            val k = pAmb / (pAmb + rHw)
            fusedAmbC += k * (hwAmbientC!! - fusedAmbC)
            pAmb = ((1.0 - k) * pAmb).coerceAtLeast(0.16) // >= 0.40 K 1-sigma MEMS floor
        }

        // Honest RSS 95% expanded uncertainty
        val sigmaChg = if (isCharging && !acAbsValid) 0.90 else 0.0
        val sigmaHand = when (motionRegime) {
            DeviceMotionRegime.STATIONARY_FLAT -> 0.0
            DeviceMotionRegime.HELD_IN_HAND -> if (acAbsValid) 0.35 else 0.85
            DeviceMotionRegime.IN_MOTION -> 0.60
        }
        val sigmaWind = if (windDetected) WIND_SIGMA_C else 0.0
        val varAcoustic = if (acousticUsable && driftFree) {
            acousticSigmaC * acousticSigmaC + gainVarC2(fusedAmbC - baselineAmbC)
        } else {
            0.0
        }
        val sigmaHumidity = if (acousticUsable && !hasHwHumidity) 0.25 else 0.0
        val sigmaMultipath = if (multipathDetected) 1.50 else 0.0
        val sigmaConflict = if (sensorConflict) (0.35 * conflictDeltaC).coerceIn(1.5, 6.0) else 0.0
        val sigmaCal = if (acousticUsable && !acAbsValid) {
            val safeMin = if (minutesSinceCal.isFinite()) minutesSinceCal.coerceAtLeast(0.0) else 0.0
            if (isDualMicDifferential) {
                (0.006 * safeMin).coerceAtMost(0.35)
            } else {
                (0.015 * safeMin).coerceAtMost(0.80)
            }
        } else {
            0.0
        }
        val u1Sigma = sqrt(
            pAmb +
                varAcoustic +
                sigmaChg * sigmaChg +
                sigmaHand * sigmaHand +
                sigmaWind * sigmaWind +
                sigmaHumidity * sigmaHumidity +
                sigmaMultipath * sigmaMultipath +
                sigmaConflict * sigmaConflict +
                sigmaCal * sigmaCal
        )
        val u95 = (1.96 * u1Sigma).coerceIn(0.15, 12.0)

        // Calibrated 0..100 confidence score mapped from uncertainty and active channels
        var conf = (100.0 - u95 * 14.0).toInt()
        if (acousticUsable) conf += if (acAbsValid) 16 else if (isDualMicDifferential) 14 else 10
        if (hwValid) conf += 10
        val rcDrift = if (rcValid && fusedAmbC.isFinite()) abs(fusedAmbC - rcAmbientC) else 0.0
        if (referenceAnchored && rcDrift <= 2.5) conf += 6
        if (isCharging && !acAbsValid) conf -= 18
        if (motionRegime != DeviceMotionRegime.STATIONARY_FLAT) conf -= 15
        if (windDetected) conf -= 20
        if (multipathDetected) conf -= 25
        if (sensorConflict) conf -= 30
        val maxConf = if (sensorConflict || multipathDetected) 45 else 98
        conf = conf.coerceIn(5, maxConf)

        val deltaT = if (fusedAmbC.isFinite() && baselineAmbC.isFinite()) {
            fusedAmbC - baselineAmbC
        } else {
            0.0
        }

        return FusionOutput(
            deltaTC = deltaT,
            ambientEstimateC = fusedAmbC,
            uncertainty95C = u95,
            confidence0to100 = conf,
            acousticActive = acousticUsable,
            hardwareThermistorActive = hwValid,
            thermalRcActive = rcValid,
            sensorConflict = sensorConflict,
            multipathDetected = multipathDetected
        )
    }
}
