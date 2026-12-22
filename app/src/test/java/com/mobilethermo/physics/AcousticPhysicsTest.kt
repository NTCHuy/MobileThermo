package com.mobilethermo.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

class AcousticPhysicsTest {

    private val fs = 48_000
    private val fc = 18_000.0
    private val pathL = 0.14
    private val blockN = 4_800 // 100 ms

    private fun synthSineBlock(
        freqHz: Double,
        startSample: Long,
        n: Int,
        phaseRad: Double,
        amp: Double = 0.5
    ): DoubleArray {
        val omega = 2.0 * PI * freqHz / fs
        return DoubleArray(n) { k ->
            val tIdx = (startSample + k).toDouble()
            amp * cos(omega * tIdx + phaseRad)
        }
    }

    @Test
    fun cramerSpeedOfSound_matchesStandard20C50RH() {
        val c = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        assertEquals(343.9851, c, 0.001)
        val dcdt = CramerAcoustics.dcDtConstantComposition(tempC = 20.0, rhFraction = 0.50)
        assertEquals(0.5858, dcdt, 0.0005)

        val sPhi = CramerAcoustics.phaseSensitivityRadPerK(pathLengthM = 0.14, freqHz = 18_000.0, refTempC = 20.0)
        assertEquals(0.07839, sPhi, 0.0005)
        val spanK = CramerAcoustics.unambiguousSpanK(pathLengthM = 0.14, freqHz = 18_000.0, refTempC = 20.0)
        assertEquals(80.15, spanK, 0.15)
    }

    @Test
    fun cramerSpeedOfSound_humiditySensitivityAt20C() {
        val c0 = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.0)
        val c50 = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        val c100 = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 1.0)
        assertTrue(c100 > c50 && c50 > c0)
        assertEquals(0.6274, c50 - c0, 0.005)
    }

    @Test
    fun cramerAcoustics_clampsOutOfRangeInputsSafely() {
        val cLow = CramerAcoustics.speedOfSoundMps(tempC = -999.0, rhFraction = -5.0, pressurePa = 10.0)
        val cHigh = CramerAcoustics.speedOfSoundMps(tempC = 999.0, rhFraction = 5.0, pressurePa = 999_999.0)
        assertTrue(cLow.isFinite() && cLow > 250.0)
        assertTrue(cHigh.isFinite() && cHigh < 450.0)
    }

    @Test
    fun cramerAcoustics_handlesNaNInputsSafely() {
        assertTrue(CramerAcoustics.waterVaporMoleFraction(Double.NaN, Double.NaN, Double.NaN).isFinite())
        assertTrue(CramerAcoustics.speedOfSoundMps(Double.NaN, Double.NaN, Double.NaN).isFinite())
        assertEquals(0.0, CramerAcoustics.deltaTFromPhaseShiftRad(0.1, Double.NaN, 18_000.0), 1e-9)
        assertEquals(0.0, CramerAcoustics.deltaTFromPhaseShiftRad(0.1, 0.14, Double.NaN), 1e-9)
        assertTrue(CramerAcoustics.deltaTFromPhaseShiftRad(0.08, 0.14, 18_000.0, refTempC = Double.NaN).isFinite())
        assertEquals(0.0, CramerAcoustics.wrapPhaseRad(Double.NaN), 1e-9)
        assertEquals(0.0, CramerAcoustics.phaseSensitivityRadPerK(Double.NaN, 18_000.0), 1e-9)
    }

    @Test
    fun lockInDemodulator_recoversPositive1CShift() {
        verifyDeltaT(targetDeltaC = +1.0, tolC = 0.05)
    }

    @Test
    fun lockInDemodulator_recoversNegative2_5CShift() {
        verifyDeltaT(targetDeltaC = -2.5, tolC = 0.08)
    }

    @Test
    fun lockInDemodulator_zeroShiftStaysNearZero() {
        verifyDeltaT(targetDeltaC = 0.0, tolC = 0.01)
    }

    private fun verifyDeltaT(targetDeltaC: Double, tolC: Double) {
        val demod = LockInDemodulator(sampleRateHz = fs, carrierHz = fc)
        var samplePos = 0L

        // Baseline settling blocks (phase = 0.25 rad)
        val basePhase = 0.25
        repeat(8) {
            val blk = synthSineBlock(fc, samplePos, blockN, basePhase)
            samplePos += blockN
            demod.processBlock(blk)
        }
        demod.zeroBaseline()
        // Consume zero request on next baseline block
        run {
            val blk = synthSineBlock(fc, samplePos, blockN, basePhase)
            samplePos += blockN
            demod.processBlock(blk)
        }

        // Apply exact Cramer phase shift for targetDeltaC
        val expectedPhi = CramerAcoustics.expectedPhaseShiftRad(
            deltaTC = targetDeltaC,
            pathLengthM = pathL,
            freqHz = fc,
            refTempC = 20.0
        )
        val recovered = mutableListOf<Double>()
        repeat(15) {
            val blk = synthSineBlock(fc, samplePos, blockN, basePhase + expectedPhi)
            samplePos += blockN
            val res = demod.processBlock(blk)
            assertTrue("Expected lock, SNR=${res.snrDb}", res.isLocked)
            val dt = CramerAcoustics.deltaTFromPhaseShiftRad(
                deltaPhiRad = res.deltaPhaseFromZeroRad,
                pathLengthM = pathL,
                freqHz = fc,
                refTempC = 20.0
            )
            if (it >= 8) recovered.add(dt)
        }
        val meanRecovered = recovered.average()
        assertEquals(targetDeltaC, meanRecovered, tolC)
    }

    @Test
    fun lockInDemodulator_unwrapsPositiveAndNegativeAcrossPiBoundary() {
        val demod = LockInDemodulator(sampleRateHz = fs, carrierHz = fc)
        var samplePos = 0L
        var phase = 2.6

        // Prime at 2.6 rad
        repeat(12) {
            demod.processBlock(synthSineBlock(fc, samplePos, blockN, phase))
            samplePos += blockN
        }
        val startUnwrapped = demod.processBlock(synthSineBlock(fc, samplePos, blockN, phase)).unwrappedPhaseRad
        samplePos += blockN

        // Step positively across +pi to +4.2 rad
        repeat(8) {
            phase += 0.20
            repeat(10) {
                demod.processBlock(synthSineBlock(fc, samplePos, blockN, phase))
                samplePos += blockN
            }
        }
        val peakUnwrapped = demod.processBlock(synthSineBlock(fc, samplePos, blockN, phase)).unwrappedPhaseRad
        samplePos += blockN
        assertEquals(1.60, peakUnwrapped - startUnwrapped, 0.02)

        // Now step negatively back across +pi -> 2.6 rad
        repeat(8) {
            phase -= 0.20
            repeat(10) {
                demod.processBlock(synthSineBlock(fc, samplePos, blockN, phase))
                samplePos += blockN
            }
        }
        val endUnwrapped = demod.processBlock(synthSineBlock(fc, samplePos, blockN, phase)).unwrappedPhaseRad
        assertEquals(0.0, endUnwrapped - startUnwrapped, 0.02)
    }

    @Test
    fun lockInDemodulator_preservesPhasePrecisionAfter10MSamples() {
        // Test wrapped phase accumulator over >10,000,000 samples (2,100 blocks x 4,800 samples)
        val demod = LockInDemodulator(sampleRateHz = fs, carrierHz = fc)
        val block = DoubleArray(blockN)
        val dOmega = 2.0 * PI * fc / fs
        var synthPhase = 0.35
        var lastResult: LockInDemodulator.FrameResult? = null

        val totalBlocks = 2_100 // 10,080,000 samples (~3.5 min at 48 kHz)
        for (b in 0 until totalBlocks) {
            for (k in 0 until blockN) {
                block[k] = 0.5 * cos(synthPhase)
                synthPhase += dOmega
                if (synthPhase >= 2.0 * PI) synthPhase -= 2.0 * PI
            }
            lastResult = demod.processBlock(block)
        }
        val res = lastResult!!
        assertTrue("Expected lock after 10M+ samples, SNR=${res.snrDb}", res.isLocked)
        assertTrue("Expected SNR > 40 dB, got ${res.snrDb}", res.snrDb > 40.0)
        assertEquals(0.35, res.unwrappedPhaseRad, 1e-4)
        assertTrue(abs(res.deltaPhaseFromZeroRad) < 1e-4)
    }

    @Test
    fun lockInDemodulator_silentSignalFailsLockWithExactMinus100dB() {
        val demod = LockInDemodulator(sampleRateHz = fs, carrierHz = fc)
        val res = demod.processBlock(DoubleArray(blockN))
        assertFalse(res.isLocked)
        assertEquals(-100.0, res.snrDb, 1e-6)
    }

    @Test
    fun lockInDemodulator_rejectsUnderrunPhaseJumpWithoutPermanentStep() {
        val demod = LockInDemodulator(sampleRateHz = fs, carrierHz = fc)
        var samplePos = 0L
        val basePhase = 0.25
        repeat(8) {
            demod.processBlock(synthSineBlock(fc, samplePos, blockN, basePhase))
            samplePos += blockN
        }
        demod.zeroBaseline()
        demod.processBlock(synthSineBlock(fc, samplePos, blockN, basePhase))
        samplePos += blockN

        // Simulate a 1-sample audio underrun (~2.36 rad step) flagged externally
        demod.markExternalGlitch()
        val glitchRes = demod.processBlock(synthSineBlock(fc, samplePos, blockN, basePhase + 2.36))
        samplePos += blockN
        assertTrue(glitchRes.glitchRejected)
        assertEquals(0.0, glitchRes.deltaPhaseFromZeroRad, 0.05)

        // Subsequent steady blocks at the shifted clock phase remain anchored near 0
        val afterRes = demod.processBlock(synthSineBlock(fc, samplePos, blockN, basePhase + 2.36))
        assertEquals(0.0, afterRes.deltaPhaseFromZeroRad, 0.08)
    }

    @Test
    fun lockInDemodulator_rejectsSuddenMultipathAmplitudeJump() {
        val demod = LockInDemodulator(sampleRateHz = fs, carrierHz = fc)
        var samplePos = 0L
        val basePhase = 0.4
        repeat(10) {
            demod.processBlock(synthSineBlock(fc, samplePos, blockN, basePhase, amp = 0.5))
            samplePos += blockN
        }
        demod.zeroBaseline()
        demod.processBlock(synthSineBlock(fc, samplePos, blockN, basePhase, amp = 0.5))
        samplePos += blockN

        // Nearby object/hand doubles carrier amplitude and shifts phase by 0.6 rad
        val mpRes = demod.processBlock(synthSineBlock(fc, samplePos, blockN, basePhase + 0.6, amp = 0.95))
        assertTrue(mpRes.glitchRejected)
        assertEquals(0.0, mpRes.deltaPhaseFromZeroRad, 0.05)
    }

    @Test
    fun lockInDemodulator_zeroBaselineAdvancesMonotonicGenerationAndReusesPcmBuffer() {
        val demod = LockInDemodulator(sampleRateHz = fs, carrierHz = fc)
        var samplePos = 0L
        val pcm = ShortArray(blockN)
        val omega = 2.0 * PI * fc / fs

        fun fillPcm(phaseRad: Double) {
            for (k in 0 until blockN) {
                val s = 0.5 * cos(omega * (samplePos + k).toDouble() + phaseRad)
                pcm[k] = (s * 32767.0).toInt().toShort()
            }
            samplePos += blockN
        }

        fillPcm(0.2)
        val r0 = demod.processPcm16(pcm)
        assertEquals(0, r0.zeroGen)

        val gen1 = demod.zeroBaseline()
        assertEquals(1, gen1)
        fillPcm(0.2)
        val r1 = demod.processPcm16(pcm)
        assertEquals(1, r1.zeroGen)
        assertEquals(0.0, r1.deltaPhaseFromZeroRad, 1e-6)
    }

    @Test
    fun cramerAcoustics_exactNonlinearInversionRecoversLargeDeltaTAndAbsoluteTemp() {
        val phiPlus = CramerAcoustics.expectedPhaseShiftRad(
            deltaTC = +15.0, pathLengthM = pathL, freqHz = fc, refTempC = 20.0
        )
        val dtPlus = CramerAcoustics.deltaTFromPhaseShiftRad(
            deltaPhiRad = phiPlus, pathLengthM = pathL, freqHz = fc, refTempC = 20.0
        )
        assertEquals(+15.0, dtPlus, 1e-4)

        val phiMinus = CramerAcoustics.expectedPhaseShiftRad(
            deltaTC = -15.0, pathLengthM = pathL, freqHz = fc, refTempC = 20.0
        )
        val dtMinus = CramerAcoustics.deltaTFromPhaseShiftRad(
            deltaPhiRad = phiMinus, pathLengthM = pathL, freqHz = fc, refTempC = 20.0
        )
        assertEquals(-15.0, dtMinus, 1e-4)

        val c25 = CramerAcoustics.speedOfSoundMps(tempC = 25.0, rhFraction = 0.60)
        val tRecovered = CramerAcoustics.tempFromSpeedOfSoundC(c25, rhFraction = 0.60)
        assertEquals(25.0, tRecovered, 1e-3)
    }

    @Test
    fun lockInDemodulator_dualMicDifferentialCancelsTxPhaseJumpsAndRecoversDeltaT() {
        val demod = LockInDemodulator(sampleRateHz = fs, carrierHz = fc)
        var samplePos = 0L
        val baseDiffPhi = -1.10 // arbitrary constant differential phase at T0
        val txJumps = doubleArrayOf(0.0, 1.7, -2.4, 0.9, 2.9, -1.3, 0.4, -0.8)

        // Baseline settling with wild per-block TX phase jumps (simulating underruns / clock drift)
        for (i in 0 until 8) {
            val txPhi = txJumps[i % txJumps.size]
            val nearBlk = synthSineBlock(fc, samplePos, blockN, txPhi, amp = 0.60)
            val farBlk = synthSineBlock(fc, samplePos, blockN, txPhi + baseDiffPhi, amp = 0.30)
            samplePos += blockN
            val res = demod.processStereoBlock(farBlk, nearBlk, blockN, invertDifferential = false)
            assertTrue(res.isLocked)
            assertTrue(res.isDifferential)
            assertTrue(res.stereoSeparated)
        }
        demod.zeroBaseline()
        run {
            val txPhi = 2.1
            val nearBlk = synthSineBlock(fc, samplePos, blockN, txPhi, amp = 0.60)
            val farBlk = synthSineBlock(fc, samplePos, blockN, txPhi + baseDiffPhi, amp = 0.30)
            samplePos += blockN
            demod.processStereoBlock(farBlk, nearBlk, blockN, invertDifferential = false)
        }

        // Apply exact Cramer +2.0 K differential phase shift while TX keeps jumping arbitrarily
        val expectedPhi = CramerAcoustics.expectedPhaseShiftRad(
            deltaTC = +2.0, pathLengthM = pathL, freqHz = fc, refTempC = 20.0
        )
        val recovered = mutableListOf<Double>()
        for (i in 0 until 14) {
            val txPhi = txJumps[(i + 3) % txJumps.size]
            val nearBlk = synthSineBlock(fc, samplePos, blockN, txPhi, amp = 0.60)
            val farBlk = synthSineBlock(fc, samplePos, blockN, txPhi + baseDiffPhi + expectedPhi, amp = 0.30)
            samplePos += blockN
            val res = demod.processStereoBlock(farBlk, nearBlk, blockN, invertDifferential = false)
            assertTrue("Expected stereo differential lock, SNR=${res.snrDb}", res.isLocked)
            assertFalse("TX phase jumps must not trigger glitch in differential mode", res.glitchRejected)
            val dt = CramerAcoustics.deltaTFromPhaseShiftRad(
                deltaPhiRad = res.deltaPhaseFromZeroRad,
                pathLengthM = pathL,
                freqHz = fc,
                refTempC = 20.0
            )
            if (i >= 7) recovered.add(dt)
        }
        assertEquals(+2.0, recovered.average(), 0.05)
    }

    @Test
    fun lockInDemodulator_dualMicDetectsMonoDuplicatedHal() {
        val demod = LockInDemodulator(sampleRateHz = fs, carrierHz = fc)
        val dup = synthSineBlock(fc, 0L, blockN, 0.3, amp = 0.5)
        val res = demod.processStereoBlock(dup, dup.copyOf(), blockN)
        assertTrue(res.isLocked)
        assertFalse("Identical L/R channels must be flagged as non-separated mono HAL", res.stereoSeparated)
    }

    @Test
    fun lockInDemodulator_windDetectorDistinguishesTurbulentWindFromCoherentNoise() {
        val demod = LockInDemodulator(sampleRateHz = fs, carrierHz = fc)
        val omegaC = 2.0 * PI * fc / fs
        val omegaLf = 2.0 * PI * 60.0 / fs

        // 1. Coherent distant 60 Hz rumble (in-phase on both mics) + separated 18 kHz carrier -> NOT wind
        val leftCoherent = DoubleArray(blockN) { k ->
            0.25 * cos(omegaC * k - 1.2) + 0.08 * cos(omegaLf * k)
        }
        val rightCoherent = DoubleArray(blockN) { k ->
            0.50 * cos(omegaC * k) + 0.08 * cos(omegaLf * k)
        }
        val resCoherent = demod.processStereoBlock(leftCoherent, rightCoherent, blockN)
        assertTrue(resCoherent.stereoSeparated)
        assertFalse("Coherent distant low-frequency sound must not trigger wind flag", resCoherent.windDetected)

        // 2. Uncorrelated turbulent low-frequency wind buffeting on L vs R -> windDetected == true
        val leftWind = DoubleArray(blockN) { k ->
            0.25 * cos(omegaC * k - 1.2) + 0.09 * cos(2.0 * PI * 37.0 * k / fs)
        }
        val rightWind = DoubleArray(blockN) { k ->
            0.50 * cos(omegaC * k) + 0.09 * cos(2.0 * PI * 89.0 * k / fs + 1.1)
        }
        val resWind = demod.processStereoBlock(leftWind, rightWind, blockN)
        assertTrue(resWind.stereoSeparated)
        assertTrue("Uncorrelated low-frequency wind buffeting must trigger wind flag", resWind.windDetected)
    }

    @Test
    fun stereoSweepAnalyzer_identifiesOrientationGroupDelayAndPenalizesMultipathBin() {
        val c0 = CramerAcoustics.speedOfSoundMps(20.0, 0.50)
        val trueDiffL = 0.14
        val freqs = doubleArrayOf(
            14_000.0, 15_000.0, 16_000.0, 17_000.0, 17_500.0, 18_000.0,
            18_500.0, 19_000.0, 19_500.0, 20_000.0, 20_500.0
        )

        fun buildProbes(rightIsFar: Boolean, corruptFreqHz: Double? = null): List<StereoBinProbe> {
            val probeDemod = LockInDemodulator(sampleRateHz = fs, carrierHz = 18_000.0)
            return freqs.mapIndexed { idx, f ->
                probeDemod.setCarrierFreq(f)
                val txPhi = (idx * 1.37) % (2.0 * PI) // arbitrary TX phase per hop
                val airPhaseLag = -2.0 * PI * f * trueDiffL / c0
                val extraMultipathPhase = if (corruptFreqHz != null && abs(f - corruptFreqHz) < 1.0) 2.2 else 0.0
                val ampFar = if (corruptFreqHz != null && abs(f - corruptFreqHz) < 1.0) 0.42 else 0.30
                val nearBlk = synthSineBlock(f, 0L, blockN, txPhi, amp = 0.60)
                val farBlk = synthSineBlock(f, 0L, blockN, txPhi + airPhaseLag + extraMultipathPhase, amp = ampFar)
                if (rightIsFar) {
                    probeDemod.probeStereoBin(nearBlk, farBlk, blockN)
                } else {
                    probeDemod.probeStereoBin(farBlk, nearBlk, blockN)
                }
            }
        }

        // Case A: L is far (invertDifferential = false), multipath corrupts 18.0 kHz
        val summaryL = StereoSweepAnalyzer.analyze(buildProbes(rightIsFar = false, corruptFreqHz = 18_000.0), soundSpeedMps = c0)
        assertTrue(summaryL.stereoConfirmed)
        assertFalse("Expected L=far -> invertDifferential=false", summaryL.invertDifferential)
        assertEquals(trueDiffL, summaryL.estimatedPathLengthM, 0.02)
        assertTrue("Expected coherent group delay, got ${summaryL.groupDelayCoherence}", summaryL.groupDelayCoherence > 0.70)
        assertTrue("Expected multipath-corrupted 18 kHz bin to be avoided", abs(summaryL.bestFreqHz - 18_000.0) > 100.0)

        // Case B: R is far (invertDifferential = true)
        val summaryR = StereoSweepAnalyzer.analyze(buildProbes(rightIsFar = true), soundSpeedMps = c0)
        assertTrue(summaryR.stereoConfirmed)
        assertTrue("Expected R=far -> invertDifferential=true", summaryR.invertDifferential)
        assertEquals(trueDiffL, summaryR.estimatedPathLengthM, 0.005)
        assertTrue(summaryR.groupDelayCoherence > 0.98)
    }
}
