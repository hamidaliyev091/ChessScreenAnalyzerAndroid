package com.chessscreenanalyzer.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object MatteObsidianColors {
    val VoidBg = Color(0xFF0B0D11)
    val CardSurface = Color(0xFF12161E)
    val ElevatedCard = Color(0xFF181D27)
    val PillInput = Color(0xFF1E2430)
    val SubtleBorder = Color(0xFF2B3445)
    val TextPrimary = Color(0xFFEEF2F6)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)
    val Emerald = Color(0xFF10B981)
    val EmeraldDeep = Color(0xFF0F2922)
    val Sky = Color(0xFF38BDF8)
    val SkyDeep = Color(0xFF0B2133)
    val Violet = Color(0xFFA78BFA)
    val VioletDeep = Color(0xFF1E1633)
    val Amber = Color(0xFFF59E0B)
    val AmberDeep = Color(0xFF291C07)
    val Crimson = Color(0xFFF43F5E)
    val CrimsonDeep = Color(0xFF2A1118)
    val BoardLight = Color(0xFFC4CDD9)
    val BoardDark = Color(0xFF4A5668)
}

private val MatteDarkScheme = darkColorScheme(
    primary = MatteObsidianColors.Emerald,
    onPrimary = Color(0xFF041C13),
    primaryContainer = MatteObsidianColors.EmeraldDeep,
    onPrimaryContainer = Color(0xFF6EE7B7),
    secondary = MatteObsidianColors.Sky,
    onSecondary = Color(0xFF061B29),
    secondaryContainer = MatteObsidianColors.SkyDeep,
    onSecondaryContainer = Color(0xFF7DD3FC),
    tertiary = MatteObsidianColors.Violet,
    onTertiary = Color(0xFF180E33),
    tertiaryContainer = MatteObsidianColors.VioletDeep,
    onTertiaryContainer = Color(0xFFDDD6FE),
    background = MatteObsidianColors.VoidBg,
    onBackground = MatteObsidianColors.TextPrimary,
    surface = MatteObsidianColors.CardSurface,
    onSurface = MatteObsidianColors.TextPrimary,
    surfaceVariant = MatteObsidianColors.ElevatedCard,
    onSurfaceVariant = MatteObsidianColors.TextSecondary,
    outline = MatteObsidianColors.SubtleBorder,
    outlineVariant = MatteObsidianColors.PillInput,
    error = MatteObsidianColors.Crimson,
    onError = Color.White,
    errorContainer = MatteObsidianColors.CrimsonDeep,
    onErrorContainer = Color(0xFFFDA4AF),
)

val MatteTypography = Typography(
    titleLarge = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 18.sp,
        letterSpacing = 0.4.sp,
        color = MatteObsidianColors.TextPrimary,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 15.sp,
        letterSpacing = 0.3.sp,
        color = MatteObsidianColors.TextPrimary,
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        letterSpacing = 0.8.sp,
        color = MatteObsidianColors.TextSecondary,
    ),
    bodyMedium = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = MatteObsidianColors.TextPrimary,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = MatteObsidianColors.TextSecondary,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        color = MatteObsidianColors.TextSecondary,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        color = MatteObsidianColors.TextMuted,
    ),
)

@Composable
fun MatteObsidianTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MatteDarkScheme,
        typography = MatteTypography,
        content = content,
    )
}
