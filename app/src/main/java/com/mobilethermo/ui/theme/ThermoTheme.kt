package com.mobilethermo.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object ThermoColors {
    val Background = Color(0xFF0B0F14)
    val Surface = Color(0xFF131A22)
    val SurfaceElevated = Color(0xFF1A232E)
    val Border = Color(0xFF233040)
    val GridLine = Color(0xFF1D2835)
    val ZeroLine = Color(0xFF334457)

    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF7B8EA8)

    val NeutralWhite = Color(0xFFF8FAFC)
    val CoolingCyan = Color(0xFF38BDF8)
    val WarmingAmber = Color(0xFFF59E0B)
    val WarmingCoral = Color(0xFFFB7185)
    val ActiveEmerald = Color(0xFF10B981)
    val SnrTrace = Color(0xFF818CF8)
}

object ThermoTypography {
    val BrandTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        letterSpacing = 1.6.sp
    )
    val HeroDelta = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 54.sp,
        lineHeight = 58.sp,
        fontFeatureSettings = "tnum"
    )
    val HeroUnit = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 20.sp,
        fontFeatureSettings = "tnum"
    )
    val MetricLabel = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        letterSpacing = 0.9.sp
    )
    val MetricValue = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        fontFeatureSettings = "tnum"
    )
    val AxisLabel = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 10.sp,
        fontFeatureSettings = "tnum"
    )
    val Pill = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        letterSpacing = 0.7.sp,
        fontFeatureSettings = "tnum"
    )
    val ButtonLabel = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        letterSpacing = 0.9.sp
    )
}

private val DarkColorScheme = darkColorScheme(
    primary = ThermoColors.CoolingCyan,
    secondary = ThermoColors.ActiveEmerald,
    background = ThermoColors.Background,
    surface = ThermoColors.Surface,
    onBackground = ThermoColors.TextPrimary,
    onSurface = ThermoColors.TextPrimary
)

@Composable
fun ThermoTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        content = content
    )
}
