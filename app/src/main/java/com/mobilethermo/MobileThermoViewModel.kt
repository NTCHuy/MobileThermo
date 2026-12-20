package com.mobilethermo

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mobilethermo.engine.AcousticInterferometerEngine
import com.mobilethermo.engine.MotionGateEngine
import com.mobilethermo.engine.PhoneCatalogRepository
import com.mobilethermo.engine.ThermalRcEngine
import com.mobilethermo.physics.CalibrationDepth
import com.mobilethermo.physics.CramerAcoustics
import com.mobilethermo.physics.DeviceHardwareCatalog
import com.mobilethermo.physics.DeviceHardwareProfile
import com.mobilethermo.physics.DeviceMotionRegime
import com.mobilethermo.physics.DriftCalibrator
import com.mobilethermo.physics.SensorFusionFilter
import com.mobilethermo.ui.CatalogSyncStatus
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
    private val catalogRepo = PhoneCatalogRepository(application)
    private val fusionFilter = SensorFusionFilter()
    private val driftCalibrator = DriftCalibrator()
    private val fusionLock = Any()

    private val prefs by lazy {
        getApplication<Application>().getSharedPreferences("mobilethermo_prefs", Context.MODE_PRIVATE)
    }
    @Volatile private var selectedProfile: DeviceHardwareProfile =
        DeviceHardwareCatalog.matchDevice(Build.MANUFACTURER, Build.MODEL)
            ?: DeviceHardwareCatalog.defaultProfile

    private val _uiState = MutableStateFlow(
        ThermoUiState(
            selectedProfile = selectedProfile,
            availableProfiles = DeviceHardwareCatalog.builtInProfiles,
            catalogSyncStatus = CatalogSyncStatus.LOCAL
        )
    )
    val uiState: StateFlow<ThermoUiState> = _uiState.asStateFlow()

    private var catalogSyncJob: Job? = null
    private var autoSyncAttempted = false

    init {
        acousticEngine.updateSpeakerGeometry(
            selectedProfile.acousticPathLengthM,
            selectedProfile.hasDualSpeakers
        )
        thermalEngine.updateThermalProfile(selectedProfile.thermalRthKPerW, selectedProfile.thermalTauSec)
        loadCachedCatalogAsync()
    }

    private fun resolveProfileForCatalog(
        catalog: List<DeviceHardwareProfile>,
        savedId: String?,
        userSelected: Boolean
    ): DeviceHardwareProfile {
        if (userSelected && !savedId.isNullOrBlank()) {
            return DeviceHardwareCatalog.findById(savedId, catalog)
        }
        return DeviceHardwareCatalog.matchDevice(Build.MANUFACTURER, Build.MODEL, catalog)
            ?: DeviceHardwareCatalog.findById(savedId, catalog)
    }

    private fun loadCachedCatalogAsync() {
        viewModelScope.launch {
            val (cached, savedId, userSelected) = withContext(Dispatchers.IO) {
                val list = catalogRepo.loadCachedCatalog()
                val id = prefs.getString("device_profile_id", null)
                val manual = prefs.getBoolean("device_profile_user_selected", false)
                Triple(list, id, manual)
            }
            val resolved = resolveProfileForCatalog(cached, savedId, userSelected)
            val hasRemote = cached.size > DeviceHardwareCatalog.builtInProfiles.size
            if (resolved.id != selectedProfile.id) {
                selectedProfile = resolved
                acousticEngine.updateSpeakerGeometry(resolved.acousticPathLengthM, resolved.hasDualSpeakers)
                thermalEngine.updateThermalProfile(resolved.thermalRthKPerW, resolved.thermalTauSec)
            }
            _uiState.update { prev ->
                prev.copy(
                    selectedProfile = resolved,
                    availableProfiles = cached,
                    catalogSyncStatus = if (hasRemote) CatalogSyncStatus.SYNCED else prev.catalogSyncStatus
                )
            }
        }
    }

    fun syncCatalogFromGitHub(silent: Boolean = false) {
        if (catalogSyncJob?.isActive == true) return
        catalogSyncJob = viewModelScope.launch {
            if (!silent) {
                _uiState.update { it.copy(catalogSyncStatus = CatalogSyncStatus.SYNCING) }
            }
            val result = catalogRepo.syncFromGitHub(force = !silent)
            result.onSuccess { merged ->
                val (savedId, userSelected) = withContext(Dispatchers.IO) {
                    prefs.getString("device_profile_id", null) to
                        prefs.getBoolean("device_profile_user_selected", false)
                }
                val resolved = resolveProfileForCatalog(merged, savedId, userSelected)
                if (resolved.id != selectedProfile.id) {
                    selectedProfile = resolved
                    acousticEngine.updateSpeakerGeometry(resolved.acousticPathLengthM, resolved.hasDualSpeakers)
                    thermalEngine.updateThermalProfile(resolved.thermalRthKPerW, resolved.thermalTauSec)
                }
                _uiState.update { prev ->
                    prev.copy(
                        selectedProfile = resolved,
                        availableProfiles = merged,
                        catalogSyncStatus = CatalogSyncStatus.SYNCED
                    )
                }
            }.onFailure {
                _uiState.update { prev ->
                    val status = when {
                        silent && prev.availableProfiles.size > DeviceHardwareCatalog.builtInProfiles.size ->
                            CatalogSyncStatus.SYNCED
                        silent -> prev.catalogSyncStatus
                        else -> CatalogSyncStatus.OFFLINE
                    }
                    prev.copy(catalogSyncStatus = status)
                }
            }
        }
    }

    private val waveformBuffer = ArrayDeque<WaveformPoint>(360)
    // Retain up to 7,500 rows (> 62 min at 2 Hz) so full 30m/1h sessions export intact
    private val csvBuffer = ArrayDeque<CsvRow>(7_500)

    private val startElapsedMs = SystemClock.elapsedRealtime()
    private val isoFormatLocal = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }

    private var lastTickElapsedMs = 0L
    private var lastAcousticDeltaC = Double.NaN
    private var lastAcousticLocked = false
    private var expectedAcousticZeroGen = 0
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
        if (!autoSyncAttempted) {
            autoSyncAttempted = true
            syncCatalogFromGitHub(silent = true)
        }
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
                    val zeroReady = acoustic.zeroGen >= expectedAcousticZeroGen
                    val rawAcousticStepC = if (acoustic.isLocked && motion.isAcousticGateOpen && zeroReady) {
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
                    val elapsedSinceCalSec = ((nowMs - calibrationAnchorElapsedMs) / 1000.0).coerceAtLeast(0.0)
                    val compensatedAcousticStepC = if (
                        !driftCalibrator.isRunning &&
                        appliedCal != null &&
                        appliedCal.acousticMode &&
                        rawAcousticStepC.isFinite()
                    ) {
                        rawAcousticStepC - appliedCal.taperedDriftStepC(dtSec, elapsedSinceCalSec)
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
                        acousticGateOpen = motion.isAcousticGateOpen && acoustic.isLocked && zeroReady,
                        hwAmbientC = thermal.hwAmbientTempC,
                        isCharging = thermal.isCharging || thermal.isAdpfThrottled,
                        motionRegime = motion.regime,
                        minutesSinceCal = minutesSinceCal
                    )

                    // Advance active drift-calibration soak window if running
                    if (driftCalibrator.isRunning) {
                        val isStill = motion.regime == DeviceMotionRegime.STATIONARY_FLAT
                        val sampleVal = if (driftCalibrator.activeAcousticMode) {
                            if (acoustic.isLocked && motion.isAcousticGateOpen && zeroReady) acoustic.deltaTC else Double.NaN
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
                            lastAcousticDeltaC = Double.NaN
                            lastAcousticLocked = false
                            expectedAcousticZeroGen = acousticEngine.zeroBaseline()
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

                    // Apply smoothly tapered learned drift compensation in battery-only mode
                    val compensatedOut = if (
                        !calRunning &&
                        latestCal != null &&
                        !latestCal.acousticMode &&
                        !rawOut.acousticActive &&
                        rawOut.deltaTC.isFinite()
                    ) {
                        val driftOffset = latestCal.taperedCumulativeOffsetC(elapsedSinceCalSec)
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
                    while (csvBuffer.size > 7_500) csvBuffer.removeFirst()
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

    fun selectDeviceProfile(profile: DeviceHardwareProfile) {
        if (selectedProfile.id == profile.id) return
        selectedProfile = profile
        prefs.edit()
            .putString("device_profile_id", profile.id)
            .putBoolean("device_profile_user_selected", true)
            .apply()
        acousticEngine.updateSpeakerGeometry(profile.acousticPathLengthM, profile.hasDualSpeakers)
        thermalEngine.updateThermalProfile(profile.thermalRthKPerW, profile.thermalTauSec)
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(fusionLock) {
            fusionFilter.reset()
            startupSettleTicks = 0
            startupSettled = !thermalRcEnabled
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            lastCalibrationElapsedMs = nowMs
            calibrationAnchorElapsedMs = nowMs
            if (driftCalibrator.isRunning) driftCalibrator.cancel()
            driftCalibrator.clearApplied()
        }
        synchronized(waveformBuffer) { waveformBuffer.clear() }
        _uiState.update { prev ->
            prev.copy(
                selectedProfile = profile,
                isCalibrating = false,
                activeCalibrationDepth = null,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                completedCalibrationDepth = null,
                appliedDriftRateCPerMin = 0.0,
                samples = emptyList()
            )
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
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            expectedAcousticZeroGen = acousticEngine.zeroBaseline()
            lastCalibrationElapsedMs = nowMs
            calibrationAnchorElapsedMs = nowMs
        }
    }

    fun startCalibration(depth: CalibrationDepth) {
        val nowMs = SystemClock.elapsedRealtime()
        val acousticMode = _uiState.value.acousticEnabled
        synchronized(fusionLock) {
            fusionFilter.zeroDeltaT()
            startupSettled = true
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            expectedAcousticZeroGen = acousticEngine.zeroBaseline()
            lastCalibrationElapsedMs = nowMs
            calibrationAnchorElapsedMs = nowMs
            driftCalibrator.start(depth, nowMs, acousticMode = acousticMode)
        }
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
        val (completedDepth, driftPerMin) = synchronized(fusionLock) {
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
            val res = driftCalibrator.completedResult
            res?.depth to ((res?.driftRateCPerSec ?: 0.0) * 60.0)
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
                completedCalibrationDepth = completedDepth,
                appliedDriftRateCPerMin = driftPerMin,
                samples = emptyList()
            )
        }
    }

    fun setAcousticEnabled(enabled: Boolean) {
        if (enabled) {
            synchronized(fusionLock) {
                expectedAcousticZeroGen = 0
                lastAcousticDeltaC = Double.NaN
                lastAcousticLocked = false
            }
            acousticEngine.start(sweepFirst = true)
        } else {
            acousticEngine.stop()
            val (stillCalibrating, activeDepth) = synchronized(fusionLock) {
                lastAcousticDeltaC = Double.NaN
                lastAcousticLocked = false
                if (driftCalibrator.isRunning && driftCalibrator.activeAcousticMode) {
                    driftCalibrator.cancel()
                }
                driftCalibrator.isRunning to driftCalibrator.activeDepth
            }
            _uiState.update { prev ->
                prev.copy(
                    isCalibrating = stillCalibrating,
                    activeCalibrationDepth = activeDepth,
                    calibrationRemainingSec = if (stillCalibrating) prev.calibrationRemainingSec else 0,
                    calibrationProgress = if (stillCalibrating) prev.calibrationProgress else 0f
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
        fun sanitizeCsvMeta(raw: String): String =
            raw.replace(Regex("[,\\r\\n\"=+@\\t]"), " ").trim()

        val model = sanitizeCsvMeta("${Build.MANUFACTURER} ${Build.MODEL}")
        val profileName = sanitizeCsvMeta(selectedProfile.displayName)
        val profileSpec = sanitizeCsvMeta(selectedProfile.specSummary)

        file.bufferedWriter().use { w ->
            w.appendLine("# MobileThermo Telemetry Export (Device: $model, Profile: $profileName [$profileSpec], API ${Build.VERSION.SDK_INT})")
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
        catalogSyncJob?.cancel()
        loopJob?.cancel()
        acousticEngine.release()
        thermalEngine.stop()
        motionEngine.stop()
        super.onCleared()
    }
}
