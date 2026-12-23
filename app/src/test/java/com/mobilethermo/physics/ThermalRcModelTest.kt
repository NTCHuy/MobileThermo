package com.mobilethermo.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt
import kotlin.math.abs

class ThermalRcModelTest {

    /** Continuous-time 4th-order Runge-Kutta (RK4) step for C_th * dT_b/dt = -(T_b - T_amb)/R_th + P_self. */
    private fun rk4ThermalStep(
        tb: Double,
        tAmb: Double,
        pSelfW: Double,
        rTh: Double,
        tau: Double,
        dt: Double
    ): Double {
        fun deriv(tVal: Double): Double = (-(tVal - tAmb) + rTh * pSelfW) / tau
        val k1 = deriv(tb)
        val k2 = deriv(tb + 0.5 * dt * k1)
        val k3 = deriv(tb + 0.5 * dt * k2)
        val k4 = deriv(tb + dt * k3)
        return tb + (dt / 6.0) * (k1 + 2.0 * k2 + 2.0 * k3 + k4)
    }

    @Test
    fun batteryCurrentNormalizer_handlesOemUnitsAndLowCurrentIdleEdgeCases() {
        // Standard AOSP microamps (discharging)
        val uA = BatteryCurrentNormalizer.normalizeToDischargeMa(-850_000L, BatteryChargeState.DISCHARGING)
        assertNotNull(uA)
        assertTrue(uA!!.detectedMicroAmps)
        assertEquals(850.0, uA.dischargeMa, 0.1)

        // Low-current idle AOSP microamps (5,000 uA = 5.0 mA; must NOT be misclassified as 5,000 mA!)
        val idleUa = BatteryCurrentNormalizer.normalizeToDischargeMa(-5_000L, BatteryChargeState.DISCHARGING)
        assertNotNull(idleUa)
        assertTrue(idleUa!!.detectedMicroAmps)
        assertEquals(5.0, idleUa.dischargeMa, 0.01)

        // Legacy OEM milliamps
        val mA = BatteryCurrentNormalizer.normalizeToDischargeMa(-850L, BatteryChargeState.DISCHARGING)
        assertNotNull(mA)
        assertFalse(mA!!.detectedMicroAmps)
        assertEquals(850.0, mA.dischargeMa, 0.1)

        // Explicit forceMicroAmps override for ultra-low sleep current (200 uA = 0.2 mA)
        val forcedUa = BatteryCurrentNormalizer.normalizeToDischargeMa(
            rawValue = -200L,
            chargeState = BatteryChargeState.DISCHARGING,
            forceMicroAmps = true
        )
        assertNotNull(forcedUa)
        assertTrue(forcedUa!!.detectedMicroAmps)
        assertEquals(0.2, forcedUa.dischargeMa, 0.001)

        // Charging yields negative discharge current, FULL yields 0.0
        val chg = BatteryCurrentNormalizer.normalizeToDischargeMa(1_200_000L, BatteryChargeState.CHARGING)
        assertEquals(-1200.0, chg!!.dischargeMa, 0.1)
        val full = BatteryCurrentNormalizer.normalizeToDischargeMa(100_000L, BatteryChargeState.FULL)
        assertEquals(0.0, full!!.dischargeMa, 1e-6)
        val zero = BatteryCurrentNormalizer.normalizeToDischargeMa(0L, BatteryChargeState.DISCHARGING)
        assertEquals(0.0, zero!!.dischargeMa, 1e-6)

        // Sentinel values return null
        assertNull(BatteryCurrentNormalizer.normalizeToDischargeMa(Int.MIN_VALUE.toLong(), BatteryChargeState.DISCHARGING))
        assertNull(BatteryCurrentNormalizer.normalizeToDischargeMa(Long.MIN_VALUE, BatteryChargeState.DISCHARGING))
    }

    @Test
    fun thermalRcKalman_convergesAgainstContinuousRk4PlantStep() {
        val rTh = 4.2
        val tau = 900.0
        val est = ThermalRcKalmanEstimator(nominalRthKPerW = rTh, nominalTauSec = tau)

        var tbTrue = 27.0
        val pSelf = 1.0
        val dt = 1.0

        // 1. Steady state at T_amb = 22.8 C (T_b = 27.0 C). The past load is unknown at the start, so the estimate
        // begins about 2 C too high; its uncertainty must cover that until the level is found.
        repeat(1800) {
            tbTrue = rk4ThermalStep(tbTrue, 22.8, pSelf, rTh, tau, dt)
            est.update(tbTrue, pSelf, dt, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT)
            assertTrue("U95 at $it s", 1.96 * sqrt(est.varianceAmbC2) > abs(est.tAmbEstC - 22.8))
        }
        assertEquals(22.8, est.tAmbEstC, 0.5)

        // 2. Ambient step to 27.8 C (+5.0 C) one minute after launch, integrated via continuous RK4
        est.reset()
        repeat(60) {
            tbTrue = rk4ThermalStep(tbTrue, 22.8, pSelf, rTh, tau, dt)
            est.update(tbTrue, pSelf, dt, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT)
        }
        repeat(900) {
            tbTrue = rk4ThermalStep(tbTrue, 27.8, pSelf, rTh, tau, dt)
            est.update(tbTrue, pSelf, dt, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT)
        }
        assertTrue("Expected convergence toward 27.8 C, got ${est.tAmbEstC}", est.tAmbEstC > 26.5 && est.tAmbEstC < 29.0)
        assertTrue("Variance must stay strictly positive and bounded", est.varianceAmbC2 in 1e-6..25.0)
    }

    @Test
    fun thermalRcKalman_chargingInflatesVarianceAndHandlesNaNAndReset() {
        val estIdle = ThermalRcKalmanEstimator()
        val estChg = ThermalRcKalmanEstimator()
        repeat(120) {
            estIdle.update(30.0, 1.0, 1.0, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT)
            estChg.update(34.0, 2.2, 1.0, isCharging = true, motionRegime = DeviceMotionRegime.HELD_IN_HAND)
        }
        assertTrue(
            "Charging/hand variance (${estChg.varianceAmbC2}) must exceed idle (${estIdle.varianceAmbC2})",
            estChg.varianceAmbC2 > estIdle.varianceAmbC2
        )

        val beforeNaN = estIdle.tAmbEstC
        val afterNaN = estIdle.update(Double.NaN, 1.0, 1.0, false, DeviceMotionRegime.STATIONARY_FLAT)
        assertEquals(beforeNaN, afterNaN, 1e-9)

        estIdle.reset()
        assertTrue(estIdle.tAmbEstC.isNaN())
    }

    @Test
    fun thermalRcKalman_suppressesShortTermThermistorQuantizationDrift() {
        val est = ThermalRcKalmanEstimator()
        val t0 = est.update(21.5, 0.41, 0.5, isCharging = false, motionRegime = DeviceMotionRegime.IN_MOTION)
        // Simulate a 0.2 C battery thermistor step-down over 22 seconds (44 ticks at 0.5 s)
        var latest = t0
        for (i in 1..44) {
            val tb = (21.5 - 0.2 * (i / 44.0)).coerceAtLeast(21.3)
            latest = est.update(tb, 0.41, 0.5, isCharging = false, motionRegime = DeviceMotionRegime.IN_MOTION)
        }
        val drift = kotlin.math.abs(latest - t0)
        assertTrue("Expected < 1.0 C drift from 0.2 C battery step, got $drift C", drift < 1.0)
    }

    @Test
    fun thermalRcKalman_boundsColdStartFastChargeAndPreservesHandRth() {
        val estFastCharge = ThermalRcKalmanEstimator(nominalRthKPerW = 4.6, nominalTauSec = 920.0)
        val initAmb = estFastCharge.update(
            tbMeasC = 34.0,
            pSelfW = 7.0,
            dtSec = 0.5,
            isCharging = true,
            motionRegime = DeviceMotionRegime.STATIONARY_FLAT
        )
        // Must not subtract 4.6 * 7.0 = 32.2 C and initialize at 1.8 C indoors
        assertTrue("Expected bounded cold-start fast-charge T_amb >= 27 C, got $initAmb", initAmb >= 27.0)
        assertTrue("Expected inflated charging variance >= 9.0, got ${estFastCharge.varianceAmbC2}", estFastCharge.varianceAmbC2 >= 9.0)

        val estFlat = ThermalRcKalmanEstimator(nominalRthKPerW = 4.2, nominalTauSec = 900.0)
        val estHand = ThermalRcKalmanEstimator(nominalRthKPerW = 4.2, nominalTauSec = 900.0)
        val flatInit = estFlat.update(30.0, 1.0, 0.5, false, DeviceMotionRegime.STATIONARY_FLAT)
        val handInit = estHand.update(30.0, 1.0, 0.5, false, DeviceMotionRegime.HELD_IN_HAND)
        assertEquals("HELD_IN_HAND must not artificially shrink R_th", flatInit, handInit, 1e-6)
    }

    /** Real phones refresh the battery temperature about once a minute; the app polls it twice a second. */
    private class PolledBattery(val tracker: BatteryEquilibriumTracker, val refreshSec: Double = 64.0) {
        var t = 0.0
        var seq = 0L
        private var held = Double.NaN
        private var lastRefresh = Double.NEGATIVE_INFINITY

        fun run(seconds: Double, discharging: Boolean = true, flat: Boolean = true, tempC: (Double) -> Double): BatteryStability {
            var state = BatteryStability.SETTLING
            repeat((seconds * 2).toInt()) {
                if (t - lastRefresh >= refreshSec) {
                    held = Math.round(tempC(t) * 10.0) / 10.0
                    lastRefresh = t
                    seq++
                }
                state = tracker.update(t, held, seq, discharging, flat, isAdpfThrottled = false).stability
                t += 0.5
            }
            return state
        }
    }

    @Test
    fun batteryEquilibriumTracker_locksOnlyWhenFlatStillAndDischarging() {
        val battery = PolledBattery(BatteryEquilibriumTracker())
        assertEquals("cooling", BatteryStability.SETTLING, battery.run(300.0) { 34.0 - 0.01 * it })
        assertEquals("charging", BatteryStability.SETTLING, battery.run(300.0, discharging = false) { 31.0 })
        assertEquals("flat, idle and discharging", BatteryStability.LOCKED, battery.run(300.0) { 31.0 })
        assertEquals("picked up", BatteryStability.SETTLING, battery.run(0.5, flat = false) { 31.0 })
    }

    @Test
    fun batteryEquilibriumTracker_waitBetweenUpdatesIsNotMistakenForSteady() {
        // 0.3 C/min cooling, seen as 60 s of silence and then a step
        val battery = PolledBattery(BatteryEquilibriumTracker())
        repeat(20) {
            assertEquals(BatteryStability.SETTLING, battery.run(30.0) { t -> 30.0 - 0.005 * t })
        }
        // A perfectly steady phone also needs several updates before it may lock
        val steady = PolledBattery(BatteryEquilibriumTracker())
        assertEquals(BatteryStability.SETTLING, steady.run(100.0) { 25.0 })
        assertEquals(BatteryStability.LOCKED, steady.run(60.0) { 25.0 })
    }

    @Test
    fun batteryReadingGuard_newestReadingAlwaysWins() {
        // A Redmi Note 13 delivers an old 35.8 C and right after it the true value. The first test APK rejected the
        // second one and kept showing 35.8 C.
        for (withSequence in listOf(true, false)) {
            val guard = BatteryReadingGuard()
            fun check(sec: Double, tempC: Double, sequence: Int) =
                guard.check(sec, tempC, if (withSequence) sequence else BatteryReadingGuard.NO_SEQUENCE)
            assertEquals(BatteryReadingGuard.Verdict.ACCEPT, check(0.0, 35.8, 12))
            assertEquals(BatteryReadingGuard.Verdict.RESTART, check(0.01, 26.3, 4_810))
            assertEquals(BatteryReadingGuard.Verdict.ACCEPT, check(83.0, 26.0, 4_811))
            assertEquals(BatteryReadingGuard.Verdict.ACCEPT, check(147.0, 25.8, 4_812))
            // Fast charging warms by 2 C per minute and must not restart anything
            assertEquals(BatteryReadingGuard.Verdict.ACCEPT, check(207.0, 27.8, 4_813))
            // Even an implausible new reading is used at once
            assertEquals(BatteryReadingGuard.Verdict.RESTART, check(208.0, 40.0, 4_814))
        }
    }

    @Test
    fun batteryReadingGuard_ignoresOldReadingDeliveredAfterNewOne() {
        val guard = BatteryReadingGuard()
        assertEquals(BatteryReadingGuard.Verdict.ACCEPT, guard.check(0.0, 26.3, 4_810))
        assertEquals(BatteryReadingGuard.Verdict.OUTDATED, guard.check(0.01, 35.8, 12))
        assertEquals(BatteryReadingGuard.Verdict.ACCEPT, guard.check(64.0, 26.2, 4_811))
        // A repeated delivery of the current update is fine
        assertEquals(BatteryReadingGuard.Verdict.ACCEPT, guard.check(65.0, 26.2, 4_811))
        // The old reading that differs only a little must not become the starting point either
        val close = BatteryReadingGuard()
        assertEquals(BatteryReadingGuard.Verdict.ACCEPT, close.check(0.0, 27.5, 12))
        assertEquals(BatteryReadingGuard.Verdict.RESTART, close.check(0.01, 26.3, 4_810))
    }

    @Test
    fun startingGuess_ignoresLaunchPowerAndCoversTheRoom() {
        // Redmi Note 13 after 45 minutes of rest: battery 21.6 C, launch power 2.9 W. The app once started at 11.6 C.
        val rested = ThermalRcKalmanEstimator(nominalRthKPerW = 4.6, nominalTauSec = 920.0)
        val spike = rested.update(21.6, 2.94, 0.5, false, DeviceMotionRegime.STATIONARY_FLAT)
        assertEquals("a rested battery is close to the room", 21.0, spike, 2.0)
        // The same reading at low power gives the same guess
        val calm = ThermalRcKalmanEstimator(nominalRthKPerW = 4.6, nominalTauSec = 920.0)
        assertEquals(spike, calm.update(21.6, 0.3, 0.5, false, DeviceMotionRegime.STATIONARY_FLAT), 1e-9)
        // Power and battery temperature of the first minutes of that session
        val session = listOf(
            Triple(2.0, 2.5, 21.6), Triple(15.0, 1.3, 21.6), Triple(29.0, 0.65, 21.6),
            Triple(64.0, 0.65, 22.2), Triple(64.0, 0.65, 22.4), Triple(10.0, 0.6, 22.6)
        )
        for ((seconds, powerW, batteryC) in session) {
            repeat((seconds * 2).toInt()) {
                rested.update(batteryC, powerW, 0.5, false, DeviceMotionRegime.STATIONARY_FLAT)
                assertEquals("room temperature", 21.0, rested.tAmbEstC, 2.0)
            }
        }
    }
}
