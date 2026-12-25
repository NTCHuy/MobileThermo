package com.mobilethermo.physics

import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Acoustic chirp operating mode for dual-mic FMCW sensing.
 * - [HIGH]: 14.0-21.0 kHz linear chirp. Audible as a faint hiss to many people, but most phone speakers
 *   are far stronger at 14-17 kHz than above it, so it has the best relative deltaT stability of the three.
 * - [SILENT]: Near-ultrasonic 17.0-21.0 kHz linear chirp (inaudible to most adults at low SPL,
 *   though children and pets may still hear high frequencies; isolates direct air-borne path for
 *   relative carrier-phase deltaT tracking only, since 4 kHz bandwidth cannot resolve close multipath
 *   for absolute beat-frequency thermometry).
 * - [WIDE]: Phase-whitened 1.0-21.0 kHz chirp (soft low-SPL white noise; 1.7 cm multipath
 *   resolution, brother-peak MAP multipath rejection, split-half multipath gating, and highest
 *   absolute temperature accuracy).
 */
enum class ChirpBand(
    val fMinHz: Double,
    val fMaxHz: Double,
    val phaseWhitened: Boolean
) {
    HIGH(fMinHz = 14_000.0, fMaxHz = 21_000.0, phaseWhitened = false),
    SILENT(fMinHz = 17_000.0, fMaxHz = 21_000.0, phaseWhitened = false),
    WIDE(fMinHz = 1_000.0, fMaxHz = 21_000.0, phaseWhitened = true);

    val bandwidthHz: Double get() = fMaxHz - fMinHz
    val centerFreqHz: Double get() = 0.5 * (fMinHz + fMaxHz)

    /** Next band in the UI toggle order. */
    fun next(): ChirpBand = entries[(ordinal + 1) % entries.size]
}

/**
 * Pure-Kotlin, allocation-free iterative Radix-2 Cooley-Tukey FFT/IFFT.
 */
object Radix2Fft {

    fun nextPow2(n: Int): Int {
        var p = 1
        while (p < n) p = p shl 1
        return p
    }

    /** In-place complex FFT (inverse = false) or IFFT scaled by 1/N (inverse = true). */
    fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        val n = re.size
        require(n > 0 && (n and (n - 1)) == 0) { "FFT size must be a power of 2, got $n" }

        // Bit-reversal permutation
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        val sign = if (inverse) 1.0 else -1.0
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val ang = sign * 2.0 * PI / len
            val wStepRe = cos(ang)
            val wStepIm = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until half) {
                    val idx1 = i + k
                    val idx2 = idx1 + half
                    val uRe = re[idx1]
                    val uIm = im[idx1]
                    val vRe = re[idx2] * wRe - im[idx2] * wIm
                    val vIm = re[idx2] * wIm + im[idx2] * wRe
                    re[idx1] = uRe + vRe
                    im[idx1] = uIm + vIm
                    re[idx2] = uRe - vRe
                    im[idx2] = uIm - vIm
                    val nextWRe = wRe * wStepRe - wIm * wStepIm
                    wIm = wRe * wStepIm + wIm * wStepRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }

        if (inverse) {
            val invN = 1.0 / n
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }
}

/**
 * Clean-room pure-Kotlin AcuTe+ dual-mic FMCW chirp processor.
 *
 * Pipeline per 100 ms chirp frame:
 * 1. Stereo channel independence check & incoherent low-frequency (<160 Hz) wind buffeting detection.
 * 2. Fast FFT matched-filter chirp boundary alignment (extracts contiguous N-sample chirp + subsample offset).
 * 3. Frequency-domain de-whitening (for WIDE phase-whitened mode), regularized reciprocal channel
 *    equalization H'(f) = gamma / (|H(f)| + c_delta * gamma), and analytic Hilbert conversion.
 * 4. Sub-window impulsive interference gating & out-of-band noise floor estimation.
 * 5. Cross-channel analytic mixing (s_L * s_R*) with Hann windowing.
 * 6. Bidirectional Zoom-DFT across physical beat-frequency window (auto-detecting FAR vs NEAR mic
 *    polarity), multi-frame power-spectrum averaging, brother-peak MAP multipath selection (WIDE mode),
 *    log-parabolic sub-bin frequency refinement, and midpoint isolated-peak phase tracking.
 * 7. Direct Cramer (1993) moist-air speed-of-sound inversion for absolute T_amb when d_STMDD is calibrated.
 */
class FmcwChirpProcessor(
    val sampleRateHz: Int = 48_000,
    val band: ChirpBand = ChirpBand.SILENT,
    val frameSamples: Int = 4096,
    private val minSnrDb: Double = 10.0
) {
    init {
        require(frameSamples >= 512 && (frameSamples and (frameSamples - 1)) == 0) {
            "frameSamples must be a power of 2 >= 512, got $frameSamples"
        }
    }

    val durationSec: Double = frameSamples.toDouble() / sampleRateHz

    /**
     * What the WIDE echo gate reads on this phone when nothing is wrong. Microphone resonances and chassis leak
     * alone split the chirp halves by several Hz, so only a departure from this counts as an echo.
     */
    data class EchoFingerprint(val splitHz: Double, val residual: Double)

    data class FmcwFrameResult(
        val beatFreqHz: Double,
        val smoothedBeatFreqHz: Double,
        val snrDb: Double,
        val isLocked: Boolean,
        val stereoSeparated: Boolean,
        val rightIsFar: Boolean,
        val deltaPhaseFromZeroRad: Double,
        val windDetected: Boolean,
        val windScore: Double,
        val zeroGen: Int,
        val absoluteTempC: Double = Double.NaN,
        val multipathDetected: Boolean = false,
        val multipathScoreHz: Double = 0.0,
        /** 1-sigma random error of [deltaPhaseFromZeroRad]; NaN while not locked. */
        val deltaPhaseSigmaRad: Double = Double.NaN,
        /** Echo pattern changed since the reference (someone moving close by, phone relocated). */
        val sceneDisturbed: Boolean = false,
        /** True only when both stereo channels carry signal and are nearly identical (mono-duplicated HAL). */
        val stereoDuplicated: Boolean = false
    )

    companion object {
        private const val TWO_PI = 2.0 * PI
        private const val STEREO_MIN_REL_DIFF = 0.03
        private const val WIND_SUBFRAMES = 32
        private const val WIND_RMS_THRESHOLD = 0.025
        private const val WIND_MAX_COHERENCE = 0.45
        private const val EQ_REG_DELTA = 0.15
        private const val POWER_SPEC_EMA_ALPHA = 0.25
        private const val BEAT_FREQ_EMA_ALPHA = 0.22
        // WIDE cross-channel multipath thresholds: when opposite-side -f_near energy confirms a
        // chassis-leak "brother" tone, fitLeakBrother() solves both tones jointly and gates on
        // WIDE_MULTIPATH_TWO_TONE_RES; otherwise split-half + single-tone Hann residual gates apply.
        private const val WIDE_MULTIPATH_SPLIT_HZ = 1.50
        private const val WIDE_MULTIPATH_JOINT_SPLIT_HZ = 0.65
        private const val WIDE_MULTIPATH_MAINLOBE_RES = 0.105
        private const val WIDE_MULTIPATH_TWO_TONE_RES = 0.06
        private const val MULTIPATH_EMA_ALPHA = 0.10
        // Peak of 10 complex-Gaussian residual probes relative to one bin's noise power (ln 10 + 0.58)
        private const val RESIDUAL_NOISE_PEAK_POWER = 2.9
        private val FLAT_MICROPHONES = EchoFingerprint(splitHz = 0.0, residual = 0.0)
        private const val NOISE_PROBE_COUNT = 16
        private const val EQ_SMOOTH_HALF_BINS = 16
    }

    private val fftLen: Int = frameSamples
    private val syncFftLen: Int = frameSamples * 2
    private val halfFrameSamples: Int = frameSamples / 2

    // Precomputed normalized TX waveform (Tukey-tapered linear chirp or phase-whitened noise)
    val txWaveform: DoubleArray

    // Frequency-domain conjugate whitening sequence (unit magnitude) & sync reference spectrum
    private val dewhitenRe: DoubleArray
    private val dewhitenIm: DoubleArray
    private val syncRefConjRe: DoubleArray
    private val syncRefConjIm: DoubleArray

    // Window & passband bounds
    private val hannWindow: DoubleArray
    private val halfHannWindow: DoubleArray
    private val halfHannSum: Double
    private val minPassBin: Int
    private val maxPassBin: Int

    // Pre-allocated work buffers (zero per-frame GC churn on audio RX thread)
    private val syncRe = DoubleArray(syncFftLen)
    private val syncIm = DoubleArray(syncFftLen)
    private val fftLRe = DoubleArray(fftLen)
    private val fftLIm = DoubleArray(fftLen)
    private val fftRRe = DoubleArray(fftLen)
    private val fftRIm = DoubleArray(fftLen)
    private val mixRe = DoubleArray(frameSamples)
    private val mixIm = DoubleArray(frameSamples)
    private val unwindowedMixRe = DoubleArray(frameSamples)
    private val unwindowedMixIm = DoubleArray(frameSamples)
    private val halfScratchRe = DoubleArray(halfFrameSamples)
    private val halfScratchIm = DoubleArray(halfFrameSamples)
    private val splitGridPow = DoubleArray(37)
    private val channelMagEma = DoubleArray(fftLen / 2 + 1)
    private val channelMagSmooth = DoubleArray(fftLen / 2 + 1)
    private var channelMagInit = false

    // Wind detector scratch buffers
    private val windSubMeanL = DoubleArray(WIND_SUBFRAMES)
    private val windSubMeanR = DoubleArray(WIND_SUBFRAMES)

    // Zoom-DFT search grid covering physical smartphone STMDD range [0.04..0.24 m]
    // Plus brother-peak headroom up to ~215 Hz (WIDE) or ~52 Hz (SILENT 17-21 kHz)
    private val zoomStepHz: Double = if (band == ChirpBand.WIDE) 0.50 else 0.25
    private val zoomMinHz: Double = if (band == ChirpBand.WIDE) 16.0 else 4.0
    private val zoomMaxHz: Double = when (band) {
        ChirpBand.WIDE -> 215.0
        ChirpBand.HIGH -> 78.0
        ChirpBand.SILENT -> 52.0
    }
    private val zoomCount: Int = (((zoomMaxHz - zoomMinHz) / zoomStepHz).toInt() + 1).coerceAtLeast(32)
    private val avgPosPower = DoubleArray(zoomCount)
    private val avgNegPower = DoubleArray(zoomCount)
    private val noiseProbeFreqs = DoubleArray(NOISE_PROBE_COUNT) { idx ->
        if (band == ChirpBand.WIDE) 440.0 + idx * 40.0 else 120.0 + idx * 15.0
    }
    private val avgPosNoiseProbe = DoubleArray(NOISE_PROBE_COUNT)
    private val avgNegNoiseProbe = DoubleArray(NOISE_PROBE_COUNT)
    private val noiseSortScratch = DoubleArray(NOISE_PROBE_COUNT)
    private var specAvgInit = false
    private val curPosRe = DoubleArray(zoomCount)
    private val curPosIm = DoubleArray(zoomCount)
    private val curNegRe = DoubleArray(zoomCount)
    private val curNegIm = DoubleArray(zoomCount)

    // Pre-allocated Bluestein Chirp-Z Transform (CZT) tables & scratch buffers for O((N+M) log(N+M)) Zoom-DFT
    private val cztFftLen: Int = Radix2Fft.nextPow2(frameSamples + zoomCount - 1)
    private val cztInWRe = DoubleArray(frameSamples)
    private val cztInWIm = DoubleArray(frameSamples)
    private val cztOutWRe = DoubleArray(zoomCount)
    private val cztOutWIm = DoubleArray(zoomCount)
    private val cztKernelFftRe = DoubleArray(cztFftLen)
    private val cztKernelFftIm = DoubleArray(cztFftLen)
    private val cztWorkRe = DoubleArray(cztFftLen)
    private val cztWorkIm = DoubleArray(cztFftLen)

    // Pre-allocated scratch buffers for impulsive gating & MAP peak selection (zero per-frame GC)
    private val subRmsScratch = DoubleArray(32)
    private val subRmsSorted = DoubleArray(32)
    private val peakCandidates = IntArray(zoomCount)

    // Polarity & tracking state
    private var polarityScore = 0.0 // >0 means rightIsFar, <0 means leftIsFar
    private var lastPolaritySet = false
    private var lastRightIsFar = false
    private var smoothedBeatHz = Double.NaN
    private var multipathDivEmaHz = 0.0
    private var multipathSplitEmaHz = 0.0
    @Volatile private var calibratedFingerprint: EchoFingerprint? = null
    private var multipathDivInit = false
    private var mainlobeResEma = 0.0
    private var mainlobeResInit = false
    private val delayTracker = CrossSpectrumDelayTracker(sampleRateHz, frameSamples, band.fMinHz, band.fMaxHz)
    private var lastDelay: CrossSpectrumDelayTracker.Estimate? = null
    private var trackedPhaseRad = 0.0
    private var zeroBaselinePhase = Double.NaN
    private val pendingZeroGen = AtomicInteger(0)
    private var appliedZeroGen = 0

    // Pre-allocated sliding 2*N stereo ring buffer for contiguous chirp extraction
    private val ringL = DoubleArray(frameSamples * 2)
    private val ringR = DoubleArray(frameSamples * 2)
    private val alignedL = DoubleArray(frameSamples)
    private val alignedR = DoubleArray(frameSamples)
    private var ringPrimed = false

    init {
        hannWindow = DoubleArray(frameSamples) { k ->
            0.5 * (1.0 - cos(TWO_PI * k / (frameSamples - 1).coerceAtLeast(1)))
        }
        halfHannWindow = DoubleArray(halfFrameSamples) { k ->
            0.5 * (1.0 - cos(TWO_PI * k / (halfFrameSamples - 1).coerceAtLeast(1)))
        }
        var hs = 0.0
        for (v in halfHannWindow) hs += v
        halfHannSum = hs.coerceAtLeast(1e-12)
        val binHz = sampleRateHz.toDouble() / fftLen
        minPassBin = (band.fMinHz / binHz).toInt().coerceIn(1, fftLen / 2 - 2)
        maxPassBin = (band.fMaxHz / binHz).toInt().coerceIn(minPassBin + 1, fftLen / 2 - 1)

        // Generate base Tukey-tapered linear up-chirp
        val baseChirp = DoubleArray(frameSamples)
        val chirpRate = band.bandwidthHz / durationSec
        val taperSamples = (frameSamples * 0.04).toInt().coerceAtLeast(8) // 4 ms edge taper
        for (n in 0 until frameSamples) {
            val t = n.toDouble() / sampleRateHz
            val win = when {
                n < taperSamples -> 0.5 * (1.0 - cos(PI * n / taperSamples))
                n >= frameSamples - taperSamples -> 0.5 * (1.0 - cos(PI * (frameSamples - 1 - n) / taperSamples))
                else -> 1.0
            }
            val phi = TWO_PI * band.fMinHz * t + PI * chirpRate * t * t
            baseChirp[n] = sin(phi) * win
        }

        dewhitenRe = DoubleArray(fftLen) { 1.0 }
        dewhitenIm = DoubleArray(fftLen) { 0.0 }

        txWaveform = if (band.phaseWhitened) {
            buildPhaseWhitenedChirp(baseChirp, dewhitenRe, dewhitenIm)
        } else {
            baseChirp
        }

        // Precompute conjugate FFT of txWaveform for O(N log N) matched-filter frame sync
        syncRefConjRe = DoubleArray(syncFftLen)
        syncRefConjIm = DoubleArray(syncFftLen)
        for (i in 0 until frameSamples) {
            syncRefConjRe[i] = txWaveform[i]
        }
        Radix2Fft.transform(syncRefConjRe, syncRefConjIm, inverse = false)
        for (i in 0 until syncFftLen) {
            syncRefConjIm[i] = -syncRefConjIm[i]
        }

        // Precompute exact midpoint-referenced Bluestein CZT tables for fast O(L log L) Zoom-DFT
        val midIdx = 0.5 * (frameSamples - 1)
        val w0 = TWO_PI * zoomMinHz / sampleRateHz
        val dw = TWO_PI * zoomStepHz / sampleRateHz
        for (n in 0 until frameSamples) {
            val ang = -(w0 * n + 0.5 * dw * n * n)
            cztInWRe[n] = cos(ang)
            cztInWIm[n] = sin(ang)
        }
        for (b in 0 until zoomCount) {
            val f = zoomMinHz + b * zoomStepHz
            val ang = TWO_PI * f * midIdx / sampleRateHz - 0.5 * dw * b * b
            cztOutWRe[b] = cos(ang)
            cztOutWIm[b] = sin(ang)
        }
        for (k in 0 until zoomCount) {
            val ang = 0.5 * dw * k * k
            cztKernelFftRe[k] = cos(ang)
            cztKernelFftIm[k] = sin(ang)
        }
        for (k in 1 until frameSamples) {
            val ang = 0.5 * dw * k * k
            cztKernelFftRe[cztFftLen - k] = cos(ang)
            cztKernelFftIm[cztFftLen - k] = sin(ang)
        }
        Radix2Fft.transform(cztKernelFftRe, cztKernelFftIm, inverse = false)
    }

    /**
     * Multiply chirp spectrum by a deterministic Hermitian-symmetric unit-magnitude pseudorandom
     * phase sequence so TX sounds like gentle white noise, storing the conjugate sequence in
     * [conjRe]/[conjIm] for lossless RX chirp recovery.
     */
    private fun buildPhaseWhitenedChirp(
        baseChirp: DoubleArray,
        conjRe: DoubleArray,
        conjIm: DoubleArray
    ): DoubleArray {
        val re = DoubleArray(fftLen)
        val im = DoubleArray(fftLen)
        for (i in 0 until frameSamples) re[i] = baseChirp[i]
        Radix2Fft.transform(re, im, inverse = false)

        // Deterministic LCG phase sequence (fixed seed -> reproducible across runs/tests)
        var seed = 0x5EED1234L
        val half = fftLen / 2
        for (k in 1 until half) {
            seed = (seed * 6364136223846793005L + 1442695040888963407L)
            val u = ((seed ushr 16) and 0xFFFFFFL).toDouble() / 0x1000000L.toDouble()
            val theta = TWO_PI * u
            val c = cos(theta)
            val s = sin(theta)
            // Apply e^{+j theta} on positive freq k and e^{-j theta} on mirror fftLen - k
            val rk = re[k]; val ik = im[k]
            re[k] = rk * c - ik * s
            im[k] = rk * s + ik * c

            val mk = fftLen - k
            val rmk = re[mk]; val imk = im[mk]
            re[mk] = rmk * c + imk * s
            im[mk] = imk * c - rmk * s

            // Store conjugate e^{-j theta} for RX de-whitening
            conjRe[k] = c
            conjIm[k] = -s
            conjRe[mk] = c
            conjIm[mk] = s
        }
        Radix2Fft.transform(re, im, inverse = true)

        // fftLen == frameSamples (exact power-of-2 circular DFT): periodic wrap is already smooth,
        // so scalar-only normalization preserves 100% lossless RX spectral de-whitening.
        val out = DoubleArray(frameSamples)
        var maxAbs = 1e-9
        for (n in 0 until frameSamples) {
            val v = re[n]
            out[n] = v
            val a = abs(v)
            if (a > maxAbs) maxAbs = a
        }
        val invMax = 1.0 / maxAbs
        for (n in 0 until frameSamples) out[n] *= invMax
        return out
    }

    fun zeroBaseline(): Int = pendingZeroGen.incrementAndGet()

    /** Advance pending zero generation to at least [targetGen] (monotonic across band switches). */
    fun zeroBaseline(targetGen: Int): Int =
        pendingZeroGen.updateAndGet { prev -> maxOf(prev + 1, targetGen) }

    fun reset() {
        channelMagInit = false
        channelMagEma.fill(0.0)
        specAvgInit = false
        avgPosPower.fill(0.0)
        avgNegPower.fill(0.0)
        avgPosNoiseProbe.fill(0.0)
        avgNegNoiseProbe.fill(0.0)
        polarityScore = 0.0
        lastPolaritySet = false
        lastRightIsFar = false
        smoothedBeatHz = Double.NaN
        multipathDivEmaHz = 0.0
        multipathSplitEmaHz = 0.0
        multipathDivInit = false
        mainlobeResEma = 0.0
        mainlobeResInit = false
        delayTracker.reset()
        lastDelay = null
        trackedPhaseRad = 0.0
        zeroBaselinePhase = Double.NaN
        appliedZeroGen = pendingZeroGen.get()
        ringPrimed = false
    }

    /**
     * Push one interleaved stereo 16-bit PCM block of [frameSamples] stereo frames into the
     * sliding 2*N ring buffer and process the aligned FMCW chirp.
     */
    fun pushStereoPcm16(
        interleavedPcm: ShortArray,
        sampleCount: Int = interleavedPcm.size,
        nominalPathLengthM: Double = 0.14,
        calibratedPathLengthM: Double = Double.NaN,
        refTempC: Double = CramerAcoustics.DEFAULT_REF_TEMP_C,
        rhFraction: Double = CramerAcoustics.DEFAULT_RH_FRACTION,
        pressurePa: Double = CramerAcoustics.DEFAULT_PRESSURE_PA,
        echoFingerprint: EchoFingerprint? = null
    ): FmcwFrameResult {
        val frames = (sampleCount.coerceAtMost(interleavedPcm.size)) / 2
        if (frames < frameSamples) {
            return FmcwFrameResult(
                beatFreqHz = Double.NaN, smoothedBeatFreqHz = smoothedBeatHz, snrDb = -100.0,
                isLocked = false, stereoSeparated = false, rightIsFar = polarityScore > 0.0,
                deltaPhaseFromZeroRad = 0.0, windDetected = false, windScore = 0.0,
                zeroGen = appliedZeroGen
            )
        }
        // Shift second half to first half, append new N frames
        System.arraycopy(ringL, frameSamples, ringL, 0, frameSamples)
        System.arraycopy(ringR, frameSamples, ringR, 0, frameSamples)
        for (i in 0 until frameSamples) {
            val base = i * 2
            ringL[frameSamples + i] = interleavedPcm[base].toDouble() / 32768.0
            ringR[frameSamples + i] = interleavedPcm[base + 1].toDouble() / 32768.0
        }
        if (!ringPrimed) {
            ringPrimed = true
            return FmcwFrameResult(
                beatFreqHz = Double.NaN, smoothedBeatFreqHz = smoothedBeatHz, snrDb = -100.0,
                isLocked = false, stereoSeparated = true, rightIsFar = polarityScore > 0.0,
                deltaPhaseFromZeroRad = 0.0, windDetected = false, windScore = 0.0,
                zeroGen = appliedZeroGen
            )
        }
        return processAlignedPairFromRing(
            nominalPathLengthM = nominalPathLengthM,
            calibratedPathLengthM = calibratedPathLengthM,
            refTempC = refTempC,
            rhFraction = rhFraction,
            pressurePa = pressurePa,
            echoFingerprint = echoFingerprint
        )
    }

    /**
     * Push one normalized stereo block (L & R of length [frameSamples]) directly for JVM testing.
     */
    fun pushStereoBlock(
        left: DoubleArray,
        right: DoubleArray,
        nominalPathLengthM: Double = 0.14,
        calibratedPathLengthM: Double = Double.NaN,
        refTempC: Double = CramerAcoustics.DEFAULT_REF_TEMP_C,
        rhFraction: Double = CramerAcoustics.DEFAULT_RH_FRACTION,
        pressurePa: Double = CramerAcoustics.DEFAULT_PRESSURE_PA,
        echoFingerprint: EchoFingerprint? = null
    ): FmcwFrameResult {
        if (left.size < frameSamples || right.size < frameSamples) {
            return FmcwFrameResult(
                beatFreqHz = Double.NaN, smoothedBeatFreqHz = smoothedBeatHz, snrDb = -100.0,
                isLocked = false, stereoSeparated = false, rightIsFar = polarityScore > 0.0,
                deltaPhaseFromZeroRad = 0.0, windDetected = false, windScore = 0.0,
                zeroGen = appliedZeroGen
            )
        }
        System.arraycopy(ringL, frameSamples, ringL, 0, frameSamples)
        System.arraycopy(ringR, frameSamples, ringR, 0, frameSamples)
        System.arraycopy(left, 0, ringL, frameSamples, frameSamples)
        System.arraycopy(right, 0, ringR, frameSamples, frameSamples)
        if (!ringPrimed) {
            ringPrimed = true
            return FmcwFrameResult(
                beatFreqHz = Double.NaN, smoothedBeatFreqHz = smoothedBeatHz, snrDb = -100.0,
                isLocked = false, stereoSeparated = true, rightIsFar = polarityScore > 0.0,
                deltaPhaseFromZeroRad = 0.0, windDetected = false, windScore = 0.0,
                zeroGen = appliedZeroGen
            )
        }
        return processAlignedPairFromRing(
            nominalPathLengthM = nominalPathLengthM,
            calibratedPathLengthM = calibratedPathLengthM,
            refTempC = refTempC,
            rhFraction = rhFraction,
            pressurePa = pressurePa,
            echoFingerprint = echoFingerprint
        )
    }

    /**
     * Core AcuTe+ FMCW processing on the 2*N stereo ring buffer.
     */
    private fun processAlignedPairFromRing(
        nominalPathLengthM: Double,
        calibratedPathLengthM: Double,
        refTempC: Double,
        rhFraction: Double,
        pressurePa: Double,
        echoFingerprint: EchoFingerprint?
    ): FmcwFrameResult {
        // 1. Check stereo channel separation & incoherent wind on newest N samples
        var sumDiffSq = 0.0
        var sumEnergy = 0.0
        var sumEnergyL = 0.0
        var sumEnergyR = 0.0
        for (i in 0 until frameSamples) {
            val l = ringL[frameSamples + i]
            val r = ringR[frameSamples + i]
            val d = l - r
            sumDiffSq += d * d
            sumEnergyL += l * l
            sumEnergyR += r * r
            sumEnergy += l * l + r * r
        }
        val hasSignal = sumEnergy > 1e-10
        val relDiff = if (sumEnergy > 1e-12) sqrt(2.0 * sumDiffSq / sumEnergy) else 0.0
        val stereoSeparated = hasSignal && relDiff > STEREO_MIN_REL_DIFF
        val stereoDuplicated = hasSignal && relDiff <= STEREO_MIN_REL_DIFF
        val (windDetected, windScore) = detectIncoherentWind(stereoSeparated)

        if (!stereoSeparated) {
            return FmcwFrameResult(
                beatFreqHz = Double.NaN, smoothedBeatFreqHz = smoothedBeatHz, snrDb = -100.0,
                isLocked = false, stereoSeparated = false, rightIsFar = polarityScore > 0.0,
                deltaPhaseFromZeroRad = if (zeroBaselinePhase.isNaN()) 0.0 else (trackedPhaseRad - zeroBaselinePhase),
                windDetected = windDetected, windScore = windScore, zeroGen = appliedZeroGen,
                stereoDuplicated = stereoDuplicated
            )
        }
        // Phase tracking runs on every stereo frame. Low-frequency wind buffeting stays outside the chirp
        // band, and in-band noise is measured per frame, so wind flags the reading without dropping it.
        updateDelayTracking(nominalPathLengthM, calibratedPathLengthM, refTempC, rhFraction, pressurePa)
        if (windDetected) return delayOnlyResult(windDetected = true, windScore = windScore)

        // 2. Fast O(N log N) matched-filter chirp sync using stronger (near) channel
        val syncSource = if (sumEnergyL >= sumEnergyR) ringL else ringR
        val k0 = findChirpStartOffset(syncSource).first.coerceIn(0, frameSamples)

        System.arraycopy(ringL, k0, alignedL, 0, frameSamples)
        System.arraycopy(ringR, k0, alignedR, 0, frameSamples)

        // 3. Analytic Hilbert + De-Whitening + Regularized Reciprocal Equalization (AcuTe+ Sec. 2.4.1)
        computeEqualizedAnalytic(alignedL, alignedR)

        // 4. Cross-channel analytic mixing s_L * conj(s_R) + sub-window impulsive gating + Hann window
        var mixEnergy = 0.0
        for (i in 0 until frameSamples) {
            val reL = fftLRe[i]; val imL = fftLIm[i]
            val reR = fftRRe[i]; val imR = fftRIm[i]
            val r = reL * reR + imL * imR
            val im = imL * reR - reL * imR
            mixRe[i] = r
            mixIm[i] = im
            mixEnergy += r * r + im * im
        }
        if (mixEnergy <= 1e-18) return delayOnlyResult(windDetected = false, windScore = windScore)

        // Sub-window impulsive interference clamp (suppresses transient claps/bursts along chirp)
        clampImpulsiveSubwindows(mixRe, mixIm)
        if (band == ChirpBand.WIDE) {
            System.arraycopy(mixRe, 0, unwindowedMixRe, 0, frameSamples)
            System.arraycopy(mixIm, 0, unwindowedMixIm, 0, frameSamples)
        }
        // Subtract Hann-weighted complex DC mean (0 Hz structure-borne chassis leakage) with zero phase bias
        var wSum = 0.0
        var dcRe = 0.0
        var dcIm = 0.0
        for (i in 0 until frameSamples) {
            val w = hannWindow[i]
            wSum += w
            dcRe += mixRe[i] * w
            dcIm += mixIm[i] * w
        }
        val invWSum = if (wSum > 1e-12) 1.0 / wSum else 0.0
        dcRe *= invWSum
        dcIm *= invWSum
        for (i in 0 until frameSamples) {
            val w = hannWindow[i]
            mixRe[i] = (mixRe[i] - dcRe) * w
            mixIm[i] = (mixIm[i] - dcIm) * w
        }

        // 5. Bidirectional Zoom-DFT centered at chirp midpoint t = T/2 via exact O(L log L) Bluestein CZT
        val midIdx = 0.5 * (frameSamples - 1)
        val invFs = 1.0 / sampleRateHz
        evaluateZoomCzt(conjugateInput = false, outRe = curPosRe, outIm = curPosIm)
        evaluateZoomCzt(conjugateInput = true, outRe = curNegRe, outIm = curNegIm)
        for (b in 0 until zoomCount) {
            val sPosRe = curPosRe[b]; val sPosIm = curPosIm[b]
            val sNegRe = curNegRe[b]; val sNegIm = curNegIm[b]
            val pPos = sPosRe * sPosRe + sPosIm * sPosIm
            val pNeg = sNegRe * sNegRe + sNegIm * sNegIm
            if (!specAvgInit) {
                avgPosPower[b] = pPos
                avgNegPower[b] = pNeg
            } else {
                avgPosPower[b] += POWER_SPEC_EMA_ALPHA * (pPos - avgPosPower[b])
                avgNegPower[b] += POWER_SPEC_EMA_ALPHA * (pNeg - avgNegPower[b])
            }
        }
        // Out-of-band baseband noise probes (well outside signal + Hann mainlobe)
        for (p in 0 until NOISE_PROBE_COUNT) {
            val f = noiseProbeFreqs[p]
            val dOmega = TWO_PI * f * invFs
            var nPosRe = 0.0; var nPosIm = 0.0
            var nNegRe = 0.0; var nNegIm = 0.0
            val startAngle = -dOmega * midIdx
            var c = cos(startAngle)
            var s = sin(startAngle)
            val stepC = cos(dOmega)
            val stepS = sin(dOmega)
            for (n in 0 until frameSamples) {
                val xr = mixRe[n]
                val xi = mixIm[n]
                nPosRe += xr * c + xi * s
                nPosIm += xi * c - xr * s
                nNegRe += xr * c - xi * s
                nNegIm += xi * c + xr * s
                val nextC = c * stepC - s * stepS
                s = s * stepC + c * stepS
                c = nextC
            }
            val pPos = nPosRe * nPosRe + nPosIm * nPosIm
            val pNeg = nNegRe * nNegRe + nNegIm * nNegIm
            if (!specAvgInit) {
                avgPosNoiseProbe[p] = pPos
                avgNegNoiseProbe[p] = pNeg
            } else {
                avgPosNoiseProbe[p] += POWER_SPEC_EMA_ALPHA * (pPos - avgPosNoiseProbe[p])
                avgNegNoiseProbe[p] += POWER_SPEC_EMA_ALPHA * (pNeg - avgNegNoiseProbe[p])
            }
        }
        specAvgInit = true

        // 6. Determine physical search window around expected STMDD & auto-detect FAR vs NEAR polarity
        val isCalibrated = calibratedPathLengthM.isFinite()
        val refPath = if (isCalibrated) calibratedPathLengthM else nominalPathLengthM
        val searchPathMin = if (isCalibrated) {
            (calibratedPathLengthM * 0.80).coerceAtLeast(0.03)
        } else {
            (refPath * 0.55).coerceIn(0.04, 0.12)
        }
        val searchPathMax = if (isCalibrated) {
            (calibratedPathLengthM * 1.20).coerceAtMost(0.24)
        } else {
            (refPath * 1.45).coerceIn(0.16, 0.23)
        }
        val fSearchMin = (band.bandwidthHz * searchPathMin / (durationSec * 365.0)).coerceAtLeast(zoomMinHz)
        val fSearchMax = (band.bandwidthHz * searchPathMax / (durationSec * 315.0)).coerceAtMost(zoomMaxHz)
        val idxMin = ((fSearchMin - zoomMinHz) / zoomStepHz).toInt().coerceIn(1, zoomCount - 2)
        val idxMax = ((fSearchMax - zoomMinHz) / zoomStepHz).toInt().coerceIn(idxMin, zoomCount - 2)

        val refC = CramerAcoustics.speedOfSoundMps(refTempC, rhFraction, pressurePa)
        val expectedBeatHz = if (refPath.isFinite() && refPath > 0.01) {
            (band.bandwidthHz * refPath) / (durationSec * refC)
        } else {
            Double.NaN
        }
        val polMinHz = if (band != ChirpBand.WIDE) {
            val floorHz = if (expectedBeatHz.isFinite()) min(15.0, expectedBeatHz * 0.75) else 15.0
            max(fSearchMin, floorHz)
        } else {
            fSearchMin
        }
        val polIdxMin = ((polMinHz - zoomMinHz) / zoomStepHz).toInt().coerceIn(idxMin, idxMax)

        var maxPosPeakPow = 0.0
        var maxNegPeakPow = 0.0
        var maxPosRawPow = 0.0
        var maxNegRawPow = 0.0
        for (b in polIdxMin..idxMax) {
            val pp = avgPosPower[b]
            val pn = avgNegPower[b]
            if (pp > maxPosRawPow) maxPosRawPow = pp
            if (pn > maxNegRawPow) maxNegRawPow = pn
            // Only genuine local maxima vote for polarity (ignores falling skirts from 0 Hz / -f_near leakage)
            if (pp >= avgPosPower[b - 1] && pp > avgPosPower[b + 1] && pp > maxPosPeakPow) {
                maxPosPeakPow = pp
            }
            if (pn >= avgNegPower[b - 1] && pn > avgNegPower[b + 1] && pn > maxNegPeakPow) {
                maxNegPeakPow = pn
            }
        }
        val maxPosPow = if (maxPosPeakPow > 0.0 || maxNegPeakPow > 0.0) maxPosPeakPow else maxPosRawPow
        val maxNegPow = if (maxPosPeakPow > 0.0 || maxNegPeakPow > 0.0) maxNegPeakPow else maxNegRawPow
        if (maxPosPow > maxNegPow * 1.15) {
            polarityScore = (polarityScore + 1.0).coerceAtMost(10.0)
        } else if (maxNegPow > maxPosPow * 1.15) {
            polarityScore = (polarityScore - 1.0).coerceAtLeast(-10.0)
        }
        val rightIsFar = polarityScore > 0.0
        if (lastPolaritySet && rightIsFar != lastRightIsFar) {
            // Polarity flipped: restart the beat EMAs on the opposite spectrum
            smoothedBeatHz = Double.NaN
            multipathDivEmaHz = 0.0
            multipathDivInit = false
            mainlobeResEma = 0.0
            mainlobeResInit = false
        }
        lastPolaritySet = true
        lastRightIsFar = rightIsFar
        val activePower = if (rightIsFar) avgPosPower else avgNegPower

        // Mainlobe-free out-of-band baseband noise floor (median of 16 probe bins rejects stray far echoes)
        val activeNoiseProbes = if (rightIsFar) avgPosNoiseProbe else avgNegNoiseProbe
        System.arraycopy(activeNoiseProbes, 0, noiseSortScratch, 0, NOISE_PROBE_COUNT)
        noiseSortScratch.sort()
        val medianProbe = 0.5 * (noiseSortScratch[NOISE_PROBE_COUNT / 2 - 1] + noiseSortScratch[NOISE_PROBE_COUNT / 2])
        val noiseFloor = medianProbe.coerceAtLeast(1e-18)

        // 7. Peak selection: AcuTe+ MAP brother-peak multipath selector (WIDE) or averaged local max (SILENT)
        val peakIdx = selectMainPeakIndex(
            power = activePower,
            idxMin = idxMin,
            idxMax = idxMax,
            noiseFloor = noiseFloor,
            expectedBeatHz = expectedBeatHz,
            isCalibrated = isCalibrated,
            speedOfSoundMps = refC
        )
        val peakPow = activePower[peakIdx]
        val snrDb = if (peakPow <= 1e-18) -100.0 else (10.0 * (ln(peakPow / noiseFloor) / ln(10.0))).coerceIn(-100.0, 70.0)
        val beatLocked = snrDb.isFinite() && snrDb >= minSnrDb

        // 8. Sub-bin log-parabolic beat-frequency interpolation (only on concave-down peak curvature)
        val pL = ln(activePower[(peakIdx - 1).coerceAtLeast(0)].coerceAtLeast(1e-18))
        val pC = ln(activePower[peakIdx].coerceAtLeast(1e-18))
        val pR = ln(activePower[(peakIdx + 1).coerceAtMost(zoomCount - 1)].coerceAtLeast(1e-18))
        val denom = (pL - 2.0 * pC + pR)
        val deltaBin = if (denom < -1e-9) (0.5 * (pL - pR) / denom).coerceIn(-0.5, 0.5) else 0.0
        var rawBeatHz = zoomMinHz + (peakIdx + deltaBin) * zoomStepHz

        // The chassis-leak brother tone sits inside the main Hann mainlobe and pulls the parabolic
        // peak by ~1 Hz. That offset does not scale with c(T), so 1-point calibration cannot cancel it:
        // fit both tones jointly and use the de-biased main-tone frequency.
        val activeCurRe = if (rightIsFar) curPosRe else curNegRe
        val activeCurIm = if (rightIsFar) curPosIm else curNegIm
        val twoTone = if (band == ChirpBand.WIDE) {
            fitLeakBrother(
                curRe = activeCurRe,
                curIm = activeCurIm,
                activePower = activePower,
                oppositePower = if (rightIsFar) avgNegPower else avgPosPower,
                noiseFloor = noiseFloor,
                peakIdx = peakIdx,
                startHz = rawBeatHz,
                speedOfSoundMps = refC
            )
        } else {
            null
        }
        if (twoTone != null && twoTone.residual <= WIDE_MULTIPATH_TWO_TONE_RES) rawBeatHz = twoTone.mainHz

        if (beatLocked && rawBeatHz.isFinite()) {
            smoothedBeatHz = if (smoothedBeatHz.isNaN()) {
                rawBeatHz
            } else {
                smoothedBeatHz + BEAT_FREQ_EMA_ALPHA * (rawBeatHz - smoothedBeatHz)
            }
        }

        // 9. Relative deltaT comes from the cross-spectrum delay tracker (updated above), not from this peak
        val delay = lastDelay
        val isLocked = delay != null && delay.isTracking

        // 10. Split-half chirp beat consistency + Hann-mainlobe residual multipath detector (WIDE mode only)
        var multipathDetected = false
        if (band == ChirpBand.WIDE && beatLocked && rawBeatHz.isFinite()) {
            val fH1 = computeSplitHalfPeakHz(0, rawBeatHz, rightIsFar)
            val fH2 = computeSplitHalfPeakHz(halfFrameSamples, rawBeatHz, rightIsFar)
            val rawDivHz = fH1 - fH2
            // Average the signed split: averaging |split| rectifies measurement noise into a false echo
            multipathSplitEmaHz = if (!multipathDivInit) {
                multipathDivInit = true
                rawDivHz
            } else {
                multipathSplitEmaHz + MULTIPATH_EMA_ALPHA * (rawDivHz - multipathSplitEmaHz)
            }
            multipathDivEmaHz = abs(multipathSplitEmaHz)
            val nearLeakBrotherConfirmed = twoTone != null
            val measuredRes = twoTone?.residual
                ?: computeMainlobeResidual(activeCurRe, activeCurIm, peakIdx, rawBeatHz)
            // Remove the part of the residual that plain noise at this SNR would produce
            val noiseRes2 = RESIDUAL_NOISE_PEAK_POWER * noiseFloor / peakPow.coerceAtLeast(1e-18)
            val rawMainlobeRes = sqrt(max(measuredRes * measuredRes - noiseRes2, 0.0))
            mainlobeResEma = if (!mainlobeResInit) {
                mainlobeResInit = true
                rawMainlobeRes
            } else {
                mainlobeResEma + MULTIPATH_EMA_ALPHA * (rawMainlobeRes - mainlobeResEma)
            }
            val boundaryClamped = peakIdx <= idxMin + 1 || peakIdx >= idxMax - 1
            // Before calibration there is no absolute reading to protect and no fingerprint to compare with
            multipathDetected = boundaryClamped || (calibratedPathLengthM.isFinite() && run {
                val normal = echoFingerprint ?: calibratedFingerprint ?: FLAT_MICROPHONES
                val excessSplitHz = abs(multipathSplitEmaHz - normal.splitHz)
                val excessResidual = mainlobeResEma - normal.residual
                if (nearLeakBrotherConfirmed) {
                    // When opposite-side -f_near energy confirms a healthy chassis-leak brother peak,
                    // trust the 2-tone Hann residual so normal brother peaks do not hide the reading.
                    excessResidual > WIDE_MULTIPATH_TWO_TONE_RES
                } else {
                    excessSplitHz > WIDE_MULTIPATH_SPLIT_HZ ||
                        (excessSplitHz > WIDE_MULTIPATH_JOINT_SPLIT_HZ && excessResidual > WIDE_MULTIPATH_MAINLOBE_RES)
                }
            })
        } else if (band == ChirpBand.WIDE) {
            multipathDivInit = false
            multipathDivEmaHz = 0.0
            multipathSplitEmaHz = 0.0
            mainlobeResInit = false
            mainlobeResEma = 0.0
        }

        // 11. Direct absolute T_amb from beat frequency + calibrated d_STMDD via Cramer (1993)
        //     Restricted strictly to clean, multipath-free WIDE frames (SILENT 4 kHz is relative-only).
        val absTempC = if (band == ChirpBand.WIDE &&
            beatLocked &&
            !multipathDetected &&
            !windDetected &&
            calibratedPathLengthM.isFinite() &&
            smoothedBeatHz.isFinite() &&
            smoothedBeatHz > 1.0
        ) {
            val speedMps = (calibratedPathLengthM * band.bandwidthHz) / (smoothedBeatHz * durationSec)
            val solved = CramerAcoustics.tempFromSpeedOfSoundC(
                targetSpeedMps = speedMps,
                rhFraction = rhFraction,
                pressurePa = pressurePa
            )
            if (solved.isFinite() && solved > -19.5 && solved < 55.0) solved else Double.NaN
        } else {
            Double.NaN
        }

        return FmcwFrameResult(
            beatFreqHz = rawBeatHz,
            smoothedBeatFreqHz = smoothedBeatHz,
            snrDb = if (delay != null && isLocked) delay.snrDb else snrDb,
            isLocked = isLocked,
            stereoSeparated = true,
            rightIsFar = rightIsFar,
            deltaPhaseFromZeroRad = deltaPhaseFromZero(),
            windDetected = windDetected,
            windScore = windScore,
            zeroGen = appliedZeroGen,
            absoluteTempC = absTempC,
            multipathDetected = multipathDetected,
            multipathScoreHz = if (band == ChirpBand.WIDE) multipathDivEmaHz else 0.0,
            deltaPhaseSigmaRad = if (isLocked && delay != null) phaseSigma(delay) else Double.NaN,
            sceneDisturbed = delay?.sceneDisturbed ?: false
        )
    }

    /** Feed both raw channels to the delay tracker and apply any pending zero request. */
    private fun updateDelayTracking(
        nominalPathLengthM: Double,
        calibratedPathLengthM: Double,
        refTempC: Double,
        rhFraction: Double,
        pressurePa: Double
    ) {
        val pathM = (if (calibratedPathLengthM.isFinite()) calibratedPathLengthM else nominalPathLengthM)
            .let { if (it.isFinite()) it.coerceIn(0.03, 0.24) else 0.14 }
        val speedMps = CramerAcoustics.speedOfSoundMps(refTempC, rhFraction, pressurePa)
        val est = delayTracker.push(ringL, ringR, pathM, speedMps)
        lastDelay = est
        // Warmer air shortens the delay: positive phase = warmer
        if (est.isTracking) trackedPhaseRad = -TWO_PI * band.centerFreqHz * est.deltaTauSec

        val targetZeroGen = pendingZeroGen.get()
        if (est.isTracking) {
            if (appliedZeroGen != targetZeroGen || zeroBaselinePhase.isNaN()) {
                zeroBaselinePhase = trackedPhaseRad
                delayTracker.onZeroed()
                appliedZeroGen = targetZeroGen
            }
        } else if (appliedZeroGen != targetZeroGen) {
            zeroBaselinePhase = Double.NaN
            appliedZeroGen = targetZeroGen
        }
    }

    private fun deltaPhaseFromZero(): Double =
        if (zeroBaselinePhase.isNaN()) 0.0 else trackedPhaseRad - zeroBaselinePhase

    private fun phaseSigma(est: CrossSpectrumDelayTracker.Estimate): Double =
        TWO_PI * band.centerFreqHz * est.sigmaTauSec

    /** Result for frames where the beat analysis is skipped but delay tracking continues. */
    private fun delayOnlyResult(windDetected: Boolean, windScore: Double): FmcwFrameResult {
        val est = lastDelay
        val locked = est != null && est.isTracking
        return FmcwFrameResult(
            beatFreqHz = Double.NaN,
            smoothedBeatFreqHz = smoothedBeatHz,
            snrDb = est?.snrDb ?: -100.0,
            isLocked = locked,
            stereoSeparated = true,
            rightIsFar = polarityScore > 0.0,
            deltaPhaseFromZeroRad = deltaPhaseFromZero(),
            windDetected = windDetected,
            windScore = windScore,
            zeroGen = appliedZeroGen,
            deltaPhaseSigmaRad = if (locked && est != null) phaseSigma(est) else Double.NaN,
            sceneDisturbed = est?.sceneDisturbed ?: false
        )
    }

    /**
     * Exact midpoint-referenced Zoom-DFT via Bluestein's Chirp-Z Transform in O(L log L).
     * Passing [conjugateInput] = true computes the negative-frequency spectrum via conjugation identity.
     */
    private fun evaluateZoomCzt(
        conjugateInput: Boolean,
        outRe: DoubleArray,
        outIm: DoubleArray
    ) {
        cztWorkRe.fill(0.0)
        cztWorkIm.fill(0.0)
        for (n in 0 until frameSamples) {
            val xr = mixRe[n]
            val xi = if (conjugateInput) -mixIm[n] else mixIm[n]
            val wr = cztInWRe[n]
            val wi = cztInWIm[n]
            cztWorkRe[n] = xr * wr - xi * wi
            cztWorkIm[n] = xr * wi + xi * wr
        }
        Radix2Fft.transform(cztWorkRe, cztWorkIm, inverse = false)
        for (k in 0 until cztFftLen) {
            val ar = cztWorkRe[k]
            val ai = cztWorkIm[k]
            val kr = cztKernelFftRe[k]
            val ki = cztKernelFftIm[k]
            cztWorkRe[k] = ar * kr - ai * ki
            cztWorkIm[k] = ar * ki + ai * kr
        }
        Radix2Fft.transform(cztWorkRe, cztWorkIm, inverse = true)
        for (b in 0 until zoomCount) {
            val ar = cztWorkRe[b]
            val ai = cztWorkIm[b]
            val wr = cztOutWRe[b]
            val wi = cztOutWIm[b]
            val yr = ar * wr - ai * wi
            val yi = ar * wi + ai * wr
            outRe[b] = yr
            outIm[b] = if (conjugateInput) -yi else yi
        }
    }

    /**
     * Evaluate beat-frequency peak on one half of the unwindowed baseband chirp mix.
     * For a linear chirp, the two time halves correspond to disjoint frequency sub-bands
     * (1-11 kHz vs 11-21 kHz in WIDE mode); a close multipath echo pulls the two halves
     * apart in frequency even when it merges inside the full-frame mainlobe.
     */
    private fun computeSplitHalfPeakHz(
        startIdx: Int,
        centerFreqHz: Double,
        rightIsFar: Boolean
    ): Double {
        var dcRe = 0.0
        var dcIm = 0.0
        for (i in 0 until halfFrameSamples) {
            val w = halfHannWindow[i]
            dcRe += unwindowedMixRe[startIdx + i] * w
            dcIm += unwindowedMixIm[startIdx + i] * w
        }
        val invWSum = 1.0 / halfHannSum
        dcRe *= invWSum
        dcIm *= invWSum
        for (i in 0 until halfFrameSamples) {
            val w = halfHannWindow[i]
            halfScratchRe[i] = (unwindowedMixRe[startIdx + i] - dcRe) * w
            halfScratchIm[i] = (unwindowedMixIm[startIdx + i] - dcIm) * w
        }

        val midHalf = 0.5 * (halfFrameSamples - 1)
        val invFs = 1.0 / sampleRateHz
        var bestIdx = 18
        var bestPow = -1.0
        for (j in 0..36) {
            val f = (centerFreqHz - 18.0 + j * 1.0).coerceAtLeast(1.0)
            val dOmega = TWO_PI * f * invFs
            val startAngle = -dOmega * midHalf
            var c = cos(startAngle)
            var s = sin(startAngle)
            val stepC = cos(dOmega)
            val stepS = sin(dOmega)
            var sr = 0.0
            var si = 0.0
            for (n in 0 until halfFrameSamples) {
                val xr = halfScratchRe[n]
                val xi = halfScratchIm[n]
                if (rightIsFar) {
                    sr += xr * c + xi * s
                    si += xi * c - xr * s
                } else {
                    sr += xr * c - xi * s
                    si += xi * c + xr * s
                }
                val nextC = c * stepC - s * stepS
                s = s * stepC + c * stepS
                c = nextC
            }
            val p = sr * sr + si * si
            splitGridPow[j] = p
            if (p > bestPow) {
                bestPow = p
                bestIdx = j
            }
        }
        val baseFreq = (centerFreqHz - 18.0 + bestIdx * 1.0).coerceAtLeast(1.0)
        if (bestIdx in 1..35) {
            val pL = ln(splitGridPow[bestIdx - 1].coerceAtLeast(1e-18))
            val pC = ln(splitGridPow[bestIdx].coerceAtLeast(1e-18))
            val pR = ln(splitGridPow[bestIdx + 1].coerceAtLeast(1e-18))
            val denom = pL - 2.0 * pC + pR
            if (denom < -1e-9) {
                val delta = (0.5 * (pL - pR) / denom).coerceIn(-0.5, 0.5)
                return (baseFreq + delta).coerceAtLeast(1.0)
            }
        }
        return baseFreq
    }

    /**
     * Closed-form normalized Hann window mainlobe kernel W_hann(df) at offset [dfHz].
     */
    private fun hannKernelNorm(dfHz: Double): Double {
        val x = dfHz * durationSec
        if (abs(x) < 1e-7) return 1.0
        if (abs(abs(x) - 1.0) < 1e-7) return 0.5
        return sin(PI * x) / (PI * x * (1.0 - x * x))
    }

    /**
     * Closed-form normalized Hann mainlobe residual of a single tone at [rawBeatHz]; large values
     * mean a second in-band arrival (close echo) is distorting the peak.
     */
    private fun computeMainlobeResidual(
        curRe: DoubleArray,
        curIm: DoubleArray,
        peakIdx: Int,
        rawBeatHz: Double
    ): Double {
        val wPeak = hannKernelNorm(zoomMinHz + peakIdx * zoomStepHz - rawBeatHz)
        if (abs(wPeak) < 0.25) return 0.0
        val a0Re = curRe[peakIdx] / wPeak
        val a0Im = curIm[peakIdx] / wPeak
        val a0Mag = hypot(a0Re, a0Im)
        if (a0Mag <= 1e-18) return 0.0
        var maxRes = 0.0
        for (binOff in -28..28 step 4) {
            if (binOff in -8..8) continue
            val k = peakIdx + binOff
            if (k !in 0 until zoomCount) continue
            val w = hannKernelNorm(zoomMinHz + k * zoomStepHz - rawBeatHz)
            val res = hypot(curRe[k] - a0Re * w, curIm[k] - a0Im * w) / a0Mag
            if (res > maxRes) maxRes = res
        }
        return maxRes
    }

    private class TwoToneFit(val mainHz: Double, val residual: Double)

    /**
     * If chassis leak is present (near-mic offset 2.0..4.8 cm, seen as a tone at -f_near on the
     * opposite side), least-squares fit main + brother Hann tones and return the main
     * frequency plus the worst unexplained bin relative to the main amplitude. Null otherwise.
     */
    private fun fitLeakBrother(
        curRe: DoubleArray,
        curIm: DoubleArray,
        activePower: DoubleArray,
        oppositePower: DoubleArray,
        noiseFloor: Double,
        peakIdx: Int,
        startHz: Double,
        speedOfSoundMps: Double
    ): TwoToneFit? {
        val cSafe = if (speedOfSoundMps.isFinite() && speedOfSoundMps > 280.0) speedOfSoundMps else 343.0
        val slope = band.bandwidthHz / (durationSec * cSafe)
        // The brother sits inside the main mainlobe (often with no local maximum of its own), but the
        // same near-mic leak leaves an isolated tone at -f_near on the opposite side. Seed the fit from it.
        val oppLo = ((0.020 * slope - zoomMinHz) / zoomStepHz).toInt().coerceIn(1, zoomCount - 2)
        val oppHi = ((0.048 * slope - zoomMinHz) / zoomStepHz).toInt().coerceIn(oppLo, zoomCount - 2)
        var oppIdx = -1
        var oppPow = max(noiseFloor * 4.0, activePower[peakIdx] * 0.01)
        for (k in oppLo..oppHi) {
            val pk = oppositePower[k]
            if (pk >= oppPow && pk >= oppositePower[k - 1] && pk > oppositePower[k + 1]) {
                oppPow = pk
                oppIdx = k
            }
        }
        if (oppIdx < 0) return null
        val broStartHz = startHz + zoomMinHz + oppIdx * zoomStepHz
        val broIdx = ((broStartHz - zoomMinHz) / zoomStepHz).toInt().coerceIn(1, zoomCount - 2)

        val lo = (peakIdx - 20).coerceAtLeast(0)
        val hi = (broIdx + 20).coerceAtMost(zoomCount - 1)
        var a1Re = 0.0; var a1Im = 0.0; var a2Re = 0.0; var a2Im = 0.0

        // Solve the complex amplitudes for fixed frequencies; returns the summed squared residual.
        fun solve(f1: Double, f2: Double): Double {
            var g11 = 0.0; var g12 = 0.0; var g22 = 0.0
            var b1Re = 0.0; var b1Im = 0.0; var b2Re = 0.0; var b2Im = 0.0; var yy = 0.0
            for (k in lo..hi step 2) {
                val f = zoomMinHz + k * zoomStepHz
                val w1 = hannKernelNorm(f - f1)
                val w2 = hannKernelNorm(f - f2)
                g11 += w1 * w1; g12 += w1 * w2; g22 += w2 * w2
                b1Re += w1 * curRe[k]; b1Im += w1 * curIm[k]
                b2Re += w2 * curRe[k]; b2Im += w2 * curIm[k]
                yy += curRe[k] * curRe[k] + curIm[k] * curIm[k]
            }
            val det = g11 * g22 - g12 * g12
            if (abs(det) < 1e-9) return Double.POSITIVE_INFINITY
            a1Re = (g22 * b1Re - g12 * b2Re) / det
            a1Im = (g22 * b1Im - g12 * b2Im) / det
            a2Re = (g11 * b2Re - g12 * b1Re) / det
            a2Im = (g11 * b2Im - g12 * b1Im) / det
            return yy - (a1Re * b1Re + a1Im * b1Im + a2Re * b2Re + a2Im * b2Im)
        }

        var f1 = startHz
        var f2 = broStartHz
        var best = solve(f1, f2)
        var step = 0.8
        repeat(8) {
            var moved = true
            var guard = 0
            while (moved && guard++ < 6) {
                moved = false
                for (dir in 0 until 4) {
                    val t1 = if (dir == 0) f1 + step else if (dir == 1) f1 - step else f1
                    val t2 = if (dir == 2) f2 + step else if (dir == 3) f2 - step else f2
                    if (abs(t1 - startHz) > 4.0 || abs(t2 - broStartHz) > 6.0) continue
                    val r = solve(t1, t2)
                    if (r < best) { best = r; f1 = t1; f2 = t2; moved = true }
                }
            }
            step *= 0.5
        }
        solve(f1, f2)
        val a1Mag = hypot(a1Re, a1Im)
        if (a1Mag <= 1e-18) return null
        var maxRes = 0.0
        for (k in lo..hi step 2) {
            val f = zoomMinHz + k * zoomStepHz
            val w1 = hannKernelNorm(f - f1)
            val w2 = hannKernelNorm(f - f2)
            val res = hypot(curRe[k] - a1Re * w1 - a2Re * w2, curIm[k] - a1Im * w1 - a2Im * w2) / a1Mag
            if (res > maxRes) maxRes = res
        }
        return TwoToneFit(f1, maxRes)
    }

    /**
     * Solve exact effective speaker-to-two-microphone distance difference d_STMDD (m)
     * from an averaged beat frequency at a known reference temperature using Cramer (1993), and remember
     * the current [EchoFingerprint] as this phone's normal.
     */
    fun calibratePathLengthM(
        meanBeatFreqHz: Double,
        refTempC: Double,
        rhFraction: Double = CramerAcoustics.DEFAULT_RH_FRACTION,
        pressurePa: Double = CramerAcoustics.DEFAULT_PRESSURE_PA
    ): Double {
        if (!meanBeatFreqHz.isFinite() || meanBeatFreqHz <= 1.0 || !refTempC.isFinite()) return Double.NaN
        val cRef = CramerAcoustics.speedOfSoundMps(refTempC, rhFraction, pressurePa)
        val d = (cRef * meanBeatFreqHz * durationSec) / band.bandwidthHz
        if (!d.isFinite() || d !in 0.02..0.24) return Double.NaN
        currentEchoFingerprint()?.let { calibratedFingerprint = it }
        return d
    }

    /** Current echo-gate reading, to be stored with a calibration; null until WIDE has locked. */
    fun currentEchoFingerprint(): EchoFingerprint? =
        if (multipathDivInit && mainlobeResInit) EchoFingerprint(multipathSplitEmaHz, mainlobeResEma) else null

    private fun findChirpStartOffset(buf2N: DoubleArray): Pair<Int, Double> {
        syncRe.fill(0.0)
        syncIm.fill(0.0)
        val n2 = frameSamples * 2
        for (i in 0 until n2) syncRe[i] = buf2N[i]
        Radix2Fft.transform(syncRe, syncIm, inverse = false)
        // Multiply by reference conjugate and form analytic cross-correlation spectrum
        // (zero negative frequencies) so IFFT yields a smooth, carrier-free envelope hypot(re, im).
        val half = syncFftLen / 2
        for (i in 0..half) {
            val sr = syncRe[i]; val si = syncIm[i]
            val rr = syncRefConjRe[i]; val ri = syncRefConjIm[i]
            val scale = if (i == 0 || i == half) 1.0 else 2.0
            syncRe[i] = (sr * rr - si * ri) * scale
            syncIm[i] = (sr * ri + si * rr) * scale
        }
        for (i in (half + 1) until syncFftLen) {
            syncRe[i] = 0.0
            syncIm[i] = 0.0
        }
        Radix2Fft.transform(syncRe, syncIm, inverse = true)

        var bestIdx = 0
        var bestVal = Double.NEGATIVE_INFINITY
        // Valid contiguous chirp start lies in [0, frameSamples]
        for (i in 0..frameSamples) {
            val v = hypot(syncRe[i], syncIm[i])
            if (v > bestVal) {
                bestVal = v
                bestIdx = i
            }
        }
        val frac = if (bestIdx in 1 until frameSamples) {
            val vL = hypot(syncRe[bestIdx - 1], syncIm[bestIdx - 1])
            val vC = hypot(syncRe[bestIdx], syncIm[bestIdx])
            val vR = hypot(syncRe[bestIdx + 1], syncIm[bestIdx + 1])
            val denom = (vL - 2.0 * vC + vR)
            if (denom < -1e-12) (0.5 * (vL - vR) / denom).coerceIn(-0.5, 0.5) else 0.0
        } else {
            0.0
        }
        return bestIdx to frac
    }

    private fun computeEqualizedAnalytic(lIn: DoubleArray, rIn: DoubleArray) {
        fftLRe.fill(0.0); fftLIm.fill(0.0)
        fftRRe.fill(0.0); fftRIm.fill(0.0)
        for (i in 0 until frameSamples) {
            fftLRe[i] = lIn[i]
            fftRRe[i] = rIn[i]
        }
        Radix2Fft.transform(fftLRe, fftLIm, inverse = false)
        Radix2Fft.transform(fftRRe, fftRIm, inverse = false)

        // Update smoothed in-band channel magnitude response |H(f)|
        for (k in minPassBin..maxPassBin) {
            val mag = 0.5 * (hypot(fftLRe[k], fftLIm[k]) + hypot(fftRRe[k], fftRIm[k]))
            channelMagEma[k] = if (!channelMagInit) mag else (channelMagEma[k] + 0.15 * (mag - channelMagEma[k]))
        }
        channelMagInit = true

        // Smooth |H(f)| across +/-16 frequency bins (~187 Hz) so equalizer corrects speaker/mic
        // roll-off without inverting narrowband multipath comb-filter notches.
        var maxH = 1e-9
        for (k in minPassBin..maxPassBin) {
            val lo = (k - EQ_SMOOTH_HALF_BINS).coerceAtLeast(minPassBin)
            val hi = (k + EQ_SMOOTH_HALF_BINS).coerceAtMost(maxPassBin)
            var sum = 0.0
            for (m in lo..hi) sum += channelMagEma[m]
            val avg = sum / (hi - lo + 1)
            channelMagSmooth[k] = avg
            if (avg > maxH) maxH = avg
        }

        // Zero DC, out-of-band, and negative frequencies (analytic Hilbert), apply de-whitening & EQ
        val reg = EQ_REG_DELTA * maxH
        for (k in 0 until fftLen) {
            if (k in minPassBin..maxPassBin) {
                // Regularized reciprocal equalizer H'(f) = gamma / (|H(f)| + c_delta * gamma), capped at 4x
                val eqGain = (maxH / (channelMagSmooth[k] + reg)).coerceIn(0.5, 4.0) * 2.0
                val dwRe = dewhitenRe[k]
                val dwIm = dewhitenIm[k]

                val lr = fftLRe[k]; val li = fftLIm[k]
                fftLRe[k] = (lr * dwRe - li * dwIm) * eqGain
                fftLIm[k] = (lr * dwIm + li * dwRe) * eqGain

                val rr = fftRRe[k]; val ri = fftRIm[k]
                fftRRe[k] = (rr * dwRe - ri * dwIm) * eqGain
                fftRIm[k] = (rr * dwIm + ri * dwRe) * eqGain
            } else {
                fftLRe[k] = 0.0; fftLIm[k] = 0.0
                fftRRe[k] = 0.0; fftRIm[k] = 0.0
            }
        }
        Radix2Fft.transform(fftLRe, fftLIm, inverse = true)
        Radix2Fft.transform(fftRRe, fftRIm, inverse = true)
    }

    /**
     * Suppress short-duration impulsive acoustic bursts (claps/knocks/traffic spikes) across
     * 32 time sub-windows of the mixed baseband signal without distorting stationary air-borne tone.
     */
    private fun clampImpulsiveSubwindows(re: DoubleArray, im: DoubleArray) {
        val subCount = subRmsScratch.size
        val subLen = frameSamples / subCount
        if (subLen < 16) return
        for (s in 0 until subCount) {
            val base = s * subLen
            var e = 0.0
            for (k in 0 until subLen) {
                val r = re[base + k]; val i = im[base + k]
                e += r * r + i * i
            }
            subRmsScratch[s] = sqrt(e / subLen)
        }
        System.arraycopy(subRmsScratch, 0, subRmsSorted, 0, subCount)
        subRmsSorted.sort()
        val medianRms = subRmsSorted[subCount / 2].coerceAtLeast(1e-12)
        val capRms = medianRms * 2.8
        for (s in 0 until subCount) {
            if (subRmsScratch[s] > capRms) {
                val scale = capRms / subRmsScratch[s]
                val base = s * subLen
                for (k in 0 until subLen) {
                    re[base + k] *= scale
                    im[base + k] *= scale
                }
            }
        }
    }

    /**
     * AcuTe+ Algorithm 1 MAP multipath peak selection:
     * In WIDE mode (20 kHz, 1.7 cm resolution), evaluates each significant local maximum
     * (>= 50% of peak amplitude and >= +6 dB above baseband noise) for a strictly weaker,
     * prominent structure-borne x near-air companion "brother peak" offset by +f_delta
     * (~15..30 Hz for typical 2.2..4.5 cm speaker-to-near-mic spacing), combined with a gentle
     * physical baseline prior around [expectedBeatHz] so room reflections and brother peaks
     * themselves cannot hijack the direct air-borne path.
     */
    private fun selectMainPeakIndex(
        power: DoubleArray,
        idxMin: Int,
        idxMax: Int,
        noiseFloor: Double,
        expectedBeatHz: Double,
        isCalibrated: Boolean,
        speedOfSoundMps: Double = 343.0
    ): Int {
        var maxRawPow = 0.0
        var maxRawIdx = idxMin
        var maxLocalPow = 0.0
        var maxLocalIdx = -1
        for (b in idxMin..idxMax) {
            val p = power[b]
            if (p > maxRawPow) {
                maxRawPow = p
                maxRawIdx = b
            }
            if (p >= power[b - 1] && p > power[b + 1] && p > maxLocalPow) {
                maxLocalPow = p
                maxLocalIdx = b
            }
        }
        val maxIdx = if (maxLocalIdx >= 0) maxLocalIdx else maxRawIdx
        val maxPow = if (maxLocalIdx >= 0) maxLocalPow else maxRawPow
        if (band != ChirpBand.WIDE || maxPow <= 1e-18) return maxIdx

        // Collect distinct local maxima above 50% of max magnitude (25% of max power) and +6 dB SNR
        val powThresh = max(maxPow * 0.25, noiseFloor * 4.0)
        var candCount = 0
        for (b in idxMin..idxMax) {
            val p = power[b]
            if (p >= powThresh && p >= power[b - 1] && p > power[b + 1]) {
                peakCandidates[candCount++] = b
            }
        }
        if (candCount == 0) return maxIdx
        if (candCount == 1) return peakCandidates[0]

        // Expected brother-peak offset f_delta = (B / T) * (d_near / c) ~ 23 Hz (for ~3.4 cm spacing)
        val cRef = if (speedOfSoundMps.isFinite() && speedOfSoundMps > 280.0) speedOfSoundMps else 343.0
        val expectedOffsetHz = (band.bandwidthHz / durationSec) * (0.034 / cRef)
        val sigmaHz = 7.0
        val twoSigmaSq = 2.0 * sigmaHz * sigmaHz
        val broMinOff = ((expectedOffsetHz - 10.0) / zoomStepHz).toInt().coerceAtLeast(4)
        val broMaxOff = ((expectedOffsetHz + 12.0) / zoomStepHz).toInt().coerceAtLeast(broMinOff + 4)

        val hasPrior = expectedBeatHz.isFinite() && expectedBeatHz > 1.0
        val priorSigmaHz = if (hasPrior) {
            (if (isCalibrated) 0.12 else 0.25) * max(expectedBeatHz, 25.0)
        } else {
            1.0
        }
        val twoPriorSigmaSq = 2.0 * priorSigmaHz * priorSigmaHz
        val priorFloor = if (isCalibrated) 0.45 else 0.60

        var bestIdx = maxIdx
        var bestScore = Double.NEGATIVE_INFINITY
        for (ci in 0 until candCount) {
            val cIdx = peakCandidates[ci]
            val mainPow = power[cIdx]
            val mainAmp = sqrt(mainPow)

            // Search strictly above cIdx for a genuine weaker companion brother peak:
            // - Must clear baseband noise floor by >= +6 dB (noiseFloor * 4.0)
            // - Must be >= 8% and < 95% of candidate amplitude (rejects noise ripples and
            //   prevents an early spurious peak from claiming the stronger true main peak as its brother)
            var bestBroEvidence = 0.0
            val bStart = cIdx + broMinOff
            if (bStart <= zoomCount - 2) {
                val bEnd = (cIdx + broMaxOff).coerceAtMost(zoomCount - 2)
                val minBroPow = max(noiseFloor * 4.0, mainPow * 0.0064) // >= +6 dB SNR & >= 0.08 * mainAmp
                val maxBroPow = mainPow * 0.9025 // < 0.95 * mainAmp
                for (k in bStart..bEnd) {
                    val pk = power[k]
                    if (pk >= minBroPow && pk <= maxBroPow && pk >= power[k - 1] && pk > power[k + 1]) {
                        val broAmp = sqrt(pk)
                        val broRatio = (broAmp / mainAmp).coerceIn(0.0, 0.85)
                        val df = (k - cIdx) * zoomStepHz
                        val distWeight = exp(-((df - expectedOffsetHz) * (df - expectedOffsetHz)) / twoSigmaSq)
                        val evidence = broRatio * distWeight
                        if (evidence > bestBroEvidence) {
                            bestBroEvidence = evidence
                        }
                    }
                }
            }

            val brotherBonus = 1.0 + 0.85 * bestBroEvidence
            val priorWeight = if (hasPrior) {
                val candFreqHz = zoomMinHz + cIdx * zoomStepHz
                val dfPrior = candFreqHz - expectedBeatHz
                priorFloor + (1.0 - priorFloor) * exp(-(dfPrior * dfPrior) / twoPriorSigmaSq)
            } else {
                1.0
            }
            val score = mainAmp * brotherBonus * priorWeight
            if (score > bestScore) {
                bestScore = score
                bestIdx = cIdx
            }
        }
        return bestIdx
    }

    private fun detectIncoherentWind(stereoSeparated: Boolean): Pair<Boolean, Double> {
        if (!stereoSeparated || frameSamples < WIND_SUBFRAMES * 8) return false to 0.0
        val subLen = frameSamples / WIND_SUBFRAMES
        val invSub = 1.0 / subLen
        var grandL = 0.0
        var grandR = 0.0
        for (s in 0 until WIND_SUBFRAMES) {
            val base = frameSamples + s * subLen
            var sl = 0.0
            var sr = 0.0
            for (k in 0 until subLen) {
                sl += ringL[base + k]
                sr += ringR[base + k]
            }
            val ml = sl * invSub
            val mr = sr * invSub
            windSubMeanL[s] = ml
            windSubMeanR[s] = mr
            grandL += ml
            grandR += mr
        }
        grandL /= WIND_SUBFRAMES
        grandR /= WIND_SUBFRAMES

        var varL = 0.0
        var varR = 0.0
        var cov = 0.0
        for (s in 0 until WIND_SUBFRAMES) {
            val dl = windSubMeanL[s] - grandL
            val dr = windSubMeanR[s] - grandR
            varL += dl * dl
            varR += dr * dr
            cov += dl * dr
        }
        val peakLfRms = max(sqrt(varL / WIND_SUBFRAMES), sqrt(varR / WIND_SUBFRAMES))
        if (peakLfRms < 1e-6) return false to 0.0
        val denom = sqrt(varL * varR)
        val corr = if (denom > 1e-12) (cov / denom).coerceIn(-1.0, 1.0) else 0.0
        val score = (peakLfRms / WIND_RMS_THRESHOLD) * (1.0 - corr).coerceIn(0.0, 1.5)
        return (peakLfRms > WIND_RMS_THRESHOLD && corr < WIND_MAX_COHERENCE) to score
    }
}
