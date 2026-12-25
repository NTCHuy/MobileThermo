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

    @Test
    fun fusion_windDetectionGatesAcousticStepAndInflatesUncertainty() {
        val filter = SensorFusionFilter()
        repeat(4) {
            filter.update(
                dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
                acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 0.1, isDualMicDifferential = true, windDetected = false
            )
        }
        val calm = filter.update(
            dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.2, isDualMicDifferential = true, windDetected = false
        )
        val windy = filter.update(
            dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = +2.5, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.3, isDualMicDifferential = true, windDetected = true
        )
        assertFalse("Wind gust must gate acoustic update", windy.acousticActive)
        assertEquals(calm.deltaTC, windy.deltaTC, 0.15)
        assertTrue("Wind must inflate U_95 (${windy.uncertainty95C} > ${calm.uncertainty95C})", windy.uncertainty95C > calm.uncertainty95C + 0.5)
        assertTrue("Wind must reduce confidence", windy.confidence0to100 < calm.confidence0to100)
    }

    @Test
    fun fusion_dualMicLowersDriftUncertaintyAndReferenceAnchorRebasesCleanly() {
        val monoFilter = SensorFusionFilter()
        val dualFilter = SensorFusionFilter()

        val monoOut = monoFilter.update(
            dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 30.0, isDualMicDifferential = false
        )
        val dualOut = dualFilter.update(
            dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 30.0, isDualMicDifferential = true
        )
        assertTrue("Dual-mic differential should have lower drift U_95 after 30 min", dualOut.uncertainty95C < monoOut.uncertainty95C)

        dualFilter.anchorToReference(24.5)
        val anchored = dualFilter.update(
            dtSec = 0.5, rcAmbientC = 24.5, rcVarianceC2 = 1.0,
            acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.0, isDualMicDifferential = true, referenceAnchored = true
        )
        assertEquals(24.5, anchored.ambientEstimateC, 0.05)
        assertEquals(0.0, anchored.deltaTC, 0.05)
        assertTrue("Reference-anchored U_95 should be tighter than uncalibrated RC floor", anchored.uncertainty95C < 1.25)
    }

    @Test
    fun fusion_calibratedFmcwAbsoluteTempAnchorsAmbientEvenWhileChargingOrBattOff() {
        val filterNoRh = SensorFusionFilter()
        val filterWithRh = SensorFusionFilter()
        // BATT OFF (rcAmbientC = NaN) + charging = true, calibrated WIDE FMCW outputs 21.4 C
        var outNoRh = filterNoRh.update(
            dtSec = 0.5, rcAmbientC = Double.NaN, rcVarianceC2 = Double.NaN,
            acousticDeltaStepC = 0.0, acousticSnrDb = 24.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = true, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 5.0, isDualMicDifferential = true,
            acousticAbsoluteC = 21.4, acousticAbsVarianceC2 = 0.36
        )
        var outWithRh = filterWithRh.update(
            dtSec = 0.5, rcAmbientC = Double.NaN, rcVarianceC2 = Double.NaN,
            acousticDeltaStepC = 0.0, acousticSnrDb = 24.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = true, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 5.0, isDualMicDifferential = true,
            acousticAbsoluteC = 21.4, acousticAbsVarianceC2 = 0.36, hasHwHumidity = true
        )
        repeat(6) {
            outNoRh = filterNoRh.update(
                dtSec = 0.5, rcAmbientC = Double.NaN, rcVarianceC2 = Double.NaN,
                acousticDeltaStepC = 0.0, acousticSnrDb = 24.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = true, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 5.5, isDualMicDifferential = true,
                acousticAbsoluteC = 21.4, acousticAbsVarianceC2 = 0.36
            )
            outWithRh = filterWithRh.update(
                dtSec = 0.5, rcAmbientC = Double.NaN, rcVarianceC2 = Double.NaN,
                acousticDeltaStepC = 0.0, acousticSnrDb = 24.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = true, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 5.5, isDualMicDifferential = true,
                acousticAbsoluteC = 21.4, acousticAbsVarianceC2 = 0.36, hasHwHumidity = true
            )
        }
        assertTrue(outNoRh.acousticActive)
        assertEquals(21.4, outNoRh.ambientEstimateC, 0.15)
        assertTrue("Calibrated FMCW should maintain tight U_95 <= 1.35 C even without hw humidity, got ${outNoRh.uncertainty95C}", outNoRh.uncertainty95C <= 1.35)
        assertTrue("Hardware humidity should strictly lower U_95 (${outWithRh.uncertainty95C} < ${outNoRh.uncertainty95C})", outWithRh.uncertainty95C < outNoRh.uncertainty95C)
    }

    @Test
    fun fusion_rejects60CRailAndConflictingEchoAgainstBatteryEstimate() {
        for (badAcTemp in doubleArrayOf(60.0, 55.0, 14.0)) {
            val filter = SensorFusionFilter()
            repeat(4) {
                filter.update(
                    dtSec = 0.5, rcAmbientC = 20.5, rcVarianceC2 = 1.0,
                    acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
                    hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                    minutesSinceCal = 0.5, isDualMicDifferential = true
                )
            }
            var out = filter.update(
                dtSec = 0.5, rcAmbientC = 20.5, rcVarianceC2 = 1.0,
                acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 1.0, isDualMicDifferential = true,
                acousticAbsoluteC = badAcTemp, acousticAbsVarianceC2 = 0.64
            )
            repeat(19) {
                out = filter.update(
                    dtSec = 0.5, rcAmbientC = 20.5, rcVarianceC2 = 1.0,
                    acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
                    hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                    minutesSinceCal = 1.2, isDualMicDifferential = true,
                    acousticAbsoluteC = badAcTemp, acousticAbsVarianceC2 = 0.64
                )
            }
            assertTrue("Conflict must be flagged for bad acoustic reading $badAcTemp C", out.sensorConflict)
            assertTrue(
                "T_amb must stay near 20.5 C instead of following $badAcTemp C, got ${out.ambientEstimateC}",
                abs(out.ambientEstimateC - 20.5) < 1.5
            )
            assertTrue("Confidence must drop <= 45 on conflict, got ${out.confidence0to100}", out.confidence0to100 <= 45)
            assertTrue("U_95 must inflate > 2.5 C on conflict, got ${out.uncertainty95C}", out.uncertainty95C > 2.5)
        }
    }

    @Test
    fun fusion_rejectsMultipathFlaggedAbsoluteTempAndInflatesUncertainty() {
        val filter = SensorFusionFilter()
        repeat(4) {
            filter.update(
                dtSec = 0.5, rcAmbientC = 20.0, rcVarianceC2 = 1.0,
                acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 0.5, isDualMicDifferential = true
            )
        }
        var out = filter.update(
            dtSec = 0.5, rcAmbientC = 20.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 1.0, isDualMicDifferential = true,
            acousticAbsoluteC = 14.0, acousticAbsVarianceC2 = 0.64, multipathDetected = true
        )
        repeat(10) {
            out = filter.update(
                dtSec = 0.5, rcAmbientC = 20.0, rcVarianceC2 = 1.0,
                acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 1.2, isDualMicDifferential = true,
                acousticAbsoluteC = 14.0, acousticAbsVarianceC2 = 0.64, multipathDetected = true
            )
        }
        assertTrue(out.multipathDetected)
        assertEquals("Multipath-flagged 14 C must not drag T_amb from 20 C", 20.0, out.ambientEstimateC, 0.5)
        assertTrue("Multipath must inflate U_95 > 2.5 C, got ${out.uncertainty95C}", out.uncertainty95C > 2.5)
        assertTrue("Multipath must cap confidence <= 45, got ${out.confidence0to100}", out.confidence0to100 <= 45)
    }

    @Test
    fun fusion_uncalibratedAcousticDriftStaysAnchoredNearBatteryRc() {
        val filter = SensorFusionFilter()
        repeat(4) {
            filter.update(
                dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
                acousticDeltaStepC = 0.0, acousticSnrDb = 30.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 0.1, isDualMicDifferential = true
            )
        }
        var out = filter.update(
            dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
            acousticDeltaStepC = 0.25, acousticSnrDb = 30.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 0.2, isDualMicDifferential = true
        )
        repeat(39) {
            out = filter.update(
                dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
                acousticDeltaStepC = 0.25, acousticSnrDb = 30.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 0.5, isDualMicDifferential = true
            )
        }
        // Raw unanchored sum would be 22.0 + 40 * 0.25 = 32.0 C; soft RC pullback must limit runaway
        assertTrue("Expected soft RC pullback below 30.0 C, got ${out.ambientEstimateC}", out.ambientEstimateC < 30.0)
    }

    @Test
    fun fusion_disabledBatteryWithoutCrossCheckDoesNotFalseConflictWithWideFmcw() {
        val filter = SensorFusionFilter()
        var out = filter.update(
            dtSec = 0.5, rcAmbientC = Double.NaN, rcVarianceC2 = Double.NaN,
            acousticDeltaStepC = 0.0, acousticSnrDb = 26.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = true, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 2.0, isDualMicDifferential = true,
            acousticAbsoluteC = 22.0, acousticAbsVarianceC2 = 0.64,
            batteryCrossCheckAmbC = Double.NaN
        )
        repeat(4) {
            out = filter.update(
                dtSec = 0.5, rcAmbientC = Double.NaN, rcVarianceC2 = Double.NaN,
                acousticDeltaStepC = 0.0, acousticSnrDb = 26.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = true, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 2.5, isDualMicDifferential = true,
                acousticAbsoluteC = 22.0, acousticAbsVarianceC2 = 0.64,
                batteryCrossCheckAmbC = Double.NaN
            )
        }
        assertFalse("Disabled charging battery must not falsely conflict with clean WIDE FMCW", out.sensorConflict)
        assertEquals(22.0, out.ambientEstimateC, 0.2)
        assertTrue("Confidence should not be conflict-capped when BATT is OFF, got ${out.confidence0to100}", out.confidence0to100 > 60)
    }

    /**
     * Phone in a room that warms by [stepK] over one minute. The battery follows the real thermal physics with a
     * 25% R_th error; the acoustic channel is drift-free. Returns the displayed deltaT at the end.
     */
    private fun warmRoom(stepK: Double, minutesAfter: Int, blindFromSec: Double = -1.0, blindToSec: Double = -1.0): Double {
        val dt = 0.5
        val power = 1.2
        val rc = ThermalRcKalmanEstimator(nominalRthKPerW = 4.2, nominalTauSec = 900.0)
        val filter = SensorFusionFilter()
        var battery = 22.0 + 5.25 * power
        var last = Double.NaN
        var lastUsable = false
        var pendingStep = 0.0
        var out: SensorFusionFilter.FusionOutput? = null
        val ticks = ((600.0 + 60.0 + minutesAfter * 60.0) / dt).toInt()
        for (i in 0 until ticks) {
            val t = i * dt
            val truth = stepK * ((t - 600.0) / 60.0).coerceIn(0.0, 1.0)
            battery += dt / 900.0 * (22.0 + truth + 5.25 * power - battery)
            val usable = !(t >= blindFromSec && t < blindToSec)
            val step = if (usable) (if (last.isFinite()) truth - last else 0.0) else Double.NaN
            val amb = rc.update(
                tbMeasC = Math.round(battery * 10.0) / 10.0, pSelfW = power, dtSec = dt, isCharging = false,
                motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                knownAmbientStepC = pendingStep, ambientTracked = usable
            )
            pendingStep = if (step.isFinite()) step else 0.0
            out = filter.update(
                dtSec = dt, rcAmbientC = amb, rcVarianceC2 = rc.varianceAmbC2,
                acousticDeltaStepC = step, acousticSnrDb = 30.0, acousticGateOpen = usable,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 1.0, isDualMicDifferential = true,
                acousticSigmaC = 0.1, acousticStepSpansGap = usable && !lastUsable && last.isFinite()
            )
            if (usable) last = truth
            lastUsable = usable
            if (t == 595.0) filter.zeroDeltaT()
        }
        return out!!.deltaTC
    }

    @Test
    fun fusion_batteryDoesNotEraseRealTemperatureChange() {
        // v1.0.6 read 0.92 K five minutes after a real +5 K change
        for (minutes in listOf(0, 1, 5, 30)) {
            assertEquals("+5 K after $minutes min", 5.0, warmRoom(5.0, minutes), 0.6)
        }
        assertEquals("-7 K after 10 min", -7.0, warmRoom(-7.0, 10), 0.8)
    }

    @Test
    fun fusion_changeWhileGateIsClosedIsRecovered() {
        assertEquals(5.0, warmRoom(5.0, 5, blindFromSec = 595.0, blindToSec = 680.0), 0.6)
    }

    @Test
    fun fusion_driftFreeAcousticStaysActiveInWindWithWiderUncertainty() {
        fun run(wind: Boolean): SensorFusionFilter.FusionOutput {
            val filter = SensorFusionFilter()
            var out: SensorFusionFilter.FusionOutput? = null
            repeat(6) {
                out = filter.update(
                    dtSec = 0.5, rcAmbientC = 22.0, rcVarianceC2 = 1.0,
                    acousticDeltaStepC = 0.2, acousticSnrDb = 30.0, acousticGateOpen = true,
                    hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                    minutesSinceCal = 0.1, isDualMicDifferential = true, windDetected = wind, acousticSigmaC = 0.1
                )
            }
            return out!!
        }
        val calm = run(wind = false)
        val windy = run(wind = true)
        assertTrue(windy.acousticActive)
        assertEquals(calm.deltaTC, windy.deltaTC, 1e-9)
        assertTrue(windy.uncertainty95C > calm.uncertainty95C + 0.5)
    }

    @Test
    fun fusion_correctingWrongStartingTemperatureIsNotShownAsChange() {
        // Room at 21 C, still air, but the battery model starts at 25 C and needs minutes to find the level
        for (acoustics in listOf(true, false)) {
            val filter = SensorFusionFilter()
            var rc = 25.0
            var out: SensorFusionFilter.FusionOutput? = null
            var minutes = 0.0
            repeat(600) { i ->
                rc += 0.5 / 80.0 * (21.0 - rc)
                val rcVar = 0.56 + 5.7 * kotlin.math.exp(-i * 0.5 / 80.0)
                minutes += 0.5 / 60.0
                out = filter.update(
                    dtSec = 0.5, rcAmbientC = rc, rcVarianceC2 = rcVar,
                    acousticDeltaStepC = if (acoustics) 0.0 else Double.NaN, acousticSnrDb = 40.0, acousticGateOpen = acoustics,
                    hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                    minutesSinceCal = minutes, isDualMicDifferential = true,
                    acousticSigmaC = if (acoustics) 0.08 else Double.NaN
                )
                assertTrue("U95 must cover the wrong level at $i", out!!.uncertainty95C > abs(out!!.ambientEstimateC - 21.0))
            }
            assertEquals("level found", 21.0, out!!.ambientEstimateC, 0.6)
            assertTrue("still air shown as ${out!!.deltaTC} (acoustics=$acoustics)", abs(out!!.deltaTC) < if (acoustics) 0.25 else 1.5)
        }
    }

    @Test
    fun fusion_batteryOnlyModeStillShowsRealRoomChange() {
        val rc = ThermalRcKalmanEstimator(nominalRthKPerW = 4.6, nominalTauSec = 920.0)
        val filter = SensorFusionFilter()
        val zeroTick = 30 * 120
        var battery = 22.0 + 4.6 * 0.7
        var reported = battery
        var deltaC = Double.NaN
        for (i in 0..zeroTick + 50 * 120) {
            val room = if (i > zeroTick) 27.0 else 22.0
            battery += 0.5 / 920.0 * (room + 4.6 * 0.7 - battery)
            if (i % 120 == 0) reported = Math.round(battery * 10.0) / 10.0
            val amb = rc.update(reported, 0.7, 0.5, false, DeviceMotionRegime.STATIONARY_FLAT)
            if (i == zeroTick) filter.zeroDeltaT()
            deltaC = filter.update(
                dtSec = 0.5, rcAmbientC = amb, rcVarianceC2 = rc.varianceAmbC2,
                acousticDeltaStepC = Double.NaN, acousticSnrDb = 0.0, acousticGateOpen = false,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 1.0
            ).deltaTC
        }
        assertTrue("+5 K in the room read as $deltaC after 50 min", deltaC > 3.4 && deltaC < 5.5)
    }

    @Test
    fun fusion_dropoutWhileBatterySettlesDoesNotBakePhantomDeltaT() {
        val filter = SensorFusionFilter()
        // 1. Lock in still air (true room = 21 C, battery RC starts wrong at 25 C)
        repeat(10) {
            filter.update(
                dtSec = 0.5, rcAmbientC = 25.0, rcVarianceC2 = 4.56,
                acousticDeltaStepC = 0.0, acousticSnrDb = 35.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 0.1, isDualMicDifferential = true, acousticSigmaC = 0.08
            )
        }
        // 2. 120 s pickup dropout while RC settles from 25 C toward 21 C in still air
        for (i in 0 until 240) {
            val t = i * 0.5
            val rc = 21.0 + 4.0 * kotlin.math.exp(-t / 60.0)
            val rcVar = 0.56 + 4.0 * kotlin.math.exp(-t / 60.0)
            filter.update(
                dtSec = 0.5, rcAmbientC = rc, rcVarianceC2 = rcVar,
                acousticDeltaStepC = Double.NaN, acousticSnrDb = Double.NaN, acousticGateOpen = false,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.HELD_IN_HAND,
                minutesSinceCal = (5.0 + t) / 60.0, isDualMicDifferential = true, acousticSigmaC = Double.NaN
            )
        }
        // 3. Relock in still air (true gap step = 0.0 K): deltaT must not jump and learned level must stay
        val relock = filter.update(
            dtSec = 0.5, rcAmbientC = 21.5, rcVarianceC2 = 1.1,
            acousticDeltaStepC = 0.0, acousticSnrDb = 35.0, acousticGateOpen = true,
            hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
            minutesSinceCal = 2.1, isDualMicDifferential = true,
            acousticSigmaC = 0.08, acousticStepSpansGap = true
        )
        assertTrue("Relock in still air must not spike deltaT, got ${relock.deltaTC}", abs(relock.deltaTC) < 0.25)
        assertTrue("Relock must keep learned ambient level near 22 C, got ${relock.ambientEstimateC}", relock.ambientEstimateC < 23.0)

        var settled = relock
        repeat(360) {
            settled = filter.update(
                dtSec = 0.5, rcAmbientC = 21.0, rcVarianceC2 = 0.8,
                acousticDeltaStepC = 0.0, acousticSnrDb = 35.0, acousticGateOpen = true,
                hwAmbientC = null, isCharging = false, motionRegime = DeviceMotionRegime.STATIONARY_FLAT,
                minutesSinceCal = 5.0, isDualMicDifferential = true, acousticSigmaC = 0.08
            )
        }
        assertEquals(21.0, settled.ambientEstimateC, 0.3)
        assertTrue("Still air 3 min after relock must remain near 0 deltaT, got ${settled.deltaTC}", abs(settled.deltaTC) < 0.25)
    }
}
