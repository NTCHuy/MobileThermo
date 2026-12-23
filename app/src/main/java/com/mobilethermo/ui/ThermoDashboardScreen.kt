package com.mobilethermo.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import com.mobilethermo.engine.AcousticInterferometerEngine
import com.mobilethermo.physics.BatteryStability
import com.mobilethermo.physics.ChirpBand
import com.mobilethermo.physics.DeviceHardwareCatalog
import com.mobilethermo.physics.DeviceHardwareProfile
import com.mobilethermo.ui.theme.ThermoColors
import com.mobilethermo.ui.theme.ThermoTypography
import java.util.Locale
import kotlin.math.abs

private fun formatCountdown(remainingSec: Int): String {
    val clamped = remainingSec.coerceAtLeast(0)
    val m = clamped / 60
    val s = clamped % 60
    return String.format(Locale.US, "%02d:%02d", m, s)
}

enum class TemperatureUnit(val symbol: String) {
    CELSIUS("°C"),
    FAHRENHEIT("°F");

    fun formatDelta(deltaC: Double): String {
        if (!deltaC.isFinite()) return "--"
        val value = if (this == CELSIUS) deltaC else deltaC * 9.0 / 5.0
        return String.format(Locale.US, "%+.1f", value)
    }

    fun formatAbsolute(tempC: Double): String {
        if (!tempC.isFinite()) return "--"
        val value = if (this == CELSIUS) tempC else tempC * 9.0 / 5.0 + 32.0
        return String.format(Locale.US, "%.1f", value)
    }

    fun formatUncertainty(uC: Double): String {
        if (!uC.isFinite()) return "--"
        val value = if (this == CELSIUS) uC else uC * 9.0 / 5.0
        return String.format(Locale.US, "%.2f", value)
    }

    fun formatDriftPerMin(driftCPerMin: Double): String {
        if (!driftCPerMin.isFinite()) return "--"
        val value = if (this == CELSIUS) driftCPerMin else driftCPerMin * 9.0 / 5.0
        return String.format(Locale.US, "%+.3f %s/m", value, symbol)
    }
}

data class ThermoUiState(
    val deltaTC: Double = Double.NaN,
    val ambientTempC: Double = Double.NaN,
    val uncertainty95C: Double = Double.NaN,
    val confidence: Int = 0,
    val unit: TemperatureUnit = TemperatureUnit.CELSIUS,
    val isStationary: Boolean = true,
    val acousticActive: Boolean = false,
    val acousticEnabled: Boolean = false,
    val acousticStatus: AcousticInterferometerEngine.Status = AcousticInterferometerEngine.Status.IDLE,
    val acousticCaptureMode: AcousticInterferometerEngine.CaptureMode = AcousticInterferometerEngine.CaptureMode.NONE,
    val chirpBand: ChirpBand = ChirpBand.HIGH,
    val beatFreqHz: Double = Double.NaN,
    val windDetected: Boolean = false,
    val multipathDetected: Boolean = false,
    val sensorConflict: Boolean = false,
    val thermalRcActive: Boolean = false,
    val thermalRcEnabled: Boolean = true,
    val batteryStability: BatteryStability = BatteryStability.SETTLING,
    val isCharging: Boolean = false,
    val hwThermActive: Boolean = false,
    val batteryTempC: Double = Double.NaN,
    val selfHeatPowerW: Double = Double.NaN,
    val carrierFreqHz: Double = 19_000.0,
    val snrDb: Double = Double.NaN,
    val imuVariance: Double = Double.NaN,
    val isCalibrating: Boolean = false,
    val calibrationRemainingSec: Int = 0,
    val calibrationProgress: Float = 0f,
    val calibrationFailed: Boolean = false,
    val calibrationMessage: String? = null,
    val referenceTempC: Double = Double.NaN,
    val calibratedPathLengthM: Double = Double.NaN,
    val selectedProfile: DeviceHardwareProfile = DeviceHardwareCatalog.defaultProfile,
    val profileAutoMatched: Boolean = true,
    val availableProfiles: List<DeviceHardwareProfile> = DeviceHardwareCatalog.builtInProfiles,
    val catalogSyncStatus: CatalogSyncStatus = CatalogSyncStatus.LOCAL,
    val isRecording: Boolean = false,
    val recordingSec: Int = 0,
    val recordingReady: Boolean = false,
    val samples: List<WaveformPoint> = emptyList()
)

enum class CatalogSyncStatus {
    LOCAL,
    SYNCING,
    SYNCED,
    OFFLINE
}

@Composable
fun ThermoDashboardScreen(
    state: ThermoUiState,
    onToggleUnit: () -> Unit,
    onZero: () -> Unit,
    onSweep: () -> Unit,
    onAcousticToggle: (Boolean) -> Unit,
    onThermalRcToggle: (Boolean) -> Unit,
    onAcousticDenied: () -> Unit,
    onExportCsv: () -> Unit,
    modifier: Modifier = Modifier,
    onToggleChirpBand: () -> Unit = {},
    onCalibrationPermissionDenied: () -> Unit = {},
    onCancelCalibration: () -> Unit = {},
    onClearCalibration: () -> Unit = {},
    onApplyReferenceTemp: (Double) -> Unit = {},
    onApplyReferenceAnchor: (Double) -> Unit = {},
    onSelectDeviceProfile: (DeviceHardwareProfile) -> Unit = {},
    onSyncCatalog: () -> Unit = {},
    onRecord: () -> Unit = {},
    onNewRecording: () -> Unit = {}
) {
    val context = LocalContext.current
    var pendingSweep by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var pendingRefTemp by rememberSaveable { mutableStateOf<Double?>(null) }
    var showCalDialog by rememberSaveable { mutableStateOf(false) }
    var showDeviceDialog by rememberSaveable { mutableStateOf(false) }
    var showRecordingDialog by rememberSaveable { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val wasSweep = pendingSweep == true
        val refVal = pendingRefTemp
        pendingSweep = null
        pendingRefTemp = null
        if (granted) {
            when {
                refVal != null -> {
                    val unitVal = if (state.unit == TemperatureUnit.CELSIUS) refVal else refVal * 9.0 / 5.0 + 32.0
                    onApplyReferenceTemp(unitVal)
                }
                wasSweep -> onSweep()
                else -> onAcousticToggle(true)
            }
        } else {
            if (refVal != null) {
                onCalibrationPermissionDenied()
            } else {
                onAcousticDenied()
            }
        }
    }

    fun requestOrApplyRefTemp(refVal: Double) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            onApplyReferenceTemp(refVal)
        } else {
            val refC = if (state.unit == TemperatureUnit.CELSIUS) refVal else (refVal - 32.0) * 5.0 / 9.0
            pendingSweep = null
            pendingRefTemp = refC
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun requestOrToggleAcoustic(enable: Boolean) {
        if (!enable) {
            onAcousticToggle(false)
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            onAcousticToggle(true)
        } else {
            pendingRefTemp = null
            pendingSweep = false
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun requestOrSweep() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            onSweep()
        } else {
            pendingRefTemp = null
            pendingSweep = true
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ThermoColors.Background)
            .safeDrawingPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TopStatusBar(
            state = state,
            onToggleUnit = onToggleUnit,
            onToggleThermalRc = { onThermalRcToggle(!state.thermalRcEnabled) },
            onToggleChirpBand = onToggleChirpBand,
            onOpenCalibration = { showCalDialog = true },
            onOpenDevicePicker = { showDeviceDialog = true }
        )

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            val isLandscape = maxWidth > maxHeight && maxWidth >= 600.dp
            if (isLandscape) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        HeroTelemetryCard(state = state)
                        MetricStrip2x2(state = state)
                    }
                    DualTraceWaveformCard(
                        samples = state.samples,
                        unit = state.unit,
                        fillHeight = true,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize()
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    HeroTelemetryCard(state = state)
                    DualTraceWaveformCard(
                        samples = state.samples,
                        unit = state.unit
                    )
                    MetricStrip2x2(state = state)
                }
            }
        }

        BottomControlBar(
            acousticEnabled = state.acousticEnabled,
            onZero = onZero,
            onSweep = ::requestOrSweep,
            onToggleAcoustic = { requestOrToggleAcoustic(!state.acousticEnabled) },
            onExportCsv = onExportCsv,
            isRecording = state.isRecording,
            recordingSec = state.recordingSec,
            recordingReady = state.recordingReady,
            onRecord = {
                if (state.recordingReady && !state.isRecording) showRecordingDialog = true else onRecord()
            }
        )
    }

    if (showRecordingDialog) {
        RecordingDialog(
            seconds = state.recordingSec,
            canRecord = state.acousticEnabled,
            onSend = {
                showRecordingDialog = false
                onRecord()
            },
            onNew = {
                showRecordingDialog = false
                onNewRecording()
            },
            onDismiss = { showRecordingDialog = false }
        )
    }

    if (showCalDialog) {
        CalibrationDialog(
            state = state,
            onApplyRefTemp = { refVal ->
                requestOrApplyRefTemp(refVal)
            },
            onApplyRefAnchor = { refVal ->
                onApplyReferenceAnchor(refVal)
                showCalDialog = false
            },
            onStop = {
                onCancelCalibration()
                showCalDialog = false
            },
            onClear = {
                onClearCalibration()
                showCalDialog = false
            },
            onDismiss = { showCalDialog = false }
        )
    }

    if (showDeviceDialog) {
        DeviceProfileDialog(
            selectedProfile = state.selectedProfile,
            profiles = state.availableProfiles,
            syncStatus = state.catalogSyncStatus,
            onSync = onSyncCatalog,
            onSelect = { profile ->
                onSelectDeviceProfile(profile)
                showDeviceDialog = false
            },
            onDismiss = { showDeviceDialog = false }
        )
    }
}

@Composable
private fun TopStatusBar(
    state: ThermoUiState,
    onToggleUnit: () -> Unit,
    onToggleThermalRc: () -> Unit,
    onToggleChirpBand: () -> Unit,
    onOpenCalibration: () -> Unit,
    onOpenDevicePicker: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "MOBILETHERMO",
                style = ThermoTypography.BrandTitle,
                color = ThermoColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val motionColor = if (state.isStationary) {
                    ThermoColors.ActiveEmerald
                } else {
                    ThermoColors.WarmingAmber
                }
                val motionText = if (state.isStationary) "STILL" else "MOTION"
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(ThermoColors.Surface)
                        .border(1.dp, ThermoColors.Border, RoundedCornerShape(999.dp))
                        .padding(horizontal = 9.dp, vertical = 5.dp)
                        .semantics(mergeDescendants = true) {
                            contentDescription = "Motion state $motionText"
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(motionColor)
                    )
                    Text(
                        text = motionText,
                        style = ThermoTypography.Pill,
                        color = motionColor
                    )
                }

                // 48dp minimum touch target around compact visual unit pill
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Switch temperature unit",
                            onClick = onToggleUnit
                        )
                        .semantics {
                            contentDescription = "Temperature unit ${state.unit.symbol}"
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(ThermoColors.SurfaceElevated)
                            .border(1.dp, ThermoColors.Border, RoundedCornerShape(999.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = state.unit.symbol,
                            style = ThermoTypography.Pill,
                            color = ThermoColors.TextPrimary
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val (battLabel, battColor) = when {
                !state.thermalRcEnabled -> "BATT OFF" to ThermoColors.TextMuted
                state.batteryStability == BatteryStability.LOCKED -> "BATT LOCKED" to ThermoColors.ActiveEmerald
                else -> "BATT SETTLE" to ThermoColors.WarmingAmber
            }
            ChannelTogglePill(
                label = battLabel,
                enabled = state.thermalRcEnabled,
                active = state.thermalRcEnabled && state.thermalRcActive,
                activeColor = battColor,
                onClickLabel = if (state.thermalRcEnabled) "Disable battery thermal sensor" else "Enable battery thermal sensor",
                onClick = onToggleThermalRc
            )
            val isWide = state.chirpBand == ChirpBand.WIDE
            val (bandLabel, bandDesc) = when (state.chirpBand) {
                ChirpBand.HIGH -> "14-21K" to "Faintly audible 14 to 21 kHz, steadiest"
                ChirpBand.SILENT -> "17-21K" to "Near-ultrasonic 17 to 21 kHz"
                ChirpBand.WIDE -> "WIDE 20K" to "Wideband 1 to 21 kHz"
            }
            val nextBandClickLabel = when (state.chirpBand.next()) {
                ChirpBand.HIGH -> "Switch to 14-21 kHz chirp"
                ChirpBand.SILENT -> "Switch to 17-21 kHz near-ultrasonic chirp"
                ChirpBand.WIDE -> "Switch to wideband phase-whitened chirp"
            }
            ChannelTogglePill(
                label = bandLabel,
                enabled = true,
                active = isWide || state.acousticEnabled,
                activeColor = if (isWide) ThermoColors.WarmingAmber else ThermoColors.CoolingCyan,
                onClickLabel = nextBandClickLabel,
                stateDesc = bandDesc,
                onClick = onToggleChirpBand
            )
            val hasCalPath = state.calibratedPathLengthM.isFinite()
            val hasRefCal = state.referenceTempC.isFinite()
            val calLabel = when {
                state.isCalibrating -> "CAL ${formatCountdown(state.calibrationRemainingSec)}"
                state.calibrationFailed -> "CAL ERR"
                hasCalPath -> "CAL d"
                hasRefCal -> "CAL REF"
                else -> "CAL"
            }
            val calColor = when {
                state.isCalibrating -> ThermoColors.WarmingAmber
                state.calibrationFailed -> ThermoColors.WarmingCoral
                hasCalPath || hasRefCal -> ThermoColors.ActiveEmerald
                else -> ThermoColors.TextSecondary
            }
            HudActionPill(
                label = calLabel,
                highlighted = state.isCalibrating || state.calibrationFailed || hasCalPath || hasRefCal,
                accentColor = calColor,
                onClickLabel = "Configure reference calibration",
                onClick = onOpenCalibration
            )
            HudActionPill(
                label = if (!state.profileAutoMatched) "SET MODEL" else state.selectedProfile.shortLabel,
                highlighted = !state.profileAutoMatched,
                accentColor = if (!state.profileAutoMatched) ThermoColors.WarmingAmber else ThermoColors.TextPrimary,
                onClickLabel = "Select phone hardware model",
                onClick = onOpenDevicePicker
            )
            if (state.hwThermActive) {
                ChannelPill(
                    label = "HW-THERM",
                    active = true,
                    activeColor = ThermoColors.ActiveEmerald
                )
            }
        }
    }
}

@Composable
private fun ChannelPill(
    label: String,
    active: Boolean,
    activeColor: Color
) {
    val fg = if (active) activeColor else ThermoColors.TextMuted
    val border = if (active) activeColor.copy(alpha = 0.45f) else ThermoColors.Border
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(ThermoColors.Surface)
            .border(1.dp, border, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .semantics(mergeDescendants = true) {
                stateDescription = if (active) "Active" else "Inactive"
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(fg)
        )
        Text(
            text = label,
            style = ThermoTypography.Pill,
            color = fg,
            maxLines = 1
        )
    }
}

@Composable
private fun ChannelTogglePill(
    label: String,
    enabled: Boolean,
    active: Boolean,
    activeColor: Color,
    onClickLabel: String,
    onClick: () -> Unit,
    stateDesc: String? = null
) {
    val fg = when {
        !enabled -> ThermoColors.TextMuted
        active -> activeColor
        else -> ThermoColors.TextSecondary
    }
    val border = if (enabled && active) activeColor.copy(alpha = 0.55f) else ThermoColors.Border
    val bg = if (enabled && active) activeColor.copy(alpha = 0.12f) else ThermoColors.Surface
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(
                role = Role.Switch,
                onClickLabel = onClickLabel,
                onClick = onClick
            )
            .semantics(mergeDescendants = true) {
                stateDescription = stateDesc ?: if (enabled) "On" else "Off"
            },
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(bg)
                .border(1.dp, border, RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(fg)
            )
            Text(
                text = label,
                style = ThermoTypography.Pill,
                color = fg,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun HudActionPill(
    label: String,
    highlighted: Boolean,
    accentColor: Color,
    onClickLabel: String,
    onClick: () -> Unit
) {
    val fg = if (highlighted) accentColor else ThermoColors.TextSecondary
    val border = if (highlighted) accentColor.copy(alpha = 0.55f) else ThermoColors.Border
    val bg = if (highlighted) accentColor.copy(alpha = 0.12f) else ThermoColors.Surface
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = onClickLabel,
                onClick = onClick
            )
            .semantics(mergeDescendants = true) {
                contentDescription = "$onClickLabel: $label"
            },
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(bg)
                .border(1.dp, border, RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(fg)
            )
            Text(
                text = label,
                style = ThermoTypography.Pill,
                color = fg,
                maxLines = 1
            )
        }
    }
}

internal fun sanitizeTempInput(raw: String): String? {
    val maxLen = if (raw.startsWith("-")) 8 else 7
    if (raw.length > maxLen) return null
    var seenDecimal = false
    for (i in raw.indices) {
        val ch = raw[i]
        when {
            ch.isDigit() -> Unit
            ch == '-' -> if (i != 0) return null
            ch == '.' || ch == ',' -> {
                if (seenDecimal) return null
                seenDecimal = true
            }
            else -> return null
        }
    }
    return raw
}

internal fun toggleTempSign(current: String): String {
    return if (current.startsWith("-")) current.drop(1) else "-$current"
}

@Composable
private fun CalibrationDialog(
    state: ThermoUiState,
    onApplyRefTemp: (Double) -> Unit,
    onApplyRefAnchor: (Double) -> Unit,
    onStop: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    var refInput by rememberSaveable(state.unit, state.referenceTempC) {
        mutableStateOf(
            if (state.referenceTempC.isFinite()) state.unit.formatAbsolute(state.referenceTempC) else ""
        )
    }
    val parsedRef = refInput.trim().replace(',', '.').toDoubleOrNull()
    val refValid = parsedRef != null && parsedRef.isFinite() && (
        if (state.unit == TemperatureUnit.CELSIUS) parsedRef in -20.0..55.0 else parsedRef in -4.0..131.0
        )

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ThermoColors.Surface)
                .border(1.dp, ThermoColors.Border, RoundedCornerShape(12.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "CALIBRATION",
                        style = ThermoTypography.BrandTitle,
                        color = ThermoColors.TextPrimary
                    )
                    Text(
                        text = "KEEP FLAT · BATT AUTO-OFF",
                        style = ThermoTypography.Pill,
                        color = ThermoColors.TextSecondary
                    )
                }
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Close calibration dialog",
                            onClick = onDismiss
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "×",
                        style = ThermoTypography.MetricValue,
                        color = ThermoColors.TextSecondary
                    )
                }
            }

            if (state.calibrationFailed) {
                val errText = state.calibrationMessage?.takeIf { it.isNotBlank() } ?: "CALIBRATION FAILED · RETRY"
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(ThermoColors.WarmingCoral.copy(alpha = 0.12f))
                        .border(1.dp, ThermoColors.WarmingCoral.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = errText,
                        style = ThermoTypography.Pill,
                        color = ThermoColors.WarmingCoral
                    )
                }
            }

            if (state.isCalibrating) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "WIDE d CAL",
                        style = ThermoTypography.Pill,
                        color = ThermoColors.WarmingAmber
                    )
                    Text(
                        text = formatCountdown(state.calibrationRemainingSec),
                        style = ThermoTypography.MetricValue,
                        color = ThermoColors.WarmingAmber
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(ThermoColors.SurfaceElevated)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(state.calibrationProgress.coerceIn(0f, 1f))
                            .height(3.dp)
                            .background(ThermoColors.WarmingAmber)
                    )
                }
            } else if (state.calibratedPathLengthM.isFinite() || state.referenceTempC.isFinite()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (state.calibratedPathLengthM.isFinite()) {
                            String.format(Locale.US, "d = %.2f cm", state.calibratedPathLengthM * 100.0)
                        } else {
                            "REF ANCHOR"
                        },
                        style = ThermoTypography.Pill,
                        color = ThermoColors.ActiveEmerald
                    )
                    if (state.referenceTempC.isFinite()) {
                        Text(
                            text = "${state.unit.formatAbsolute(state.referenceTempC)} ${state.unit.symbol}",
                            style = ThermoTypography.Pill,
                            color = ThermoColors.TextPrimary
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(ThermoColors.Background)
                        .border(1.dp, ThermoColors.Border, RoundedCornerShape(10.dp))
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Toggle negative sign",
                            onClick = {
                                refInput = toggleTempSign(refInput)
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "±",
                        style = ThermoTypography.MetricValue,
                        color = ThermoColors.TextSecondary
                    )
                }

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(ThermoColors.Background)
                        .border(1.dp, ThermoColors.Border, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (refInput.isEmpty()) {
                            Text(
                                text = "REF ${state.unit.symbol}",
                                style = ThermoTypography.Pill,
                                color = ThermoColors.TextMuted
                            )
                        }
                        BasicTextField(
                            value = refInput,
                            onValueChange = { raw ->
                                sanitizeTempInput(raw)?.let { refInput = it }
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                            textStyle = ThermoTypography.MetricValue.copy(color = ThermoColors.TextPrimary),
                            cursorBrush = SolidColor(ThermoColors.CoolingCyan),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Text(
                        text = state.unit.symbol,
                        style = ThermoTypography.Pill,
                        color = ThermoColors.TextMuted
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val canStart = refValid && !state.isCalibrating
                ActionButton(
                    label = "SET REF",
                    contentDesc = "Set reference temperature anchor and turn battery estimate off",
                    accent = if (canStart) ThermoColors.CoolingCyan else null,
                    enabled = canStart,
                    onClick = { if (canStart) onApplyRefAnchor(parsedRef) },
                    modifier = Modifier.weight(1f)
                )
                ActionButton(
                    label = "CAL d",
                    contentDesc = "Run 12 second wideband distance calibration and turn battery estimate off",
                    accent = if (canStart) ThermoColors.ActiveEmerald else null,
                    enabled = canStart,
                    onClick = { if (canStart) onApplyRefTemp(parsedRef) },
                    modifier = Modifier.weight(1f)
                )
            }

            if (state.isCalibrating || state.calibratedPathLengthM.isFinite() || state.referenceTempC.isFinite()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (state.isCalibrating) {
                        ActionButton(
                            label = "STOP",
                            contentDesc = "Stop and undo active calibration",
                            accent = ThermoColors.WarmingCoral,
                            onClick = onStop,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (state.calibratedPathLengthM.isFinite() || state.referenceTempC.isFinite()) {
                        ActionButton(
                            label = "CLEAR",
                            contentDesc = "Clear applied calibration",
                            accent = null,
                            onClick = onClear,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroTelemetryCard(state: ThermoUiState) {
    val deltaColor = when {
        !state.deltaTC.isFinite() -> ThermoColors.TextMuted
        abs(state.deltaTC) < 0.05 -> ThermoColors.NeutralWhite
        state.deltaTC > 0.0 -> ThermoColors.WarmingAmber
        else -> ThermoColors.CoolingCyan
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(ThermoColors.Surface)
            .border(1.dp, ThermoColors.Border, RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "ΔT",
                style = ThermoTypography.MetricLabel,
                color = ThermoColors.TextSecondary
            )
            val qualText = if (state.sensorConflict) "CONFLICT · ${state.confidence}%" else "QUAL ${state.confidence}%"
            val qualColor = if (state.sensorConflict) ThermoColors.WarmingAmber else ThermoColors.TextSecondary
            Text(
                text = qualText,
                style = ThermoTypography.Pill,
                color = qualColor
            )
        }

        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = state.unit.formatDelta(state.deltaTC),
                style = ThermoTypography.HeroDelta,
                color = deltaColor,
                maxLines = 1,
                softWrap = false
            )
            Text(
                text = state.unit.symbol,
                style = ThermoTypography.HeroUnit,
                color = ThermoColors.TextSecondary,
                modifier = Modifier.padding(bottom = 8.dp)
            )
        }

        val ambText = if (state.ambientTempC.isFinite()) {
            "T_AMB ${state.unit.formatAbsolute(state.ambientTempC)} ± ${state.unit.formatUncertainty(state.uncertainty95C)} ${state.unit.symbol}"
        } else {
            "T_AMB -- ± -- ${state.unit.symbol}"
        }
        Text(
            text = ambText,
            style = ThermoTypography.MetricValue,
            color = if (state.sensorConflict) ThermoColors.WarmingAmber else ThermoColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        val confFrac = (state.confidence.coerceIn(0, 100)) / 100f
        val barColor = when {
            state.sensorConflict || state.multipathDetected -> ThermoColors.WarmingAmber
            state.confidence >= 70 -> ThermoColors.ActiveEmerald
            state.confidence >= 40 -> ThermoColors.WarmingAmber
            else -> ThermoColors.WarmingCoral
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(ThermoColors.SurfaceElevated)
                .semantics {
                    contentDescription = "Signal quality ${state.confidence} percent"
                    progressBarRangeInfo = ProgressBarRangeInfo(confFrac, 0f..1f)
                }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(confFrac)
                    .height(3.dp)
                    .background(barColor)
            )
        }
    }
}

@Composable
private fun MetricStrip2x2(state: ThermoUiState) {
    val battVal = if (state.batteryTempC.isFinite()) {
        "${state.unit.formatAbsolute(state.batteryTempC)} ${state.unit.symbol}"
    } else {
        "--"
    }
    val powerVal = if (state.selfHeatPowerW.isFinite()) {
        String.format(Locale.US, "%.2f W", state.selfHeatPowerW)
    } else {
        "--"
    }
    val carrierLabel = when {
        state.acousticStatus == AcousticInterferometerEngine.Status.LOCKED && state.windDetected -> "CARRIER · WIND"
        state.acousticStatus == AcousticInterferometerEngine.Status.LOCKED && state.multipathDetected -> "CARRIER · ECHO"
        state.acousticStatus == AcousticInterferometerEngine.Status.LOCKED &&
            state.acousticCaptureMode == AcousticInterferometerEngine.CaptureMode.DUAL_MIC -> {
            if (state.chirpBand == ChirpBand.WIDE) "WIDE · 2M" else "FMCW · 2M"
        }
        else -> "CARRIER · SNR"
    }
    val (carrierVal, carrierColor) = when (state.acousticStatus) {
        AcousticInterferometerEngine.Status.HEADPHONES_BLOCKED -> "HP LOCK" to ThermoColors.WarmingAmber
        AcousticInterferometerEngine.Status.PERMISSION_DENIED -> "NO MIC" to ThermoColors.WarmingCoral
        AcousticInterferometerEngine.Status.MUTED -> "MUTED" to ThermoColors.WarmingAmber
        AcousticInterferometerEngine.Status.AUDIO_FOCUS_DENIED -> "BUSY" to ThermoColors.WarmingAmber
        AcousticInterferometerEngine.Status.ERROR -> "ERR" to ThermoColors.WarmingCoral
        AcousticInterferometerEngine.Status.SWEEPING -> "SWEEP" to ThermoColors.CoolingCyan
        AcousticInterferometerEngine.Status.SETTLING -> "SETTLE" to ThermoColors.WarmingAmber
        AcousticInterferometerEngine.Status.IDLE -> "OFF" to ThermoColors.TextMuted
        AcousticInterferometerEngine.Status.LOCKED -> {
            val fKhz = state.carrierFreqHz / 1000.0
            when {
                state.windDetected -> {
                    if (state.snrDb.isFinite()) {
                        String.format(Locale.US, "WIND · %.0f dB", state.snrDb) to ThermoColors.WarmingAmber
                    } else {
                        "WIND" to ThermoColors.WarmingAmber
                    }
                }
                state.multipathDetected -> "ECHO · HOLD" to ThermoColors.WarmingAmber
                state.acousticCaptureMode == AcousticInterferometerEngine.CaptureMode.DUAL_MIC &&
                    state.beatFreqHz.isFinite() -> {
                    val text = if (state.snrDb.isFinite()) {
                        String.format(Locale.US, "%.1f Hz · %.0f dB", state.beatFreqHz, state.snrDb)
                    } else {
                        String.format(Locale.US, "%.1f Hz · --", state.beatFreqHz)
                    }
                    text to ThermoColors.TextPrimary
                }
                else -> {
                    val text = if (state.snrDb.isFinite()) {
                        String.format(Locale.US, "%.1f kHz · %.0f dB", fKhz, state.snrDb)
                    } else {
                        String.format(Locale.US, "%.1f kHz · --", fKhz)
                    }
                    text to ThermoColors.TextPrimary
                }
            }
        }
    }
    val imuVal = if (state.imuVariance.isFinite()) {
        String.format(Locale.US, "%.4f", state.imuVariance)
    } else {
        "--"
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricCell("T_BATT", battVal, Modifier.weight(1f))
            MetricCell("P_SELF", powerVal, Modifier.weight(1f))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricCell(carrierLabel, carrierVal, Modifier.weight(1f), valueColor = carrierColor)
            MetricCell("IMU VAR", imuVal, Modifier.weight(1f))
        }
    }
}

@Composable
private fun MetricCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = ThermoColors.TextPrimary
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(ThermoColors.Surface)
            .border(1.dp, ThermoColors.Border, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = label,
            style = ThermoTypography.MetricLabel,
            color = ThermoColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            style = ThermoTypography.MetricValue,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun BottomControlBar(
    acousticEnabled: Boolean,
    onZero: () -> Unit,
    onSweep: () -> Unit,
    onToggleAcoustic: () -> Unit,
    onExportCsv: () -> Unit,
    isRecording: Boolean,
    recordingSec: Int,
    recordingReady: Boolean,
    onRecord: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        ActionButton(
            label = "ZERO",
            contentDesc = "Zero calibrate delta temperature",
            accent = null,
            onClick = onZero,
            modifier = Modifier.weight(1f)
        )
        ActionButton(
            label = "SWEEP",
            contentDesc = "Run ultrasonic carrier frequency sweep",
            accent = null,
            onClick = onSweep,
            modifier = Modifier.weight(1f)
        )
        ActionButton(
            label = if (acousticEnabled) "AC ON" else "AC OFF",
            contentDesc = if (acousticEnabled) "Disable acoustic sensor" else "Enable acoustic sensor",
            accent = if (acousticEnabled) ThermoColors.CoolingCyan else null,
            onClick = onToggleAcoustic,
            modifier = Modifier.weight(1.1f)
        )
        ActionButton(
            label = when {
                isRecording -> "STOP $recordingSec"
                recordingReady -> "REC ✓"
                else -> "REC"
            },
            contentDesc = when {
                isRecording -> "Stop recording, $recordingSec seconds recorded"
                recordingReady -> "Send the finished recording or start a new one"
                else -> "Record 14 to 21 kilohertz sound only, without speech"
            },
            accent = when {
                isRecording -> ThermoColors.WarmingAmber
                recordingReady -> ThermoColors.ActiveEmerald
                else -> null
            },
            onClick = onRecord,
            modifier = Modifier.weight(1.1f),
            enabled = acousticEnabled || isRecording || recordingReady
        )
        ActionButton(
            label = "CSV",
            contentDesc = "Export telemetry CSV log",
            accent = null,
            onClick = onExportCsv,
            modifier = Modifier.weight(0.8f)
        )
    }
}

@Composable
private fun RecordingDialog(
    seconds: Int,
    canRecord: Boolean,
    onSend: () -> Unit,
    onNew: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ThermoColors.Surface)
                .border(1.dp, ThermoColors.Border, RoundedCornerShape(12.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "RECORDING",
                    style = ThermoTypography.BrandTitle,
                    color = ThermoColors.TextPrimary
                )
                Text(
                    text = "$seconds S · 14-21 KHZ ONLY · NO SPEECH",
                    style = ThermoTypography.Pill,
                    color = ThermoColors.TextSecondary
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ActionButton(
                    label = "SEND",
                    contentDesc = "Send the recording",
                    accent = ThermoColors.ActiveEmerald,
                    onClick = onSend,
                    modifier = Modifier.weight(1f)
                )
                ActionButton(
                    label = "NEW REC",
                    contentDesc = "Discard this recording and start a new one",
                    accent = null,
                    enabled = canRecord,
                    onClick = onNew,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun ActionButton(
    label: String,
    contentDesc: String,
    accent: Color?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val bg = accent?.copy(alpha = 0.14f) ?: ThermoColors.Surface
    val border = accent?.copy(alpha = 0.65f) ?: ThermoColors.Border
    val fg = accent ?: ThermoColors.TextPrimary

    Box(
        modifier = modifier
            .height(48.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(10.dp))
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .semantics {
                contentDescription = contentDesc
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = ThermoTypography.ButtonLabel,
            color = fg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DeviceProfileDialog(
    selectedProfile: DeviceHardwareProfile,
    profiles: List<DeviceHardwareProfile>,
    syncStatus: CatalogSyncStatus,
    onSync: () -> Unit,
    onSelect: (DeviceHardwareProfile) -> Unit,
    onDismiss: () -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(profiles, query) {
        val tokens = query.trim().lowercase(Locale.US).split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) {
            profiles
        } else {
            profiles.filter { p ->
                tokens.all { p.searchHaystack.contains(it) }
            }
        }
    }

    val syncLabel = when (syncStatus) {
        CatalogSyncStatus.SYNCING -> "SYNCING..."
        CatalogSyncStatus.SYNCED -> "${profiles.size} SYNCED"
        CatalogSyncStatus.OFFLINE -> "OFFLINE · RETRY"
        CatalogSyncStatus.LOCAL -> "SYNC GITHUB"
    }
    val syncColor = when (syncStatus) {
        CatalogSyncStatus.SYNCING -> ThermoColors.WarmingAmber
        CatalogSyncStatus.SYNCED -> ThermoColors.ActiveEmerald
        CatalogSyncStatus.OFFLINE -> ThermoColors.WarmingAmber
        CatalogSyncStatus.LOCAL -> ThermoColors.CoolingCyan
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ThermoColors.Surface)
                .border(1.dp, ThermoColors.Border, RoundedCornerShape(12.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "DEVICE MODEL",
                        style = ThermoTypography.BrandTitle,
                        color = ThermoColors.TextPrimary
                    )
                    Text(
                        text = selectedProfile.specSummary,
                        style = ThermoTypography.Pill,
                        color = ThermoColors.ActiveEmerald,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(
                                enabled = syncStatus != CatalogSyncStatus.SYNCING,
                                role = Role.Button,
                                onClickLabel = "Sync phone catalog from GitHub",
                                onClick = onSync
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(syncColor.copy(alpha = 0.12f))
                                .border(1.dp, syncColor.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = syncLabel,
                                style = ThermoTypography.Pill,
                                color = syncColor,
                                maxLines = 1
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(
                                role = Role.Button,
                                onClickLabel = "Close device picker",
                                onClick = onDismiss
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "×",
                            style = ThermoTypography.MetricValue,
                            color = ThermoColors.TextSecondary
                        )
                    }
                }
            }

            // Minimalist search bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(ThermoColors.Background)
                    .border(1.dp, ThermoColors.Border, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text(
                            text = "SEARCH ${profiles.size} MODELS...",
                            style = ThermoTypography.Pill,
                            color = ThermoColors.TextMuted
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = ThermoTypography.MetricValue.copy(color = ThermoColors.TextPrimary),
                        cursorBrush = SolidColor(ThermoColors.CoolingCyan),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (query.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clickable(
                                role = Role.Button,
                                onClickLabel = "Clear search",
                                onClick = { query = "" }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "×",
                            style = ThermoTypography.MetricValue,
                            color = ThermoColors.TextSecondary
                        )
                    }
                }
            }

            val catalogOrigin = if (profiles.size > DeviceHardwareCatalog.builtInProfiles.size) {
                "GITHUB CATALOG"
            } else {
                "BUILT-IN CATALOG"
            }
            Text(
                text = if (query.isBlank()) {
                    "${profiles.size} MODELS · $catalogOrigin"
                } else {
                    "${filtered.size} MATCHES"
                },
                style = ThermoTypography.Pill,
                color = ThermoColors.TextMuted
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(filtered, key = { it.id }) { profile ->
                    val isSelected = profile.id == selectedProfile.id
                    val border = if (isSelected) ThermoColors.ActiveEmerald.copy(alpha = 0.65f) else ThermoColors.Border
                    val bg = if (isSelected) ThermoColors.ActiveEmerald.copy(alpha = 0.12f) else ThermoColors.SurfaceElevated
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(bg)
                            .border(1.dp, border, RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button, onClick = { onSelect(profile) })
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = profile.displayName,
                                style = ThermoTypography.MetricValue,
                                color = if (isSelected) ThermoColors.ActiveEmerald else ThermoColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = profile.specSummary,
                                style = ThermoTypography.Pill,
                                color = ThermoColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = profile.brand.uppercase(Locale.US),
                            style = ThermoTypography.Pill,
                            color = ThermoColors.TextMuted
                        )
                    }
                }
            }
        }
    }
}
