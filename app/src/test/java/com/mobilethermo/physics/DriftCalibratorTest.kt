package com.mobilethermo.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriftCalibratorTest {

    @Test
    fun calibrator_recoversExactLinearDriftSlopeOver5MinuteWindow() {
        val calibrator = DriftCalibrator()
        val startMs = 10_000L
        val trueSlopeCPerSec = -0.0025 // -0.15 C/min steady downward drift
        calibrator.start(CalibrationDepth.MIN_5, startMs, acousticMode = true)
        assertTrue(calibrator.isRunning)

        var result: CalibrationResult? = null
        // 500 ms ticks across 300 seconds = 600 ticks
        for (i in 0..600) {
            val tSec = i * 0.5
            val nowMs = startMs + (i * 500L)
            val y = 0.04 + trueSlopeCPerSec * tSec
            result = calibrator.recordTick(nowMs, sampleValueC = y, isStationary = true)
            if (i < 600) assertNull(result)
        }

        assertNotNull(result)
        assertFalse(calibrator.isRunning)
        assertEquals(CalibrationDepth.MIN_5, result!!.depth)
        assertTrue(result.acousticMode)
        assertEquals(trueSlopeCPerSec, result.driftRateCPerSec, 1e-6)
        assertEquals(0.0, result.residualSigmaC, 1e-6)
        assertEquals(601, result.sampleCount)
    }

    @Test
    fun calibrator_ignoresMotionSpikesDuringSoak() {
        val calibrator = DriftCalibrator()
        val startMs = 1_000L
        val trueSlopeCPerSec = 0.001 // +0.06 C/min
        calibrator.start(CalibrationDepth.MIN_1, startMs, acousticMode = false)

        var result: CalibrationResult? = null
        for (i in 0..120) {
            val tSec = i * 0.5
            val nowMs = startMs + (i * 500L)
            val isMoving = (i in 40..50)
            val sample = if (isMoving) 12.5 else (trueSlopeCPerSec * tSec)
            result = calibrator.recordTick(nowMs, sampleValueC = sample, isStationary = !isMoving)
        }

        assertNotNull(result)
        assertEquals(trueSlopeCPerSec, result!!.driftRateCPerSec, 1e-6)
        assertEquals(110, result.sampleCount)
    }

    @Test
    fun calibrator_clampsExtremeSlopesAndFormatsCountdownCleanly() {
        val calibrator = DriftCalibrator(maxAbsDriftCPerSec = 0.02)
        val startMs = 0L
        calibrator.start(CalibrationDepth.MIN_1, startMs, acousticMode = true)
        assertEquals("01:00", DriftCalibrator.formatRemaining(calibrator.remainingSec(0L)))
        assertEquals("00:30", DriftCalibrator.formatRemaining(calibrator.remainingSec(30_000L)))

        var result: CalibrationResult? = null
        for (i in 0..120) {
            val tSec = i * 0.5
            result = calibrator.recordTick(i * 500L, sampleValueC = 0.5 * tSec, isStationary = true)
        }
        assertNotNull(result)
        assertEquals(0.02, result!!.driftRateCPerSec, 1e-9)
    }

    @Test
    fun calibrator_rejectsInsufficientStationarySamplesWithoutSavingCompletedResult() {
        val calibrator = DriftCalibrator(minSamplesForSlope = 10)
        calibrator.start(CalibrationDepth.MIN_1, 0L, acousticMode = true)
        var result: CalibrationResult? = null
        // Phone moving throughout the soak -> only 3 stationary samples collected
        for (i in 0..120) {
            result = calibrator.recordTick(
                nowElapsedMs = i * 500L,
                sampleValueC = 0.1 * i,
                isStationary = (i < 3)
            )
        }
        assertNull("Insufficient stationary samples must not return a calibration result", result)
        assertNull("completedResult must remain null on failed soak", calibrator.completedResult)
        assertFalse(calibrator.isRunning)
    }

    @Test
    fun calibrationResult_tapersLongTermDriftExtrapolationSmoothly() {
        val res = CalibrationResult(
            depth = CalibrationDepth.MIN_5,
            driftRateCPerSec = -0.002,
            residualSigmaC = 0.01,
            sampleCount = 600,
            acousticMode = true
        )
        val earlyStep = res.taperedDriftStepC(dtSec = 1.0, elapsedSinceCalSec = 0.0)
        val lateStep = res.taperedDriftStepC(dtSec = 1.0, elapsedSinceCalSec = 900.0)
        assertEquals(-0.002, earlyStep, 1e-9)
        assertTrue("Drift step must decay exponentially over time", kotlin.math.abs(lateStep) < kotlin.math.abs(earlyStep) * 0.1)

        // Cumulative offset stays bounded by driftRate * tau even after hours
        val asymptotic = res.taperedCumulativeOffsetC(elapsedSinceCalSec = 36_000.0)
        assertEquals(-0.002 * 300.0, asymptotic, 1e-4)
    }
}
