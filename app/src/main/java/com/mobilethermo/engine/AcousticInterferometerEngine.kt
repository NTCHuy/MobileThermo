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
import com.mobilethermo.physics.ChirpBand
import com.mobilethermo.physics.CramerAcoustics
import com.mobilethermo.physics.FmcwChirpProcessor
import com.mobilethermo.physics.LockInDemodulator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.PI
import kotlin.math.sin

/**
 * Production Android Hybrid Acoustic Thermometer Engine (FMCW Chirp + CW Fallback).
 *
 * Dual-mic stereo mode (default when CHANNEL_IN_STEREO is verified at runtime):
 * - HIGH (default): 14.0-21.0 kHz FMCW chirp. Faintly audible; steadiest relative deltaT because phone
 *   speakers lose most of their output above ~17 kHz.
 * - SILENT: Near-ultrasonic 17.0-21.0 kHz FMCW chirp (inaudible to most adults at low SPL; children
 *   and pets may still hear high frequencies). Relative deltaT only.
 * - WIDE (opt-in): Phase-whitened 1.0-21.0 kHz soft white-noise FMCW chirp with 1.7 cm multipath
 *   resolution, regularized reciprocal channel equalization, impulsive burst clamping, brother-peak
 *   MAP multipath selection, split-half multipath gating, and direct Cramer (1993) absolute T_amb
 *   once d_STMDD is calibrated.
 *
 * Single-mic fallback (mono-only or mono-duplicated stereo HALs):
 * - Automatically falls back to a coherent CW I/Q lock-in tone, 14.0-20.5 kHz (17.0 kHz and up in SILENT).
 *
 * Safety & compatibility:
 * - Auto-mutes when wired/USB/Bluetooth headphones or hearing aids are connected.
 * - Detects muted media volume (STREAM_MUSIC == 0) and reports Status.MUTED.
 * - Scales digital TX amplitude inversely against STREAM_MUSIC volume to suppress room multipath
 *   reverberation and speaker diaphragm excursion drift.
 * - Falls back cleanly from 48 kHz to 44.1 kHz and stereo to mono capture if needed.
 * - Probes UNPROCESSED -> CAMCORDER -> VOICE_RECOGNITION audio sources.
 * - Unblocks native AudioTrack/AudioRecord I/O before joining threads on stop().
 * - Stops with Status.ERROR on AudioRecord/AudioTrack read/write errors (no infinite spin).
 * - Zero fake data: reports IDLE / PERMISSION_DENIED / HEADPHONES_BLOCKED / MUTED / ERROR honestly.
 */
class AcousticInterferometerEngine(private val context: Context) {

    enum class Status {
        IDLE, SWEEPING, SETTLING, LOCKED, PERMISSION_DENIED, HEADPHONES_BLOCKED, MUTED, AUDIO_FOCUS_DENIED, ERROR
    }

    enum class CaptureMode {
        NONE, MONO, DUAL_MIC
    }

    internal enum class ReadAction {
        OK, RETRY_ZERO, FATAL_ERROR
    }

    data class AcousticReading(
        val status: Status = Status.IDLE,
        val carrierFreqHz: Double = 19_000.0,
        val snrDb: Double = Double.NaN,
        val deltaPhaseRad: Double = 0.0,
        val deltaTC: Double = 0.0,
        val isLocked: Boolean = false,
        val pathLengthM: Double = DEFAULT_PATH_LENGTH_M,
        val zeroGen: Int = 0,
        val captureMode: CaptureMode = CaptureMode.NONE,
        val chirpBand: ChirpBand = ChirpBand.HIGH,
        val beatFreqHz: Double = Double.NaN,
        val absoluteTempC: Double = Double.NaN,
        val hasCalibratedDistance: Boolean = false,
        val windDetected: Boolean = false,
        val multipathDetected: Boolean = false,
        val multipathScoreHz: Double = 0.0,
        /** 1-sigma random error of [deltaTC] from the dual-mic delay tracker; NaN in mono CW mode. */
        val deltaTSigmaC: Double = Double.NaN,
        /** Echo pattern around the phone is changing, so [deltaTC] is less trustworthy right now. */
        val sceneDisturbed: Boolean = false
    )

    companion object {
        const val DEFAULT_PATH_LENGTH_M = 0.14
        internal const val MAX_CONSECUTIVE_ZERO_READS = 20
        private const val DEFAULT_DUAL_MIC_MONO_SPEAKER_PATH_M = 0.130
        private val SUPPORTED_SAMPLE_RATES = intArrayOf(48_000, 44_100)
        private const val BLOCK_DURATION_MS = 100
        private const val BASE_TX_AMPLITUDE = 0.09 // ~ -20.9 dBFS nominal at 30% media volume
        private const val TARGET_EFFECTIVE_SPL_AMP = 0.027 // ~ -31 dBFS at 100% media volume
        private const val MIN_TX_AMPLITUDE = 0.025
        private const val MAX_TX_AMPLITUDE = 0.14
        private const val TWO_PI = 2.0 * PI
        private const val SILENT_MIN_CARRIER_HZ = 17_000.0
        private const val AUDIBLE_TX_GAIN = 2.0 // HIGH band is audible by choice: trade 6 dB of loudness for SNR
        private val SWEEP_FREQS_HZ = doubleArrayOf(
            14_000.0, 14_500.0, 15_000.0, 15_500.0, 16_000.0, 16_500.0,
            17_000.0, 17_500.0, 18_000.0, 18_500.0, 19_000.0, 19_500.0, 20_000.0, 20_500.0
        )

        internal fun evaluateReadResult(count: Int, consecutiveZeros: Int): ReadAction = when {
            count < 0 -> ReadAction.FATAL_ERROR
            count == 0 && consecutiveZeros + 1 >= MAX_CONSECUTIVE_ZERO_READS -> ReadAction.FATAL_ERROR
            count == 0 -> ReadAction.RETRY_ZERO
            else -> ReadAction.OK
        }

        internal fun shouldResweepMonoOnBandSwitch(prev: ChirpBand, next: ChirpBand): Boolean =
            (next == ChirpBand.SILENT) != (prev == ChirpBand.SILENT)

        private val EXTERNAL_OUTPUT_TYPES: Set<Int> = buildSet {
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            add(AudioDeviceInfo.TYPE_LINE_ANALOG)
            add(AudioDeviceInfo.TYPE_LINE_DIGITAL)
            add(AudioDeviceInfo.TYPE_AUX_LINE)
            add(AudioDeviceInfo.TYPE_HDMI)
            // Keep TYPE_USB_DEVICE & TYPE_USB_HEADSET blocked for DAC/IEM safety; drop passive TYPE_USB_ACCESSORY.
            add(AudioDeviceInfo.TYPE_USB_DEVICE)
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(AudioDeviceInfo.TYPE_USB_HEADSET)
            }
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
    private val fmcwReinitRequested = AtomicBoolean(false)
    private val zeroGenCounter = AtomicInteger(0)

    @Volatile private var activeFreqHz: Double = 19_000.0
    @Volatile private var activeSampleRateHz: Int = 48_000
    @Volatile private var targetTxAmplitude: Double = BASE_TX_AMPLITUDE
    @Volatile private var refTempC: Double = CramerAcoustics.DEFAULT_REF_TEMP_C
    @Volatile private var rhFraction: Double = CramerAcoustics.DEFAULT_RH_FRACTION
    @Volatile private var pressurePa: Double = CramerAcoustics.DEFAULT_PRESSURE_PA
    @Volatile private var pathLengthM: Double = DEFAULT_PATH_LENGTH_M
    @Volatile private var calibratedPathLengthM: Double = Double.NaN
    @Volatile private var echoFingerprint: FmcwChirpProcessor.EchoFingerprint? = null
    @Volatile private var stereoLeftOnly: Boolean = true
    @Volatile private var activeCaptureMode: CaptureMode = CaptureMode.NONE
    @Volatile private var activeChirpBand: ChirpBand = ChirpBand.HIGH
    @Volatile private var txModeFmcw: Boolean = false

    @Volatile private var demodulator = LockInDemodulator(sampleRateHz = 48_000, carrierHz = 19_000.0)
    @Volatile private var fmcwProcessor = FmcwChirpProcessor(sampleRateHz = 48_000, band = ChirpBand.HIGH)
    private val lifecycleLock = ReentrantLock()
    private val lifecycleExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MT-AudioLifecycle").apply { isDaemon = true }
    }
    @Volatile private var released = false
    private var callbackThread: HandlerThread? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false

    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var audioRecord: AudioRecord? = null
    private var txThread: Thread? = null
    private var rxThread: Thread? = null
    private var deviceCallbackRegistered = false

    private val recordRequested = AtomicBoolean(false)
    @Volatile private var recorder: UltrasonicRecorder? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (running.get()) {
                stopAsync(Status.IDLE)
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

    fun updateCalibratedPathLength(
        newCalibratedPathM: Double?,
        fingerprint: FmcwChirpProcessor.EchoFingerprint? = null
    ) {
        echoFingerprint = fingerprint
        calibratedPathLengthM = if (newCalibratedPathM != null && newCalibratedPathM.isFinite()) {
            newCalibratedPathM.coerceIn(0.02, 0.24)
        } else {
            Double.NaN
        }
    }

    fun setChirpBand(band: ChirpBand) {
        val prev = activeChirpBand
        if (prev == band) return
        activeChirpBand = band
        if (running.get()) {
            if (txModeFmcw) {
                // Defer FFT-heavy FmcwChirpProcessor recreation to the audio RX thread (no main-thread jank)
                fmcwReinitRequested.set(true)
            } else if (shouldResweepMonoOnBandSwitch(prev, band)) {
                // Honor SILENT >= 17 kHz promise (and allow stronger 14-17 kHz when leaving SILENT) in mono CW mode
                sweepRequested.set(true)
            }
        }
    }

    fun currentEchoFingerprint(): FmcwChirpProcessor.EchoFingerprint? = fmcwProcessor.currentEchoFingerprint()

    fun calibratePathLengthFromBeat(meanBeatFreqHz: Double, knownRefTempC: Double): Double {
        if (activeChirpBand != ChirpBand.WIDE) return Double.NaN
        if (!meanBeatFreqHz.isFinite() || meanBeatFreqHz <= 1.0 || !knownRefTempC.isFinite()) return Double.NaN
        val proc = fmcwProcessor
        val band = activeChirpBand
        if (proc.band == band && proc.sampleRateHz == activeSampleRateHz) {
            return proc.calibratePathLengthM(
                meanBeatFreqHz = meanBeatFreqHz,
                refTempC = knownRefTempC,
                rhFraction = rhFraction,
                pressurePa = pressurePa
            )
        }
        val durationSec = proc.frameSamples.toDouble() / activeSampleRateHz
        val cRef = CramerAcoustics.speedOfSoundMps(knownRefTempC, rhFraction, pressurePa)
        val d = (cRef * meanBeatFreqHz * durationSec) / band.bandwidthHz
        return if (d.isFinite() && d in 0.02..0.24) d else Double.NaN
    }

    /** Compute effective speaker-to-mic acoustic baseline L (m) for current capture mode & calibration. */
    private fun effectivePathLengthM(): Double {
        val cal = calibratedPathLengthM
        if (cal.isFinite()) return cal
        val nominal = pathLengthM
        if (activeCaptureMode == CaptureMode.DUAL_MIC && !stereoLeftOnly && nominal < 0.06) {
            return DEFAULT_DUAL_MIC_MONO_SPEAKER_PATH_M
        }
        return nominal
    }

    fun zeroBaseline(): Int {
        val gen = zeroGenCounter.incrementAndGet()
        if (txModeFmcw) {
            // If an FMCW band switch/reset is pending on the RX thread, do not tag the outgoing processor
            // with this generation; the reinitialized processor will receive >= gen once settled.
            if (!fmcwReinitRequested.get()) {
                fmcwProcessor.zeroBaseline(gen)
            }
        } else {
            demodulator.zeroBaseline(gen)
        }
        return gen
    }

    fun requestCarrierSweep() {
        if (running.get()) {
            if (txModeFmcw) {
                fmcwReinitRequested.set(true)
            } else {
                sweepRequested.set(true)
            }
        } else {
            startAsync(sweepFirst = true)
        }
    }

    /** Reset FMCW spectral/beat EMAs on the audio RX thread (used when restarting WIDE calibration). */
    fun requestFmcwReset() {
        if (running.get() && txModeFmcw) {
            fmcwReinitRequested.set(true)
        }
    }

    /** Fast non-blocking preflight check suitable for UI-thread validation before async audio startup. */
    fun preflightStatus(): Status? = when {
        !hasRecordPermission() -> Status.PERMISSION_DENIED
        isExternalOutputConnected() -> Status.HEADPHONES_BLOCKED
        audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 -> Status.MUTED
        else -> null
    }

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun notifyPermissionDenied() {
        _reading.value = AcousticReading(status = Status.PERMISSION_DENIED, chirpBand = activeChirpBand)
    }

    fun isRunning(): Boolean = running.get()

    /** Start keeping the 14-21 kHz part of the microphone signal in memory (see [UltrasonicRecorder]). */
    fun startRecording() {
        if (!running.get()) return
        recorder = null
        recordRequested.set(true)
    }

    fun stopRecording() {
        recordRequested.set(false)
        recorder?.finish()
    }

    fun isRecording(): Boolean = recordRequested.get() || recorder?.isFinished == false

    /** The current or last recording. It is kept until the next one starts. */
    fun currentRecording(): UltrasonicRecorder? = recorder

    fun notifyStatus(status: Status) {
        _reading.value = AcousticReading(status = status, chirpBand = activeChirpBand)
    }

    /** Serialized off-main-thread start so native AudioRecord/AudioTrack probing never stalls the UI. */
    fun startAsync(sweepFirst: Boolean = true, onComplete: ((Boolean) -> Unit)? = null) {
        if (released) {
            onComplete?.invoke(false)
            return
        }
        val preflight = preflightStatus()
        if (preflight != null) {
            _reading.value = AcousticReading(status = preflight, chirpBand = activeChirpBand)
            onComplete?.invoke(false)
            return
        }
        runCatching {
            lifecycleExecutor.execute {
                val ok = if (released) false else start(sweepFirst)
                onComplete?.invoke(ok && !released)
            }
        }.onFailure {
            onComplete?.invoke(false)
        }
    }

    /** Serialized off-main-thread stop so thread joins never block onStop() or UI taps. */
    fun stopAsync(finalStatus: Status = Status.IDLE) {
        if (released) return
        runCatching {
            lifecycleExecutor.execute {
                stopInternal(finalStatus)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start(sweepFirst: Boolean = true): Boolean = lifecycleLock.withLock {
            if (released) return false
            if (running.get()) return true
            if (!hasRecordPermission()) {
                _reading.value = AcousticReading(status = Status.PERMISSION_DENIED, chirpBand = activeChirpBand)
                return false
            }
            if (isExternalOutputConnected()) {
                _reading.value = AcousticReading(status = Status.HEADPHONES_BLOCKED, chirpBand = activeChirpBand)
                return false
            }
            if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                _reading.value = AcousticReading(status = Status.MUTED, chirpBand = activeChirpBand)
                return false
            }
            if (!requestAudioFocus()) {
                _reading.value = AcousticReading(status = Status.AUDIO_FOCUS_DENIED, chirpBand = activeChirpBand)
                return false
            }

        val captureCandidates = buildCaptureCandidates()
        var chosenRate = -1
        var chosenStereoRx = false
        var chosenRec: AudioRecord? = null
        var chosenTrack: AudioTrack? = null

        for (rate in SUPPORTED_SAMPLE_RATES) {
            val blockSamples = (rate * BLOCK_DURATION_MS) / 1000
            val minPlayBuf = AudioTrack.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minPlayBuf <= 0) continue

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
            _reading.value = AcousticReading(status = Status.ERROR, chirpBand = activeChirpBand)
            return false
        }

        activeSampleRateHz = chosenRate
        targetTxAmplitude = computeAdaptiveTxAmplitude()
        activeCaptureMode = if (chosenStereoRx) CaptureMode.DUAL_MIC else CaptureMode.MONO
        txModeFmcw = chosenStereoRx
        val blockSamples = (chosenRate * BLOCK_DURATION_MS) / 1000
        val initZeroGen = zeroGenCounter.incrementAndGet()
        demodulator = LockInDemodulator(sampleRateHz = chosenRate, carrierHz = activeFreqHz).apply {
            zeroBaseline(initZeroGen)
        }
        fmcwProcessor = FmcwChirpProcessor(sampleRateHz = chosenRate, band = activeChirpBand).apply {
            zeroBaseline(initZeroGen)
        }
        fmcwReinitRequested.set(false)

        return@withLock try {
            audioRecord = chosenRec
            audioTrack = chosenTrack
            if (!deviceCallbackRegistered) {
                val cbThread = HandlerThread("MT-AudioDeviceCb").apply { start() }
                callbackThread = cbThread
                audioManager.registerAudioDeviceCallback(deviceCallback, Handler(cbThread.looper))
                deviceCallbackRegistered = true
            }

            running.set(true)
            sweepRequested.set(!chosenStereoRx && sweepFirst)
            _reading.value = AcousticReading(
                status = if (!chosenStereoRx && sweepFirst) Status.SWEEPING else Status.SETTLING,
                carrierFreqHz = if (chosenStereoRx) activeChirpBand.centerFreqHz else activeFreqHz,
                pathLengthM = effectivePathLengthM(),
                captureMode = activeCaptureMode,
                chirpBand = activeChirpBand,
                hasCalibratedDistance = calibratedPathLengthM.isFinite()
            )

            val tx = Thread({ runTxLoop(chosenTrack, chosenRate) }, "MT-Acoustic-TX")
            val rx = Thread({ runRxLoop(chosenRec, chosenRate, blockSamples, chosenStereoRx) }, "MT-Acoustic-RX")
            txThread = tx
            rxThread = rx
            // Start under the lock so a concurrent stop()/start() can never launch stale workers.
            tx.start()
            rx.start()
            true
        } catch (_: Throwable) {
            stopLocked(Status.ERROR, fromWorker = false)
            false
        }
    }

    fun stop() {
        stopInternal(Status.IDLE)
    }

    fun release() {
        released = true
        lifecycleExecutor.shutdownNow()
        stopInternal(Status.IDLE)
    }

    private fun stopInternal(finalStatus: Status) {
        lifecycleLock.withLock {
            stopLocked(finalStatus, fromWorker = false)
        }
    }

    /**
     * Non-blocking worker shutdown: if the main thread or another callback already owns
     * [lifecycleLock] to stop the engine, exit immediately instead of deadlocking join(500)
     * or overwriting a terminal status (e.g., HEADPHONES_BLOCKED / MUTED / IDLE) with ERROR.
     */
    private fun stopFromWorker(finalStatus: Status) {
        // Wait in short slices: a worker can fail while start() still holds the lock (retry until it is
        // released), while stopLocked() clears [running] first, which ends the wait without deadlock.
        while (running.get()) {
            if (!lifecycleLock.tryLock(10L, TimeUnit.MILLISECONDS)) continue
            try {
                stopLocked(finalStatus, fromWorker = true)
            } finally {
                lifecycleLock.unlock()
            }
            return
        }
    }

    private fun stopLocked(finalStatus: Status, fromWorker: Boolean) {
        val wasRunning = running.getAndSet(false)
        if (fromWorker && !wasRunning) return
        stopRecording()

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
            txModeFmcw = false
            _reading.value = AcousticReading(
                status = finalStatus,
                carrierFreqHz = activeChirpBand.centerFreqHz,
                pathLengthM = effectivePathLengthM(),
                captureMode = CaptureMode.NONE,
                chirpBand = activeChirpBand,
                hasCalibratedDistance = calibratedPathLengthM.isFinite()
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
        if (tx != null && tx != currentThread) runCatching { tx.join(800) }
        if (rx != null && rx != currentThread) runCatching { rx.join(800) }

        runCatching { tr?.release() }
        runCatching { rec?.release() }
        activeCaptureMode = CaptureMode.NONE
        txModeFmcw = false

        _reading.value = AcousticReading(
            status = finalStatus,
            carrierFreqHz = activeChirpBand.centerFreqHz,
            pathLengthM = effectivePathLengthM(),
            captureMode = CaptureMode.NONE,
            chirpBand = activeChirpBand,
            hasCalibratedDistance = calibratedPathLengthM.isFinite()
        )
    }

    private fun runTxLoop(track: AudioTrack, sampleRateHz: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val chunkFrames = 480 // ~10 ms at 48 kHz for rapid mode/frequency transitions
        val buf = ShortArray(chunkFrames * 2) // stereo interleaved (L, R)
        var txPhaseRad = 0.0
        var chirpCursor = 0
        var lastWave: DoubleArray? = null
        var lastTxModeFmcw: Boolean? = null
        var rampGain = 0.0
        var smoothAmp = targetTxAmplitude
        var consecutiveZeroWrites = 0
        val rampStep = 1.0 / (sampleRateHz * 0.05) // 50 ms soft fade-in
        val ampAlpha = 1.0 / (sampleRateHz * 0.05)

        try {
            track.play()
            while (running.get()) {
                val leftOnly = stereoLeftOnly
                val tgtAmp = targetTxAmplitude
                val modeFmcw = txModeFmcw
                if (lastTxModeFmcw != null && lastTxModeFmcw != modeFmcw) {
                    rampGain = 0.0
                }
                lastTxModeFmcw = modeFmcw
                if (modeFmcw) {
                    val wave = fmcwProcessor.txWaveform
                    if (wave.isEmpty()) {
                        Thread.sleep(5L)
                        continue
                    }
                    if (wave !== lastWave) {
                        lastWave = wave
                        chirpCursor = 0
                        rampGain = 0.0
                    }
                    val wLen = wave.size
                    if (chirpCursor >= wLen) chirpCursor = 0
                    for (i in 0 until chunkFrames) {
                        if (rampGain < 1.0) rampGain = (rampGain + rampStep).coerceAtMost(1.0)
                        smoothAmp += (tgtAmp - smoothAmp) * ampAlpha
                        val s = wave[chirpCursor] * smoothAmp * rampGain
                        val pcm = (s * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                        val base = i * 2
                        buf[base] = pcm
                        buf[base + 1] = if (leftOnly) 0 else pcm
                        chirpCursor++
                        if (chirpCursor >= wLen) chirpCursor = 0
                    }
                } else {
                    val freq = activeFreqHz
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
                }
                val written = track.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)
                when (evaluateReadResult(written, consecutiveZeroWrites)) {
                    ReadAction.FATAL_ERROR -> {
                        if (running.get()) stopFromWorker(Status.ERROR)
                        break
                    }
                    ReadAction.RETRY_ZERO -> {
                        if (!running.get()) break
                        consecutiveZeroWrites++
                        runCatching { Thread.sleep(5L) }
                    }
                    ReadAction.OK -> consecutiveZeroWrites = 0
                }
            }
        } catch (_: Throwable) {
            if (running.get()) {
                stopFromWorker(Status.ERROR)
            }
        }
    }

    private fun runRxLoop(rec: AudioRecord, sampleRateHz: Int, blockSamples: Int, isStereoStream: Boolean) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val fmcwTargetSamples = fmcwProcessor.frameSamples
        val maxFrames = maxOf(blockSamples, fmcwTargetSamples)
        val rawBuf = ShortArray(if (isStereoStream) maxFrames * 2 else maxFrames)
        val monoFallbackBuf = ShortArray(blockSamples)
        var settleBlocks = if (isStereoStream) 12 else 0 // ~1.0 s settle for FMCW EQ & spectral EMA warm-up
        var consecutiveDupStereoBlocks = 0
        var zeroRefGen = -1
        var zeroRefTempC = refTempC
        var consecutiveZeroReads = 0
        var lastUnderrunCount = runCatching { audioTrack?.underrunCount ?: 0 }.getOrDefault(0)

        try {
            rec.startRecording()
            while (running.get()) {
                if (isExternalOutputConnected()) {
                    stopFromWorker(Status.HEADPHONES_BLOCKED)
                    return
                }
                if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                    stopFromWorker(Status.MUTED)
                    return
                }
                targetTxAmplitude = computeAdaptiveTxAmplitude()

                // Handle FMCW re-initialization (band switch or user-requested rescan) on audio RX thread
                if (txModeFmcw && (fmcwReinitRequested.compareAndSet(true, false) || fmcwProcessor.band != activeChirpBand)) {
                    val desiredBand = activeChirpBand
                    val pendingGen = zeroGenCounter.get()
                    if (fmcwProcessor.band != desiredBand) {
                        fmcwProcessor = FmcwChirpProcessor(sampleRateHz = sampleRateHz, band = desiredBand).apply {
                            if (pendingGen > 0) zeroBaseline(pendingGen)
                        }
                    } else {
                        fmcwProcessor.reset()
                        if (pendingGen > 0) fmcwProcessor.zeroBaseline(pendingGen)
                    }
                    settleBlocks = 12
                    consecutiveDupStereoBlocks = 0
                }

                // Handle single-mic CW carrier sweep (mono-only / duplicated-mono fallback)
                if (!txModeFmcw && sweepRequested.compareAndSet(true, false)) {
                    performMonoCarrierSweep(rec, sampleRateHz, rawBuf, monoFallbackBuf, isStereoStream)
                    if (!running.get()) return
                    demodulator.setCarrierFreq(activeFreqHz)
                    settleBlocks = 5
                }

                val targetReadShorts = if (isStereoStream && txModeFmcw && activeCaptureMode == CaptureMode.DUAL_MIC) {
                    fmcwProcessor.frameSamples * 2
                } else if (isStereoStream) {
                    blockSamples * 2
                } else {
                    blockSamples
                }
                val readCount = readFullBlock(rec, rawBuf, targetReadShorts)
                when (evaluateReadResult(readCount, consecutiveZeroReads)) {
                    ReadAction.FATAL_ERROR -> {
                        if (running.get()) stopFromWorker(Status.ERROR)
                        return
                    }
                    ReadAction.RETRY_ZERO -> {
                        if (!running.get()) return
                        consecutiveZeroReads++
                        runCatching { Thread.sleep(5L) }
                        continue
                    }
                    ReadAction.OK -> consecutiveZeroReads = 0
                }
                if (!running.get()) return
                if (recordRequested.compareAndSet(true, false)) {
                    recorder = UltrasonicRecorder(sampleRateHz, channels = if (isStereoStream) 2 else 1)
                }
                recorder?.push(rawBuf, readCount)

                val effPathM = effectivePathLengthM()
                val curUnderruns = runCatching { audioTrack?.underrunCount ?: lastUnderrunCount }.getOrDefault(lastUnderrunCount)
                val hadUnderrun = curUnderruns != lastUnderrunCount
                if (hadUnderrun) {
                    lastUnderrunCount = curUnderruns
                }
                if (isStereoStream && txModeFmcw && activeCaptureMode == CaptureMode.DUAL_MIC) {
                    // Underruns need no handling here: both mics share one clock, so a TX slip cannot shift their delay
                    val proc = fmcwProcessor
                    val res = proc.pushStereoPcm16(
                        interleavedPcm = rawBuf,
                        sampleCount = readCount,
                        nominalPathLengthM = effPathM,
                        calibratedPathLengthM = calibratedPathLengthM,
                        refTempC = refTempC,
                        rhFraction = rhFraction,
                        pressurePa = pressurePa,
                        echoFingerprint = echoFingerprint
                    )
                    if (!running.get()) return

                    if (res.stereoDuplicated) {
                        consecutiveDupStereoBlocks++
                        if (consecutiveDupStereoBlocks >= 10) {
                            // HAL is duplicating mono onto both stereo channels -> switch cleanly to MONO CW
                            activeCaptureMode = CaptureMode.MONO
                            txModeFmcw = false
                            demodulator.reset()
                            sweepRequested.set(true)
                            continue
                        }
                    } else if (res.stereoSeparated) {
                        consecutiveDupStereoBlocks = 0
                    }

                    if (settleBlocks > 0) {
                        settleBlocks--
                        if (settleBlocks == 0) proc.zeroBaseline(zeroGenCounter.incrementAndGet())
                        if (!running.get()) return
                        _reading.value = AcousticReading(
                            status = Status.SETTLING,
                            carrierFreqHz = proc.band.centerFreqHz,
                            snrDb = res.snrDb,
                            deltaPhaseRad = 0.0,
                            deltaTC = 0.0,
                            isLocked = false,
                            pathLengthM = effPathM,
                            zeroGen = res.zeroGen,
                            captureMode = CaptureMode.DUAL_MIC,
                            chirpBand = proc.band,
                            beatFreqHz = res.smoothedBeatFreqHz,
                            absoluteTempC = Double.NaN,
                            hasCalibratedDistance = calibratedPathLengthM.isFinite(),
                            windDetected = res.windDetected,
                            multipathDetected = res.multipathDetected,
                            multipathScoreHz = res.multipathScoreHz
                        )
                        continue
                    }

                    // deltaT is relative to the air at the zero, so invert around that temperature
                    if (res.zeroGen != zeroRefGen) {
                        zeroRefGen = res.zeroGen
                        zeroRefTempC = refTempC
                    }
                    val deltaT = CramerAcoustics.deltaTFromPhaseShiftRad(
                        deltaPhiRad = res.deltaPhaseFromZeroRad,
                        pathLengthM = effPathM,
                        freqHz = proc.band.centerFreqHz,
                        refTempC = zeroRefTempC,
                        rhFraction = rhFraction,
                        pressurePa = pressurePa
                    )
                    val sensitivityRadPerK = CramerAcoustics.phaseSensitivityRadPerK(
                        pathLengthM = effPathM,
                        freqHz = proc.band.centerFreqHz,
                        refTempC = zeroRefTempC,
                        rhFraction = rhFraction,
                        pressurePa = pressurePa
                    )
                    if (!running.get()) return

                    _reading.value = AcousticReading(
                        status = if (res.isLocked) Status.LOCKED else Status.SETTLING,
                        carrierFreqHz = proc.band.centerFreqHz,
                        snrDb = res.snrDb,
                        deltaPhaseRad = res.deltaPhaseFromZeroRad,
                        deltaTC = deltaT,
                        isLocked = res.isLocked,
                        pathLengthM = effPathM,
                        zeroGen = res.zeroGen,
                        captureMode = CaptureMode.DUAL_MIC,
                        chirpBand = proc.band,
                        beatFreqHz = res.smoothedBeatFreqHz,
                        absoluteTempC = res.absoluteTempC,
                        hasCalibratedDistance = calibratedPathLengthM.isFinite(),
                        windDetected = res.windDetected,
                        multipathDetected = res.multipathDetected,
                        multipathScoreHz = res.multipathScoreHz,
                        deltaTSigmaC = if (sensitivityRadPerK > 0.0) res.deltaPhaseSigmaRad / sensitivityRadPerK else Double.NaN,
                        sceneDisturbed = res.sceneDisturbed
                    )
                    continue
                }

                // Single-mic CW fallback path
                if (hadUnderrun) {
                    demodulator.markExternalGlitch()
                }
                val res = if (isStereoStream) {
                    val frames = (readCount / 2).coerceAtMost(monoFallbackBuf.size)
                    for (i in 0 until frames) monoFallbackBuf[i] = rawBuf[i * 2]
                    demodulator.processPcm16(monoFallbackBuf, frames)
                } else {
                    demodulator.processPcm16(rawBuf, readCount)
                }
                if (!running.get()) return

                if (settleBlocks > 0) {
                    settleBlocks--
                    if (settleBlocks == 0) demodulator.zeroBaseline(zeroGenCounter.incrementAndGet())
                    if (!running.get()) return
                    _reading.value = AcousticReading(
                        status = Status.SETTLING,
                        carrierFreqHz = activeFreqHz,
                        snrDb = res.snrDb,
                        deltaPhaseRad = 0.0,
                        deltaTC = 0.0,
                        isLocked = false,
                        pathLengthM = effPathM,
                        zeroGen = res.zeroGen,
                        captureMode = CaptureMode.MONO,
                        chirpBand = activeChirpBand,
                        hasCalibratedDistance = calibratedPathLengthM.isFinite()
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
                if (!running.get()) return

                _reading.value = AcousticReading(
                    status = if (res.isLocked) Status.LOCKED else Status.SETTLING,
                    carrierFreqHz = activeFreqHz,
                    snrDb = res.snrDb,
                    deltaPhaseRad = res.deltaPhaseFromZeroRad,
                    deltaTC = deltaT,
                    isLocked = res.isLocked,
                    pathLengthM = effPathM,
                    zeroGen = res.zeroGen,
                    captureMode = CaptureMode.MONO,
                    chirpBand = activeChirpBand,
                    hasCalibratedDistance = calibratedPathLengthM.isFinite()
                )
            }
        } catch (_: Throwable) {
            if (running.get()) {
                stopFromWorker(Status.ERROR)
            }
        }
    }

    private fun performMonoCarrierSweep(
        rec: AudioRecord,
        sampleRateHz: Int,
        rawBuf: ShortArray,
        monoBuf: ShortArray,
        isStereoStream: Boolean
    ) {
        var bestFreq = 19_000.0
        var bestSnr = -100.0
        var zeroReads = 0
        val probeDemod = LockInDemodulator(sampleRateHz = sampleRateHz, carrierHz = 19_000.0)
        val monoReadShorts = if (isStereoStream) monoBuf.size * 2 else monoBuf.size

        fun readChecked(): Int {
            while (running.get()) {
                val n = readFullBlock(rec, rawBuf, monoReadShorts)
                when (evaluateReadResult(n, zeroReads)) {
                    ReadAction.FATAL_ERROR -> {
                        if (running.get()) stopFromWorker(Status.ERROR)
                        return -1
                    }
                    ReadAction.RETRY_ZERO -> {
                        zeroReads++
                        runCatching { Thread.sleep(5L) }
                    }
                    ReadAction.OK -> {
                        zeroReads = 0
                        return n
                    }
                }
            }
            return -1
        }

        // SILENT keeps its promise in the single-mic fallback too; other bands may use the stronger 14-17 kHz range
        val minCarrierHz = if (activeChirpBand == ChirpBand.SILENT) SILENT_MIN_CARRIER_HZ else 0.0
        val sweepFreqs = SWEEP_FREQS_HZ.filter { it >= minCarrierHz }
        activeFreqHz = sweepFreqs[0]
        if (readChecked() < 0 || readChecked() < 0) return

        for (f in sweepFreqs) {
            if (!running.get()) return
            activeFreqHz = f
            _reading.value = AcousticReading(
                status = Status.SWEEPING,
                carrierFreqHz = f,
                snrDb = bestSnr,
                isLocked = false,
                pathLengthM = effectivePathLengthM(),
                captureMode = CaptureMode.MONO,
                chirpBand = activeChirpBand
            )
            if (readChecked() < 0 || readChecked() < 0) return
            val n = readChecked()
            if (n < 0) return
            probeDemod.setCarrierFreq(f)
            val res = if (isStereoStream) {
                val frames = (n / 2).coerceAtMost(monoBuf.size)
                for (i in 0 until frames) monoBuf[i] = rawBuf[i * 2]
                probeDemod.processPcm16(monoBuf, frames)
            } else {
                probeDemod.processPcm16(rawBuf, n)
            }
            if (res.snrDb > bestSnr) {
                bestSnr = res.snrDb
                bestFreq = f
            }
        }
        activeFreqHz = bestFreq
    }

    private fun readFullBlock(rec: AudioRecord, dst: ShortArray, targetCount: Int = dst.size): Int {
        val count = targetCount.coerceAtMost(dst.size)
        var offset = 0
        while (offset < count && running.get()) {
            val n = rec.read(dst, offset, count - offset, AudioRecord.READ_BLOCKING)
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
        val amp = (TARGET_EFFECTIVE_SPL_AMP / volFrac).coerceIn(MIN_TX_AMPLITUDE, MAX_TX_AMPLITUDE)
        return if (activeChirpBand == ChirpBand.HIGH) amp * AUDIBLE_TX_GAIN else amp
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
