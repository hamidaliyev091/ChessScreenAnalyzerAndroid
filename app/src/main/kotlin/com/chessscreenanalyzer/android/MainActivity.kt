package com.chessscreenanalyzer.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.ModelManager
import com.chessscreenanalyzer.android.service.capture.CaptureConsentHelper
import com.chessscreenanalyzer.android.service.capture.CaptureForegroundService
import com.chessscreenanalyzer.android.ui.MainAppViewModel
import com.chessscreenanalyzer.android.ui.screens.DashboardActions
import com.chessscreenanalyzer.android.ui.screens.DashboardScreen
import com.chessscreenanalyzer.android.ui.screens.LogConsoleSheet
import com.chessscreenanalyzer.android.ui.screens.OnboardingActions
import com.chessscreenanalyzer.android.ui.screens.OnboardingWizardScreen
import com.chessscreenanalyzer.android.ui.screens.SettingsActions
import com.chessscreenanalyzer.android.ui.screens.SettingsScreen
import com.chessscreenanalyzer.android.ui.state.AppDestination
import com.chessscreenanalyzer.android.ui.state.MainUiState
import com.chessscreenanalyzer.android.ui.theme.AppTheme
import com.chessscreenanalyzer.android.ui.theme.ChessAnalyzerTheme
import com.chessscreenanalyzer.android.ui.theme.resolveIsDarkTheme
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val viewModel: MainAppViewModel by viewModels()

    private var pendingModelImportFile: String = ModelManager.BOARD_READER_FILE

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.refreshPermissions()
        viewModel.showToast(if (granted) "Notifications enabled" else "Notification permission denied")
    }

    private val settingsRefreshLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.refreshPermissions()
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = CaptureForegroundService.createStartIntent(
                context = this,
                resultCode = result.resultCode,
                data = result.data!!,
            )
            ContextCompat.startForegroundService(this, svcIntent)
            viewModel.showToast("Screen capture started")
        } else {
            viewModel.showToast("Screen capture permission cancelled")
        }
        viewModel.refreshPermissions()
    }

    private val openModelDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.importModelUri(pendingModelImportFile, contentResolver, uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            val isDark = resolveIsDarkTheme(state.config.themeMode)
            ChessAnalyzerTheme(themeMode = state.config.themeMode) {
                val view = LocalView.current
                val bgColor = MaterialTheme.colorScheme.background
                if (!view.isInEditMode) {
                    SideEffect {
                        window.setBackgroundDrawable(ColorDrawable(bgColor.toArgb()))
                        WindowCompat.getInsetsController(window, view).apply {
                            isAppearanceLightStatusBars = !isDark
                            isAppearanceLightNavigationBars = !isDark
                        }
                    }
                }
                MainAppRoot(state = state)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.setAppInForeground(true)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshPermissions()
    }

    override fun onStop() {
        viewModel.setAppInForeground(false)
        super.onStop()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun MainAppRoot(state: MainUiState) {
        val snackbarHostState = remember { SnackbarHostState() }

        LaunchedEffect(state.toastMessage) {
            val msg = state.toastMessage ?: return@LaunchedEffect
            snackbarHostState.showSnackbar(msg)
            viewModel.consumeToast()
        }

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            modifier = Modifier.fillMaxSize(),
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                when (state.destination) {
                    AppDestination.DASHBOARD -> DashboardScreen(
                        state = state,
                        actions = DashboardActions(
                            onToggleStartPause = {
                                if (!state.permissions.projectionActive) {
                                    launchScreenCaptureConsent()
                                } else {
                                    viewModel.toggleStartPause()
                                }
                            },
                            onSelectRegion = {
                                if (!state.permissions.overlayGranted) {
                                    viewModel.showToast("Grant 'Display over other apps' first")
                                    viewModel.navigate(AppDestination.ONBOARDING)
                                } else if (!state.permissions.projectionActive) {
                                    viewModel.showToast("Start Screen Capture first")
                                    launchScreenCaptureConsent()
                                } else {
                                    moveTaskToBack(true)
                                    viewModel.requestRegionSelectAfterDelay(300L)
                                }
                            },
                            onAutoDetect = {
                                if (!state.permissions.projectionActive) {
                                    viewModel.showToast("Start Screen Capture first")
                                    launchScreenCaptureConsent()
                                } else {
                                    moveTaskToBack(true)
                                    viewModel.autoDetectBoardAfterDelay(350L)
                                }
                            },
                            onResync = { viewModel.resync() },
                            onToggleArm = { viewModel.toggleArm() },
                            onToggleOverlay = { viewModel.toggleOverlay() },
                            onStopAndExit = {
                                viewModel.shutdownAll()
                                finishAndRemoveTask()
                            },
                            onSelectOrientation = { viewModel.setOrientation(it) },
                            onFlipPreviewBoard = { viewModel.flipPreviewBoard() },
                            onCopyFen = { copyToClipboard(it) },
                            onOpenSettings = { viewModel.navigate(AppDestination.SETTINGS) },
                            onOpenOnboarding = { viewModel.navigate(AppDestination.ONBOARDING) },
                            onOpenLogs = { viewModel.setLogConsoleOpen(true) },
                            onImportReaderModel = { launchModelImport(ModelManager.BOARD_READER_FILE) },
                            onImportYoloModel = { launchModelImport(ModelManager.CHESS_YOLO_FILE) },
                            onSwatchPositioned = { coords -> recordActivitySwatch(coords) },
                        ),
                    )

                    AppDestination.SETTINGS -> SettingsScreen(
                        state = state,
                        actions = SettingsActions(
                            onSelectTab = { viewModel.selectSettingsTab(it) },
                            onUpdateConfig = { viewModel.updateConfig(it) },
                            onEmergencyStop = { viewModel.emergencyStop() },
                            onBack = { viewModel.navigate(AppDestination.DASHBOARD) },
                        ),
                    )

                    AppDestination.ONBOARDING -> OnboardingWizardScreen(
                        state = state,
                        actions = OnboardingActions(
                            onRequestNotifications = { requestNotificationsPermission() },
                            onOpenOverlaySettings = { openOverlayPermissionSettings() },
                            onRequestBatteryExemption = { requestBatteryOptimizationExemption() },
                            onOpenAccessibilitySettings = { openAccessibilitySettings() },
                            onOpenAppInfoSettings = { openAppInfoSettings() },
                            onRequestScreenCapture = { launchScreenCaptureConsent() },
                            onSelectOemPreview = { viewModel.selectPreviewOem(it) },
                            onBack = { viewModel.navigate(AppDestination.DASHBOARD) },
                        ),
                    )
                }

                if (state.logConsoleOpen) {
                    ModalBottomSheet(
                        onDismissRequest = { viewModel.setLogConsoleOpen(false) },
                        containerColor = MaterialTheme.colorScheme.surface,
                        dragHandle = {
                            BottomSheetDefaults.DragHandle(color = AppTheme.colors.outline)
                        },
                    ) {
                        LogConsoleSheet(
                            logs = state.logs,
                            selectedFilter = state.logFilter,
                            onSelectFilter = { viewModel.setLogFilter(it) },
                            onExportLogs = { shareLogsText(it) },
                            onClearLogs = { viewModel.clearLogs() },
                            onDismiss = { viewModel.setLogConsoleOpen(false) },
                        )
                    }
                }
            }
        }
    }

    private fun recordActivitySwatch(coords: LayoutCoordinates) {
        if (!coords.isAttached) return
        val b = coords.boundsInWindow()
        val rect = ScreenRect(
            left = b.left.roundToInt(),
            top = b.top.roundToInt(),
            width = (b.right - b.left).roundToInt(),
            height = (b.bottom - b.top).roundToInt(),
        )
        viewModel.updateActivitySwatchBounds(rect)
    }

    private fun requestNotificationsPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.refreshPermissions()
            viewModel.showToast("Notifications enabled automatically on Android < 13")
        }
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        settingsRefreshLauncher.launch(intent)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        )
        runCatching {
            settingsRefreshLauncher.launch(intent)
        }.onFailure {
            openAppInfoSettings()
        }
    }

    private fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        settingsRefreshLauncher.launch(intent)
    }

    private fun openAppInfoSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName"),
        )
        settingsRefreshLauncher.launch(intent)
    }

    private fun launchScreenCaptureConsent() {
        val consentIntent = CaptureConsentHelper.createScreenCaptureIntent(this)
        mediaProjectionLauncher.launch(consentIntent)
    }

    private fun launchModelImport(fileName: String) {
        pendingModelImportFile = fileName
        openModelDocumentLauncher.launch(arrayOf("*/*"))
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Chess Data", text))
        viewModel.showToast("Copied to clipboard")
    }

    private fun shareLogsText(text: String) {
        if (text.isBlank()) {
            viewModel.showToast("No logs to export")
            return
        }
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Chess Screen Analyzer Runtime Logs")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(shareIntent, "Export Runtime Logs"))
    }
}
