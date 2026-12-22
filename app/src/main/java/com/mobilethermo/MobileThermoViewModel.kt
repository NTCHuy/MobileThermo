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
import com.mobilethermo.physics.BatteryStability
import com.mobilethermo.physics.ChirpBand
import com.mobilethermo.physics.CramerAcoustics
import com.mobilethermo.physics.DeviceHardwareCatalog
import com.mobilethermo.physics.DeviceHardwareProfile
import com.mobilethermo.physics.DeviceMotionRegime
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
        val battStability: String,
        val carrierHz: Double,
        val beatHz: Double,
        val fmcwAbsTC: Double,
        val snrDb: Double,
        val imuVar: Double,
        val confidence: Int,
        val motionRegime: String,
        val acousticStatus: String,
        val micMode: String,
        val chirpBand: String,
        val windDetected: Boolean,
        val acousticActive: Boolean,
        val hwThermActive: Boolean
    )

    companion object {
        private const val REF_CAL_DURATION_SEC = 12
        private const val REF_CAL_MIN_SAMPLES = 8
    }

    private val acousticEngine = AcousticInterferometerEngine(application)
    private val thermalEngine = ThermalRcEngine(application)
    private val motionEngine = MotionGateEngine(application)
    private val catalogRepo = PhoneCatalogRepository(application)
    private val fusionFilter = SensorFusionFilter()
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
    @Volatile private var activeReferenceTempC: Double = Double.NaN
    @Volatile private var activeCalibratedPathM: Double = Double.NaN
    @Volatile private var activeChirpBand: ChirpBand = ChirpBand.SILENT
    @Volatile private var calibrationMutatedByUser: Boolean = false

    // Active 12-second 1-point d_STMDD beat-frequency calibration state
    private var refCalRunning = false
    private var refCalTargetTempC = Double.NaN
    private var refCalStartMs = 0L
    private var refCalBand: ChirpBand = ChirpBand.SILENT
    private val refCalBeats = ArrayList<Double>(32)

    private data class SavedProfileCalibration(
        val refTempC: Double,
        val rcBiasC: Double,
        val calibratedPathM: Double
    )

    private fun calPathPrefKey(profileId: String, band: ChirpBand): String =
        "cal_path_m_${profileId}_${band.name}"

    private fun readCalibratedPathForBand(profileId: String, band: ChirpBand): Double {
        val pathM = prefs.getFloat(calPathPrefKey(profileId, band), Float.NaN).toDouble()
        return if (pathM.isFinite() && pathM in 0.02..0.24) pathM else Double.NaN
    }

    private fun readProfileCalibration(
        profileId: String,
        band: ChirpBand = activeChirpBand
    ): SavedProfileCalibration {
        val ref = prefs.getFloat("ref_temp_c_$profileId", Float.NaN).toDouble()
        val bias = prefs.getFloat("rc_bias_c_$profileId", 0f).toDouble()
        val pathM = readCalibratedPathForBand(profileId, band)
        return SavedProfileCalibration(
            refTempC = if (ref.isFinite() && ref in -20.0..55.0) ref else Double.NaN,
            rcBiasC = if (bias.isFinite()) bias.coerceIn(-8.0, 8.0) else 0.0,
            calibratedPathM = pathM
        )
    }

    private fun applySavedProfileCalibration(cal: SavedProfileCalibration) {
        activeReferenceTempC = cal.refTempC
        activeCalibratedPathM = cal.calibratedPathM
        if (cal.refTempC.isFinite()) {
            thermalEngine.setAmbientBiasOffset(cal.rcBiasC)
        } else {
            thermalEngine.clearAmbientBiasOffset()
        }
        acousticEngine.updateCalibratedPathLength(cal.calibratedPathM.takeIf { it.isFinite() })
    }

    private fun trimmedMean(samples: List<Double>): Double {
        if (samples.isEmpty()) return Double.NaN
        val sorted = samples.sorted()
        val trim = (sorted.size / 5).coerceAtMost((sorted.size - 1) / 2)
        var sum = 0.0
        var cnt = 0
        for (i in trim until (sorted.size - trim)) {
            sum += sorted[i]
            cnt++
        }
        return if (cnt > 0) sum / cnt else Double.NaN
    }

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
            val savedCal = withContext(Dispatchers.IO) { readProfileCalibration(resolved.id, activeChirpBand) }
            val hasRemote = cached.size > DeviceHardwareCatalog.builtInProfiles.size
            val profileChanged = resolved.id != selectedProfile.id
            if (profileChanged) {
                selectedProfile = resolved
                acousticEngine.updateSpeakerGeometry(resolved.acousticPathLengthM, resolved.hasDualSpeakers)
                thermalEngine.updateThermalProfile(resolved.thermalRthKPerW, resolved.thermalTauSec)
            }
            if (profileChanged || !calibrationMutatedByUser) {
                applySavedProfileCalibration(savedCal)
            }
            _uiState.update { prev ->
                prev.copy(
                    selectedProfile = resolved,
                    availableProfiles = cached,
                    catalogSyncStatus = if (hasRemote) CatalogSyncStatus.SYNCED else prev.catalogSyncStatus,
                    referenceTempC = activeReferenceTempC,
                    calibratedPathLengthM = activeCalibratedPathM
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
                    val savedCal = withContext(Dispatchers.IO) { readProfileCalibration(resolved.id, activeChirpBand) }
                    selectedProfile = resolved
                    acousticEngine.updateSpeakerGeometry(resolved.acousticPathLengthM, resolved.hasDualSpeakers)
                    thermalEngine.updateThermalProfile(resolved.thermalRthKPerW, resolved.thermalTauSec)
                    applySavedProfileCalibration(savedCal)
                }
                _uiState.update { prev ->
                    prev.copy(
                        selectedProfile = resolved,
                        availableProfiles = merged,
                        catalogSyncStatus = CatalogSyncStatus.SYNCED,
                        referenceTempC = activeReferenceTempC,
                        calibratedPathLengthM = activeCalibratedPathM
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
    private var backgroundedElapsedMs = 0L
    private var startupSettleTicks = 0
    private var startupSettled = false
    private var loopJob: Job? = null
    @Volatile private var isForeground = false
    // BATT ON by default for immediate zero-setup T_amb on app open
    @Volatile private var thermalRcEnabled = true

    fun onForeground() {
        if (isForeground) return
        isForeground = true
        val nowMs = SystemClock.elapsedRealtime()
        if (backgroundedElapsedMs > 0L && (nowMs - backgroundedElapsedMs) > 10_000L) {
            synchronized(fusionLock) {
                fusionFilter.reset()
                startupSettleTicks = 0
                startupSettled = !thermalRcEnabled
                lastCalibrationElapsedMs = nowMs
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
        loopJob?.cancel()
        loopJob = null
        acousticEngine.stop()
        motionEngine.stop()
        thermalEngine.stop()
        synchronized(fusionLock) {
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            refCalRunning = false
            refCalBeats.clear()
        }
        _uiState.update {
            it.copy(
                acousticEnabled = false,
                acousticActive = false,
                acousticStatus = AcousticInterferometerEngine.Status.IDLE,
                isCalibrating = false,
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
                val battStability = if (useBatteryRc) thermal.batteryStability else BatteryStability.OFF

                val refTemp = when {
                    thermal.hwAmbientTempC != null -> thermal.hwAmbientTempC
                    acoustic.absoluteTempC.isFinite() -> acoustic.absoluteTempC
                    rcAmbForFusion.isFinite() -> rcAmbForFusion
                    activeReferenceTempC.isFinite() -> activeReferenceTempC
                    else -> CramerAcoustics.DEFAULT_REF_TEMP_C
                }
                val rhFrac = (thermal.hwHumidityPercent ?: 50.0) / 100.0
                val pressPa = (thermal.hwPressureHpa ?: 1013.25) * 100.0
                acousticEngine.updateEnvironmentalContext(refTemp, rhFrac, pressPa)

                var calRunning = false
                var calRemainingSec = 0
                var calProgress = 0f
                var shouldZeroAcousticBaseline = false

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

                    val minutesSinceCal = (nowMs - lastCalibrationElapsedMs) / 60_000.0
                    val isDualMic = acoustic.captureMode == AcousticInterferometerEngine.CaptureMode.DUAL_MIC
                    val acAbsVarC2 = if (acoustic.chirpBand == ChirpBand.WIDE) 0.36 else 1.0
                    val rawOut = fusionFilter.update(
                        dtSec = dtSec,
                        rcAmbientC = rcAmbForFusion,
                        rcVarianceC2 = rcVarForFusion,
                        acousticDeltaStepC = rawAcousticStepC,
                        acousticSnrDb = acoustic.snrDb,
                        acousticGateOpen = motion.isAcousticGateOpen && acoustic.isLocked && zeroReady,
                        hwAmbientC = thermal.hwAmbientTempC,
                        isCharging = thermal.isCharging || thermal.isAdpfThrottled,
                        motionRegime = motion.regime,
                        minutesSinceCal = minutesSinceCal,
                        isDualMicDifferential = isDualMic,
                        windDetected = acoustic.windDetected && acoustic.isLocked,
                        referenceAnchored = activeReferenceTempC.isFinite(),
                        acousticAbsoluteC = if (!refCalRunning) acoustic.absoluteTempC else Double.NaN,
                        acousticAbsVarianceC2 = acAbsVarC2
                    )

                    // Advance active 12-second 1-point d_STMDD beat-frequency calibration
                    if (refCalRunning) {
                        val elapsedSec = ((nowMs - refCalStartMs) / 1000.0).coerceAtLeast(0.0)
                        val isStill = motion.regime != DeviceMotionRegime.IN_MOTION
                        if (isStill &&
                            acoustic.captureMode == AcousticInterferometerEngine.CaptureMode.DUAL_MIC &&
                            acoustic.chirpBand == refCalBand &&
                            acoustic.isLocked &&
                            !acoustic.windDetected &&
                            acoustic.beatFreqHz.isFinite() &&
                            acoustic.beatFreqHz > 1.0
                        ) {
                            refCalBeats.add(acoustic.beatFreqHz)
                        }
                        if (elapsedSec >= REF_CAL_DURATION_SEC.toDouble()) {
                            refCalRunning = false
                            val targetRefC = refCalTargetTempC
                            val calBand = refCalBand
                            if (refCalBeats.size >= REF_CAL_MIN_SAMPLES && targetRefC.isFinite() && calBand == activeChirpBand) {
                                val robustBeatHz = trimmedMean(refCalBeats)
                                val dCal = acousticEngine.calibratePathLengthFromBeat(robustBeatHz, targetRefC)
                                if (dCal.isFinite()) {
                                    activeCalibratedPathM = dCal
                                    acousticEngine.updateCalibratedPathLength(dCal)
                                    val profileId = selectedProfile.id
                                    prefs.edit().putFloat(calPathPrefKey(profileId, calBand), dCal.toFloat()).apply()
                                }
                            }
                            refCalBeats.clear()
                            if (targetRefC.isFinite()) {
                                fusionFilter.anchorToReference(targetRefC)
                            }
                            startupSettled = true
                            lastAcousticDeltaC = Double.NaN
                            lastAcousticLocked = false
                            expectedAcousticZeroGen = acousticEngine.zeroBaseline()
                            lastCalibrationElapsedMs = nowMs
                            shouldZeroAcousticBaseline = true
                        } else {
                            calRunning = true
                            calRemainingSec = (REF_CAL_DURATION_SEC - elapsedSec).toInt().coerceAtLeast(0)
                            calProgress = (elapsedSec / REF_CAL_DURATION_SEC.toDouble()).toFloat().coerceIn(0f, 1f)
                        }
                    }

                    // Allow 3s (6 ticks) for cold-start CPU/power & sticky battery telemetry to settle
                    if (!startupSettled && !calRunning && rawOut.ambientEstimateC.isFinite()) {
                        startupSettleTicks++
                        if (startupSettleTicks <= 6) {
                            fusionFilter.zeroDeltaT()
                            lastCalibrationElapsedMs = nowMs
                            rawOut.copy(deltaTC = 0.0)
                        } else {
                            startupSettled = true
                            rawOut
                        }
                    } else if (shouldZeroAcousticBaseline) {
                        rawOut.copy(deltaTC = 0.0)
                    } else {
                        rawOut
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
                    battStability = battStability.name,
                    carrierHz = acoustic.carrierFreqHz,
                    beatHz = acoustic.beatFreqHz,
                    fmcwAbsTC = acoustic.absoluteTempC,
                    snrDb = acoustic.snrDb,
                    imuVar = motion.accelVarianceM2S4,
                    confidence = fused.confidence0to100,
                    motionRegime = motion.regime.name,
                    acousticStatus = acoustic.status.name,
                    micMode = acoustic.captureMode.name,
                    chirpBand = acoustic.chirpBand.name,
                    windDetected = acoustic.windDetected,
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
                        acousticCaptureMode = acoustic.captureMode,
                        chirpBand = activeChirpBand,
                        beatFreqHz = acoustic.beatFreqHz,
                        windDetected = acoustic.windDetected && acoustic.isLocked,
                        thermalRcActive = fused.thermalRcActive,
                        thermalRcEnabled = useBatteryRc,
                        batteryStability = battStability,
                        isCharging = thermal.isCharging,
                        hwThermActive = fused.hardwareThermistorActive,
                        batteryTempC = battTempDisplay,
                        selfHeatPowerW = selfHeatDisplay,
                        carrierFreqHz = acoustic.carrierFreqHz,
                        snrDb = acoustic.snrDb,
                        imuVariance = motion.accelVarianceM2S4,
                        isCalibrating = calRunning,
                        calibrationRemainingSec = calRemainingSec,
                        calibrationProgress = calProgress,
                        referenceTempC = activeReferenceTempC,
                        calibratedPathLengthM = activeCalibratedPathM,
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
        val savedCal = readProfileCalibration(profile.id, activeChirpBand)
        applySavedProfileCalibration(savedCal)
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(fusionLock) {
            fusionFilter.reset()
            startupSettleTicks = 0
            startupSettled = !thermalRcEnabled
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            lastCalibrationElapsedMs = nowMs
            refCalRunning = false
            refCalBeats.clear()
        }
        synchronized(waveformBuffer) { waveformBuffer.clear() }
        _uiState.update { prev ->
            prev.copy(
                selectedProfile = profile,
                isCalibrating = false,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                referenceTempC = savedCal.refTempC,
                calibratedPathLengthM = savedCal.calibratedPathM,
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

    fun toggleChirpBand() {
        val next = if (activeChirpBand == ChirpBand.SILENT) ChirpBand.WIDE else ChirpBand.SILENT
        activeChirpBand = next
        val nextCalPath = readCalibratedPathForBand(selectedProfile.id, next)
        activeCalibratedPathM = nextCalPath
        acousticEngine.updateCalibratedPathLength(nextCalPath.takeIf { it.isFinite() })
        acousticEngine.setChirpBand(next)
        synchronized(fusionLock) {
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            expectedAcousticZeroGen = 0
            refCalRunning = false
            refCalBeats.clear()
        }
        _uiState.update { prev ->
            prev.copy(
                chirpBand = next,
                calibratedPathLengthM = nextCalPath,
                isCalibrating = false,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f
            )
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
        }
    }

    /**
     * 1-point reference calibration: anchors BATT steady-state bias immediately and runs a
     * 12-second stationary FMCW beat-frequency average to solve exact d_STMDD via Cramer (1993),
     * permanently unlocking instant absolute acoustic T_amb for this device.
     */
    fun applyReferenceTemperature(tempInActiveUnit: Double) {
        if (!tempInActiveUnit.isFinite()) return
        val unit = _uiState.value.unit
        val refC = if (unit == TemperatureUnit.CELSIUS) {
            tempInActiveUnit
        } else {
            (tempInActiveUnit - 32.0) * 5.0 / 9.0
        }
        if (refC !in -20.0..55.0) return

        val thermal = thermalEngine.reading.value
        val rawRcAmb = thermal.rawRcAmbientEstimateC
        val biasC = if (rawRcAmb.isFinite()) (rawRcAmb - refC).coerceIn(-8.0, 8.0) else 0.0

        val profileId = selectedProfile.id
        calibrationMutatedByUser = true
        activeReferenceTempC = refC
        thermalEngine.setAmbientBiasOffset(biasC)
        prefs.edit()
            .putFloat("ref_temp_c_$profileId", refC.toFloat())
            .putFloat("rc_bias_c_$profileId", biasC.toFloat())
            .apply()

        val acousticRunning = _uiState.value.acousticEnabled || acousticEngine.start(sweepFirst = true)
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(fusionLock) {
            fusionFilter.anchorToReference(refC)
            startupSettled = true
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            expectedAcousticZeroGen = if (acousticRunning) acousticEngine.zeroBaseline() else 0
            lastCalibrationElapsedMs = nowMs
            if (acousticRunning) {
                refCalRunning = true
                refCalTargetTempC = refC
                refCalStartMs = nowMs
                refCalBand = activeChirpBand
                refCalBeats.clear()
            } else {
                refCalRunning = false
                refCalBeats.clear()
            }
        }
        _uiState.update { prev ->
            prev.copy(
                acousticEnabled = acousticRunning || prev.acousticEnabled,
                referenceTempC = refC,
                isCalibrating = acousticRunning,
                calibrationRemainingSec = if (acousticRunning) REF_CAL_DURATION_SEC else 0,
                calibrationProgress = 0f
            )
        }
    }

    fun cancelCalibration() {
        synchronized(fusionLock) {
            refCalRunning = false
            refCalBeats.clear()
        }
        _uiState.update { prev ->
            prev.copy(
                isCalibrating = false,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f
            )
        }
    }

    fun clearCalibration() {
        val profileId = selectedProfile.id
        calibrationMutatedByUser = true
        activeReferenceTempC = Double.NaN
        activeCalibratedPathM = Double.NaN
        thermalEngine.clearAmbientBiasOffset()
        acousticEngine.updateCalibratedPathLength(null)
        prefs.edit()
            .remove("ref_temp_c_$profileId")
            .remove("rc_bias_c_$profileId")
            .remove("cal_path_m_$profileId")
            .remove(calPathPrefKey(profileId, ChirpBand.SILENT))
            .remove(calPathPrefKey(profileId, ChirpBand.WIDE))
            .apply()
        synchronized(fusionLock) {
            refCalRunning = false
            refCalBeats.clear()
        }
        _uiState.update { prev ->
            prev.copy(
                isCalibrating = false,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                referenceTempC = Double.NaN,
                calibratedPathLengthM = Double.NaN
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
        }
        synchronized(waveformBuffer) { waveformBuffer.clear() }
        _uiState.update { prev ->
            prev.copy(
                thermalRcEnabled = enabled,
                thermalRcActive = false,
                batteryStability = if (enabled) BatteryStability.SETTLING else BatteryStability.OFF,
                batteryTempC = if (enabled) prev.batteryTempC else Double.NaN,
                selfHeatPowerW = if (enabled) prev.selfHeatPowerW else Double.NaN,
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
            synchronized(fusionLock) {
                lastAcousticDeltaC = Double.NaN
                lastAcousticLocked = false
                refCalRunning = false
                refCalBeats.clear()
            }
            _uiState.update { prev ->
                prev.copy(
                    isCalibrating = false,
                    calibrationRemainingSec = 0,
                    calibrationProgress = 0f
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
            w.appendLine("timestamp_iso,elapsed_s,delta_t_c,t_amb_c,u95_c,t_batt_c,p_self_w,batt_stability,carrier_hz,beat_hz,fmcw_abs_t_c,snr_db,imu_var,confidence,motion_regime,acoustic_status,mic_mode,chirp_band,wind_detected,acoustic_active,hw_therm_active")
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
                        r.battStability,
                        fmt(r.carrierHz, 1),
                        fmt(r.beatHz, 2),
                        fmt(r.fmcwAbsTC, 2),
                        fmt(r.snrDb, 1),
                        fmt(r.imuVar, 5),
                        r.confidence.toString(),
                        r.motionRegime,
                        r.acousticStatus,
                        r.micMode,
                        r.chirpBand,
                        r.windDetected.toString(),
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
