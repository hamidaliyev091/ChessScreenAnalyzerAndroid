package com.chessscreenanalyzer.android.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import com.chessscreenanalyzer.android.core.model.AppThemeMode

object AppTheme {
    val colors: AppSemanticColors
        @Composable
        get() = LocalAppSemanticColors.current
}

@Composable
fun resolveIsDarkTheme(themeMode: AppThemeMode): Boolean = when (themeMode) {
    AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    AppThemeMode.LIGHT -> false
    AppThemeMode.DARK -> true
}

@Composable
fun ChessAnalyzerTheme(
    themeMode: AppThemeMode = AppThemeMode.LIGHT,
    content: @Composable () -> Unit,
) {
    val isDark = resolveIsDarkTheme(themeMode)
    val semanticColors = if (isDark) DarkSemanticColors else LightSemanticColors
    val colorScheme = if (isDark) GruvboxDarkColorScheme else GruvboxLightColorScheme

    CompositionLocalProvider(LocalAppSemanticColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = ChessTypography,
            content = content,
        )
    }
}
