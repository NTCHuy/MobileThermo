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
        // In 4.0 kHz 17-21 kHz SILENT mode, beat frequency sits near ~20.4 Hz
        assertEquals(expectedBeat20, r20.smoothedBeatFreqHz, 2.0)

        // Zero baseline at 20.0 C
        proc.zeroBaseline()
        run {
            val (l, r) = synthFrame(tempC = 20.0, rightIsFar = true)
            proc.pushStereoBlock(l, r, nominalPathLengthM = trueD, calibratedPathLengthM = trueD)
        }

        // 2. Step room temperature to 25.0 C (+5.0 K): SILENT must stay relative-only (absoluteTempC = NaN)
        //    while isolated-peak carrier phase tracks +5.0 K cleanly despite structure-borne leakage.
        var res25: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(24) {
            val (l, r) = synthFrame(tempC = 25.0, rightIsFar = true)
            res25 = proc.pushStereoBlock(l, r, nominalPathLengthM = trueD, calibratedPathLengthM = trueD)
        }
        val r25 = res25!!
        assertTrue(r25.isLocked)
        assertTrue("SILENT 17-21 kHz must remain relative-only (absoluteTempC = NaN)", r25.absoluteTempC.isNaN())

        val phaseDeltaT = CramerAcoustics.deltaTFromPhaseShiftRad(
            deltaPhiRad = r25.deltaPhaseFromZeroRad,
            pathLengthM = trueD,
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

    @Test
    fun fmcwWide_brotherPeakMapRejectsStrongBrotherPeakJumpTo124Hz() {
        // Exact regression for the ~123.8 Hz jump in WIDE mode:
        // d_STMDD = 0.150 m -> direct peak at ~102.2 Hz; near-mic spacing 3.2 cm -> strong brother
        // peak at ~124.0 Hz (~64% of main amplitude, entering MAP candidates) + realistic room noise.
        // With the old inverted ratioBonus = mainAmp / broAmp, the 124 Hz brother peak matched
        // pure noise 23 Hz above it, saturated ratioBonus=6.0, and hijacked the true 102 Hz peak!
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.WIDE)
        val tx = proc.txWaveform
        val trueD = 0.150
        val nearD = 0.032
        val halOffset = 731.4
        val c = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        val expectedDirectHz = (ChirpBand.WIDE.bandwidthHz * trueD) / (proc.durationSec * c)

        var seed = 0xCAFEBABEL
        fun nextNoise(): Double {
            seed = seed * 6364136223846793005L + 1442695040888963407L
            return (((seed ushr 33).toDouble() / (1L shl 31).toDouble()) - 0.5) * 0.015
        }

        val tauNear = (nearD / c) * fs
        val tauFar = ((nearD + trueD) / c) * fs
        val leakSig = periodicFractionalDelay(tx, halOffset)
        val nearAir = periodicFractionalDelay(tx, halOffset + tauNear)
        val farAir = periodicFractionalDelay(tx, halOffset + tauFar)

        var lastRes: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(16) {
            // Strong structure-borne leakage on near mic (0.45 / 0.70 = 64% brother-to-main ratio)
            val near = combineWeighted(0.70 to nearAir, 0.45 to leakSig)
            val far = combineWeighted(0.35 to farAir, 0.10 to leakSig)
            for (i in near.indices) {
                near[i] += nextNoise()
                far[i] += nextNoise()
            }
            lastRes = proc.pushStereoBlock(near, far, nominalPathLengthM = 0.150)
        }
        val r = lastRes!!
        assertTrue("Expected WIDE lock, SNR=${r.snrDb}", r.isLocked)
        assertTrue(
            "Beat frequency must NEVER jump to ~124 Hz brother peak, got ${r.smoothedBeatFreqHz}",
            r.smoothedBeatFreqHz < 108.0
        )
        assertEquals(
            "Beat frequency must stay on direct ~102.2 Hz peak (allowing slight Hann mainlobe pull from 64% brother peak)",
            expectedDirectHz,
            r.smoothedBeatFreqHz,
            2.2
        )
        val calD = proc.calibratePathLengthM(r.smoothedBeatFreqHz, refTempC = 20.0)
        assertEquals(trueD, calD, 0.004)

        // Verify post-calibration absolute T_amb at 25.0 C stays accurate under the same strong brother peak
        val c25 = CramerAcoustics.speedOfSoundMps(tempC = 25.0, rhFraction = 0.50)
        val tauNear25 = (nearD / c25) * fs
        val tauFar25 = ((nearD + trueD) / c25) * fs
        val nearAir25 = periodicFractionalDelay(tx, halOffset + tauNear25)
        val farAir25 = periodicFractionalDelay(tx, halOffset + tauFar25)
        var res25: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(24) {
            val near = combineWeighted(0.70 to nearAir25, 0.45 to leakSig)
            val far = combineWeighted(0.35 to farAir25, 0.10 to leakSig)
            for (i in near.indices) {
                near[i] += nextNoise()
                far[i] += nextNoise()
            }
            res25 = proc.pushStereoBlock(near, far, nominalPathLengthM = 0.150, calibratedPathLengthM = calD)
        }
        assertTrue(res25!!.isLocked)
        assertEquals("WIDE absolute T_amb at 25 C with strong brother peak", 25.0, res25!!.absoluteTempC, 0.8)
    }

    @Test
    fun fmcwWide_brotherPeakMapRejectsStrongerCloseRoomReflection() {
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.WIDE)
        val tx = proc.txWaveform
        val trueD = 0.150
        val nearD = 0.032
        val echoExtraD = 0.062 // room reflection at +6.2 cm -> beat ~144 Hz (inside search window!)
        val c = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        val expectedDirectHz = (ChirpBand.WIDE.bandwidthHz * trueD) / (proc.durationSec * c)

        val tauNear = (nearD / c) * fs
        val tauFar = ((nearD + trueD) / c) * fs
        val tauEcho = ((nearD + trueD + echoExtraD) / c) * fs
        val leakSig = periodicFractionalDelay(tx, 612.0)
        val nearAir = periodicFractionalDelay(tx, 612.0 + tauNear)
        val farAir = periodicFractionalDelay(tx, 612.0 + tauFar)
        val farEcho = periodicFractionalDelay(tx, 612.0 + tauEcho)

        var lastRes: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(14) {
            // Far mic receives a 25% STRONGER reflection than the direct path
            val near = combineWeighted(0.70 to nearAir, 0.28 to leakSig)
            val far = combineWeighted(0.32 to farAir, 0.40 to farEcho, 0.08 to leakSig)
            lastRes = proc.pushStereoBlock(near, far, nominalPathLengthM = 0.150)
        }
        val r = lastRes!!
        assertTrue(r.isLocked)
        assertEquals(
            "MAP selector must lock onto direct path (~102 Hz) over stronger ~144 Hz room reflection",
            expectedDirectHz,
            r.smoothedBeatFreqHz,
            2.0
        )
    }

    @Test
    fun fmcwWide_leftIsFarPhaseTrackingCancelsFractionalSyncJitter() {
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.WIDE)
        val tx = proc.txWaveform
        val trueD = 0.145
        val nearD = 0.030
        val jitterOffsets = doubleArrayOf(842.0, 842.38, 841.61, 842.47, 841.55, 842.19)

        fun synthLeftIsFar(tempC: Double, halOffset: Double): Pair<DoubleArray, DoubleArray> {
            val c = CramerAcoustics.speedOfSoundMps(tempC = tempC, rhFraction = 0.50)
            val tauNear = (nearD / c) * fs
            val tauFar = ((nearD + trueD) / c) * fs
            val nearAir = periodicFractionalDelay(tx, halOffset + tauNear)
            val farAir = periodicFractionalDelay(tx, halOffset + tauFar)
            val leak = periodicFractionalDelay(tx, halOffset)
            // Left is FAR, Right is NEAR
            return combineWeighted(0.35 to farAir, 0.10 to leak) to combineWeighted(0.70 to nearAir, 0.14 to leak)
        }

        // Prime & calibrate at 20.0 C under subsample HAL jitter
        var r20: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(10) { idx ->
            val (l, r) = synthLeftIsFar(20.0, jitterOffsets[idx % jitterOffsets.size])
            r20 = proc.pushStereoBlock(l, r, nominalPathLengthM = 0.145)
        }
        assertTrue(r20!!.isLocked)
        assertFalse("Expected leftIsFar -> rightIsFar=false", r20!!.rightIsFar)
        val calD = proc.calibratePathLengthM(r20!!.smoothedBeatFreqHz, refTempC = 20.0)
        assertEquals(trueD, calD, 0.002)

        val gen = proc.zeroBaseline(5)
        assertEquals(5, gen)
        run {
            val (l, r) = synthLeftIsFar(20.0, 842.25)
            val z = proc.pushStereoBlock(l, r, nominalPathLengthM = 0.145, calibratedPathLengthM = calD)
            assertEquals(5, z.zeroGen)
        }

        // Step to 24.0 C (+4.0 K) with varying fractional offsets every frame
        var r24: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(16) { idx ->
            val (l, r) = synthLeftIsFar(24.0, jitterOffsets[idx % jitterOffsets.size])
            r24 = proc.pushStereoBlock(l, r, nominalPathLengthM = 0.145, calibratedPathLengthM = calD)
        }
        val phaseDeltaT = CramerAcoustics.deltaTFromPhaseShiftRad(
            deltaPhiRad = r24!!.deltaPhaseFromZeroRad,
            pathLengthM = calD,
            freqHz = ChirpBand.WIDE.centerFreqHz,
            refTempC = 20.0
        )
        assertEquals("leftIsFar phase tracking must recover +4.0 K under subsample jitter", +4.0, phaseDeltaT, 0.35)
    }

    @Test
    fun fmcwSilent_dcNotchCancelsHeavyStructureBorneLeakage() {
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.SILENT)
        val tx = proc.txWaveform
        val trueD = 0.150
        val nearD = 0.030
        val c = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        val expectedBeatHz = (ChirpBand.SILENT.bandwidthHz * trueD) / (proc.durationSec * c)
        val tauNear = (nearD / c) * fs
        val tauFar = ((nearD + trueD) / c) * fs
        val leak = periodicFractionalDelay(tx, 910.4)
        val nearAir = periodicFractionalDelay(tx, 910.4 + tauNear)
        val farAir = periodicFractionalDelay(tx, 910.4 + tauFar)

        var lastRes: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(12) {
            // 0 Hz cross-term nearLeak*farLeak (0.45*0.75 = 0.3375) is 2x stronger than nearAir*farAir (0.175);
            // DC notch cancels the 0 Hz skirt so peak stays on air-borne beat (~20.4 Hz) instead of fSearchMin (~17 Hz)
            val near = combineWeighted(0.70 to nearAir, 0.45 to leak)
            val far = combineWeighted(0.25 to farAir, 0.75 to leak)
            lastRes = proc.pushStereoBlock(near, far, nominalPathLengthM = 0.150)
        }
        val r = lastRes!!
        assertTrue("Expected SILENT lock under heavy 0 Hz chassis leakage, SNR=${r.snrDb}", r.isLocked)
        assertTrue("Local-max polarity voting must preserve rightIsFar=true despite strong -f_near skirt", r.rightIsFar)
        assertTrue(
            "DC notch must prevent 0 Hz leakage skirt from pulling peak down to fSearchMin, got ${r.smoothedBeatFreqHz}",
            r.smoothedBeatFreqHz > 14.0
        )
        assertEquals(expectedBeatHz, r.smoothedBeatFreqHz, 4.5)
    }

    @Test
    fun fmcwWide_brotherPeakMapRejectsEarlyArtifactBelowMainPeak() {
        // An early cross-term at ~80 Hz (22 Hz BELOW the ~102 Hz direct peak, e.g. from a near-mic
        // echo mixing with farAir) must NOT claim the stronger 102 Hz direct peak as its "brother"!
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.WIDE)
        val tx = proc.txWaveform
        val trueD = 0.150
        val nearD = 0.032
        val c = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        val expectedDirectHz = (ChirpBand.WIDE.bandwidthHz * trueD) / (proc.durationSec * c)

        val tauNear = (nearD / c) * fs
        val tauNearEcho = ((nearD + 0.032) / c) * fs // +3.2 cm reflection hitting near mic -> beats at ~80 Hz with farAir
        val tauFar = ((nearD + trueD) / c) * fs
        val leak = periodicFractionalDelay(tx, 520.0)
        val nearAir = periodicFractionalDelay(tx, 520.0 + tauNear)
        val nearEcho = periodicFractionalDelay(tx, 520.0 + tauNearEcho)
        val farAir = periodicFractionalDelay(tx, 520.0 + tauFar)

        var lastRes: FmcwChirpProcessor.FmcwFrameResult? = null
        repeat(14) {
            val near = combineWeighted(0.70 to nearAir, 0.45 to nearEcho, 0.22 to leak)
            val far = combineWeighted(0.35 to farAir, 0.08 to leak)
            lastRes = proc.pushStereoBlock(near, far, nominalPathLengthM = 0.150)
        }
        val r = lastRes!!
        assertTrue(r.isLocked)
        assertEquals(
            "Early ~80 Hz artifact must not hijack the ~102 Hz direct path",
            expectedDirectHz,
            r.smoothedBeatFreqHz,
            2.0
        )
    }

    @Test
    fun fmcwSilent_echo30PctPlus3cmNeverOutputsWrongAbsoluteTemp() {
        val trueD = 0.150
        val nearD = 0.030
        val c20 = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        for (phaseDeg in doubleArrayOf(0.0, 90.0, 180.0, 270.0)) {
            val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.SILENT)
            val tx = proc.txWaveform
            val hal = 900.0
            val nearAir = periodicFractionalDelay(tx, hal + (nearD / c20) * fs)
            val farAir = periodicFractionalDelay(tx, hal + ((nearD + trueD) / c20) * fs)
            val extraSamp = (phaseDeg / 360.0) * (fs / ChirpBand.SILENT.centerFreqHz)
            val farEcho = periodicFractionalDelay(tx, hal + ((nearD + trueD + 0.03) / c20) * fs + extraSamp)

            var last: FmcwChirpProcessor.FmcwFrameResult? = null
            repeat(10) {
                last = proc.pushStereoBlock(
                    combineWeighted(0.70 to nearAir),
                    combineWeighted(0.35 to farAir, 0.35 * 0.30 to farEcho),
                    nominalPathLengthM = trueD,
                    calibratedPathLengthM = trueD
                )
            }
            assertTrue(
                "SILENT 17-21 kHz must return NaN absoluteTempC even under 30% +3 cm echo (phase=$phaseDeg)",
                last!!.absoluteTempC.isNaN()
            )
        }
    }

    @Test
    fun fmcwWide_echo30PctPlus3cmFlagsMultipathAndRejects14CAbsoluteTemp() {
        val trueD = 0.150
        val nearD = 0.032
        val c20 = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        for (phaseDeg in doubleArrayOf(0.0, 90.0, 180.0, 270.0)) {
            val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.WIDE)
            val tx = proc.txWaveform
            val hal = 820.0
            val nearAir = periodicFractionalDelay(tx, hal + (nearD / c20) * fs)
            val farAir = periodicFractionalDelay(tx, hal + ((nearD + trueD) / c20) * fs)

            // Calibrate cleanly at 20.0 C
            var calRes: FmcwChirpProcessor.FmcwFrameResult? = null
            repeat(10) {
                calRes = proc.pushStereoBlock(
                    combineWeighted(0.70 to nearAir),
                    combineWeighted(0.35 to farAir),
                    nominalPathLengthM = trueD
                )
            }
            val calD = proc.calibratePathLengthM(calRes!!.smoothedBeatFreqHz, refTempC = 20.0)
            assertTrue("Expected finite clean calibration d", calD.isFinite())

            // Inject 30% echo at +3 cm
            val extraSamp = (phaseDeg / 360.0) * (fs / ChirpBand.WIDE.centerFreqHz)
            val farEcho = periodicFractionalDelay(tx, hal + ((nearD + trueD + 0.03) / c20) * fs + extraSamp)
            var echoRes: FmcwChirpProcessor.FmcwFrameResult? = null
            repeat(12) {
                echoRes = proc.pushStereoBlock(
                    combineWeighted(0.70 to nearAir),
                    combineWeighted(0.35 to farAir, 0.35 * 0.30 to farEcho),
                    nominalPathLengthM = trueD,
                    calibratedPathLengthM = calD
                )
            }
            assertTrue(
                "WIDE split-half detector must flag 30% +3 cm echo (phase=$phaseDeg, score=${echoRes!!.multipathScoreHz} Hz)",
                echoRes!!.multipathDetected
            )
            assertTrue(
                "Corrupted WIDE echo frame must return NaN absoluteTempC (phase=$phaseDeg, got ${echoRes!!.absoluteTempC})",
                echoRes!!.absoluteTempC.isNaN()
            )
        }
    }

    @Test
    fun fmcw_rejectsSuddenPeakAmplitudeAndPhaseJump() {
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.SILENT)
        val tx = proc.txWaveform
        val trueD = 0.150
        val nearD = 0.030
        val c20 = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        val nearAir = periodicFractionalDelay(tx, 3950.0 + (nearD / c20) * fs)
        val farAir = periodicFractionalDelay(tx, 3950.0 + ((nearD + trueD) / c20) * fs)

        repeat(10) {
            proc.pushStereoBlock(combineWeighted(0.70 to nearAir), combineWeighted(0.35 to farAir), nominalPathLengthM = trueD)
        }
        proc.zeroBaseline()
        proc.pushStereoBlock(combineWeighted(0.70 to nearAir), combineWeighted(0.35 to farAir), nominalPathLengthM = trueD)

        // Inject a sudden 2x amplitude jump + ~0.5 rad phase shift (via ~1.5 mm path disturbance)
        val disturbedFar = periodicFractionalDelay(tx, 3950.0 + ((nearD + trueD + 0.0015) / c20) * fs)
        val glitch = proc.pushStereoBlock(
            combineWeighted(0.70 to nearAir),
            combineWeighted(0.70 to disturbedFar),
            nominalPathLengthM = trueD
        )
        assertEquals(
            "Sudden peak amplitude jump must not permanently walk deltaPhaseFromZeroRad",
            0.0,
            glitch.deltaPhaseFromZeroRad,
            0.05
        )

        // Subsequent clean frames after the transient disturbance must remain at 0 (no rebound step bias!)
        var postGlitch = glitch
        repeat(5) {
            postGlitch = proc.pushStereoBlock(
                combineWeighted(0.70 to nearAir),
                combineWeighted(0.35 to farAir),
                nominalPathLengthM = trueD
            )
        }
        assertEquals(
            "Clean recovery after transient amplitude/phase glitch must introduce zero permanent bias",
            0.0,
            postGlitch.deltaPhaseFromZeroRad,
            0.05
        )

        // External audio underrun re-anchors immediately to a shifted steady-state phase with zero step
        proc.markExternalGlitch()
        val underrunRes = proc.pushStereoBlock(
            combineWeighted(0.70 to nearAir),
            combineWeighted(0.35 to disturbedFar),
            nominalPathLengthM = trueD
        )
        assertEquals(0.0, underrunRes.deltaPhaseFromZeroRad, 0.05)
    }

    @Test
    fun fmcw_windDetectorDistinguishesTurbulentWindFromCoherentRumble() {
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.SILENT)
        val tx = proc.txWaveform
        val trueD = 0.150
        val nearD = 0.030
        val c20 = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        val nearAir = periodicFractionalDelay(tx, 700.0 + (nearD / c20) * fs)
        val farAir = periodicFractionalDelay(tx, 700.0 + ((nearD + trueD) / c20) * fs)
        val n = proc.frameSamples

        // 1. Coherent distant 60 Hz rumble (in-phase on both mics) -> NOT wind
        val lCoherent = DoubleArray(n) { k -> 0.70 * nearAir[k] + 0.08 * cos(2.0 * PI * 60.0 * k / fs) }
        val rCoherent = DoubleArray(n) { k -> 0.35 * farAir[k] + 0.08 * cos(2.0 * PI * 60.0 * k / fs) }
        proc.pushStereoBlock(lCoherent, rCoherent, nominalPathLengthM = trueD)
        val coherentRes = proc.pushStereoBlock(lCoherent, rCoherent, nominalPathLengthM = trueD)
        assertTrue(coherentRes.stereoSeparated)
        assertFalse("Coherent distant low-frequency sound must not trigger wind flag", coherentRes.windDetected)

        // 2. Uncorrelated turbulent low-frequency wind buffeting on L vs R -> windDetected == true
        val lWind = DoubleArray(n) { k -> 0.70 * nearAir[k] + 0.09 * cos(2.0 * PI * 37.0 * k / fs) }
        val rWind = DoubleArray(n) { k -> 0.35 * farAir[k] + 0.09 * cos(2.0 * PI * 89.0 * k / fs + 1.1) }
        proc.pushStereoBlock(lWind, rWind, nominalPathLengthM = trueD)
        val windRes = proc.pushStereoBlock(lWind, rWind, nominalPathLengthM = trueD)
        assertTrue(windRes.stereoSeparated)
        assertTrue("Uncorrelated low-frequency wind buffeting must trigger wind flag", windRes.windDetected)
    }

    @Test
    fun fmcw_externalGlitchDuringUnlockedFramePersistsUntilNextLock() {
        val proc = FmcwChirpProcessor(sampleRateHz = fs, band = ChirpBand.SILENT)
        val tx = proc.txWaveform
        val trueD = 0.150
        val nearD = 0.030
        val c20 = CramerAcoustics.speedOfSoundMps(tempC = 20.0, rhFraction = 0.50)
        val nearAir = periodicFractionalDelay(tx, 3950.0 + (nearD / c20) * fs)
        val farAir = periodicFractionalDelay(tx, 3950.0 + ((nearD + trueD) / c20) * fs)

        repeat(10) {
            proc.pushStereoBlock(combineWeighted(0.70 to nearAir), combineWeighted(0.35 to farAir), nominalPathLengthM = trueD)
        }
        proc.zeroBaseline()
        proc.pushStereoBlock(combineWeighted(0.70 to nearAir), combineWeighted(0.35 to farAir), nominalPathLengthM = trueD)

        // Underrun occurs during an unlocked silence frame
        proc.markExternalGlitch()
        val silentBlock = DoubleArray(proc.frameSamples)
        val unlocked = proc.pushStereoBlock(silentBlock, silentBlock, nominalPathLengthM = trueD)
        assertFalse(unlocked.isLocked)

        // Next locked frame arrives with a shifted steady-state phase; preserved flag must re-anchor cleanly
        val shiftedFar = periodicFractionalDelay(tx, 3950.0 + ((nearD + trueD + 0.0025) / c20) * fs)
        var reanchored = unlocked
        for (i in 0 until 12) {
            reanchored = proc.pushStereoBlock(
                combineWeighted(0.70 to nearAir),
                combineWeighted(0.35 to shiftedFar),
                nominalPathLengthM = trueD
            )
            if (reanchored.isLocked) break
        }
        assertTrue("Expected FMCW lock to resume after silence", reanchored.isLocked)
        assertEquals(0.0, reanchored.deltaPhaseFromZeroRad, 0.05)
    }

    @Test
    fun `chassis leak does not bias temperature after one point calibration`() {
        val d = 0.14
        fun beatAndTemp(trueC: Double, calibratedM: Double): Pair<Double, Double> {
            val proc = FmcwChirpProcessor(48_000, ChirpBand.WIDE)
            val c = CramerAcoustics.speedOfSoundMps(trueC)
            val tx = proc.txWaveform
            val nearAir = delayed(tx, 0.034 / c * 48_000)
            val farAir = delayed(tx, (0.034 + d) / c * 48_000)
            val near = DoubleArray(tx.size) { 0.2 * (0.70 * nearAir[it] + 0.45 * tx[it]) }
            val far = DoubleArray(tx.size) { 0.2 * (0.25 * farAir[it] + 0.75 * tx[it]) }
            var res = proc.pushStereoBlock(near, far, 0.14, calibratedM)
            repeat(29) { res = proc.pushStereoBlock(near, far, 0.14, calibratedM) }
            return res.smoothedBeatFreqHz to res.absoluteTempC
        }
        val beat = beatAndTemp(20.0, Double.NaN).first
        val cal = FmcwChirpProcessor(48_000, ChirpBand.WIDE).calibratePathLengthM(beat, 20.0)
        for (t in listOf(10.0, 20.0, 30.0)) {
            assertEquals(t, beatAndTemp(t, cal).second, 1.0)
        }
    }

    /** Exact circular fractional-sample delay (the TX frame loops, so circular is faithful). */
    private fun delayed(x: DoubleArray, samples: Double): DoubleArray {
        val n = x.size
        val re = x.copyOf()
        val im = DoubleArray(n)
        Radix2Fft.transform(re, im, false)
        for (k in 0 until n) {
            val f = if (k <= n / 2) k else k - n
            val a = -2.0 * Math.PI * f * samples / n
            val r = re[k]
            val i = im[k]
            re[k] = r * Math.cos(a) - i * Math.sin(a)
            im[k] = r * Math.sin(a) + i * Math.cos(a)
        }
        Radix2Fft.transform(re, im, true)
        return re
    }
}
