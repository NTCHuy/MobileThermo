package com.mobilethermo.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.mobilethermo.ui.theme.ThermoColors
import com.mobilethermo.ui.theme.ThermoTypography
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

@Immutable
data class WaveformPoint(
    val timestampMs: Long,
    val deltaTC: Double,
    val snrDb: Double? = null
)

private val GRID_FRACTIONS = floatArrayOf(0.25f, 0.5f, 0.75f)

private data class WaveformStats(
    val visible: List<WaveformPoint>,
    val startTs: Long,
    val latestTs: Long,
    val maxAbs: Double,
    val snrMin: Double,
    val snrMax: Double,
    val hasSnr: Boolean
)

@Composable
fun DualTraceWaveformCard(
    samples: List<WaveformPoint>,
    unit: TemperatureUnit,
    modifier: Modifier = Modifier,
    windowMs: Long = 60_000L,
    fillHeight: Boolean = false
) {
    val stats = remember(samples, unit, windowMs) {
        val latestTs = samples.maxOfOrNull { it.timestampMs } ?: 0L
        val startTs = latestTs - windowMs
        val visible = ArrayList<WaveformPoint>(samples.size)
        var maxAbs = if (unit == TemperatureUnit.CELSIUS) 0.5 else 1.0
        var snrMin = 10.0
        var snrMax = 40.0
        var hasSnr = false

        for (p in samples) {
            if (p.timestampMs >= startTs) {
                visible.add(p)
                val v = if (unit == TemperatureUnit.CELSIUS) p.deltaTC else p.deltaTC * 9.0 / 5.0
                if (v.isFinite()) {
                    val a = abs(v) * 1.15
                    if (a > maxAbs) maxAbs = a
                }
                val s = p.snrDb
                if (s != null && s.isFinite()) {
                    if (!hasSnr) {
                        snrMin = minOf(10.0, s - 5.0)
                        snrMax = maxOf(40.0, s + 5.0)
                        hasSnr = true
                    } else {
                        if (s - 5.0 < snrMin) snrMin = s - 5.0
                        if (s + 5.0 > snrMax) snrMax = s + 5.0
                    }
                }
            }
        }
        WaveformStats(
            visible = visible,
            startTs = startTs,
            latestTs = latestTs,
            maxAbs = maxAbs,
            snrMin = snrMin,
            snrMax = snrMax,
            hasSnr = hasSnr
        )
    }

    val visible = stats.visible
    val startTs = stats.startTs
    val latestTs = stats.latestTs
    val maxAbs = stats.maxAbs
    val snrMin = stats.snrMin
    val snrMax = stats.snrMax
    val hasSnr = stats.hasSnr

    val deltaPath = remember { Path() }
    val fillPath = remember { Path() }
    val snrPath = remember { Path() }

    val lastFiniteDelta = visible.lastOrNull { it.deltaTC.isFinite() }?.deltaTC
    val traceColor = when {
        lastFiniteDelta == null -> ThermoColors.CoolingCyan
        abs(lastFiniteDelta) < 0.05 -> ThermoColors.NeutralWhite
        lastFiniteDelta > 0.0 -> ThermoColors.WarmingAmber
        else -> ThermoColors.CoolingCyan
    }

    val windowSec = (windowMs / 1000L).coerceAtLeast(1L)
    val latestDeltaText = visible.lastOrNull()?.let { unit.formatDelta(it.deltaTC) } ?: "--"
    val latestSnrText = visible.lastOrNull()?.snrDb?.takeIf { it.isFinite() }
        ?.let { String.format(Locale.US, "%.0f dB", it) } ?: "--"

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(ThermoColors.Surface)
            .border(1.dp, ThermoColors.Border, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .semantics {
                contentDescription = "$windowSec second waveform plot, latest delta T $latestDeltaText ${unit.symbol}, SNR $latestSnrText"
            },
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LegendDot("ΔT", traceColor)
                LegendDot("SNR", ThermoColors.SnrTrace)
            }
            Text(
                text = "${windowSec}s",
                style = ThermoTypography.AxisLabel,
                color = ThermoColors.TextMuted
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (fillHeight) Modifier.weight(1f) else Modifier.height(160.dp)),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Column(
                modifier = Modifier
                    .width(48.dp)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End
            ) {
                Text(
                    text = String.format(Locale.US, "+%.2f", maxAbs),
                    style = ThermoTypography.AxisLabel,
                    color = ThermoColors.TextMuted,
                    maxLines = 1
                )
                Text(
                    text = "0.00",
                    style = ThermoTypography.AxisLabel,
                    color = ThermoColors.TextSecondary,
                    maxLines = 1
                )
                Text(
                    text = String.format(Locale.US, "-%.2f", maxAbs),
                    style = ThermoTypography.AxisLabel,
                    color = ThermoColors.TextMuted,
                    maxLines = 1
                )
            }

            Canvas(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(vertical = 6.dp)
            ) {
                val w = size.width
                val h = size.height
                val midY = h / 2f

                // Gridlines aligned to +50%, 0%, -50% of maxAbs
                for (frac in GRID_FRACTIONS) {
                    val y = h * frac
                    drawLine(
                        color = if (frac == 0.5f) ThermoColors.ZeroLine else ThermoColors.GridLine,
                        start = Offset(0f, y),
                        end = Offset(w, y),
                        strokeWidth = if (frac == 0.5f) 1.5f else 1f
                    )
                }

                if (visible.size < 2 || latestTs <= startTs) return@Canvas

                val spanMs = max(1L, windowMs).toFloat()
                deltaPath.reset()
                fillPath.reset()
                snrPath.reset()

                var inDeltaSeg = false
                var hasAnyDelta = false
                var segStartX = 0f
                var segLastX = 0f
                var inSnrSeg = false
                var hasAnySnr = false

                for (p in visible) {
                    val x = (((p.timestampMs - startTs).toFloat() / spanMs) * w).coerceIn(0f, w)
                    val v = if (unit == TemperatureUnit.CELSIUS) p.deltaTC else p.deltaTC * 9.0 / 5.0
                    if (v.isFinite()) {
                        val normY = (v / maxAbs).toFloat().coerceIn(-1f, 1f)
                        val y = midY - normY * midY
                        if (!inDeltaSeg) {
                            deltaPath.moveTo(x, y)
                            fillPath.moveTo(x, midY)
                            fillPath.lineTo(x, y)
                            segStartX = x
                            inDeltaSeg = true
                            hasAnyDelta = true
                        } else {
                            deltaPath.lineTo(x, y)
                            fillPath.lineTo(x, y)
                        }
                        segLastX = x
                    } else if (inDeltaSeg) {
                        fillPath.lineTo(segLastX, midY)
                        fillPath.lineTo(segStartX, midY)
                        fillPath.close()
                        inDeltaSeg = false
                    }

                    val s = p.snrDb
                    if (s != null && s.isFinite()) {
                        val snrSpan = max(1.0, snrMax - snrMin)
                        val sNorm = ((s - snrMin) / snrSpan).toFloat().coerceIn(0f, 1f)
                        val sy = h - (sNorm * h)
                        if (!inSnrSeg) {
                            snrPath.moveTo(x, sy)
                            inSnrSeg = true
                            hasAnySnr = true
                        } else {
                            snrPath.lineTo(x, sy)
                        }
                    } else {
                        inSnrSeg = false
                    }
                }

                if (inDeltaSeg) {
                    fillPath.lineTo(segLastX, midY)
                    fillPath.lineTo(segStartX, midY)
                    fillPath.close()
                }

                // SNR secondary trace
                if (hasAnySnr) {
                    drawPath(
                        path = snrPath,
                        color = ThermoColors.SnrTrace,
                        style = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round)
                    )
                }

                // Delta-T primary trace + symmetric zero-centered gradient fill
                if (hasAnyDelta) {
                    drawPath(
                        path = fillPath,
                        brush = Brush.verticalGradient(
                            0.0f to traceColor.copy(alpha = 0.22f),
                            0.5f to traceColor.copy(alpha = 0.02f),
                            1.0f to traceColor.copy(alpha = 0.22f),
                            startY = 0f,
                            endY = h
                        )
                    )
                    drawPath(
                        path = deltaPath,
                        color = traceColor,
                        style = Stroke(
                            width = 2.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )
                }
            }

            if (hasSnr) {
                Column(
                    modifier = Modifier
                        .width(34.dp)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.Start
                ) {
                    Text(
                        text = String.format(Locale.US, "%.0fdB", snrMax),
                        style = ThermoTypography.AxisLabel,
                        color = ThermoColors.SnrTrace,
                        maxLines = 1
                    )
                    Text(
                        text = String.format(Locale.US, "%.0fdB", snrMin),
                        style = ThermoTypography.AxisLabel,
                        color = ThermoColors.SnrTrace.copy(alpha = 0.90f),
                        maxLines = 1
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 54.dp, end = if (hasSnr) 40.dp else 0.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("-${windowSec}s", style = ThermoTypography.AxisLabel, color = ThermoColors.TextMuted)
            Text("-${windowSec / 2L}s", style = ThermoTypography.AxisLabel, color = ThermoColors.TextMuted)
            Text("0s", style = ThermoTypography.AxisLabel, color = ThermoColors.TextMuted)
        }
    }
}

@Composable
private fun LegendDot(label: String, color: androidx.compose.ui.graphics.Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(
            text = label,
            style = ThermoTypography.AxisLabel,
            color = ThermoColors.TextSecondary
        )
    }
}
