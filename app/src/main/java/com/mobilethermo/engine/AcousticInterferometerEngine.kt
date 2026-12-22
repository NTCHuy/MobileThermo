package com.mobilethermo.engine

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import androidx.core.content.ContextCompat
import com.mobilethermo.physics.CramerAcoustics
import com.mobilethermo.physics.LockInDemodulator
import com.mobilethermo.physics.StereoBinProbe
import com.mobilethermo.physics.StereoSweepAnalyzer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin

/**
 * Production Android Acoustic Phase Interferometer Engine.
 * Emits a volume-normalized, low-SPL (<= -17 to -31 dBFS), soft-ramped CW near-ultrasonic tone
 * (14.0-20.5 kHz) using a continuous wrapped phase accumulator and demodulates via:
 * 1. Dual-mic differential stereo capture (CHANNEL_IN_STEREO, arg(Z_far * Z_near*)) when true
 *    spatially separated top/bottom microphones are verified at runtime — cancelling TX-RX clock
 *    skew, AudioTrack underruns, and speaker voice-coil phase drift;
 * 2. Automatic single-mic coherent I/Q lock-in fallback on mono-only or mono-duplicated HALs.
 *
 * Safety & compatibility:
 * - Auto-mutes when wired/USB/Bluetooth headphones or hearing aids are connected.
 * - Detects muted media volume (STREAM_MUSIC == 0) and reports Status.MUTED.
 * - Scales digital TX amplitude inversely against STREAM_MUSIC volume to suppress room multipath
 *   reverberation and speaker diaphragm excursion drift.
 * - Falls back cleanly from 48 kHz to 44.1 kHz and stereo to mono capture if needed.
 * - Probes UNPROCESSED -> CAMCORDER -> VOICE_RECOGNITION audio sources.
 * - Unblocks native AudioTrack/AudioRecord I/O before joining threads on stop().
 * - Zero fake data: reports IDLE / PERMISSION_DENIED / HEADPHONES_BLOCKED / MUTED / ERROR honestly.
 */
class AcousticInterferometerEngine(private val context: Context) {

    enum class Status {
        IDLE, SWEEPING, SETTLING, LOCKED, PERMISSION_DENIED, HEADPHONES_BLOCKED, MUTED, ERROR
    }

    enum class CaptureMode {
        NONE, MONO, DUAL_MIC
    }

    data class AcousticReading(
        val status: Status = Status.IDLE,
        val carrierFreqHz: Double = 18_000.0,
        val snrDb: Double = Double.NaN,
        val deltaPhaseRad: Double = 0.0,
        val deltaTC: Double = 0.0,
        val isLocked: Boolean = false,
        val pathLengthM: Double = DEFAULT_PATH_LENGTH_M,
        val zeroGen: Int = 0,
        val captureMode: CaptureMode = CaptureMode.NONE,
        val windDetected: Boolean = false,
        val estimatedPathLengthM: Double = Double.NaN,
        val groupDelayCoherence: Double = 0.0
    )

    companion object {
        const val DEFAULT_PATH_LENGTH_M = 0.14
        private const val DEFAULT_DUAL_MIC_MONO_SPEAKER_PATH_M = 0.130
        private val SUPPORTED_SAMPLE_RATES = intArrayOf(48_000, 44_100)
        private const val BLOCK_DURATION_MS = 100
        private const val BASE_TX_AMPLITUDE = 0.09 // ~ -20.9 dBFS nominal at 30% media volume
        private const val TARGET_EFFECTIVE_SPL_AMP = 0.027 // ~ -31 dBFS at 100% media volume
        private const val MIN_TX_AMPLITUDE = 0.025
        private const val MAX_TX_AMPLITUDE = 0.14
        private const val TWO_PI = 2.0 * PI
        private val SWEEP_FREQS_HZ = doubleArrayOf(
            14_000.0, 15_000.0, 16_000.0, 17_000.0, 17_500.0, 18_000.0,
            18_500.0, 19_000.0, 19_500.0, 20_000.0, 20_500.0
        )

        private val EXTERNAL_OUTPUT_TYPES: Set<Int> = buildSet {
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            add(AudioDeviceInfo.TYPE_USB_HEADSET)
            add(AudioDeviceInfo.TYPE_USB_DEVICE)
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                add(AudioDeviceInfo.TYPE_HEARING_AID)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
                add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(AudioDeviceInfo.TYPE_BLE_BROADCAST)
            }
        }
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val _reading = MutableStateFlow(AcousticReading())
    val reading: StateFlow<AcousticReading> = _reading.asStateFlow()

    private val running = AtomicBoolean(false)
    private val sweepRequested = AtomicBoolean(false)

    @Volatile private var activeFreqHz: Double = 18_000.0
    @Volatile private var activeSampleRateHz: Int = 48_000
    @Volatile private var targetTxAmplitude: Double = BASE_TX_AMPLITUDE
    @Volatile private var refTempC: Double = CramerAcoustics.DEFAULT_REF_TEMP_C
    @Volatile private var rhFraction: Double = CramerAcoustics.DEFAULT_RH_FRACTION
    @Volatile private var pressurePa: Double = CramerAcoustics.DEFAULT_PRESSURE_PA
    @Volatile private var pathLengthM: Double = DEFAULT_PATH_LENGTH_M
    @Volatile private var calibratedPathLengthM: Double = Double.NaN
    @Volatile private var stereoLeftOnly: Boolean = true
    @Volatile private var activeCaptureMode: CaptureMode = CaptureMode.NONE
    @Volatile private var invertDifferential: Boolean = false
    @Volatile private var sweepEstimatedPathM: Double = Double.NaN
    @Volatile private var sweepGroupDelayCoherence: Double = 0.0

    @Volatile private var demodulator = LockInDemodulator(sampleRateHz = 48_000, carrierHz = 18_000.0)
    private val lifecycleLock = Any()
    private var callbackThread: HandlerThread? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false

    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var audioRecord: AudioRecord? = null
    private var txThread: Thread? = null
    private var rxThread: Thread? = null
    private var deviceCallbackRegistered = false

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (running.get()) {
                stopInternal(Status.IDLE)
            }
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (running.get() && isExternalOutputConnected()) {
                stopInternal(Status.HEADPHONES_BLOCKED)
            }
        }
    }

    fun updateEnvironmentalContext(
        refTempC: Double,
        rhFraction: Double,
        pressurePa: Double
    ) {
        if (refTempC.isFinite()) this.refTempC = refTempC.coerceIn(-10.0, 50.0)
        if (rhFraction.isFinite()) this.rhFraction = rhFraction.coerceIn(0.05, 0.99)
        if (pressurePa.isFinite()) this.pressurePa = pressurePa.coerceIn(70_000.0, 108_000.0)
    }

    fun updatePathLength(newPathLengthM: Double) {
        if (newPathLengthM.isFinite()) {
            pathLengthM = newPathLengthM.coerceIn(0.015, 0.25)
        }
    }

    fun updateSpeakerGeometry(newPathLengthM: Double, hasDualSpeakers: Boolean) {
        updatePathLength(newPathLengthM)
        stereoLeftOnly = hasDualSpeakers
    }

    fun updateCalibratedPathLength(newCalibratedPathM: Double?) {
        calibratedPathLengthM = if (newCalibratedPathM != null && newCalibratedPathM.isFinite()) {
            newCalibratedPathM.coerceIn(0.02, 0.24)
        } else {
            Double.NaN
        }
    }

    /** Compute effective speaker-to-mic acoustic baseline L (m) for current capture mode & calibration. */
    private fun effectivePathLengthM(): Double {
        val cal = calibratedPathLengthM
        if (cal.isFinite()) return cal
        val nominal = pathLengthM
        if (activeCaptureMode == CaptureMode.DUAL_MIC && !stereoLeftOnly && nominal < 0.06) {
            // Mono-speaker phones gain full top-to-bottom mic baseline in dual-mic stereo mode
            val est = sweepEstimatedPathM
            return if (sweepGroupDelayCoherence >= 0.75 && est.isFinite() && est in 0.07..0.19) {
                est
            } else {
                DEFAULT_DUAL_MIC_MONO_SPEAKER_PATH_M
            }
        }
        return nominal
    }

    fun zeroBaseline(): Int = demodulator.zeroBaseline()

    fun requestCarrierSweep() {
        if (running.get()) {
            sweepRequested.set(true)
        } else {
            start(sweepFirst = true)
        }
    }

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun notifyPermissionDenied() {
        _reading.value = AcousticReading(status = Status.PERMISSION_DENIED)
    }

    @SuppressLint("MissingPermission")
    fun start(sweepFirst: Boolean = true): Boolean = synchronized(lifecycleLock) {
        if (running.get()) return true
        if (!hasRecordPermission()) {
            _reading.value = AcousticReading(status = Status.PERMISSION_DENIED)
            return false
        }
        if (isExternalOutputConnected()) {
            _reading.value = AcousticReading(status = Status.HEADPHONES_BLOCKED)
            return false
        }
        if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            _reading.value = AcousticReading(status = Status.MUTED)
            return false
        }
        if (!requestAudioFocus()) {
            _reading.value = AcousticReading(status = Status.MUTED)
            return false
        }

        val captureCandidates = buildCaptureCandidates()
        var chosenRate = -1
        var chosenStereoRx = false
        var chosenRec: AudioRecord? = null
        var chosenTrack: AudioTrack? = null

        for (rate in SUPPORTED_SAMPLE_RATES) {
            val blockSamples = (rate * BLOCK_DURATION_MS) / 1000
            // Use STEREO output so dual-speaker phones can route LEFT_ONLY (avoiding bottom-speaker
            // 3 cm domination and dual-speaker destructive interference).
            val minPlayBuf = AudioTrack.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minPlayBuf <= 0) continue

            // Keep TX buffer compact (~40-80 ms) so frequency sweep transitions settle within 200 ms
            val txTargetBytes = ((rate * 40) / 1000) * 4 // 40 ms * 2ch * 2 bytes
            val playBufBytes = maxOf(minPlayBuf, txTargetBytes)

            var initializedRec: AudioRecord? = null
            var recIsStereo = false
            for ((source, channelMask) in captureCandidates) {
                val isStereo = (channelMask == AudioFormat.CHANNEL_IN_STEREO)
                val minRecBuf = AudioRecord.getMinBufferSize(
                    rate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minRecBuf <= 0) continue
                val bytesPerFrame = if (isStereo) 4 else 2
                val recBufBytes = maxOf(minRecBuf * 2, blockSamples * bytesPerFrame * 2)
                val rec = try {
                    AudioRecord.Builder()
                        .setAudioSource(source)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(rate)
                                .setChannelMask(channelMask)
                                .build()
                        )
                        .setBufferSizeInBytes(recBufBytes)
                        .build()
                } catch (_: Throwable) {
                    null
                }
                if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                    initializedRec = rec
                    recIsStereo = isStereo
                    break
                } else {
                    rec?.release()
                }
            }

            if (initializedRec == null) continue

            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(playBufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (_: Throwable) {
                null
            }

            if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                initializedRec.release()
                track?.release()
                continue
            }

            chosenRate = rate
            chosenStereoRx = recIsStereo
            chosenRec = initializedRec
            chosenTrack = track
            break
        }

        if (chosenRate <= 0 || chosenRec == null || chosenTrack == null) {
            abandonAudioFocus()
            _reading.value = AcousticReading(status = Status.ERROR)
            return false
        }

        activeSampleRateHz = chosenRate
        targetTxAmplitude = computeAdaptiveTxAmplitude()
        activeCaptureMode = if (chosenStereoRx) CaptureMode.DUAL_MIC else CaptureMode.MONO
        invertDifferential = false
        sweepEstimatedPathM = Double.NaN
        sweepGroupDelayCoherence = 0.0
        val blockSamples = (chosenRate * BLOCK_DURATION_MS) / 1000
        demodulator = LockInDemodulator(sampleRateHz = chosenRate, carrierHz = activeFreqHz)

        audioRecord = chosenRec
        audioTrack = chosenTrack
        if (!deviceCallbackRegistered) {
            val cbThread = HandlerThread("MT-AudioDeviceCb").apply { start() }
            callbackThread = cbThread
            audioManager.registerAudioDeviceCallback(deviceCallback, Handler(cbThread.looper))
            deviceCallbackRegistered = true
        }

        running.set(true)
        sweepRequested.set(sweepFirst)
        _reading.value = AcousticReading(
            status = if (sweepFirst) Status.SWEEPING else Status.SETTLING,
            carrierFreqHz = activeFreqHz,
            pathLengthM = effectivePathLengthM(),
            captureMode = activeCaptureMode
        )

        val tx = Thread({ runTxLoop(chosenTrack, chosenRate) }, "MT-Acoustic-TX")
        val rx = Thread({ runRxLoop(chosenRec, chosenRate, blockSamples, chosenStereoRx) }, "MT-Acoustic-RX")
        txThread = tx
        rxThread = rx
        tx.start()
        rx.start()
        true
    }

    fun stop() {
        stopInternal(Status.IDLE)
    }

    fun release() {
        stopInternal(Status.IDLE)
    }

    private fun stopInternal(finalStatus: Status) {
        synchronized(lifecycleLock) {
            val wasRunning = running.getAndSet(false)
            if (deviceCallbackRegistered) {
                runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
                deviceCallbackRegistered = false
            }
            val cbThread = callbackThread
            callbackThread = null
            cbThread?.quitSafely()
            abandonAudioFocus()

            if (!wasRunning && audioTrack == null && audioRecord == null) {
                activeCaptureMode = CaptureMode.NONE
                _reading.value = AcousticReading(
                    status = finalStatus,
                    carrierFreqHz = activeFreqHz,
                    pathLengthM = effectivePathLengthM(),
                    captureMode = CaptureMode.NONE
                )
                return
            }

            // Unblock native AudioTrack/AudioRecord blocking calls BEFORE joining threads
            val tr = audioTrack
            val rec = audioRecord
            audioTrack = null
            audioRecord = null
            runCatching {
                tr?.pause()
                tr?.flush()
                tr?.stop()
            }
            runCatching {
                rec?.stop()
            }

            val currentThread = Thread.currentThread()
            val tx = txThread
            val rx = rxThread
            txThread = null
            rxThread = null
            if (tx != null && tx != currentThread) runCatching { tx.join(500) }
            if (rx != null && rx != currentThread) runCatching { rx.join(500) }

            runCatching { tr?.release() }
            runCatching { rec?.release() }
            activeCaptureMode = CaptureMode.NONE

            _reading.value = AcousticReading(
                status = finalStatus,
                carrierFreqHz = activeFreqHz,
                pathLengthM = effectivePathLengthM(),
                captureMode = CaptureMode.NONE
            )
        }
    }

    private fun runTxLoop(track: AudioTrack, sampleRateHz: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val chunkFrames = 480 // ~10 ms at 48 kHz for rapid frequency-sweep transitions
        val buf = ShortArray(chunkFrames * 2) // stereo interleaved (L, R)
        var txPhaseRad = 0.0
        var rampGain = 0.0
        var smoothAmp = targetTxAmplitude
        val rampStep = 1.0 / (sampleRateHz * 0.05) // 50 ms soft fade-in
        val ampAlpha = 1.0 / (sampleRateHz * 0.05)

        try {
            track.play()
            while (running.get()) {
                val freq = activeFreqHz
                val leftOnly = stereoLeftOnly
                val tgtAmp = targetTxAmplitude
                val dPhase = TWO_PI * freq / sampleRateHz
                for (i in 0 until chunkFrames) {
                    if (rampGain < 1.0) rampGain = (rampGain + rampStep).coerceAtMost(1.0)
                    smoothAmp += (tgtAmp - smoothAmp) * ampAlpha
                    val s = sin(txPhaseRad) * smoothAmp * rampGain
                    val pcm = (s * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                    val base = i * 2
                    buf[base] = pcm
                    buf[base + 1] = if (leftOnly) 0 else pcm
                    txPhaseRad += dPhase
                    if (txPhaseRad >= TWO_PI) {
                        txPhaseRad -= TWO_PI * kotlin.math.floor(txPhaseRad / TWO_PI)
                    }
                }
                val written = track.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)
                if (written < 0) {
                    if (running.get()) stopInternal(Status.ERROR)
                    break
                }
            }
        } catch (_: Throwable) {
            if (running.get()) {
                stopInternal(Status.ERROR)
            }
        }
    }

    private fun runRxLoop(rec: AudioRecord, sampleRateHz: Int, blockSamples: Int, isStereoStream: Boolean) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rawBuf = ShortArray(if (isStereoStream) blockSamples * 2 else blockSamples)
        val monoFallbackBuf = ShortArray(blockSamples)
        var settleBlocks = 0
        var consecutiveDupStereoBlocks = 0
        var lastUnderrunCount = runCatching { audioTrack?.underrunCount ?: 0 }.getOrDefault(0)

        try {
            rec.startRecording()
            while (running.get()) {
                if (isExternalOutputConnected()) {
                    stopInternal(Status.HEADPHONES_BLOCKED)
                    return
                }
                if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                    stopInternal(Status.MUTED)
                    return
                }
                targetTxAmplitude = computeAdaptiveTxAmplitude()

                if (sweepRequested.compareAndSet(true, false)) {
                    performCarrierSweep(rec, sampleRateHz, rawBuf, isStereoStream)
                    if (!running.get()) return
                    demodulator.setCarrierFreq(activeFreqHz)
                    settleBlocks = 5 // 500 ms settle before publishing deltaT
                    consecutiveDupStereoBlocks = 0
                }

                val readCount = readFullBlock(rec, rawBuf)
                if (readCount <= 0) continue

                val useDifferential = isStereoStream && activeCaptureMode == CaptureMode.DUAL_MIC
                val curUnderruns = runCatching { audioTrack?.underrunCount ?: lastUnderrunCount }.getOrDefault(lastUnderrunCount)
                if (curUnderruns != lastUnderrunCount) {
                    lastUnderrunCount = curUnderruns
                    // Dual-mic differential phase cancels TX underruns; only flag glitch in single-mic mode
                    if (!useDifferential) {
                        demodulator.markExternalGlitch()
                    }
                }

                val res = if (useDifferential) {
                    val stereoRes = demodulator.processStereoPcm16(rawBuf, readCount, invertDifferential)
                    if (stereoRes.isLocked && !stereoRes.stereoSeparated) {
                        consecutiveDupStereoBlocks++
                        if (consecutiveDupStereoBlocks >= 10) {
                            // HAL is duplicating mono onto both stereo channels -> fall back cleanly to MONO
                            activeCaptureMode = CaptureMode.MONO
                            demodulator.reset()
                            settleBlocks = 3
                        }
                    } else if (stereoRes.stereoSeparated) {
                        consecutiveDupStereoBlocks = 0
                    }
                    stereoRes
                } else if (isStereoStream) {
                    val frames = (readCount / 2).coerceAtMost(monoFallbackBuf.size)
                    for (i in 0 until frames) {
                        monoFallbackBuf[i] = rawBuf[i * 2]
                    }
                    demodulator.processPcm16(monoFallbackBuf, frames)
                } else {
                    demodulator.processPcm16(rawBuf, readCount)
                }

                val effPathM = effectivePathLengthM()
                if (settleBlocks > 0) {
                    settleBlocks--
                    if (settleBlocks == 0) demodulator.zeroBaseline()
                    _reading.value = AcousticReading(
                        status = Status.SETTLING,
                        carrierFreqHz = activeFreqHz,
                        snrDb = res.snrDb,
                        deltaPhaseRad = 0.0,
                        deltaTC = 0.0,
                        isLocked = false,
                        pathLengthM = effPathM,
                        zeroGen = res.zeroGen,
                        captureMode = activeCaptureMode,
                        windDetected = res.windDetected,
                        estimatedPathLengthM = sweepEstimatedPathM,
                        groupDelayCoherence = sweepGroupDelayCoherence
                    )
                    continue
                }

                val deltaT = CramerAcoustics.deltaTFromPhaseShiftRad(
                    deltaPhiRad = res.deltaPhaseFromZeroRad,
                    pathLengthM = effPathM,
                    freqHz = activeFreqHz,
                    refTempC = refTempC,
                    rhFraction = rhFraction,
                    pressurePa = pressurePa
                )

                _reading.value = AcousticReading(
                    status = if (res.isLocked) Status.LOCKED else Status.SETTLING,
                    carrierFreqHz = activeFreqHz,
                    snrDb = res.snrDb,
                    deltaPhaseRad = res.deltaPhaseFromZeroRad,
                    deltaTC = deltaT,
                    isLocked = res.isLocked,
                    pathLengthM = effPathM,
                    zeroGen = res.zeroGen,
                    captureMode = activeCaptureMode,
                    windDetected = res.windDetected,
                    estimatedPathLengthM = sweepEstimatedPathM,
                    groupDelayCoherence = sweepGroupDelayCoherence
                )
            }
        } catch (_: Throwable) {
            if (running.get()) {
                stopInternal(Status.ERROR)
            }
        }
    }

    private fun performCarrierSweep(
        rec: AudioRecord,
        sampleRateHz: Int,
        rawBuf: ShortArray,
        isStereoStream: Boolean
    ) {
        var bestFreq = 18_000.0
        var bestSnr = -100.0
        val probeDemod = LockInDemodulator(sampleRateHz = sampleRateHz, carrierHz = 18_000.0)
        val stereoProbes = if (isStereoStream) ArrayList<StereoBinProbe>(SWEEP_FREQS_HZ.size) else null

        // Cold-start warm-up (200 ms) so AudioTrack/AudioRecord HAL and 50 ms TX fade-in settle
        // before probing the first bin (14.0 kHz) on initial AC ON.
        activeFreqHz = SWEEP_FREQS_HZ[0]
        readFullBlock(rec, rawBuf)
        readFullBlock(rec, rawBuf)

        for (f in SWEEP_FREQS_HZ) {
            if (!running.get()) return
            activeFreqHz = f
            _reading.value = AcousticReading(
                status = Status.SWEEPING,
                carrierFreqHz = f,
                snrDb = bestSnr,
                isLocked = false,
                pathLengthM = effectivePathLengthM(),
                captureMode = activeCaptureMode
            )
            // Discard 2 full blocks (200 ms) so TX AudioTrack + HAL + air + RX buffers flush the previous carrier
            readFullBlock(rec, rawBuf)
            readFullBlock(rec, rawBuf)
            val n = readFullBlock(rec, rawBuf)
            if (n > 0) {
                probeDemod.setCarrierFreq(f)
                if (isStereoStream && stereoProbes != null) {
                    val probe = probeDemod.probeStereoPcm16(rawBuf, n)
                    stereoProbes.add(probe)
                    val displaySnr = if (probe.stereoSeparated) probe.effSnrDb else maxOf(probe.snrLeftDb, probe.snrRightDb)
                    if (displaySnr > bestSnr) {
                        bestSnr = displaySnr
                        bestFreq = f
                    }
                } else {
                    val res = probeDemod.processPcm16(rawBuf, n)
                    if (res.snrDb > bestSnr) {
                        bestSnr = res.snrDb
                        bestFreq = f
                    }
                }
            }
        }

        if (isStereoStream && stereoProbes != null && stereoProbes.isNotEmpty()) {
            val c0 = CramerAcoustics.speedOfSoundMps(refTempC, rhFraction, pressurePa)
            val summary = StereoSweepAnalyzer.analyze(stereoProbes, soundSpeedMps = c0)
            activeCaptureMode = if (summary.stereoConfirmed) CaptureMode.DUAL_MIC else CaptureMode.MONO
            invertDifferential = summary.invertDifferential
            sweepEstimatedPathM = summary.estimatedPathLengthM
            sweepGroupDelayCoherence = summary.groupDelayCoherence
            activeFreqHz = summary.bestFreqHz
        } else {
            activeCaptureMode = CaptureMode.MONO
            invertDifferential = false
            sweepEstimatedPathM = Double.NaN
            sweepGroupDelayCoherence = 0.0
            activeFreqHz = bestFreq
        }
    }

    private fun readFullBlock(rec: AudioRecord, dst: ShortArray): Int {
        var offset = 0
        while (offset < dst.size && running.get()) {
            val n = rec.read(dst, offset, dst.size - offset, AudioRecord.READ_BLOCKING)
            if (n <= 0) return n
            offset += n
        }
        return offset
    }

    /**
     * Volume-adaptive TX amplitude (AcuTe+ Appendix B): keeps physical acoustic SPL low and
     * consistent across media-volume settings to suppress distant room reverberation and speaker
     * diaphragm excursion drift.
     */
    private fun computeAdaptiveTxAmplitude(): Double {
        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val volFrac = (curVol.toDouble() / maxVol.toDouble()).coerceIn(0.05, 1.0)
        return (TARGET_EFFECTIVE_SPL_AMP / volFrac).coerceIn(MIN_TX_AMPLITUDE, MAX_TX_AMPLITUDE)
    }

    private fun buildCaptureCandidates(): List<Pair<Int, Int>> {
        val supportsUnprocessed =
            audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        return buildList {
            if (supportsUnprocessed) {
                add(MediaRecorder.AudioSource.UNPROCESSED to AudioFormat.CHANNEL_IN_STEREO)
            }
            // CAMCORDER exposes raw stereo top+bottom microphones on most Android OEMs without voice mono-mix
            add(MediaRecorder.AudioSource.CAMCORDER to AudioFormat.CHANNEL_IN_STEREO)
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION to AudioFormat.CHANNEL_IN_STEREO)
            if (supportsUnprocessed) {
                add(MediaRecorder.AudioSource.UNPROCESSED to AudioFormat.CHANNEL_IN_MONO)
            }
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION to AudioFormat.CHANNEL_IN_MONO)
        }
    }

    private fun isExternalOutputConnected(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { it.type in EXTERNAL_OUTPUT_TYPES }
    }

    @Suppress("DEPRECATION")
    private fun requestAudioFocus(): Boolean {
        val res = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
            audioFocusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
        hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        return hasAudioFocus
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        hasAudioFocus = false
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                audioManager.abandonAudioFocus(audioFocusListener)
            }
        }
    }
}
