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
}
