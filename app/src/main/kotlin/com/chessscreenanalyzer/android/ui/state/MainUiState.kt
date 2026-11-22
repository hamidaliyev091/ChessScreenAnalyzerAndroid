package com.chessscreenanalyzer.android.ui.state

import com.chessscreenanalyzer.android.core.engine.ThermalGovernor
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.OemFamily
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.model.TelemetrySnapshot
import com.chessscreenanalyzer.android.platform.OemGuidanceProvider
import com.chessscreenanalyzer.android.platform.OemGuidanceSpec

data class PermissionReadiness(
    val notificationsGranted: Boolean = false,
    val overlayGranted: Boolean = false,
    val batteryUnrestricted: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val accessibilityEnabledInSettings: Boolean = false,
    val projectionActive: Boolean = false,
) {
    val coreOverlayReady: Boolean
        get() = notificationsGranted && overlayGranted && projectionActive
}

enum class AppDestination {
    DASHBOARD,
    SETTINGS,
    ONBOARDING,
}

enum class SettingsTab(val title: String) {
    ENGINE("Engine"),
    VISION("Vision"),
    OVERLAY("Overlay"),
    AUTOCLICK("Autoclick"),
}

enum class LogFilter(val label: String) {
    ALL("All"),
    INFO("Info"),
    WARN("Warn"),
    ERROR("Error"),
    ENGINE("Engine"),
}

data class MainUiState(
    val destination: AppDestination = AppDestination.DASHBOARD,
    val settingsTab: SettingsTab = SettingsTab.ENGINE,
    val telemetry: TelemetrySnapshot = TelemetrySnapshot(),
    val config: ChessConfig = ChessConfig(),
    val boardRegion: ScreenRect? = null,
    val analysisResult: AnalysisResult? = null,
    val displayOrientationOverride: BoardOrientation? = null,
    val logs: List<String> = emptyList(),
    val logConsoleOpen: Boolean = false,
    val logFilter: LogFilter = LogFilter.ALL,
    val permissions: PermissionReadiness = PermissionReadiness(),
    val oemGuidance: OemGuidanceSpec = OemGuidanceProvider.currentGuidance(),
    val previewOemFamily: OemFamily = oemGuidance.family,
    val modelsReady: Boolean = true,
    val missingModelFiles: List<String> = emptyList(),
    val isSlimFlavor: Boolean = false,
    val maxEngineCores: Int = ThermalGovernor.maxAllowedThreads(),
    val flagSecureMode: FlagSecureMode = FlagSecureMode.UNKNOWN,
    val singleAppDetected: Boolean = false,
    val thermalWarning: String? = null,
    val hudVisible: Boolean = false,
    val toastMessage: String? = null,
) {
    val effectivePreviewOrientation: BoardOrientation
        get() = displayOrientationOverride ?: when (config.orientation) {
            BoardOrientation.AUTO -> telemetry.resolvedOrientation
            else -> config.orientation
        }
}
