package com.mobilethermo.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class FmcwChirpProcessorTest {

    private val fs = 48_000

    /**
     * Exact continuous-time periodic fractional delay via FFT phase shift
     * (zero amplitude roll-off and zero group-delay distortion up to Nyquist).
     */
    private fun periodicFractionalDelay(wave: DoubleArray, delaySamples: Double): DoubleArray {
        val n = wave.size
        val re = wave.copyOf()
        val im = DoubleArray(n)
        Radix2Fft.transform(re, im, inverse = false)
        val half = n / 2
        for (k in 1 until half) {
            val ang = -2.0 * PI * k * delaySamples / n
            val c = cos(ang)
            val s = sin(ang)
            val rk = re[k]; val ik = im[k]
            re[k] = rk * c - ik * s
            im[k] = rk * s + ik * c

            val mk = n - k
            val rmk = re[mk]; val imk = im[mk]
            re[mk] = rmk * c + imk * s
            im[mk] = imk * c - rmk * s
        }
        Radix2Fft.transform(re, im, inverse = true)
        return re
    }

    private fun combineWeighted(vararg terms: Pair<Double, DoubleArray>): DoubleArray {
        val n = terms[0].second.size
        val out = DoubleArray(n)
        for ((w, arr) in terms) {
            for (i in 0 until n) out[i] += w * arr[i]
        }
        return out
    }

    @Test
    fun radix2Fft_roundTripRecoversExactSignal() {
        val n = 1024
        val orig = DoubleArray(n) { k -> cos(2.0 * PI * 13.0 * k / n) + 0.4 * sin(2.0 * PI * 71.0 * k / n) }
        val re = orig.copyOf()
        val im = DoubleArray(n)
        Radix2Fft.transform(re, im, inverse = false)
        Radix2Fft.transform(re, im, inverse = true)
        for (i in 0 until n) {
            assertEquals(orig[i], re[i], 1e-11)
            assertEquals(0.0, im[i], 1e-11)
        }
    }

    @Test
    fun fmcwSilent_recoversBeatFrequencyCalibratesDAndMeasuresAbsoluteAndDeltaTWithStructureLeakage() {
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.SILENT)
        val tx = proc.txWaveform
        val trueD = 0.150 // 15.0 cm STMDD
        val nearD = 0.030 // 3.0 cm speaker-to-near-mic
        val halOffset = 1357.3 // arbitrary non-integer HAL latency offset

        fun synthFrame(
            tempC: Double,
            rightIsFar: Boolean = true,
            structLeakAmp: Double = 0.12
        ): Pair<DoubleArray, DoubleArray> {
            val c = CramerAcoustics.speedOfSoundMps(tempC = tempC, rhFraction = 0.50)
            val tauNearSamp = (nearD / c) * fs
            val tauFarSamp = ((nearD + trueD) / c) * fs
            val leakSig = periodicFractionalDelay(tx, halOffset)
            val nearAir = periodicFractionalDelay(tx, halOffset + tauNearSamp)
            val farAir = periodicFractionalDelay(tx, halOffset + tauFarSamp)
            val near = combineWeighted(0.70 to nearAir, structLeakAmp to leakSig)
            val far = combineWeighted(0.35 to farAir, (structLeakAmp * 0.5) to leakSig)
            return if (rightIsFar) near to far else far to near
        }

        // 1. Prime and calibrate at T_ref = 20.0 C
        var res20: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(10) {
            val (l, r) = synthFrame(tempC = 20.0, rightIsFar = true)
            res20 = proc.pushStereoBlock(l, r, nominalPathLengthM = 0.14)
        }
        val r20 = res20!!
        assertTrue("Expected SILENT FMCW lock, SNR=${r20.snrDb}", r20.isLocked)
        assertTrue("Expected rightIsFar=true", r20.rightIsFar)
        assertTrue(r20.stereoSeparated)

        val expectedBeat20 = (ChirpBand.SILENT.bandwidthHz * trueD) /
            (proc.durationSec * CramerAcoustics.speedOfSoundMps(20.0, 0.50))
        // In 6.5 kHz SILENT mode (Rayleigh limit c/B = 5.3 cm), the 3.0 cm near-mic brother peak
        // slightly pulls the raw beat peak by ~1 Hz; 1-point d_STMDD calibration absorbs this offset.
        assertEquals(expectedBeat20, r20.smoothedBeatFreqHz, 1.5)

        val calD = proc.calibratePathLengthM(r20.smoothedBeatFreqHz, refTempC = 20.0)
        assertEquals("Calibrated effective d_STMDD within 6 mm of geometric baseline", trueD, calD, 0.006)

        // Zero baseline at 20.0 C
        proc.zeroBaseline()
        run {
            val (l, r) = synthFrame(tempC = 20.0, rightIsFar = true)
            proc.pushStereoBlock(l, r, nominalPathLengthM = 0.14, calibratedPathLengthM = calD)
        }

        // 2. Step room temperature to 25.0 C (+5.0 K) and verify both absolute T_amb and isolated-peak phase deltaT
        var res25: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(24) {
            val (l, r) = synthFrame(tempC = 25.0, rightIsFar = true)
            res25 = proc.pushStereoBlock(l, r, nominalPathLengthM = 0.14, calibratedPathLengthM = calD)
        }
        val r25 = res25!!
        assertTrue(r25.isLocked)
        assertEquals("Absolute FMCW T_amb at 25 C", 25.0, r25.absoluteTempC, 0.8)

        val phaseDeltaT = CramerAcoustics.deltaTFromPhaseShiftRad(
            deltaPhiRad = r25.deltaPhaseFromZeroRad,
            pathLengthM = calD,
            freqHz = ChirpBand.SILENT.centerFreqHz,
            refTempC = 20.0
        )
        assertEquals("Isolated air-borne peak phase deltaT despite structure-borne leak", +5.0, phaseDeltaT, 0.50)
    }

    @Test
    fun fmcwWide_phaseWhitenedRecoversExactAbsoluteTempUnderRoomEchoAndStructureLeak() {
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.WIDE)
        val tx = proc.txWaveform
        val trueD = 0.145
        val nearD = 0.032
        val halOffset = 842.0

        fun synthWideFrame(tempC: Double): Pair<DoubleArray, DoubleArray> {
            val c = CramerAcoustics.speedOfSoundMps(tempC = tempC, rhFraction = 0.50)
            val tauNear = (nearD / c) * fs
            val tauFar = ((nearD + trueD) / c) * fs
            val tauEcho = (0.38 / c) * fs // nearby desk/wall reflection at 38 cm
            val leakSig = periodicFractionalDelay(tx, halOffset)
            val nearAir = periodicFractionalDelay(tx, halOffset + tauNear)
            val farAir = periodicFractionalDelay(tx, halOffset + tauFar)
            val echoSig = periodicFractionalDelay(tx, halOffset + tauEcho)
            // Left is FAR, Right is NEAR (tests opposite OEM mic polarity!)
            val farL = combineWeighted(0.35 to farAir, 0.12 to leakSig, 0.16 to echoSig)
            val nearR = combineWeighted(0.70 to nearAir, 0.15 to leakSig, 0.14 to echoSig)
            return farL to nearR
        }

        // Calibrate at 22.0 C
        var res22: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(10) {
            val (l, r) = synthWideFrame(22.0)
            res22 = proc.pushStereoBlock(l, r, nominalPathLengthM = 0.14)
        }
        val r22 = res22!!
        assertTrue("Expected WIDE phase-whitened FMCW lock, SNR=${r22.snrDb}", r22.isLocked)
        assertFalse("Expected leftIsFar -> rightIsFar=false", r22.rightIsFar)

        val calD = proc.calibratePathLengthM(r22.smoothedBeatFreqHz, refTempC = 22.0)
        assertEquals(trueD, calD, 0.002)

        // Step to 16.0 C (-6.0 K) and check direct absolute T_amb accuracy
        var res16: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(24) {
            val (l, r) = synthWideFrame(16.0)
            res16 = proc.pushStereoBlock(l, r, nominalPathLengthM = 0.14, calibratedPathLengthM = calD)
        }
        val r16 = res16!!
        assertTrue(r16.isLocked)
        assertEquals("WIDE phase-whitened absolute T_amb at 16 C", 16.0, r16.absoluteTempC, 0.6)
    }

    @Test
    fun fmcw_detectsMonoDuplicatedHal() {
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.SILENT)
        val mono = proc.txWaveform.copyOf()
        proc.pushStereoBlock(mono, mono.copyOf())
        val res = proc.pushStereoBlock(mono, mono.copyOf())
        assertFalse("Identical L/R channels must not be treated as dual-mic FMCW", res.stereoSeparated)
        assertFalse(res.isLocked)

        // Independent broadband noise (no chirp) must also stay unlocked
        val noiseProc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.WIDE)
        var seed = 123456789L
        fun nextRand(): Double {
            seed = seed * 6364136223846793005L + 1442695040888963407L
            return (((seed ushr 33).toDouble() / (1L shl 31).toDouble()) - 0.5) * 0.2
        }
        var noiseRes: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(8) {
            val l = DoubleArray(noiseProc.frameSamples) { nextRand() }
            val r = DoubleArray(noiseProc.frameSamples) { nextRand() }
            noiseRes = noiseProc.pushStereoBlock(l, r)
        }
        assertFalse("Pure independent noise must not lock FMCW (SNR=${noiseRes!!.snrDb})", noiseRes!!.isLocked)
    }
}
