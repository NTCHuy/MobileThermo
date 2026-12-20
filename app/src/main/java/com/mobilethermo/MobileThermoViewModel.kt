package com.mobilethermo

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mobilethermo.engine.AcousticInterferometerEngine
import com.mobilethermo.engine.MotionGateEngine
import com.mobilethermo.engine.ThermalRcEngine
import com.mobilethermo.physics.CalibrationDepth
import com.mobilethermo.physics.CramerAcoustics
import com.mobilethermo.physics.DeviceMotionRegime
import com.mobilethermo.physics.DriftCalibrator
import com.mobilethermo.physics.SensorFusionFilter
import com.mobilethermo.ui.TemperatureUnit
import com.mobilethermo.ui.ThermoUiState
import com.mobilethermo.ui.WaveformPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class MobileThermoViewModel(application: Application) : AndroidViewModel(application) {

    data class CsvRow(
        val timestampIso: String,
        val elapsedSec: Double,
        val deltaTC: Double,
        val tAmbC: Double,
        val u95C: Double,
        val tBattC: Double,
        val pSelfW: Double,
        val carrierHz: Double,
        val snrDb: Double,
        val imuVar: Double,
        val confidence: Int,
        val motionRegime: String,
        val acousticStatus: String,
        val acousticActive: Boolean,
        val hwThermActive: Boolean
    )

    private val acousticEngine = AcousticInterferometerEngine(application)
    private val thermalEngine = ThermalRcEngine(application)
    private val motionEngine = MotionGateEngine(application)
    private val fusionFilter = SensorFusionFilter()
    private val driftCalibrator = DriftCalibrator()
    private val fusionLock = Any()

    private val _uiState = MutableStateFlow(ThermoUiState())
    val uiState: StateFlow<ThermoUiState> = _uiState.asStateFlow()

    private val waveformBuffer = ArrayDeque<WaveformPoint>(360)
    private val csvBuffer = ArrayDeque<CsvRow>(650)

    private val startElapsedMs = SystemClock.elapsedRealtime()
    private val isoFormatLocal = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }

    private var lastTickElapsedMs = 0L
    private var lastAcousticDeltaC = Double.NaN
    private var lastAcousticLocked = false
    private var lastCalibrationElapsedMs = SystemClock.elapsedRealtime()
    private var calibrationAnchorElapsedMs = SystemClock.elapsedRealtime()
    private var backgroundedElapsedMs = 0L
    private var startupSettleTicks = 0
    private var startupSettled = false
    private var loopJob: Job? = null
    @Volatile private var isForeground = false
    @Volatile private var thermalRcEnabled = true

    fun onForeground() {
        if (isForeground) return
        isForeground = true
        val nowMs = SystemClock.elapsedRealtime()
        if (backgroundedElapsedMs > 0L && (nowMs - backgroundedElapsedMs) > 10_000L) {
            synchronized(fusionLock) {
                fusionFilter.reset()
                startupSettleTicks = 0
                startupSettled = false
                lastCalibrationElapsedMs = nowMs
                calibrationAnchorElapsedMs = nowMs
            }
            synchronized(waveformBuffer) { waveformBuffer.clear() }
        }
        thermalEngine.start()
        motionEngine.start()
        startFusionLoop()
    }

    fun onBackground() {
        if (!isForeground) return
        isForeground = false
        backgroundedElapsedMs = SystemClock.elapsedRealtime()
        // Hard-stop ultrasound TX/RX, IMU, battery receiver, and polling loop on background
        // (complies with Android 14/15 background microphone rules and prevents battery drain).
        loopJob?.cancel()
        loopJob = null
        acousticEngine.stop()
        motionEngine.stop()
        thermalEngine.stop()
        synchronized(fusionLock) {
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            if (driftCalibrator.isRunning) {
                driftCalibrator.cancel()
            }
        }
        _uiState.update {
            it.copy(
                acousticEnabled = false,
                acousticActive = false,
                acousticStatus = AcousticInterferometerEngine.Status.IDLE,
                isCalibrating = false,
                activeCalibrationDepth = null,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f
            )
        }
    }

    private fun startFusionLoop() {
        loopJob?.cancel()
        loopJob = viewModelScope.launch(Dispatchers.Default) {
            lastTickElapsedMs = SystemClock.elapsedRealtime()
            while (isActive) {
                val nowMs = SystemClock.elapsedRealtime()
                val dtSec = ((nowMs - lastTickElapsedMs) / 1000.0).coerceIn(0.1, 10.0)
                lastTickElapsedMs = nowMs

                val motion = motionEngine.reading.value
                val useBatteryRc = thermalRcEnabled
                val thermal = thermalEngine.refresh(motion.regime)
                val acoustic = acousticEngine.reading.value
                val rcAmbForFusion = if (useBatteryRc) thermal.rcAmbientEstimateC else Double.NaN
                val rcVarForFusion = if (useBatteryRc) thermal.rcVarianceC2 else Double.NaN
                val battTempDisplay = if (useBatteryRc) thermal.batteryTempC else Double.NaN
                val selfHeatDisplay = if (useBatteryRc) thermal.selfHeatPowerW else Double.NaN

                val refTemp = when {
                    thermal.hwAmbientTempC != null -> thermal.hwAmbientTempC
                    rcAmbForFusion.isFinite() -> rcAmbForFusion
                    else -> CramerAcoustics.DEFAULT_REF_TEMP_C
                }
                val rhFrac = (thermal.hwHumidityPercent ?: 50.0) / 100.0
                val pressPa = (thermal.hwPressureHpa ?: 1013.25) * 100.0
                acousticEngine.updateEnvironmentalContext(refTemp, rhFrac, pressPa)

                var shouldZeroAcousticBaseline = false
                var calRunning = false
                var calActiveDepth: CalibrationDepth? = null
                var calRemainingSec = 0
                var calProgress = 0f
                var calCompletedDepth: CalibrationDepth? = null
                var calDriftPerMin = 0.0

                val fused = synchronized(fusionLock) {
                    val rawAcousticStepC = if (acoustic.isLocked && motion.isAcousticGateOpen) {
                        val step = if (lastAcousticLocked && lastAcousticDeltaC.isFinite()) {
                            acoustic.deltaTC - lastAcousticDeltaC
                        } else {
                            0.0
                        }
                        lastAcousticDeltaC = acoustic.deltaTC
                        lastAcousticLocked = true
                        step
                    } else {
                        lastAcousticLocked = false
                        Double.NaN
                    }

                    val appliedCal = driftCalibrator.completedResult
                    val compensatedAcousticStepC = if (
                        !driftCalibrator.isRunning &&
                        appliedCal != null &&
                        appliedCal.acousticMode &&
                        rawAcousticStepC.isFinite()
                    ) {
                        rawAcousticStepC - appliedCal.driftRateCPerSec * dtSec
                    } else {
                        rawAcousticStepC
                    }

                    val minutesSinceCal = (nowMs - lastCalibrationElapsedMs) / 60_000.0
                    val rawOut = fusionFilter.update(
                        dtSec = dtSec,
                        rcAmbientC = rcAmbForFusion,
                        rcVarianceC2 = rcVarForFusion,
                        acousticDeltaStepC = compensatedAcousticStepC,
                        acousticSnrDb = acoustic.snrDb,
                        acousticGateOpen = motion.isAcousticGateOpen && acoustic.isLocked,
                        hwAmbientC = thermal.hwAmbientTempC,
                        isCharging = thermal.isCharging,
                        motionRegime = motion.regime,
                        minutesSinceCal = minutesSinceCal
                    )

                    // Advance active drift-calibration soak window if running
                    if (driftCalibrator.isRunning) {
                        val isStill = motion.regime != DeviceMotionRegime.IN_MOTION
                        val sampleVal = if (driftCalibrator.activeAcousticMode) {
                            if (acoustic.isLocked && motion.isAcousticGateOpen) acoustic.deltaTC else Double.NaN
                        } else {
                            rawOut.deltaTC
                        }
                        val finished = driftCalibrator.recordTick(
                            nowElapsedMs = nowMs,
                            sampleValueC = sampleVal,
                            isStationary = isStill
                        )
                        if (finished != null) {
                            fusionFilter.zeroDeltaT()
                            startupSettled = true
                            lastAcousticDeltaC = 0.0
                            lastCalibrationElapsedMs = nowMs
                            calibrationAnchorElapsedMs = nowMs
                            shouldZeroAcousticBaseline = true
                        }
                    }

                    calRunning = driftCalibrator.isRunning
                    calActiveDepth = driftCalibrator.activeDepth
                    calRemainingSec = driftCalibrator.remainingSec(nowMs)
                    calProgress = driftCalibrator.progressFraction(nowMs)
                    val latestCal = driftCalibrator.completedResult
                    calCompletedDepth = latestCal?.depth
                    calDriftPerMin = (latestCal?.driftRateCPerSec ?: 0.0) * 60.0

                    // Apply learned linear drift compensation in battery-only mode
                    val compensatedOut = if (
                        !calRunning &&
                        latestCal != null &&
                        !latestCal.acousticMode &&
                        !rawOut.acousticActive &&
                        rawOut.deltaTC.isFinite()
                    ) {
                        val elapsedCalSec = ((nowMs - calibrationAnchorElapsedMs) / 1000.0).coerceAtLeast(0.0)
                        val driftOffset = latestCal.driftRateCPerSec * elapsedCalSec
                        rawOut.copy(deltaTC = rawOut.deltaTC - driftOffset)
                    } else {
                        rawOut
                    }

                    // Allow 3s (6 ticks) for cold-start CPU/power & sticky battery telemetry to settle
                    // before locking the initial zero baseline.
                    if (!startupSettled && !calRunning && compensatedOut.ambientEstimateC.isFinite()) {
                        startupSettleTicks++
                        if (startupSettleTicks <= 6) {
                            fusionFilter.zeroDeltaT()
                            lastCalibrationElapsedMs = nowMs
                            calibrationAnchorElapsedMs = nowMs
                            compensatedOut.copy(deltaTC = 0.0)
                        } else {
                            startupSettled = true
                            compensatedOut
                        }
                    } else if (shouldZeroAcousticBaseline) {
                        compensatedOut.copy(deltaTC = 0.0)
                    } else {
                        compensatedOut
                    }
                }

                if (shouldZeroAcousticBaseline) {
                    acousticEngine.zeroBaseline()
                }

                val nowWall = System.currentTimeMillis()
                val wavePoint = WaveformPoint(
                    timestampMs = nowWall,
                    deltaTC = fused.deltaTC,
                    snrDb = if (acoustic.snrDb.isFinite()) acoustic.snrDb else null
                )
                val waveSnapshot = synchronized(waveformBuffer) {
                    waveformBuffer.addLast(wavePoint)
                    while (waveformBuffer.size > 300) waveformBuffer.removeFirst()
                    waveformBuffer.toList()
                }

                val isoTime = isoFormatLocal.get()?.format(Date(nowWall)) ?: ""
                val csvRow = CsvRow(
                    timestampIso = isoTime,
                    elapsedSec = (nowMs - startElapsedMs) / 1000.0,
                    deltaTC = fused.deltaTC,
                    tAmbC = fused.ambientEstimateC,
                    u95C = fused.uncertainty95C,
                    tBattC = battTempDisplay,
                    pSelfW = selfHeatDisplay,
                    carrierHz = acoustic.carrierFreqHz,
                    snrDb = acoustic.snrDb,
                    imuVar = motion.accelVarianceM2S4,
                    confidence = fused.confidence0to100,
                    motionRegime = motion.regime.name,
                    acousticStatus = acoustic.status.name,
                    acousticActive = fused.acousticActive,
                    hwThermActive = fused.hardwareThermistorActive
                )
                synchronized(csvBuffer) {
                    csvBuffer.addLast(csvRow)
                    while (csvBuffer.size > 600) csvBuffer.removeFirst()
                }

                val isAcousticRunning = acoustic.status == AcousticInterferometerEngine.Status.LOCKED ||
                    acoustic.status == AcousticInterferometerEngine.Status.SETTLING ||
                    acoustic.status == AcousticInterferometerEngine.Status.SWEEPING

                _uiState.update { prev ->
                    prev.copy(
                        deltaTC = fused.deltaTC,
                        ambientTempC = fused.ambientEstimateC,
                        uncertainty95C = fused.uncertainty95C,
                        confidence = fused.confidence0to100,
                        isStationary = motion.isAcousticGateOpen &&
                            motion.regime != DeviceMotionRegime.IN_MOTION,
                        acousticActive = fused.acousticActive,
                        acousticEnabled = isAcousticRunning,
                        acousticStatus = acoustic.status,
                        thermalRcActive = fused.thermalRcActive,
                        thermalRcEnabled = useBatteryRc,
                        hwThermActive = fused.hardwareThermistorActive,
                        batteryTempC = battTempDisplay,
                        selfHeatPowerW = selfHeatDisplay,
                        carrierFreqHz = acoustic.carrierFreqHz,
                        snrDb = acoustic.snrDb,
                        imuVariance = motion.accelVarianceM2S4,
                        isCalibrating = calRunning,
                        activeCalibrationDepth = calActiveDepth,
                        calibrationRemainingSec = calRemainingSec,
                        calibrationProgress = calProgress,
                        completedCalibrationDepth = calCompletedDepth,
                        appliedDriftRateCPerMin = calDriftPerMin,
                        samples = waveSnapshot
                    )
                }

                delay(500L)
            }
        }
    }

    fun toggleUnit() {
        _uiState.update { prev ->
            val next = if (prev.unit == TemperatureUnit.CELSIUS) {
                TemperatureUnit.FAHRENHEIT
            } else {
                TemperatureUnit.CELSIUS
            }
            prev.copy(unit = next)
        }
    }

    fun zeroCalibrate() {
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(fusionLock) {
            fusionFilter.zeroDeltaT()
            startupSettled = true
            lastAcousticDeltaC = 0.0
            lastCalibrationElapsedMs = nowMs
            calibrationAnchorElapsedMs = nowMs
        }
        acousticEngine.zeroBaseline()
    }

    fun startCalibration(depth: CalibrationDepth) {
        val nowMs = SystemClock.elapsedRealtime()
        val acousticMode = _uiState.value.acousticEnabled
        synchronized(fusionLock) {
            fusionFilter.zeroDeltaT()
            startupSettled = true
            lastAcousticDeltaC = 0.0
            lastCalibrationElapsedMs = nowMs
            calibrationAnchorElapsedMs = nowMs
            driftCalibrator.start(depth, nowMs, acousticMode = acousticMode)
        }
        acousticEngine.zeroBaseline()
        _uiState.update { prev ->
            prev.copy(
                isCalibrating = true,
                activeCalibrationDepth = depth,
                calibrationRemainingSec = depth.durationSec,
                calibrationProgress = 0f
            )
        }
    }

    fun cancelCalibration() {
        synchronized(fusionLock) {
            driftCalibrator.cancel()
        }
        _uiState.update { prev ->
            prev.copy(
                isCalibrating = false,
                activeCalibrationDepth = null,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f
            )
        }
    }

    fun clearCalibration() {
        synchronized(fusionLock) {
            driftCalibrator.clearApplied()
        }
        _uiState.update { prev ->
            prev.copy(
                isCalibrating = false,
                activeCalibrationDepth = null,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                completedCalibrationDepth = null,
                appliedDriftRateCPerMin = 0.0
            )
        }
    }

    fun setThermalRcEnabled(enabled: Boolean) {
        if (thermalRcEnabled == enabled) return
        thermalRcEnabled = enabled
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(fusionLock) {
            fusionFilter.reset()
            startupSettleTicks = 0
            startupSettled = !enabled
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            lastCalibrationElapsedMs = nowMs
            calibrationAnchorElapsedMs = nowMs
            if (driftCalibrator.isRunning) {
                driftCalibrator.cancel()
            }
            if (driftCalibrator.completedResult?.acousticMode == false) {
                driftCalibrator.clearApplied()
            }
        }
        synchronized(waveformBuffer) { waveformBuffer.clear() }
        _uiState.update { prev ->
            prev.copy(
                thermalRcEnabled = enabled,
                thermalRcActive = false,
                batteryTempC = if (enabled) prev.batteryTempC else Double.NaN,
                selfHeatPowerW = if (enabled) prev.selfHeatPowerW else Double.NaN,
                isCalibrating = false,
                activeCalibrationDepth = null,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                completedCalibrationDepth = driftCalibrator.completedResult?.depth,
                appliedDriftRateCPerMin = (driftCalibrator.completedResult?.driftRateCPerSec ?: 0.0) * 60.0,
                samples = emptyList()
            )
        }
    }

    fun setAcousticEnabled(enabled: Boolean) {
        if (enabled) {
            acousticEngine.start(sweepFirst = true)
        } else {
            acousticEngine.stop()
            synchronized(fusionLock) {
                lastAcousticDeltaC = Double.NaN
                lastAcousticLocked = false
                if (driftCalibrator.isRunning && driftCalibrator.activeAcousticMode) {
                    driftCalibrator.cancel()
                }
            }
            _uiState.update { prev ->
                prev.copy(
                    isCalibrating = driftCalibrator.isRunning,
                    activeCalibrationDepth = driftCalibrator.activeDepth,
                    calibrationRemainingSec = if (driftCalibrator.isRunning) prev.calibrationRemainingSec else 0,
                    calibrationProgress = if (driftCalibrator.isRunning) prev.calibrationProgress else 0f
                )
            }
        }
    }

    fun onAcousticPermissionDenied() {
        acousticEngine.notifyPermissionDenied()
    }

    fun triggerCarrierSweep() {
        acousticEngine.requestCarrierSweep()
    }

    suspend fun buildCsvShareIntent(): Intent? = withContext(Dispatchers.IO) {
        val rows = synchronized(csvBuffer) { csvBuffer.toList() }
        if (rows.isEmpty()) return@withContext null

        val ctx = getApplication<Application>()
        val exportDir = File(ctx.cacheDir, "exports").apply { mkdirs() }

        // Prune stale CSV exports (> 24h old) to prevent unbounded cache growth
        val cutoffMs = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        exportDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".csv") && f.lastModified() < cutoffMs) {
                f.delete()
            }
        }

        val file = File(exportDir, "mobilethermo_${System.currentTimeMillis()}.csv")
        val model = "${Build.MANUFACTURER} ${Build.MODEL}"
            .replace(Regex("[,\\r\\n\"=+]"), " ")
            .trim()

        file.bufferedWriter().use { w ->
            w.appendLine("# MobileThermo Telemetry Export (Device: $model, API ${Build.VERSION.SDK_INT})")
            w.appendLine("timestamp_iso,elapsed_s,delta_t_c,t_amb_c,u95_c,t_batt_c,p_self_w,carrier_hz,snr_db,imu_var,confidence,motion_regime,acoustic_status,acoustic_active,hw_therm_active")
            for (r in rows) {
                fun fmt(v: Double, p: Int = 3) = if (v.isFinite()) String.format(Locale.US, "%.${p}f", v) else ""
                w.appendLine(
                    listOf(
                        r.timestampIso,
                        fmt(r.elapsedSec, 2),
                        fmt(r.deltaTC, 3),
                        fmt(r.tAmbC, 2),
                        fmt(r.u95C, 2),
                        fmt(r.tBattC, 2),
                        fmt(r.pSelfW, 2),
                        fmt(r.carrierHz, 1),
                        fmt(r.snrDb, 1),
                        fmt(r.imuVar, 5),
                        r.confidence.toString(),
                        r.motionRegime,
                        r.acousticStatus,
                        r.acousticActive.toString(),
                        r.hwThermActive.toString()
                    ).joinToString(",")
                )
            }
        }

        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "MobileThermo Telemetry CSV")
            clipData = ClipData.newRawUri("MobileThermo CSV", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    override fun onCleared() {
        loopJob?.cancel()
        acousticEngine.release()
        thermalEngine.stop()
        motionEngine.stop()
        super.onCleared()
    }
}
