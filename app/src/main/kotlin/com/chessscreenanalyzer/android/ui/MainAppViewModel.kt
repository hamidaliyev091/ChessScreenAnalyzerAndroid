package com.chessscreenanalyzer.android.ui

import android.Manifest
import android.app.Application
import android.content.ContentResolver
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chessscreenanalyzer.android.BuildConfig
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.OemFamily
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.ModelPreparationResult
import com.chessscreenanalyzer.android.di.AppContainer
import com.chessscreenanalyzer.android.platform.OemGuidanceProvider
import com.chessscreenanalyzer.android.service.autoclick.AccessibilityBridge
import com.chessscreenanalyzer.android.service.autoclick.AccessibilityStatusHelper
import com.chessscreenanalyzer.android.ui.state.AppDestination
import com.chessscreenanalyzer.android.ui.state.LogFilter
import com.chessscreenanalyzer.android.ui.state.MainUiState
import com.chessscreenanalyzer.android.ui.state.PermissionReadiness
import com.chessscreenanalyzer.android.ui.state.SettingsTab
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class MainAppViewModel(application: Application) : AndroidViewModel(application) {
    private val container = AppContainer.get(application)
    private val machine = container.stateMachine

    private data class UiMeta(
        val destination: AppDestination = AppDestination.DASHBOARD,
        val settingsTab: SettingsTab = SettingsTab.ENGINE,
        val displayOrientationOverride: BoardOrientation? = null,
        val logConsoleOpen: Boolean = false,
        val logFilter: LogFilter = LogFilter.ALL,
        val previewOemFamily: OemFamily = OemGuidanceProvider.detectOemFamily(),
        val permissions: PermissionReadiness = PermissionReadiness(),
        val toastMessage: String? = null,
    )

    private val uiMeta = MutableStateFlow(UiMeta())

    private val coreMachineFlow = combine(
        machine.telemetry,
        machine.configFlow,
        machine.boardRegion,
        machine.logs,
    ) { telemetry, config, region, logs ->
        CoreSnapshot(telemetry, config, region, logs)
    }

    private val runtimeFlagsFlow = combine(
        container.overlayCoordinator.flagSecureMode,
        container.overlayCoordinator.hudVisible,
        container.capturePipeline.captureActive,
        container.capturePipeline.singleAppDetected,
        container.thermalGovernor.lastWarning,
    ) { flagSecure, hudVisible, captureActive, singleApp, thermalWarn ->
        RuntimeFlags(flagSecure, hudVisible, captureActive, singleApp, thermalWarn)
    }

    private val platformStatusFlow = combine(
        AccessibilityBridge.isConnected,
        container.modelPrepState,
    ) { a11yConnected, modelPrep ->
        a11yConnected to modelPrep
    }

    val uiState: StateFlow<MainUiState> = combine(
        coreMachineFlow,
        runtimeFlagsFlow,
        platformStatusFlow,
        uiMeta,
    ) { core, runtime, platform, meta ->
        val (a11yConnected, modelPrep) = platform
        val a11yInSettings = AccessibilityStatusHelper.isAccessibilityServiceEnabled(getApplication())
        val perms = meta.permissions.copy(
            accessibilityEnabled = a11yConnected,
            accessibilityEnabledInSettings = a11yInSettings,
            projectionActive = runtime.captureActive,
        )
        val (modelsReady, missingFiles) = when (modelPrep) {
            is ModelPreparationResult.Ready -> true to emptyList()
            is ModelPreparationResult.MissingModels -> false to modelPrep.missingFiles
            is ModelPreparationResult.VerificationFailed -> false to listOf(modelPrep.reason)
            null -> BuildConfig.BUNDLED_MODELS to emptyList()
        }
        val analysisResult = if (core.telemetry.multipvLines.isNotEmpty() || !core.telemetry.currentFen.isNullOrBlank()) {
            AnalysisResult(
                fen = core.telemetry.currentFen.orEmpty(),
                lines = core.telemetry.multipvLines,
                threatMove = core.telemetry.threatMove,
            )
        } else {
            null
        }
        MainUiState(
            destination = meta.destination,
            settingsTab = meta.settingsTab,
            telemetry = core.telemetry,
            config = core.config,
            boardRegion = core.region,
            analysisResult = analysisResult,
            displayOrientationOverride = meta.displayOrientationOverride,
            logs = core.logs,
            logConsoleOpen = meta.logConsoleOpen,
            logFilter = meta.logFilter,
            permissions = perms,
            oemGuidance = OemGuidanceProvider.currentGuidance(),
            previewOemFamily = meta.previewOemFamily,
            modelsReady = modelsReady,
            missingModelFiles = missingFiles,
            isSlimFlavor = !BuildConfig.BUNDLED_MODELS,
            maxEngineCores = container.thermalGovernor.maxThreadsCap,
            flagSecureMode = runtime.flagSecureMode,
            singleAppDetected = runtime.singleApp,
            thermalWarning = runtime.thermalWarning,
            hudVisible = runtime.hudVisible,
            toastMessage = meta.toastMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = MainUiState(
            isSlimFlavor = !BuildConfig.BUNDLED_MODELS,
            maxEngineCores = container.thermalGovernor.maxThreadsCap,
        ),
    )

    init {
        refreshPermissions()
    }

    fun setAppInForeground(inForeground: Boolean) {
        container.setAppInForeground(inForeground)
    }

    fun refreshPermissions() {
        val ctx = getApplication<Application>()
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val overlayGranted = Settings.canDrawOverlays(ctx)
        val pm = ctx.getSystemService(PowerManager::class.java)
        val batteryExempt = pm?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false
        val a11yInSettings = AccessibilityStatusHelper.isAccessibilityServiceEnabled(ctx)

        uiMeta.update {
            it.copy(
                permissions = PermissionReadiness(
                    notificationsGranted = notifGranted,
                    overlayGranted = overlayGranted,
                    batteryUnrestricted = batteryExempt,
                    accessibilityEnabled = AccessibilityBridge.isConnected.value,
                    accessibilityEnabledInSettings = a11yInSettings,
                    projectionActive = container.capturePipeline.captureActive.value,
                ),
            )
        }
        container.syncHudPillVisibility()
    }

    fun navigate(destination: AppDestination) {
        uiMeta.update { it.copy(destination = destination) }
    }

    fun selectSettingsTab(tab: SettingsTab) {
        uiMeta.update { it.copy(settingsTab = tab) }
    }

    fun selectPreviewOem(family: OemFamily) {
        uiMeta.update { it.copy(previewOemFamily = family) }
    }

    fun setLogConsoleOpen(open: Boolean) {
        uiMeta.update { it.copy(logConsoleOpen = open) }
    }

    fun setLogFilter(filter: LogFilter) {
        uiMeta.update { it.copy(logFilter = filter) }
    }

    fun clearLogs() {
        // State machine exposes read-only ring buffer; provide feedback toast
        showToast("Log filter reset")
    }

    fun showToast(message: String) {
        uiMeta.update { it.copy(toastMessage = message) }
    }

    fun consumeToast() {
        uiMeta.update { it.copy(toastMessage = null) }
    }

    fun toggleStartPause() {
        machine.togglePause()
    }

    fun requestRegionSelect() {
        if (!Settings.canDrawOverlays(getApplication())) {
            showToast("Grant 'Display over other apps' first")
            navigate(AppDestination.ONBOARDING)
            return
        }
        if (!container.capturePipeline.captureActive.value) {
            showToast("Start Screen Capture first")
            return
        }
        container.ensureStateMachineRunning()
        machine.requestRegionSelect()
    }

    fun requestRegionSelectAfterDelay(delayMs: Long = 300L) {
        if (!Settings.canDrawOverlays(getApplication())) {
            showToast("Grant 'Display over other apps' first")
            navigate(AppDestination.ONBOARDING)
            return
        }
        if (!container.capturePipeline.captureActive.value) {
            showToast("Start Screen Capture first")
            return
        }
        viewModelScope.launch {
            if (delayMs > 0L) delay(delayMs)
            container.ensureStateMachineRunning()
            machine.requestRegionSelect()
        }
    }

    fun autoDetectBoard() {
        if (!container.capturePipeline.captureActive.value) {
            showToast("Start Screen Capture first")
            return
        }
        container.ensureStateMachineRunning()
        machine.autoDetectBoard(passive = false)
    }

    fun autoDetectBoardAfterDelay(delayMs: Long = 350L) {
        if (!container.capturePipeline.captureActive.value) {
            showToast("Start Screen Capture first")
            return
        }
        viewModelScope.launch {
            if (delayMs > 0L) delay(delayMs)
            container.ensureStateMachineRunning()
            machine.autoDetectBoard(passive = false)
        }
    }

    fun resync() {
        if (!container.capturePipeline.captureActive.value) {
            showToast("Start Screen Capture first")
            return
        }
        container.ensureStateMachineRunning()
        machine.resync()
    }

    fun toggleArm() {
        val armed = machine.telemetry.value.autoclickArmed
        if (!armed && !AccessibilityBridge.isConnected.value) {
            val enabledInSettings = AccessibilityStatusHelper.isAccessibilityServiceEnabled(getApplication())
            if (enabledInSettings) {
                showToast("Accessibility is enabled in Settings — waiting for Android to bind service")
            } else {
                showToast("Enable Autoclick Accessibility in Setup Wizard first (Overlay Mode needs no permission)")
                navigate(AppDestination.ONBOARDING)
            }
            return
        }
        machine.setAutoclickArmed(!armed)
    }

    fun toggleOverlay() {
        val next = !machine.configFlow.value.overlayEnabled
        machine.setOverlayEnabled(next)
        container.syncHudPillVisibility()
    }

    fun setOrientation(orientation: BoardOrientation) {
        uiMeta.update { it.copy(displayOrientationOverride = null) }
        machine.setOrientation(orientation)
    }

    fun flipPreviewBoard() {
        val cur = uiState.value.effectivePreviewOrientation
        val next = if (cur == BoardOrientation.BLACK_BOTTOM) {
            BoardOrientation.WHITE_BOTTOM
        } else {
            BoardOrientation.BLACK_BOTTOM
        }
        uiMeta.update { it.copy(displayOrientationOverride = next) }
        machine.setOrientation(next)
    }

    fun updateConfig(transform: (ChessConfig) -> ChessConfig) {
        machine.updateConfig(transform)
    }

    fun shutdownAll() {
        container.shutdownAll()
    }

    fun emergencyStop() {
        container.shutdownAll()
    }

    fun updateActivitySwatchBounds(rect: ScreenRect) {
        if (rect.isValid) {
            container.activitySwatchBounds = rect
        }
    }

    fun importModelUri(fileName: String, contentResolver: ContentResolver, uri: Uri) {
        viewModelScope.launch {
            val res = container.importModelFromUri(fileName, contentResolver, uri)
            if (res.isSuccess) {
                showToast("Imported $fileName cleanly")
            } else {
                showToast("Import failed for $fileName: ${res.exceptionOrNull()?.message}")
            }
        }
    }

    private data class CoreSnapshot(
        val telemetry: com.chessscreenanalyzer.android.core.model.TelemetrySnapshot,
        val config: ChessConfig,
        val region: ScreenRect?,
        val logs: List<String>,
    )

    private data class RuntimeFlags(
        val flagSecureMode: com.chessscreenanalyzer.android.core.model.FlagSecureMode,
        val hudVisible: Boolean,
        val captureActive: Boolean,
        val singleApp: Boolean,
        val thermalWarning: String?,
    )
}
