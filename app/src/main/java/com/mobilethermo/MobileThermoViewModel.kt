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
import com.mobilethermo.physics.FmcwChirpProcessor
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
import java.io.StringWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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
        val hwThermActive: Boolean,
        val multipathDetected: Boolean,
        val sensorConflict: Boolean,
        /** Acoustic channel on its own, before fusion with the battery model. */
        val acousticDeltaC: Double,
        val acousticSigmaC: Double,
        val pathLengthM: Double,
        val absEchoBlocked: Boolean
    )

    companion object {
        private const val REF_CAL_DURATION_SEC = 12
        private const val REF_CAL_MIN_SAMPLES = 8
        private const val REF_CAL_MAX_REL_IQR = 0.03
        internal const val RC_BIAS_TTL_MS = 24L * 60L * 60L * 1000L

        internal fun isRcBiasFresh(savedTsMs: Long, nowWallMs: Long): Boolean =
            savedTsMs > 0L && nowWallMs >= savedTsMs && (nowWallMs - savedTsMs) <= RC_BIAS_TTL_MS

        internal fun sanitizeCsvMeta(raw: String): String =
            raw.replace(Regex("[,\\r\\n\"=+@\\t]"), " ")
                .trim()
                .trimStart('-', '=', '+', '@', '\t', '\r', '\n')
                .trim()
    }

    private data class SavedProfileCalibration(
        val refTempC: Double,
        val rcBiasC: Double,
        val calibratedPathM: Double
    )

    private data class CalibrationSnapshot(
        val refTempC: Double,
        val rcBiasC: Double,
        val calibratedPathM: Double,
        val thermalRcEnabled: Boolean,
        val chirpBand: ChirpBand,
        val acousticWasEnabled: Boolean,
        val sessionReferenceAnchored: Boolean
    )

    private val acousticEngine = AcousticInterferometerEngine(application)
    private val thermalEngine = ThermalRcEngine(application)
    private val motionEngine = MotionGateEngine(application)
    private val catalogRepo = PhoneCatalogRepository(application)
    private val fusionFilter = SensorFusionFilter()
    private val fusionLock = Any()
    private val exportLock = Any()

    private val prefs by lazy {
        getApplication<Application>().getSharedPreferences("mobilethermo_prefs", Context.MODE_PRIVATE)
    }

    private val initialAutoMatch: DeviceHardwareProfile? =
        DeviceHardwareCatalog.matchDevice(Build.MANUFACTURER, Build.MODEL, device = Build.DEVICE)
    @Volatile private var selectedProfile: DeviceHardwareProfile =
        initialAutoMatch ?: DeviceHardwareCatalog.defaultProfile
    @Volatile private var profileMatchedOrSelected: Boolean = initialAutoMatch != null

    private val _uiState = MutableStateFlow(
        ThermoUiState(
            selectedProfile = selectedProfile,
            profileAutoMatched = profileMatchedOrSelected,
            availableProfiles = DeviceHardwareCatalog.builtInProfiles,
            catalogSyncStatus = CatalogSyncStatus.LOCAL
        )
    )
    val uiState: StateFlow<ThermoUiState> = _uiState.asStateFlow()

    private var catalogSyncJob: Job? = null
    private var autoSyncAttempted = false
    @Volatile private var activeReferenceTempC: Double = Double.NaN
    @Volatile private var activeRcBiasC: Double = 0.0
    @Volatile private var activeCalibratedPathM: Double = Double.NaN
    @Volatile private var activeChirpBand: ChirpBand = ChirpBand.HIGH
    @Volatile private var sessionReferenceAnchored: Boolean = false
    @Volatile private var profileSelectedByUserInSession: Boolean = false
    @Volatile private var calibrationMutatedByUser: Boolean = false
    @Volatile private var lastHasHwHumidity: Boolean = false
    @Volatile private var lastHasHwPressure: Boolean = false
    @Volatile private var calibrationFailed: Boolean = false
    @Volatile private var calibrationMessage: String? = null
    @Volatile private var acousticDesiredOn: Boolean = false

    // Active 12-second atomic 1-point d_STMDD WIDE beat-frequency calibration state
    private var refCalRunning = false
    private var calAttemptSeq = 0L
    private var activeCalAttemptId = 0L
    private var refCalTargetTempC = Double.NaN
    private var refCalTargetBiasC = 0.0
    private var refCalStartMs = 0L
    private var refCalTapMs = 0L
    private var refCalClockStarted = false
    private var refCalBand: ChirpBand = ChirpBand.WIDE
    private var refCalSawActive = false
    private var refCalSnapshot: CalibrationSnapshot? = null
    private var refCalLastFingerprint: FmcwChirpProcessor.EchoFingerprint? = null
    private val refCalBeats = ArrayList<Double>(32)

    private fun calPathPrefKey(profileId: String, band: ChirpBand): String =
        "cal_path_v2_m_${profileId}_${band.name}"

    private fun echoSplitPrefKey(profileId: String): String = "cal_echo_split_hz_$profileId"
    private fun echoResidualPrefKey(profileId: String): String = "cal_echo_residual_$profileId"

    private fun readEchoFingerprint(profileId: String): FmcwChirpProcessor.EchoFingerprint? {
        val split = prefs.getFloat(echoSplitPrefKey(profileId), Float.NaN).toDouble()
        val residual = prefs.getFloat(echoResidualPrefKey(profileId), Float.NaN).toDouble()
        return if (split.isFinite() && residual.isFinite()) {
            FmcwChirpProcessor.EchoFingerprint(split, residual)
        } else {
            null
        }
    }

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
        val biasTsMs = prefs.getLong("rc_bias_ts_ms_$profileId", 0L)
        val biasFresh = isRcBiasFresh(biasTsMs, System.currentTimeMillis())
        val pathM = readCalibratedPathForBand(profileId, band)
        return SavedProfileCalibration(
            refTempC = if (ref.isFinite() && ref in -20.0..55.0) ref else Double.NaN,
            rcBiasC = if (biasFresh && bias.isFinite()) bias.coerceIn(-8.0, 8.0) else 0.0,
            calibratedPathM = pathM
        )
    }

    private fun applySavedProfileCalibration(cal: SavedProfileCalibration) {
        activeReferenceTempC = cal.refTempC
        activeRcBiasC = cal.rcBiasC
        activeCalibratedPathM = cal.calibratedPathM
        if (cal.refTempC.isFinite() && cal.rcBiasC != 0.0) {
            thermalEngine.setAmbientBiasOffset(cal.rcBiasC)
        } else {
            thermalEngine.clearAmbientBiasOffset()
        }
        acousticEngine.updateCalibratedPathLength(
            cal.calibratedPathM.takeIf { it.isFinite() },
            readEchoFingerprint(selectedProfile.id)
        )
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

    private fun acousticStatusFailureMessage(status: AcousticInterferometerEngine.Status): String =
        when (status) {
            AcousticInterferometerEngine.Status.PERMISSION_DENIED -> "NO MIC PERMISSION"
            AcousticInterferometerEngine.Status.HEADPHONES_BLOCKED -> "UNPLUG HEADPHONES"
            AcousticInterferometerEngine.Status.MUTED -> "UNMUTE MEDIA VOL"
            AcousticInterferometerEngine.Status.AUDIO_FOCUS_DENIED -> "AUDIO BUSY · PAUSE MEDIA"
            AcousticInterferometerEngine.Status.ERROR -> "AUDIO START ERR"
            else -> "AUDIO STOPPED · RETRY"
        }

    /**
     * Restore pre-calibration state without writing anything to SharedPreferences.
     * Caller must hold [fusionLock]; returns true if the caller should stop [acousticEngine]
     * after releasing [fusionLock].
     */
    private fun rollbackCalibrationLocked(errorMsg: String?): Boolean {
        val snap = refCalSnapshot
        refCalRunning = false
        activeCalAttemptId = 0L
        refCalTargetTempC = Double.NaN
        refCalTargetBiasC = 0.0
        refCalSawActive = false
        refCalLastFingerprint = null
        refCalBeats.clear()
        refCalSnapshot = null

        calibrationFailed = errorMsg != null
        calibrationMessage = errorMsg

        if (snap == null) return false

        activeReferenceTempC = snap.refTempC
        activeRcBiasC = snap.rcBiasC
        activeCalibratedPathM = snap.calibratedPathM
        thermalRcEnabled = snap.thermalRcEnabled
        activeChirpBand = snap.chirpBand
        sessionReferenceAnchored = snap.sessionReferenceAnchored

        if (snap.refTempC.isFinite() && snap.rcBiasC != 0.0) {
            thermalEngine.setAmbientBiasOffset(snap.rcBiasC)
        } else {
            thermalEngine.clearAmbientBiasOffset()
        }
        if (snap.sessionReferenceAnchored && snap.refTempC.isFinite()) {
            fusionFilter.anchorToReference(snap.refTempC)
            startupSettled = true
        } else {
            fusionFilter.reset()
            startupSettleTicks = 0
            startupSettled = !snap.thermalRcEnabled
        }
        acousticEngine.updateCalibratedPathLength(
            snap.calibratedPathM.takeIf { it.isFinite() },
            readEchoFingerprint(selectedProfile.id)
        )
        acousticEngine.setChirpBand(snap.chirpBand)
        lastAcousticDeltaC = Double.NaN
        lastAcousticLocked = false
        expectedAcousticZeroGen = 0
        lastCalibrationElapsedMs = SystemClock.elapsedRealtime()
        if (!snap.acousticWasEnabled) {
            acousticDesiredOn = false
        }
        return !snap.acousticWasEnabled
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
    ): Pair<DeviceHardwareProfile, Boolean> {
        if (userSelected && !savedId.isNullOrBlank()) {
            return DeviceHardwareCatalog.findById(savedId, catalog) to true
        }
        val matched = DeviceHardwareCatalog.matchDevice(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            catalog = catalog,
            device = Build.DEVICE
        )
        return if (matched != null) {
            matched to true
        } else {
            DeviceHardwareCatalog.defaultProfile to false
        }
    }

    private fun loadCachedCatalogAsync() {
        viewModelScope.launch {
            val (cached, savedId, userSelected) = withContext(Dispatchers.IO) {
                val list = catalogRepo.loadCachedCatalog()
                val id = prefs.getString("device_profile_id", null)
                val manual = prefs.getBoolean("device_profile_user_selected", false)
                Triple(list, id, manual)
            }
            val hasRemote = cached.size > DeviceHardwareCatalog.builtInProfiles.size
            if (profileSelectedByUserInSession) {
                _uiState.update { prev ->
                    prev.copy(
                        availableProfiles = cached,
                        catalogSyncStatus = if (hasRemote) CatalogSyncStatus.SYNCED else prev.catalogSyncStatus
                    )
                }
                return@launch
            }
            val (resolved, matched) = resolveProfileForCatalog(cached, savedId, userSelected)
            val savedCal = withContext(Dispatchers.IO) { readProfileCalibration(resolved.id, activeChirpBand) }
            val profileChanged = resolved.id != selectedProfile.id
            profileMatchedOrSelected = matched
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
                    profileAutoMatched = matched,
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
                val isCalActive = synchronized(fusionLock) { refCalRunning }
                if (profileSelectedByUserInSession || isCalActive) {
                    _uiState.update { prev ->
                        prev.copy(
                            availableProfiles = merged,
                            catalogSyncStatus = CatalogSyncStatus.SYNCED
                        )
                    }
                    return@onSuccess
                }
                val (resolved, matched) = resolveProfileForCatalog(merged, savedId, userSelected)
                profileMatchedOrSelected = matched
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
                        profileAutoMatched = matched,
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
    private var lastAcousticZeroGen = -1
    private var expectedAcousticZeroGen = 0
    private var lastCalibrationElapsedMs = SystemClock.elapsedRealtime()
    private var backgroundedElapsedMs = 0L
    private var startupSettleTicks = 0
    private var startupSettled = false
    private var lastThermalRestartCount = 0
    private var loopJob: Job? = null
    @Volatile private var isForeground = false
    // BATT ON by default for immediate zero-setup T_amb on app open
    @Volatile private var thermalRcEnabled = true

    fun onForeground() {
        if (isForeground) return
        isForeground = true
        val nowMs = SystemClock.elapsedRealtime()
        if (backgroundedElapsedMs > 0L && (nowMs - backgroundedElapsedMs) > 10_000L) {
            thermalEngine.resetEstimator()
            synchronized(fusionLock) {
                sessionReferenceAnchored = false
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
        synchronized(fusionLock) {
            if (refCalRunning) {
                rollbackCalibrationLocked(errorMsg = null)
            }
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
        }
        acousticDesiredOn = false
        acousticEngine.stopAsync()
        motionEngine.stop()
        thermalEngine.stop()
        _uiState.update {
            it.copy(
                acousticEnabled = false,
                acousticActive = false,
                acousticStatus = AcousticInterferometerEngine.Status.IDLE,
                thermalRcEnabled = thermalRcEnabled,
                chirpBand = activeChirpBand,
                referenceTempC = activeReferenceTempC,
                calibratedPathLengthM = activeCalibratedPathM,
                isCalibrating = false,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                calibrationFailed = calibrationFailed,
                calibrationMessage = calibrationMessage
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

                val hasHwHumidity = thermal.hwHumidityPercent != null
                val hasHwPressure = thermal.hwPressureHpa != null
                lastHasHwHumidity = hasHwHumidity
                lastHasHwPressure = hasHwPressure

                // Never feed acoustic.absoluteTempC or stale cross-session reference back into environmental context
                val hasSessionRef = sessionReferenceAnchored && activeReferenceTempC.isFinite()
                val refTemp = when {
                    thermal.hwAmbientTempC != null -> thermal.hwAmbientTempC
                    hasSessionRef -> activeReferenceTempC
                    rcAmbForFusion.isFinite() -> rcAmbForFusion
                    else -> CramerAcoustics.DEFAULT_REF_TEMP_C
                }
                val rhFrac = (thermal.hwHumidityPercent ?: 50.0) / 100.0
                val pressPa = (thermal.hwPressureHpa ?: 1013.25) * 100.0
                acousticEngine.updateEnvironmentalContext(refTemp, rhFrac, pressPa)

                // Only use Thermal-RC as a passive cross-check when BATT is ON or genuinely equilibrated/unplugged
                val battCrossCheckAmbC = if (useBatteryRc ||
                    (!thermal.isCharging && !thermal.isAdpfThrottled && thermal.batteryStability == BatteryStability.LOCKED)
                ) {
                    thermal.rcAmbientEstimateC
                } else {
                    Double.NaN
                }

                var calRunning = false
                var calRemainingSec = 0
                var calProgress = 0f
                var shouldZeroAcousticBaseline = false
                var shouldStopAcousticAfterRollback = false

                val fused = synchronized(fusionLock) {
                    // The first battery reading after launch can be an old stored one. Once it is disproved, nothing
                    // built on it may survive in the fused estimate. A temperature typed in by the user stays.
                    if (thermal.restartCount != lastThermalRestartCount) {
                        lastThermalRestartCount = thermal.restartCount
                        if (useBatteryRc && !hasSessionRef) {
                            fusionFilter.reset()
                            startupSettleTicks = 0
                            startupSettled = false
                        }
                    }
                    val zeroReady = acoustic.zeroGen >= expectedAcousticZeroGen
                    // The dual-mic tracker measures deltaT from a fixed reference, so a change that happened while
                    // the gate was closed is recovered from the last good value. Mono CW phase has to re-anchor.
                    val driftFreeAcoustic = acoustic.deltaTSigmaC.isFinite()
                    var acousticStepSpansGap = false
                    val rawAcousticStepC = if (acoustic.isLocked && motion.isAcousticGateOpen && zeroReady) {
                        val sameBaseline = lastAcousticDeltaC.isFinite() && acoustic.zeroGen == lastAcousticZeroGen
                        val step = if (sameBaseline && (lastAcousticLocked || driftFreeAcoustic)) {
                            acousticStepSpansGap = !lastAcousticLocked
                            acoustic.deltaTC - lastAcousticDeltaC
                        } else {
                            0.0
                        }
                        lastAcousticDeltaC = acoustic.deltaTC
                        lastAcousticLocked = true
                        lastAcousticZeroGen = acoustic.zeroGen
                        step
                    } else {
                        lastAcousticLocked = false
                        Double.NaN
                    }
                    thermalEngine.reportAcousticAmbientStep(
                        stepC = if (driftFreeAcoustic) rawAcousticStepC else Double.NaN,
                        tracking = driftFreeAcoustic && rawAcousticStepC.isFinite() && !acoustic.sceneDisturbed
                    )

                    val minutesSinceCal = (nowMs - lastCalibrationElapsedMs) / 60_000.0
                    val isDualMic = acoustic.captureMode == AcousticInterferometerEngine.CaptureMode.DUAL_MIC
                    val acAbsCandidate = if (!refCalRunning && acoustic.chirpBand == ChirpBand.WIDE) {
                        acoustic.absoluteTempC
                    } else {
                        Double.NaN
                    }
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
                        referenceAnchored = hasSessionRef,
                        acousticAbsoluteC = acAbsCandidate,
                        // The WIDE beat frequency resolves ~1 Hz of 80 Hz, i.e. a few kelvin; it is a coarse anchor
                        acousticAbsVarianceC2 = 4.0,
                        // A constant echo is part of the reference and does not disturb deltaT. While something close
                        // to the phone changes it, the tracker holds deltaT. The WIDE beat-frequency echo gate still blocks absolute readings and calibration.
                        multipathDetected = acoustic.sceneDisturbed && acoustic.isLocked,
                        hasHwHumidity = hasHwHumidity,
                        batteryCrossCheckAmbC = battCrossCheckAmbC,
                        acousticSigmaC = acoustic.deltaTSigmaC,
                        acousticStepSpansGap = acousticStepSpansGap
                    )

                    // Advance active 12-second atomic WIDE d_STMDD beat-frequency calibration
                    if (refCalRunning) {
                        val acStatus = acoustic.status
                        if (acStatus == AcousticInterferometerEngine.Status.LOCKED ||
                            acStatus == AcousticInterferometerEngine.Status.SETTLING ||
                            acStatus == AcousticInterferometerEngine.Status.SWEEPING
                        ) {
                            refCalSawActive = true
                        }
                        // Start the 12-second collection clock once fresh WIDE audio locks (or fail within 10 s)
                        if (!refCalClockStarted &&
                            zeroReady &&
                            acoustic.chirpBand == ChirpBand.WIDE &&
                            acoustic.isLocked &&
                            acStatus == AcousticInterferometerEngine.Status.LOCKED
                        ) {
                            refCalClockStarted = true
                            refCalStartMs = nowMs
                        }
                        val waitSec = ((nowMs - refCalTapMs) / 1000.0).coerceAtLeast(0.0)
                        val elapsedSec = if (refCalClockStarted) {
                            ((nowMs - refCalStartMs) / 1000.0).coerceAtLeast(0.0)
                        } else {
                            0.0
                        }
                        val fatalStatus = acStatus == AcousticInterferometerEngine.Status.PERMISSION_DENIED ||
                            acStatus == AcousticInterferometerEngine.Status.HEADPHONES_BLOCKED ||
                            acStatus == AcousticInterferometerEngine.Status.MUTED ||
                            acStatus == AcousticInterferometerEngine.Status.AUDIO_FOCUS_DENIED ||
                            acStatus == AcousticInterferometerEngine.Status.ERROR ||
                            (refCalSawActive && acStatus == AcousticInterferometerEngine.Status.IDLE)

                        when {
                            fatalStatus -> {
                                shouldStopAcousticAfterRollback =
                                    rollbackCalibrationLocked(acousticStatusFailureMessage(acStatus))
                            }
                            !refCalClockStarted && waitSec >= 10.0 -> {
                                shouldStopAcousticAfterRollback =
                                    rollbackCalibrationLocked("AUDIO LOCK TIMEOUT · RETRY")
                            }
                            acoustic.captureMode == AcousticInterferometerEngine.CaptureMode.MONO -> {
                                shouldStopAcousticAfterRollback =
                                    rollbackCalibrationLocked("MONO MIC · USE SET REF")
                            }
                            else -> {
                                val isStillFlat = motion.regime == DeviceMotionRegime.STATIONARY_FLAT
                                if (isStillFlat &&
                                    zeroReady &&
                                    acoustic.captureMode == AcousticInterferometerEngine.CaptureMode.DUAL_MIC &&
                                    acoustic.chirpBand == ChirpBand.WIDE &&
                                    acoustic.isLocked &&
                                    !acoustic.windDetected &&
                                    !acoustic.multipathDetected &&
                                    acoustic.beatFreqHz.isFinite() &&
                                    acoustic.beatFreqHz > 1.0
                                ) {
                                    refCalBeats.add(acoustic.beatFreqHz)
                                    acousticEngine.currentEchoFingerprint()?.let { refCalLastFingerprint = it }
                                }
                                if (elapsedSec >= REF_CAL_DURATION_SEC.toDouble()) {
                                    val targetRefC = refCalTargetTempC
                                    val targetBiasC = refCalTargetBiasC
                                    val calBand = refCalBand
                                    val samples = refCalBeats.toList()
                                    if (samples.size < REF_CAL_MIN_SAMPLES || !targetRefC.isFinite() || calBand != ChirpBand.WIDE) {
                                        shouldStopAcousticAfterRollback =
                                            rollbackCalibrationLocked("INSUFFICIENT LOCK · KEEP FLAT")
                                    } else {
                                        val sorted = samples.sorted()
                                        val q25 = sorted[sorted.size / 4]
                                        val q75 = sorted[(sorted.size * 3) / 4]
                                        val robustBeatHz = trimmedMean(samples)
                                        val relIqr = if (robustBeatHz.isFinite() && robustBeatHz > 1.0) {
                                            (q75 - q25) / robustBeatHz
                                        } else {
                                            Double.POSITIVE_INFINITY
                                        }
                                        val dCal = if (relIqr <= REF_CAL_MAX_REL_IQR) {
                                            acousticEngine.calibratePathLengthFromBeat(robustBeatHz, targetRefC)
                                        } else {
                                            Double.NaN
                                        }
                                        if (relIqr > REF_CAL_MAX_REL_IQR) {
                                            shouldStopAcousticAfterRollback =
                                                rollbackCalibrationLocked("MULTIPATH / JITTER · RETRY")
                                        } else if (!dCal.isFinite()) {
                                            shouldStopAcousticAfterRollback =
                                                rollbackCalibrationLocked("INVALID DISTANCE · RETRY")
                                        } else {
                                            // Atomic commit to prefs and active state only after full success
                                            val fingerprint = acousticEngine.currentEchoFingerprint() ?: refCalLastFingerprint
                                            refCalRunning = false
                                            activeCalAttemptId = 0L
                                            refCalSawActive = false
                                            refCalSnapshot = null
                                            refCalLastFingerprint = null
                                            refCalBeats.clear()
                                            calibrationMutatedByUser = true
                                            calibrationFailed = false
                                            calibrationMessage = null

                                            activeReferenceTempC = targetRefC
                                            activeRcBiasC = targetBiasC
                                            activeCalibratedPathM = dCal
                                            sessionReferenceAnchored = true
                                            thermalRcEnabled = false
                                            if (targetBiasC != 0.0) {
                                                thermalEngine.setAmbientBiasOffset(targetBiasC)
                                            } else {
                                                thermalEngine.clearAmbientBiasOffset()
                                            }
                                            acousticEngine.updateCalibratedPathLength(dCal, fingerprint)
                                            val profileId = selectedProfile.id
                                            prefs.edit()
                                                .putFloat("ref_temp_c_$profileId", targetRefC.toFloat())
                                                .putFloat("rc_bias_c_$profileId", targetBiasC.toFloat())
                                                .putLong("rc_bias_ts_ms_$profileId", System.currentTimeMillis())
                                                .putFloat(calPathPrefKey(profileId, ChirpBand.WIDE), dCal.toFloat())
                                                .putFloat(echoSplitPrefKey(profileId), fingerprint?.splitHz?.toFloat() ?: Float.NaN)
                                                .putFloat(echoResidualPrefKey(profileId), fingerprint?.residual?.toFloat() ?: Float.NaN)
                                                .apply()

                                            fusionFilter.anchorToReference(targetRefC)
                                            startupSettled = true
                                            lastAcousticDeltaC = Double.NaN
                                            lastAcousticLocked = false
                                            expectedAcousticZeroGen = acousticEngine.zeroBaseline()
                                            lastCalibrationElapsedMs = nowMs
                                            shouldZeroAcousticBaseline = true
                                        }
                                    }
                                } else {
                                    calRunning = true
                                    calRemainingSec = (REF_CAL_DURATION_SEC - elapsedSec).toInt().coerceAtLeast(0)
                                    calProgress = (elapsedSec / REF_CAL_DURATION_SEC.toDouble()).toFloat().coerceIn(0f, 1f)
                                }
                            }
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

                if (shouldStopAcousticAfterRollback) {
                    acousticEngine.stopAsync()
                }

                val nowWall = System.currentTimeMillis()
                val wavePoint = WaveformPoint(
                    timestampMs = nowMs,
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
                    hwThermActive = fused.hardwareThermistorActive,
                    multipathDetected = fused.multipathDetected,
                    sensorConflict = fused.sensorConflict,
                    acousticDeltaC = if (acoustic.isLocked) acoustic.deltaTC else Double.NaN,
                    acousticSigmaC = acoustic.deltaTSigmaC,
                    pathLengthM = acoustic.pathLengthM,
                    absEchoBlocked = acoustic.multipathDetected
                )
                synchronized(csvBuffer) {
                    csvBuffer.addLast(csvRow)
                    while (csvBuffer.size > 7_500) csvBuffer.removeFirst()
                }

                val rawDisplayAcoustic = if (shouldStopAcousticAfterRollback) {
                    AcousticInterferometerEngine.AcousticReading(
                        status = AcousticInterferometerEngine.Status.IDLE,
                        chirpBand = activeChirpBand
                    )
                } else {
                    acoustic
                }
                if (rawDisplayAcoustic.status == AcousticInterferometerEngine.Status.PERMISSION_DENIED ||
                    rawDisplayAcoustic.status == AcousticInterferometerEngine.Status.HEADPHONES_BLOCKED ||
                    rawDisplayAcoustic.status == AcousticInterferometerEngine.Status.MUTED ||
                    rawDisplayAcoustic.status == AcousticInterferometerEngine.Status.AUDIO_FOCUS_DENIED ||
                    rawDisplayAcoustic.status == AcousticInterferometerEngine.Status.ERROR
                ) {
                    acousticDesiredOn = false
                }
                val isStopInProgress = !acousticDesiredOn && (
                    rawDisplayAcoustic.status == AcousticInterferometerEngine.Status.LOCKED ||
                        rawDisplayAcoustic.status == AcousticInterferometerEngine.Status.SETTLING ||
                        rawDisplayAcoustic.status == AcousticInterferometerEngine.Status.SWEEPING
                    )
                val effectiveAcoustic = if (isStopInProgress) {
                    AcousticInterferometerEngine.AcousticReading(
                        status = AcousticInterferometerEngine.Status.IDLE,
                        chirpBand = activeChirpBand
                    )
                } else {
                    rawDisplayAcoustic
                }
                val isAcousticRunning = effectiveAcoustic.status == AcousticInterferometerEngine.Status.LOCKED ||
                    effectiveAcoustic.status == AcousticInterferometerEngine.Status.SETTLING ||
                    effectiveAcoustic.status == AcousticInterferometerEngine.Status.SWEEPING
                val currentBattOn = thermalRcEnabled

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
                        acousticStatus = effectiveAcoustic.status,
                        acousticCaptureMode = effectiveAcoustic.captureMode,
                        chirpBand = activeChirpBand,
                        beatFreqHz = effectiveAcoustic.beatFreqHz,
                        windDetected = effectiveAcoustic.windDetected && effectiveAcoustic.isLocked,
                        multipathDetected = fused.multipathDetected,
                        sensorConflict = fused.sensorConflict,
                        thermalRcActive = fused.thermalRcActive,
                        thermalRcEnabled = currentBattOn,
                        batteryStability = if (currentBattOn) battStability else BatteryStability.OFF,
                        isCharging = thermal.isCharging,
                        hwThermActive = fused.hardwareThermistorActive,
                        batteryTempC = if (currentBattOn) battTempDisplay else Double.NaN,
                        selfHeatPowerW = if (currentBattOn) selfHeatDisplay else Double.NaN,
                        carrierFreqHz = effectiveAcoustic.carrierFreqHz,
                        snrDb = effectiveAcoustic.snrDb,
                        imuVariance = motion.accelVarianceM2S4,
                        isCalibrating = calRunning,
                        calibrationRemainingSec = calRemainingSec,
                        calibrationProgress = calProgress,
                        calibrationFailed = calibrationFailed,
                        calibrationMessage = calibrationMessage,
                        referenceTempC = activeReferenceTempC,
                        calibratedPathLengthM = activeCalibratedPathM,
                        isRecording = acousticEngine.isRecording(),
                        recordingSec = acousticEngine.currentRecording()?.seconds?.toInt() ?: 0,
                        recordingReady = hasFinishedRecording(),
                        samples = waveSnapshot
                    )
                }

                delay(500L)
            }
        }
    }

    fun selectDeviceProfile(profile: DeviceHardwareProfile) {
        if (selectedProfile.id == profile.id && profileMatchedOrSelected) return
        val shouldStopAcoustic = synchronized(fusionLock) {
            if (refCalRunning) rollbackCalibrationLocked(errorMsg = null) else false
        }
        if (shouldStopAcoustic) acousticEngine.stopAsync()

        val prevProfile = selectedProfile
        selectedProfile = profile
        profileMatchedOrSelected = true
        profileSelectedByUserInSession = true
        sessionReferenceAnchored = false
        prefs.edit()
            .putString("device_profile_id", profile.id)
            .putBoolean("device_profile_user_selected", true)
            .apply()
        acousticEngine.updateSpeakerGeometry(profile.acousticPathLengthM, profile.hasDualSpeakers)
        if (profile.hasDualSpeakers != prevProfile.hasDualSpeakers ||
            kotlin.math.abs(profile.acousticPathLengthM - prevProfile.acousticPathLengthM) > 0.015
        ) {
            acousticEngine.requestFmcwReset()
        }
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
            calibrationFailed = false
            calibrationMessage = null
        }
        synchronized(waveformBuffer) { waveformBuffer.clear() }
        _uiState.update { prev ->
            prev.copy(
                selectedProfile = profile,
                profileAutoMatched = true,
                isCalibrating = false,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                calibrationFailed = false,
                calibrationMessage = null,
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
        val shouldStopAcoustic = synchronized(fusionLock) {
            if (refCalRunning) rollbackCalibrationLocked(errorMsg = null) else false
        }
        if (shouldStopAcoustic) acousticEngine.stopAsync()

        val next = activeChirpBand.next()
        activeChirpBand = next
        val nextCalPath = readCalibratedPathForBand(selectedProfile.id, next)
        activeCalibratedPathM = nextCalPath
        acousticEngine.updateCalibratedPathLength(
            nextCalPath.takeIf { it.isFinite() },
            readEchoFingerprint(selectedProfile.id)
        )
        acousticEngine.setChirpBand(next)
        synchronized(fusionLock) {
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            expectedAcousticZeroGen = 0
        }
        _uiState.update { prev ->
            prev.copy(
                chirpBand = next,
                calibratedPathLengthM = nextCalPath,
                isCalibrating = false,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                calibrationFailed = calibrationFailed,
                calibrationMessage = calibrationMessage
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

    private fun parseRefTempC(tempInActiveUnit: Double): Double? {
        if (!tempInActiveUnit.isFinite()) return null
        val unit = _uiState.value.unit
        val refC = if (unit == TemperatureUnit.CELSIUS) {
            tempInActiveUnit
        } else {
            (tempInActiveUnit - 32.0) * 5.0 / 9.0
        }
        return if (refC in -20.0..55.0) refC else null
    }

    /**
     * Reference-only anchor (works on all devices including mono mics): turns T_batt OFF,
     * saves reference temperature and RC bias offset, and anchors T_amb cleanly without
     * running distance d_STMDD calibration.
     */
    fun applyReferenceAnchorOnly(tempInActiveUnit: Double) {
        val refC = parseRefTempC(tempInActiveUnit) ?: return
        val shouldStopAcoustic = synchronized(fusionLock) {
            if (refCalRunning) rollbackCalibrationLocked(errorMsg = null) else false
        }
        if (shouldStopAcoustic) acousticEngine.stopAsync()

        val thermal = thermalEngine.reading.value
        val rawRcAmb = thermal.rawRcAmbientEstimateC
        val battEquilibrated = thermal.batteryStability == BatteryStability.LOCKED &&
            !thermal.isCharging && !thermal.isAdpfThrottled
        val biasC = if (battEquilibrated && rawRcAmb.isFinite()) (rawRcAmb - refC).coerceIn(-8.0, 8.0) else 0.0

        val profileId = selectedProfile.id
        calibrationMutatedByUser = true
        activeReferenceTempC = refC
        activeRcBiasC = biasC
        sessionReferenceAnchored = true
        thermalRcEnabled = false
        if (biasC != 0.0) {
            thermalEngine.setAmbientBiasOffset(biasC)
        } else {
            thermalEngine.clearAmbientBiasOffset()
        }
        prefs.edit()
            .putFloat("ref_temp_c_$profileId", refC.toFloat())
            .putFloat("rc_bias_c_$profileId", biasC.toFloat())
            .putLong("rc_bias_ts_ms_$profileId", System.currentTimeMillis())
            .apply()

        val nowMs = SystemClock.elapsedRealtime()
        val acousticEnabledNow = _uiState.value.acousticEnabled
        val fused = synchronized(fusionLock) {
            calibrationFailed = false
            calibrationMessage = null
            fusionFilter.anchorToReference(refC)
            startupSettled = true
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            expectedAcousticZeroGen = if (acousticEnabledNow) acousticEngine.zeroBaseline() else 0
            lastCalibrationElapsedMs = nowMs
            fusionFilter.update(
                dtSec = 0.5,
                rcAmbientC = Double.NaN,
                rcVarianceC2 = Double.NaN,
                acousticDeltaStepC = Double.NaN,
                acousticSnrDb = Double.NaN,
                acousticGateOpen = false,
                hwAmbientC = thermal.hwAmbientTempC,
                isCharging = thermal.isCharging || thermal.isAdpfThrottled,
                motionRegime = motionEngine.reading.value.regime,
                minutesSinceCal = 0.0,
                referenceAnchored = true,
                hasHwHumidity = thermal.hwHumidityPercent != null
            )
        }
        _uiState.update { prev ->
            prev.copy(
                ambientTempC = fused.ambientEstimateC,
                deltaTC = fused.deltaTC,
                uncertainty95C = fused.uncertainty95C,
                confidence = fused.confidence0to100,
                thermalRcEnabled = false,
                thermalRcActive = false,
                batteryStability = BatteryStability.OFF,
                batteryTempC = Double.NaN,
                selfHeatPowerW = Double.NaN,
                referenceTempC = refC,
                isCalibrating = false,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                calibrationFailed = false,
                calibrationMessage = null
            )
        }
    }

    /**
     * Atomic 12-second WIDE dual-mic 1-point reference + d_STMDD calibration.
     * Turns T_batt OFF while calibrating, snapshots prior state, and does NOT persist
     * anything to SharedPreferences until 12 seconds complete with >= 8 clean low-jitter
     * WIDE dual-mic beats and a valid calibrated distance.
     */
    fun applyReferenceTemperature(tempInActiveUnit: Double) {
        val refC = parseRefTempC(tempInActiveUnit) ?: return

        val thermal = thermalEngine.reading.value
        val rawRcAmb = thermal.rawRcAmbientEstimateC
        val battEquilibrated = thermal.batteryStability == BatteryStability.LOCKED &&
            !thermal.isCharging && !thermal.isAdpfThrottled
        val biasC = if (battEquilibrated && rawRcAmb.isFinite()) (rawRcAmb - refC).coerceIn(-8.0, 8.0) else 0.0

        val wasAcousticEnabled = _uiState.value.acousticEnabled
        val engineAlreadyRunning = acousticEngine.isRunning()
        synchronized(fusionLock) {
            if (refCalRunning) return
            refCalSnapshot = CalibrationSnapshot(
                refTempC = activeReferenceTempC,
                rcBiasC = activeRcBiasC,
                calibratedPathM = activeCalibratedPathM,
                thermalRcEnabled = thermalRcEnabled,
                chirpBand = activeChirpBand,
                acousticWasEnabled = wasAcousticEnabled,
                sessionReferenceAnchored = sessionReferenceAnchored
            )
            calibrationFailed = false
            calibrationMessage = null
            thermalRcEnabled = false
        }

        // Fast non-blocking preflight when acoustic engine must start (keeps UI responsive & rollback atomic)
        if (!wasAcousticEnabled) {
            val preflightFailure = acousticEngine.preflightStatus()
            if (preflightFailure != null) {
                acousticEngine.notifyStatus(preflightFailure)
                val failMsg = acousticStatusFailureMessage(preflightFailure)
                synchronized(fusionLock) {
                    rollbackCalibrationLocked(failMsg)
                }
                _uiState.update { prev ->
                    prev.copy(
                        acousticEnabled = false,
                        acousticStatus = preflightFailure,
                        thermalRcEnabled = thermalRcEnabled,
                        batteryStability = if (thermalRcEnabled) prev.batteryStability else BatteryStability.OFF,
                        chirpBand = activeChirpBand,
                        referenceTempC = activeReferenceTempC,
                        calibratedPathLengthM = activeCalibratedPathM,
                        isCalibrating = false,
                        calibrationRemainingSec = 0,
                        calibrationProgress = 0f,
                        calibrationFailed = true,
                        calibrationMessage = failMsg
                    )
                }
                return
            }
        }

        // d_STMDD calibration strictly requires WIDE 20 kHz bandwidth with an unconstrained search window
        val bandChanged = activeChirpBand != ChirpBand.WIDE
        activeChirpBand = ChirpBand.WIDE
        activeCalibratedPathM = Double.NaN
        acousticEngine.updateCalibratedPathLength(null)
        if (bandChanged) {
            acousticEngine.setChirpBand(ChirpBand.WIDE)
        } else {
            acousticEngine.requestFmcwReset()
        }

        val nowMs = SystemClock.elapsedRealtime()
        val myAttemptId = synchronized(fusionLock) {
            sessionReferenceAnchored = true
            fusionFilter.anchorToReference(refC)
            startupSettled = true
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            expectedAcousticZeroGen = acousticEngine.zeroBaseline()
            lastCalibrationElapsedMs = nowMs
            val attemptId = ++calAttemptSeq
            activeCalAttemptId = attemptId
            refCalRunning = true
            refCalTargetTempC = refC
            refCalTargetBiasC = biasC
            refCalTapMs = nowMs
            refCalStartMs = nowMs
            refCalClockStarted = false
            refCalBand = ChirpBand.WIDE
            refCalSawActive = false
            refCalLastFingerprint = null
            refCalBeats.clear()
            attemptId
        }
        acousticDesiredOn = true
        _uiState.update { prev ->
            prev.copy(
                acousticEnabled = true,
                thermalRcEnabled = false,
                thermalRcActive = false,
                batteryStability = BatteryStability.OFF,
                batteryTempC = Double.NaN,
                selfHeatPowerW = Double.NaN,
                chirpBand = ChirpBand.WIDE,
                isCalibrating = true,
                calibrationRemainingSec = REF_CAL_DURATION_SEC,
                calibrationProgress = 0f,
                calibrationFailed = false,
                calibrationMessage = null
            )
        }

        if (!wasAcousticEnabled || !engineAlreadyRunning) {
            acousticEngine.startAsync(sweepFirst = true) { started ->
                if (!started) {
                    val acStatus = acousticEngine.reading.value.status
                    val failMsg = acousticStatusFailureMessage(acStatus)
                    val rolledBackThisAttempt = synchronized(fusionLock) {
                        if (refCalRunning && activeCalAttemptId == myAttemptId) {
                            rollbackCalibrationLocked(failMsg)
                            true
                        } else {
                            false
                        }
                    }
                    if (!rolledBackThisAttempt) return@startAsync
                    acousticDesiredOn = false
                    _uiState.update { prev ->
                        prev.copy(
                            acousticEnabled = false,
                            acousticStatus = acStatus,
                            thermalRcEnabled = thermalRcEnabled,
                            batteryStability = if (thermalRcEnabled) prev.batteryStability else BatteryStability.OFF,
                            chirpBand = activeChirpBand,
                            referenceTempC = activeReferenceTempC,
                            calibratedPathLengthM = activeCalibratedPathM,
                            isCalibrating = false,
                            calibrationRemainingSec = 0,
                            calibrationProgress = 0f,
                            calibrationFailed = true,
                            calibrationMessage = failMsg
                        )
                    }
                }
            }
        }
    }

    fun cancelCalibration() {
        val shouldStopAcoustic = synchronized(fusionLock) {
            rollbackCalibrationLocked(errorMsg = null)
        }
        if (shouldStopAcoustic) acousticEngine.stopAsync()
        _uiState.update { prev ->
            prev.copy(
                acousticEnabled = if (shouldStopAcoustic) false else prev.acousticEnabled,
                thermalRcEnabled = thermalRcEnabled,
                batteryStability = if (thermalRcEnabled) BatteryStability.SETTLING else BatteryStability.OFF,
                chirpBand = activeChirpBand,
                referenceTempC = activeReferenceTempC,
                calibratedPathLengthM = activeCalibratedPathM,
                isCalibrating = false,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                calibrationFailed = false,
                calibrationMessage = null
            )
        }
    }

    fun clearCalibration() {
        val profileId = selectedProfile.id
        val shouldStopAcoustic = synchronized(fusionLock) {
            if (refCalRunning) rollbackCalibrationLocked(errorMsg = null) else false
        }
        if (shouldStopAcoustic) acousticEngine.stopAsync()

        calibrationMutatedByUser = true
        activeReferenceTempC = Double.NaN
        activeRcBiasC = 0.0
        activeCalibratedPathM = Double.NaN
        sessionReferenceAnchored = false
        thermalEngine.clearAmbientBiasOffset()
        acousticEngine.updateCalibratedPathLength(null)
        prefs.edit()
            .remove("ref_temp_c_$profileId")
            .remove("rc_bias_c_$profileId")
            .remove("rc_bias_ts_ms_$profileId")
            .remove("cal_path_m_$profileId")
            .remove("cal_path_m_${profileId}_${ChirpBand.SILENT.name}")
            .remove("cal_path_m_${profileId}_${ChirpBand.WIDE.name}")
            .remove(calPathPrefKey(profileId, ChirpBand.HIGH))
            .remove(calPathPrefKey(profileId, ChirpBand.SILENT))
            .remove(calPathPrefKey(profileId, ChirpBand.WIDE))
            .remove(echoSplitPrefKey(profileId))
            .remove(echoResidualPrefKey(profileId))
            .apply()
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(fusionLock) {
            refCalRunning = false
            activeCalAttemptId = 0L
            refCalSawActive = false
            refCalSnapshot = null
            refCalLastFingerprint = null
            refCalBeats.clear()
            calibrationFailed = false
            calibrationMessage = null
            fusionFilter.reset()
            startupSettleTicks = 0
            startupSettled = !thermalRcEnabled
            lastAcousticDeltaC = Double.NaN
            lastAcousticLocked = false
            lastCalibrationElapsedMs = nowMs
        }
        synchronized(waveformBuffer) { waveformBuffer.clear() }
        _uiState.update { prev ->
            prev.copy(
                acousticEnabled = if (shouldStopAcoustic) false else prev.acousticEnabled,
                ambientTempC = if (thermalRcEnabled) prev.ambientTempC else Double.NaN,
                deltaTC = if (thermalRcEnabled) prev.deltaTC else Double.NaN,
                thermalRcEnabled = thermalRcEnabled,
                chirpBand = activeChirpBand,
                isCalibrating = false,
                calibrationRemainingSec = 0,
                calibrationProgress = 0f,
                calibrationFailed = false,
                calibrationMessage = null,
                referenceTempC = Double.NaN,
                calibratedPathLengthM = Double.NaN,
                samples = emptyList()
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
            acousticDesiredOn = true
            synchronized(fusionLock) {
                expectedAcousticZeroGen = 0
                lastAcousticDeltaC = Double.NaN
                lastAcousticLocked = false
            }
            acousticEngine.startAsync(sweepFirst = true)
        } else {
            acousticDesiredOn = false
            synchronized(fusionLock) {
                if (refCalRunning) rollbackCalibrationLocked(errorMsg = null)
                lastAcousticDeltaC = Double.NaN
                lastAcousticLocked = false
            }
            acousticEngine.stopAsync()
            _uiState.update { prev ->
                prev.copy(
                    acousticEnabled = false,
                    thermalRcEnabled = thermalRcEnabled,
                    chirpBand = activeChirpBand,
                    referenceTempC = activeReferenceTempC,
                    calibratedPathLengthM = activeCalibratedPathM,
                    isCalibrating = false,
                    calibrationRemainingSec = 0,
                    calibrationProgress = 0f,
                    calibrationFailed = calibrationFailed,
                    calibrationMessage = calibrationMessage
                )
            }
        }
    }

    fun onAcousticPermissionDenied(fromCalibration: Boolean = false) {
        acousticEngine.notifyPermissionDenied()
        val markCalError = synchronized(fusionLock) {
            when {
                refCalRunning -> {
                    rollbackCalibrationLocked("NO MIC PERMISSION")
                    true
                }
                fromCalibration -> {
                    calibrationFailed = true
                    calibrationMessage = "NO MIC PERMISSION"
                    true
                }
                else -> false
            }
        }
        if (markCalError) {
            _uiState.update { prev ->
                prev.copy(
                    isCalibrating = false,
                    calibrationRemainingSec = 0,
                    calibrationProgress = 0f,
                    calibrationFailed = true,
                    calibrationMessage = "NO MIC PERMISSION"
                )
            }
        }
    }

    fun triggerCarrierSweep() {
        acousticDesiredOn = true
        acousticEngine.requestCarrierSweep()
    }

    /**
     * REC button: starts a recording, or stops the active one.
     * Returns true when a recording is ready to be shared with [buildRecordingShareIntent].
     */
    fun toggleRecording(): Boolean {
        if (acousticEngine.isRecording()) {
            acousticEngine.stopRecording()
        } else if (!hasFinishedRecording()) {
            acousticEngine.startRecording()
        }
        val ready = hasFinishedRecording()
        val secs = acousticEngine.currentRecording()?.seconds?.toInt() ?: 0
        _uiState.update {
            it.copy(isRecording = acousticEngine.isRecording(), recordingSec = secs, recordingReady = ready)
        }
        return ready
    }

    /** Replace the finished recording with a new one. */
    fun startNewRecording() {
        acousticEngine.startRecording()
        _uiState.update {
            it.copy(
                isRecording = acousticEngine.isRecording(),
                recordingSec = 0,
                recordingReady = hasFinishedRecording()
            )
        }
    }

    private fun hasFinishedRecording(): Boolean =
        acousticEngine.currentRecording()?.let { it.isFinished && it.startedAtEpochMs > 0L } == true

    /** Zip with the 14-21 kHz sound (WAV), the telemetry of the same session (CSV) and a short description. */
    suspend fun buildRecordingShareIntent(): Intent? = withContext(Dispatchers.IO) {
        val recording = acousticEngine.currentRecording()?.takeIf { it.isFinished && it.startedAtEpochMs > 0L }
            ?: return@withContext null
        val rows = synchronized(csvBuffer) { csvBuffer.toList() }
        synchronized(exportLock) {
            var tmp: File? = null
            try {
                val dir = exportDir()
                val file = File(dir, "mobilethermo_recording_${recording.startedAtEpochMs}.zip")
                tmp = File.createTempFile("mobilethermo_recording_", ".tmp", dir)
                ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
                    zip.putNextEntry(ZipEntry("info.txt"))
                    val startIso = isoFormatLocal.get()?.format(Date(recording.startedAtEpochMs)) ?: ""
                    zip.write(
                        ("start_iso=$startIso\nstart_epoch_ms=${recording.startedAtEpochMs}\n" +
                            "seconds=${recording.seconds}\nsample_rate_hz=${recording.sampleRateHz}\n" +
                            "channels=${recording.channels}\n" +
                            "content=14-21 kHz only, lower frequencies removed before storage\n").toByteArray()
                    )
                    zip.putNextEntry(ZipEntry("sound_14_21khz.wav"))
                    recording.writeWav(zip)
                    zip.putNextEntry(ZipEntry("telemetry.csv"))
                    zip.write(StringWriter().also { writeCsv(it, rows) }.toString().toByteArray())
                    zip.closeEntry()
                }
                if (!tmp.renameTo(file)) {
                    return@synchronized null
                }
                shareIntent(file, "application/zip", "MobileThermo recording")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                if (tmp != null && tmp.exists()) tmp.delete()
            }
        }
    }

    suspend fun buildCsvShareIntent(): Intent? = withContext(Dispatchers.IO) {
        val rows = synchronized(csvBuffer) { csvBuffer.toList() }
        if (rows.isEmpty()) return@withContext null
        synchronized(exportLock) {
            var tmp: File? = null
            try {
                val dir = exportDir()
                val file = File(dir, "mobilethermo_${System.currentTimeMillis()}.csv")
                tmp = File.createTempFile("mobilethermo_", ".tmp", dir)
                tmp.bufferedWriter().use { writeCsv(it, rows) }
                if (!tmp.renameTo(file)) {
                    return@synchronized null
                }
                shareIntent(file, "text/csv", "MobileThermo Telemetry CSV")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                if (tmp != null && tmp.exists()) tmp.delete()
            }
        }
    }

    /** Cache folder for shared files; anything older than a day is removed. */
    private fun exportDir(): File {
        val dir = File(getApplication<Application>().cacheDir, "exports").apply { mkdirs() }
        val cutoffMs = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.extension in setOf("csv", "zip", "tmp") && f.lastModified() < cutoffMs) f.delete()
        }
        return dir
    }

    private fun shareIntent(file: File, mimeType: String, subject: String): Intent {
        val ctx = getApplication<Application>()
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            clipData = ClipData.newRawUri(subject, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun writeCsv(w: Writer, rows: List<CsvRow>) {
        val model = sanitizeCsvMeta("${Build.MANUFACTURER} ${Build.MODEL}")
        val profileName = sanitizeCsvMeta(selectedProfile.displayName)
        val profileSpec = sanitizeCsvMeta(selectedProfile.specSummary)
        val rhSource = if (lastHasHwHumidity) "HW" else "STD 50%"
        val pressSource = if (lastHasHwPressure) "HW" else "STD 1013.25 hPa"

        w.appendLine("# MobileThermo Telemetry Export (Device: $model, Profile: $profileName [$profileSpec], RH: $rhSource, P: $pressSource, API ${Build.VERSION.SDK_INT})")
        w.appendLine("timestamp_iso,elapsed_s,delta_t_c,t_amb_c,u95_c,t_batt_c,p_self_w,batt_stability,carrier_hz,beat_hz,fmcw_abs_t_c,snr_db,imu_var,confidence,motion_regime,acoustic_status,mic_mode,chirp_band,wind_detected,acoustic_active,hw_therm_active,multipath_detected,sensor_conflict,acoustic_delta_t_c,acoustic_sigma_c,path_length_m,abs_echo_blocked")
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
                    r.hwThermActive.toString(),
                    r.multipathDetected.toString(),
                    r.sensorConflict.toString(),
                    fmt(r.acousticDeltaC, 3),
                    fmt(r.acousticSigmaC, 3),
                    fmt(r.pathLengthM, 4),
                    r.absEchoBlocked.toString()
                ).joinToString(",")
            )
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
