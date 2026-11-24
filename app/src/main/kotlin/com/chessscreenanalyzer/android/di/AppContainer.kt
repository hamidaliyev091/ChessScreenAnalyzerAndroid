package com.chessscreenanalyzer.android.di

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.provider.Settings
import com.chessscreenanalyzer.android.MainActivity
import com.chessscreenanalyzer.android.R
import com.chessscreenanalyzer.android.core.controller.AnalysisStateMachine
import com.chessscreenanalyzer.android.core.controller.CapturedFrame
import com.chessscreenanalyzer.android.core.controller.PreferencesRepository
import com.chessscreenanalyzer.android.core.engine.StockfishUciClient
import com.chessscreenanalyzer.android.core.engine.ThermalGovernor
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.FenifyBoardReader
import com.chessscreenanalyzer.android.core.vision.ModelManager
import com.chessscreenanalyzer.android.core.vision.ModelPreparationResult
import com.chessscreenanalyzer.android.core.vision.NativeVisionPrep
import com.chessscreenanalyzer.android.core.vision.YoloBoardLocator
import com.chessscreenanalyzer.android.platform.OverlayControllerBridge
import com.chessscreenanalyzer.android.service.autoclick.AccessibilityBridge
import com.chessscreenanalyzer.android.service.autoclick.AndroidMoveDispatcher
import com.chessscreenanalyzer.android.service.capture.CaptureForegroundService
import com.chessscreenanalyzer.android.service.capture.CaptureServiceRegistry
import com.chessscreenanalyzer.android.service.capture.ScreenCapturePipeline
import com.chessscreenanalyzer.android.service.overlay.FlagSecurePixelSample
import com.chessscreenanalyzer.android.service.overlay.HudActionCallbacks
import com.chessscreenanalyzer.android.service.overlay.OverlayCanvasRenderer
import com.chessscreenanalyzer.android.service.overlay.OverlayCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Application-scoped dependency graph connecting `:core:*` and `:service:*` modules without cycles.
 */
class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext ?: context
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val preferencesRepository = PreferencesRepository(appContext)
    val modelManager = ModelManager(appContext)
    val boardReader = FenifyBoardReader(modelManager)
    val yoloLocator = YoloBoardLocator(modelManager)
    val thermalGovernor = ThermalGovernor(appContext).apply { start() }
    val stockfishClient = StockfishUciClient(
        context = appContext,
        thermalGovernor = thermalGovernor,
        initialConfig = thermalGovernor.defaultConfig(),
    )

    val capturePipeline: ScreenCapturePipeline = CaptureServiceRegistry.getOrCreatePipeline(appContext)

    val overlayCoordinator: OverlayCoordinator = OverlayCoordinator(
        context = appContext,
        sentinelClearedCheck = { sx, sy ->
            isSentinelCleared(sx, sy)
        },
        trustedWindowManagerProvider = {
            AccessibilityBridge.activeOverlayWindowManager()
        },
    )

    lateinit var stateMachine: AnalysisStateMachine
        private set

    val overlayBridge = OverlayControllerBridge(
        coordinator = overlayCoordinator,
        initialSelectionProvider = {
            if (::stateMachine.isInitialized) stateMachine.boardRegion.value else null
        },
    )

    val moveDispatcher = AndroidMoveDispatcher(
        onLeaveChessApp = { pkg ->
            if (::stateMachine.isInitialized) {
                stateMachine.onForegroundPackageChanged(pkg)
            }
        },
    )

    private val _modelPrepState = MutableStateFlow<ModelPreparationResult?>(null)
    val modelPrepState: StateFlow<ModelPreparationResult?> = _modelPrepState.asStateFlow()

    @Volatile
    var activitySwatchBounds: ScreenRect? = null

    @Volatile
    private var appInForeground: Boolean = false

    @Volatile
    private var singleAppProbeDoneForSession: Boolean = false

    init {
        stateMachine = AnalysisStateMachine(
            frameSource = capturePipeline,
            overlayController = overlayBridge,
            moveDispatcher = moveDispatcher,
            regionSelector = overlayBridge,
            preferencesRepository = preferencesRepository,
            boardReader = boardReader,
            yoloLocator = yoloLocator,
            stockfishClient = stockfishClient,
            thermalGovernor = thermalGovernor,
            initialConfig = thermalGovernor.defaultConfig(),
            ownPackageName = appContext.packageName,
        )

        CaptureServiceRegistry.stateMachine = stateMachine
        CaptureServiceRegistry.overlayController = overlayBridge
        CaptureServiceRegistry.onShutdownAll = { shutdownAll() }
        CaptureServiceRegistry.notificationSmallIconRes = R.mipmap.ic_launcher
        CaptureServiceRegistry.contentLaunchIntentFactory = { ctx ->
            val launch = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            PendingIntent.getActivity(
                ctx,
                0,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        capturePipeline.attachStateMachine(stateMachine)
        capturePipeline.attachOverlayController(overlayBridge)

        overlayCoordinator.setHudCallbacks(
            HudActionCallbacks(
                onTogglePause = { stateMachine.togglePause() },
                onAutoDetect = { stateMachine.autoDetectBoard() },
                onSelectRegion = { stateMachine.requestRegionSelect() },
                onToggleArm = {
                    val next = !stateMachine.telemetry.value.autoclickArmed
                    if (next && !AccessibilityBridge.isConnected.value) {
                        stateMachine.disarmAutoclick()
                    } else {
                        stateMachine.setAutoclickArmed(next)
                    }
                },
                onCycleOrientation = {
                    val cur = stateMachine.configFlow.value.orientation
                    val next = when (cur) {
                        BoardOrientation.AUTO -> BoardOrientation.WHITE_BOTTOM
                        BoardOrientation.WHITE_BOTTOM -> BoardOrientation.BLACK_BOTTOM
                        BoardOrientation.BLACK_BOTTOM -> BoardOrientation.AUTO
                    }
                    stateMachine.setOrientation(next)
                },
                onStopCapture = { stopCaptureAndAnalysis() },
                onCloseAll = { shutdownAll() },
                onEmergencyStop = {},
            ),
        )

        observeStreams()
        AccessibilityBridge.addBeforeDetachListener {
            overlayCoordinator.onTrustedOverlayDisconnecting()
        }
        appScope.launch {
            prepareModels()
        }
    }

    suspend fun prepareModels(): ModelPreparationResult {
        val result = modelManager.ensureModelsReady()
        _modelPrepState.value = result
        when (result) {
            is ModelPreparationResult.Ready -> {
                stateMachine.recordDiagnostic(
                    "INFO",
                    "Models ready (format=${result.format}, nativePrep=${NativeVisionPrep.isNativeLoaded}, reader=${result.readerFile.length()}B, yolo=${result.yoloFile.length()}B)",
                )
                if (!NativeVisionPrep.isNativeLoaded) {
                    stateMachine.recordDiagnostic(
                        "WARN",
                        "NativeVisionPrep unavailable (${NativeVisionPrep.loadError ?: "unknown"}); using Kotlin fallback",
                    )
                }
            }
            is ModelPreparationResult.MissingModels -> {
                stateMachine.recordDiagnostic("WARN", "Models missing: ${result.missingFiles.joinToString()}")
            }
            is ModelPreparationResult.VerificationFailed -> {
                stateMachine.recordDiagnostic("ERROR", "Model preparation failed: ${result.reason}")
            }
        }
        return result
    }

    suspend fun importModelFromUri(
        fileName: String,
        contentResolver: ContentResolver,
        uri: Uri,
    ): Result<Unit> {
        val opened = contentResolver.openInputStream(uri)
            ?: return Result.failure(IllegalStateException("Cannot open selected file"))
        val res = opened.use { input ->
            modelManager.importModelFile(fileName, input)
        }
        prepareModels()
        return res.map { }
    }

    fun ensureStateMachineRunning() {
        stateMachine.startLoop(appScope)
        syncHudPillVisibility()
    }

    fun setAppInForeground(inForeground: Boolean) {
        appInForeground = inForeground
        if (inForeground) {
            overlayCoordinator.clearOverlay()
        }
        if (::stateMachine.isInitialized) {
            stateMachine.setOwnAppForeground(inForeground)
        }
        syncHudPillVisibility()
        if (!inForeground && capturePipeline.captureActive.value && !singleAppProbeDoneForSession) {
            appScope.launch {
                runSingleAppHudProbeIfNeeded()
            }
        }
    }

    fun syncHudPillVisibility() {
        val shouldShow = !appInForeground &&
            capturePipeline.captureActive.value &&
            stateMachine.configFlow.value.overlayEnabled &&
            Settings.canDrawOverlays(appContext)
        if (shouldShow) {
            overlayCoordinator.showHudPill()
        } else {
            overlayCoordinator.hideHudPill()
        }
    }

    fun stopCaptureAndAnalysis() {
        moveDispatcher.emergencyAbort()
        moveDispatcher.setArmed(false)
        stateMachine.disarmAutoclick()
        stateMachine.stopLoop()
        appScope.launch {
            stateMachine.stopEngine()
        }
        capturePipeline.stopCapture(notifyStateMachine = false)
        runCatching { appContext.stopService(Intent(appContext, CaptureForegroundService::class.java)) }
        appContext.getSystemService(NotificationManager::class.java)?.cancel(CaptureForegroundService.NOTIFICATION_ID)
        singleAppProbeDoneForSession = false
        overlayCoordinator.hideAll()
    }

    fun shutdownAll() {
        moveDispatcher.emergencyAbort()
        moveDispatcher.setArmed(false)
        stateMachine.disarmAutoclick()
        stateMachine.stopLoop()
        appScope.launch {
            stateMachine.stopEngine()
            runCatching { stockfishClient.stop() }
        }
        capturePipeline.stopCapture(notifyStateMachine = false)
        runCatching { appContext.stopService(Intent(appContext, CaptureForegroundService::class.java)) }
        appContext.getSystemService(NotificationManager::class.java)?.cancel(CaptureForegroundService.NOTIFICATION_ID)
        singleAppProbeDoneForSession = false
        overlayCoordinator.destroy()
    }

    fun stopCaptureAndPipeline() {
        shutdownAll()
    }

    private fun observeStreams() {
        appScope.launch {
            AccessibilityBridge.foregroundPackage.collect { pkg ->
                stateMachine.onForegroundPackageChanged(pkg)
            }
        }

        appScope.launch {
            AccessibilityBridge.isConnected.collect {
                overlayCoordinator.onTrustedOverlayAvailabilityChanged()
            }
        }

        appScope.launch {
            combine(
                stateMachine.telemetry,
                stateMachine.boardRegion,
                stateMachine.configFlow,
            ) { telemetry, region, config ->
                Triple(telemetry, region, config)
            }.collect { (telemetry, region, config) ->
                overlayCoordinator.updateHudState(
                    state = telemetry.state,
                    evalText = telemetry.evalText,
                    paused = telemetry.paused,
                    armed = telemetry.autoclickArmed,
                    orientation = config.orientation,
                    boardRegion = region,
                    gameOverReason = telemetry.gameOverReason,
                )
            }
        }

        appScope.launch {
            stateMachine.configFlow.collect {
                syncHudPillVisibility()
            }
        }

        appScope.launch {
            capturePipeline.captureActive
                .collect { active ->
                    if (active) {
                        singleAppProbeDoneForSession = false
                        ensureStateMachineRunning()
                        stateMachine.onCaptureStarted()
                        runFlagSecureProbeOnly()
                        syncHudPillVisibility()
                        if (!appInForeground) {
                            runSingleAppHudProbeIfNeeded()
                        }
                    } else {
                        singleAppProbeDoneForSession = false
                        overlayCoordinator.clearOverlay()
                        syncHudPillVisibility()
                    }
                }
        }
    }

    private suspend fun runFlagSecureProbeOnly() {
        if (!Settings.canDrawOverlays(appContext)) return
        // Give Activity swatch a brief frame to settle before sampling ImageReader
        delay(150L)

        val mode = try {
            overlayCoordinator.runFlagSecureProbe(activitySwatchRect = activitySwatchBounds) { cx, cy ->
                val frame = capturePipeline.acquireNextNonNullFrame(800L)
                    ?: capturePipeline.acquireLatestFrame()
                frame?.use { f ->
                    sampleRgbPixel(f, cx, cy)
                }
            }
        } finally {
            // ColorOS OplusScreenSecurityMask may black out the probe frame; purge it so LTPO VRR never serves a stale black frame.
            delay(60L)
            capturePipeline.invalidateCachedFrame()
        }
        stateMachine.recordDiagnostic("INFO", "FLAG_SECURE probe finished: mode=$mode")
    }

    private suspend fun runSingleAppHudProbeIfNeeded() {
        if (singleAppProbeDoneForSession) return
        if (!Settings.canDrawOverlays(appContext) || appInForeground) return
        if (!capturePipeline.captureActive.value || !stateMachine.configFlow.value.overlayEnabled) return
        singleAppProbeDoneForSession = true
        delay(180L)
        overlayCoordinator.getHudStatusDotProbeRegion()?.let { (dotRect, dotColor) ->
            capturePipeline.probeSingleAppHudVisibility(
                hudRegion = dotRect,
                expectedArgb = dotColor,
                timeoutMs = 900L,
            )
        }
    }

    private suspend fun isSentinelCleared(sx: Int, sy: Int): Boolean {
        val frame = capturePipeline.acquireLatestFrame() ?: return true
        return frame.use { f ->
            val sample = sampleRgbPixel(f, sx + 2, sy + 2) ?: return@use true
            val expR = Color.red(OverlayCanvasRenderer.SENTINEL_ARGB)
            val expG = Color.green(OverlayCanvasRenderer.SENTINEL_ARGB)
            val expB = Color.blue(OverlayCanvasRenderer.SENTINEL_ARGB)
            val matchesSentinel = abs(sample.red - expR) <= 18 &&
                abs(sample.green - expG) <= 18 &&
                abs(sample.blue - expB) <= 18
            !matchesSentinel
        }
    }

    private fun sampleRgbPixel(frame: CapturedFrame, px: Int, py: Int): FlagSecurePixelSample? {
        if (frame.width <= 0 || frame.height <= 0 || frame.pixelStride < 3) return null
        val x = px.coerceIn(0, frame.width - 1)
        val y = py.coerceIn(0, frame.height - 1)
        val off = y * frame.rowStride + x * frame.pixelStride
        if (off + 2 >= frame.buffer.limit()) return null
        val rOff = if (frame.isBgr) 2 else 0
        val bOff = if (frame.isBgr) 0 else 2
        val r = frame.buffer.get(off + rOff).toInt() and 0xFF
        val g = frame.buffer.get(off + 1).toInt() and 0xFF
        val b = frame.buffer.get(off + bOff).toInt() and 0xFF
        return FlagSecurePixelSample(r, g, b)
    }

    companion object {
        @Volatile
        private var instance: AppContainer? = null

        fun get(context: Context): AppContainer =
            instance ?: synchronized(this) {
                instance ?: AppContainer(context).also { instance = it }
            }
    }
}
