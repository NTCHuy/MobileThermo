package com.mobilethermo.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SensorFusionTest {

    @Test
    fun fusion_tracksFastAcousticTransientWithinTightBounds() {
        val filter = SensorFusionFilter()
        repeat(4) {
            filter.update(
                dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
                acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 0.1
            )
        }
        val out = filter.update(
            dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = +1.2, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.2
        )
        assertTrue(out.acousticActive)
        assertEquals(1.2, out.deltaTC, 0.15)
    }

    @Test
    fun fusion_maintainsDeltaTContinuityAcrossAcousticUnlockAndRelock() {
        val filter = SensorFusionFilter()
        // 1. Establish locked baseline and +0.8 C acoustic rise
        repeat(6) {
            filter.update(
                dtSec = 0.5, rcAmbientC = 23.0, rcVarianceC2 = 1.0,
                acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 0.1
            )
        }
        val preOutage = filter.update(
            dtSec = 0.5, rcAmbientC = 23.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = +0.8, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.2
        )

        // 2. Multi-tick motion outage with huge bogus acoustic spikes (+5.0 C)
        var duringOutage = preOutage
        repeat(4) {
            duringOutage = filter.update(
                dtSec = 0.5, rcAmbientC = 23.0, rcVarianceC2 = 1.0,
                acousticDeltaStepC = +5.0, acousticSnrDb = 30.0, acousticGateOpen = false,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.IN_MOTION,
                minutesSinceCal = 0.3
            )
            assertFalse(duringOutage.acousticActive)
        }

        // 3. Relock with a nonzero stale step (+2.0 C) -> relock re-anchor must suppress jump!
        val relock = filter.update(
            dtSec = 0.5, rcAmbientC = 23.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = +2.0, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.4
        )
        assertTrue(relock.acousticActive)
        assertTrue(
            "Relock step discontinuity detected: ${relock.deltaTC} vs ${duringOutage.deltaTC}",
            abs(relock.deltaTC - duringOutage.deltaTC) < 0.25
        )
    }

    @Test
    fun fusion_zeroDeltaTResetsRelativeReadingWithoutChangingAmbientEstimate() {
        val filter = SensorFusionFilter()
        repeat(4) {
            filter.update(
                dtSec = 0.5, rcAmbientC = 24.0, rcVarianceC2 = 1.0,
                acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 0.1
            )
        }
        val shifted = filter.update(
            dtSec = 0.5, rcAmbientC = 24.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = +1.5, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.2
        )
        assertTrue(shifted.deltaTC > 1.2)
        val ambBeforeZero = shifted.ambientEstimateC

        filter.zeroDeltaT()
        val afterZero = filter.update(
            dtSec = 0.5, rcAmbientC = ambBeforeZero, rcVarianceC2 = 1.0,
            acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.0
        )
        assertEquals(0.0, afterZero.deltaTC, 1e-4)
        assertEquals(ambBeforeZero, afterZero.ambientEstimateC, 0.05)
    }

    @Test
    fun fusion_uncertaintyAndConfidenceReflectOperatingConditionsWithFiniteOutputs() {
        val idealFilter = SensorFusionFilter()
        val worstFilter = SensorFusionFilter()

        val ideal = idealFilter.update(
            dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 0.5,
            acousticDeltaStepC = 0.0, acousticSnrDb = 35.0, acousticGateOpen = true,
            hwAmbientC = 22.0, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.0
        )
        val worst = worstFilter.update(
            dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 4.0,
            acousticDeltaStepC = Double.NaN, acousticSnrDb = Double.NaN, acousticGateOpen = false,
            hwAmbientC = null, isCharging = true, motionRegime = DeviceMotionRegime.HELD_IN_HAND,
            minutesSinceCal = 30.0
        )
        assertTrue(ideal.deltaTC.isFinite() && ideal.ambientEstimateC.isFinite() && ideal.uncertainty95C.isFinite())
        assertTrue(worst.deltaTC.isFinite() && worst.ambientEstimateC.isFinite() && worst.uncertainty95C.isFinite())
        assertTrue(ideal.uncertainty95C < worst.uncertainty95C)
        assertTrue(ideal.confidence0to100 > worst.confidence0to100)
    }

    @Test
    fun sensorFusion_pureAcousticModeWorksWhenBatteryThermalRcDisabled() {
        val fusion = SensorFusionFilter()
        // First acoustic frame anchors at 0.0 (relock re-anchor), T_amb stays NaN
        val f0 = fusion.update(
            dtSec = 0.5,
            rcAmbientC = Double.NaN,
            rcVarianceC2 = Double.NaN,
            acousticDeltaStepC = 0.4,
            acousticSnrDb = 30.0,
            acousticGateOpen = true,
            hwAmbientC = null,
            isCharging = false,
            motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.0
        )
        org.junit.Assert.assertTrue(f0.acousticActive)
        org.junit.Assert.assertFalse(f0.thermalRcActive)
        org.junit.Assert.assertTrue(f0.ambientEstimateC.isNaN())
        org.junit.Assert.assertEquals(0.0, f0.deltaTC, 1e-6)

        // Subsequent acoustic steps accumulate relative deltaT cleanly with zero battery input
        val f1 = fusion.update(
            dtSec = 0.5,
            rcAmbientC = Double.NaN,
            rcVarianceC2 = Double.NaN,
            acousticDeltaStepC = 0.35,
            acousticSnrDb = 30.0,
            acousticGateOpen = true,
            hwAmbientC = null,
            isCharging = false,
            motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.5
        )
        org.junit.Assert.assertEquals(0.35, f1.deltaTC, 1e-6)
        org.junit.Assert.assertTrue(f1.ambientEstimateC.isNaN())
        org.junit.Assert.assertTrue(f1.uncertainty95C.isFinite())
    }

    @Test
    fun sensorFusion_preventsCovarianceCollapseUnderRepeated2HzBatteryRcPolling() {
        val fusion = SensorFusionFilter()
        var out = fusion.update(
            dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = Double.NaN, acousticSnrDb = Double.NaN, acousticGateOpen = false,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.0
        )
        repeat(120) {
            out = fusion.update(
                dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
                acousticDeltaStepC = Double.NaN, acousticSnrDb = Double.NaN, acousticGateOpen = false,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 1.0
            )
        }
        // Uncalibrated battery-RC alone must not collapse U_95 below realistic ~1.35 C floor
        assertTrue("Expected honest battery-RC U_95 >= 1.35 C, got ${out.uncertainty95C}", out.uncertainty95C >= 1.35)
    }
}
