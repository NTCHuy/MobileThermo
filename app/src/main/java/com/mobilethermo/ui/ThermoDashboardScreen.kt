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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.mobilethermo.engine.AcousticInterferometerEngine
import com.mobilethermo.ui.theme.ThermoColors
import com.mobilethermo.ui.theme.ThermoTypography
import java.util.Locale
import kotlin.math.abs

enum class TemperatureUnit(val symbol: String) {
    CELSIUS("°C"),
    FAHRENHEIT("°F");

    fun formatDelta(deltaC: Double): String {
        if (!deltaC.isFinite()) return "--"
        val value = if (this == CELSIUS) deltaC else deltaC * 9.0 / 5.0
        return String.format(Locale.US, "%+.2f", value)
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
    val thermalRcActive: Boolean = false,
    val hwThermActive: Boolean = false,
    val batteryTempC: Double = Double.NaN,
    val selfHeatPowerW: Double = Double.NaN,
    val carrierFreqHz: Double = 18_000.0,
    val snrDb: Double = Double.NaN,
    val imuVariance: Double = Double.NaN,
    val samples: List<WaveformPoint> = emptyList()
)

@Composable
fun ThermoDashboardScreen(
    state: ThermoUiState,
    onToggleUnit: () -> Unit,
    onZero: () -> Unit,
    onSweep: () -> Unit,
    onAcousticToggle: (Boolean) -> Unit,
    onAcousticDenied: () -> Unit,
    onExportCsv: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var pendingSweep by rememberSaveable { mutableStateOf<Boolean?>(null) }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val wasSweep = pendingSweep == true
        pendingSweep = null
        if (granted) {
            if (wasSweep) onSweep() else onAcousticToggle(true)
        } else {
            onAcousticDenied()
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
            pendingSweep = true
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ThermoColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TopStatusBar(
            state = state,
            onToggleUnit = onToggleUnit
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
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        DualTraceWaveformCard(
                            samples = state.samples,
                            unit = state.unit
                        )
                    }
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
            onExportCsv = onExportCsv
        )
    }
}

@Composable
private fun TopStatusBar(
    state: ThermoUiState,
    onToggleUnit: () -> Unit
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
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ChannelPill(
                label = "ACOUSTIC",
                active = state.acousticActive,
                activeColor = ThermoColors.CoolingCyan
            )
            ChannelPill(
                label = "THERMAL-RC",
                active = state.thermalRcActive,
                activeColor = ThermoColors.ActiveEmerald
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
            Text(
                text = "CONF ${state.confidence}%",
                style = ThermoTypography.Pill,
                color = ThermoColors.TextSecondary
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
            color = ThermoColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        val confFrac = (state.confidence.coerceIn(0, 100)) / 100f
        val barColor = when {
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
                    contentDescription = "Confidence ${state.confidence} percent"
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
    val (carrierVal, carrierColor) = when (state.acousticStatus) {
        AcousticInterferometerEngine.Status.HEADPHONES_BLOCKED -> "HP LOCK" to ThermoColors.WarmingAmber
        AcousticInterferometerEngine.Status.PERMISSION_DENIED -> "NO MIC" to ThermoColors.WarmingCoral
        AcousticInterferometerEngine.Status.MUTED -> "MUTED" to ThermoColors.WarmingAmber
        AcousticInterferometerEngine.Status.ERROR -> "ERR" to ThermoColors.WarmingCoral
        AcousticInterferometerEngine.Status.SWEEPING -> "SWEEP" to ThermoColors.CoolingCyan
        AcousticInterferometerEngine.Status.SETTLING -> "SETTLE" to ThermoColors.WarmingAmber
        AcousticInterferometerEngine.Status.IDLE -> "OFF" to ThermoColors.TextMuted
        AcousticInterferometerEngine.Status.LOCKED -> {
            val fKhz = state.carrierFreqHz / 1000.0
            val text = if (state.snrDb.isFinite()) {
                String.format(Locale.US, "%.1f kHz · %.0f dB", fKhz, state.snrDb)
            } else {
                String.format(Locale.US, "%.1f kHz · --", fKhz)
            }
            text to ThermoColors.TextPrimary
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
            MetricCell("CARRIER · SNR", carrierVal, Modifier.weight(1f), valueColor = carrierColor)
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
    onExportCsv: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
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
            label = "CSV",
            contentDesc = "Export telemetry CSV log",
            accent = null,
            onClick = onExportCsv,
            modifier = Modifier.weight(0.9f)
        )
    }
}

@Composable
private fun ActionButton(
    label: String,
    contentDesc: String,
    accent: Color?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bg = accent?.copy(alpha = 0.14f) ?: ThermoColors.Surface
    val border = accent?.copy(alpha = 0.65f) ?: ThermoColors.Border
    val fg = accent ?: ThermoColors.TextPrimary

    Box(
        modifier = modifier
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(10.dp))
            .clickable(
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
