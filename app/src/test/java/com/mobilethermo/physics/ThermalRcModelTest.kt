package com.mobilethermo.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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

        // 1. Steady state at T_amb = 22.8 C (T_b = 27.0 C)
        repeat(60) {
            tbTrue = rk4ThermalStep(tbTrue, 22.8, pSelf, rTh, tau, dt)
            est.update(tbTrue, pSelf, dt, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT)
        }
        assertEquals(22.8, est.tAmbEstC, 0.35)

        // 2. Ambient step to 27.8 C (+5.0 C) integrated via continuous RK4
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

    @Test
    fun batteryEquilibriumTracker_locksOnlyWhenFlatStillAndDischarging() {
        val tracker = BatteryEquilibriumTracker()
        var t = 0.0

        // 1. Rapidly cooling battery (-0.01 C/s = -0.6 C/min) -> stays SETTLING
        var res = tracker.update(t, 34.0, isDischarging = true, isStillFlat = true, isAdpfThrottled = false)
        repeat(60) {
            t += 0.5
            res = tracker.update(t, 34.0 - 0.01 * t, isDischarging = true, isStillFlat = true, isAdpfThrottled = false)
        }
        assertEquals(BatteryStability.SETTLING, res.stability)

        // 2. Flat temperature while charging -> stays SETTLING
        repeat(80) {
            t += 0.5
            res = tracker.update(t, 31.0, isDischarging = false, isStillFlat = true, isAdpfThrottled = false)
        }
        assertEquals(BatteryStability.SETTLING, res.stability)

        // 3. Flat temperature while discharging & stationary flat for >= 35 s -> transitions to LOCKED
        repeat(80) {
            t += 0.5
            res = tracker.update(t, 31.0, isDischarging = true, isStillFlat = true, isAdpfThrottled = false)
        }
        assertEquals("Expected LOCKED after sustained flat discharging stillness", BatteryStability.LOCKED, res.stability)

        // 4. Phone picked up (not flat) -> immediately drops back to SETTLING
        t += 0.5
        res = tracker.update(t, 31.0, isDischarging = true, isStillFlat = false, isAdpfThrottled = false)
        assertEquals(BatteryStability.SETTLING, res.stability)
    }
}
