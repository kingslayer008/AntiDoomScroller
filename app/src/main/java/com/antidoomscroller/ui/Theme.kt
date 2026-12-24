package com.antidoomscroller.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Ink = Color(0xFF0B100E)
val InkDeep = Color(0xFF070B09)
val InkGlow = Color(0xFF101B16)
val Surface1 = Color(0xFF141D19)
val Surface2 = Color(0xFF1B2822)
val Surface3 = Color(0xFF22332B)
val BorderSoft = Color(0x14FFFFFF)
val BorderStrong = Color(0x2EFFFFFF)
val Accent = Color(0xFFC8F169)
val AccentInk = Color(0xFF142008)
val TextPrimary = Color(0xFFF3F6F1)
val TextMuted = Color(0xFF94A39B)
val TextFaint = Color(0xFF64736C)
val Warn = Color(0xFFFFB86B)
val Danger = Color(0xFFFF7D7D)
val Sky = Color(0xFF8AD7FF)

val CardShape = RoundedCornerShape(24.dp)
val ControlShape = RoundedCornerShape(18.dp)
val PillShape = RoundedCornerShape(50)

private val AntiDoomColors = darkColorScheme(
    primary = Accent,
    onPrimary = AccentInk,
    primaryContainer = Accent.copy(alpha = 0.16f),
    onPrimaryContainer = Accent,
    secondary = Accent,
    onSecondary = AccentInk,
    secondaryContainer = Surface2,
    onSecondaryContainer = TextPrimary,
    tertiary = Sky,
    onTertiary = Ink,
    background = Ink,
    onBackground = TextPrimary,
    surface = Surface1,
    onSurface = TextPrimary,
    surfaceVariant = Surface2,
    onSurfaceVariant = TextMuted,
    outline = Color(0xFF34443C),
    outlineVariant = BorderSoft,
    error = Danger,
    onError = Ink,
    errorContainer = Color(0xFF3B1D1D),
    onErrorContainer = Color(0xFFFFC9C9),
    scrim = Color(0xCC000000),
)

private val AntiDoomType = Typography(
    displayLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 46.sp,
        lineHeight = 48.sp,
        letterSpacing = (-1.6).sp,
    ),
    displayMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 36.sp,
        lineHeight = 38.sp,
        letterSpacing = (-1.1).sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.7).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 25.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.4).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 21.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 18.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.3.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        letterSpacing = 1.3.sp,
    ),
)

private val AntiDoomShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

@Composable
fun AntiDoomTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AntiDoomColors,
        typography = AntiDoomType,
        shapes = AntiDoomShapes,
        content = content,
    )
}
