package com.chessscreenanalyzer.android.core.controller

import com.chessscreenanalyzer.android.core.chess.BoardDiffMatcher
import com.chessscreenanalyzer.android.core.chess.ChessBoard
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.chess.Move
import com.chessscreenanalyzer.android.core.chess.Piece
import com.chessscreenanalyzer.android.core.engine.ClockTimeManager
import com.chessscreenanalyzer.android.core.engine.StockfishUciClient
import com.chessscreenanalyzer.android.core.engine.ThermalGovernor
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.AppMode
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.ClockSnapshot
import com.chessscreenanalyzer.android.core.model.ClockTurnState
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.GameOverReason
import com.chessscreenanalyzer.android.core.model.GestureStyle
import com.chessscreenanalyzer.android.core.model.MachineState
import com.chessscreenanalyzer.android.core.model.ScrambleTimingProfile
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.model.TelemetrySnapshot
import com.chessscreenanalyzer.android.core.vision.CheckerboardFallbackLocator
import com.chessscreenanalyzer.android.core.vision.ClockDetector
import com.chessscreenanalyzer.android.core.vision.FenifyBoardReader
import com.chessscreenanalyzer.android.core.vision.FrameChangeDecision
import com.chessscreenanalyzer.android.core.vision.FrameChangeDetector
import com.chessscreenanalyzer.android.core.vision.NeuralBoardTracker
import com.chessscreenanalyzer.android.core.vision.FrameLuminanceStats
import com.chessscreenanalyzer.android.core.vision.VisionPreprocessor
import com.chessscreenanalyzer.android.core.vision.YoloBoardLocator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Finite state machine driving capture -> change detection -> vision -> Stockfish UCI -> overlay/autoclick.
 *
 * 1:1 port of desktop `src/controller/state_machine.py` with Android-hardened additions:
 * - Mask-aware [FrameChangeDetector] integration with zero idle overlay strobing
 * - [FlagSecureMode.PASS_THROUGH] blanking bypass
 * - Foreground-package, display-geometry, and MediaProjection-stop auto-disarm
 * - Promotion-aware `VERIFYING` (slot-only retry max 1, Auto-Queen adoption, resync unlock)
 * - Mid-turn arming Cases A, B, and C
 */
class AnalysisStateMachine(
    private val frameSource: ScreenFrameSource? = null,
    private val overlayController: OverlayController? = null,
    private val moveDispatcher: MoveDispatcher? = null,
    private val regionSelector: RegionSelectorPort? = null,
    private val preferencesRepository: PreferencesRepository? = null,
    private val boardReader: FenifyBoardReader? = null,
    tracker: NeuralBoardTracker? = null,
    private val yoloLocator: YoloBoardLocator? = null,
    private val frameChangeDetector: FrameChangeDetector = FrameChangeDetector(),
    stockfishClient: StockfishUciClient? = null,
    private val thermalGovernor: ThermalGovernor? = null,
    initialConfig: ChessConfig = ChessConfig(),
    initialRegion: ScreenRect? = null,
    private val enginePort: AnalysisEnginePort? = stockfishClient?.let(::StockfishEnginePort),
    trackerPort: BoardTrackerPort? = null,
    private val ownPackageName: String? = DEFAULT_OWN_PACKAGE,
    private val gateIdleOnFrameChange: Boolean = true,
    private val verifyTimeoutMs: Long = DEFAULT_VERIFY_TIMEOUT_MS,
    private val verifyPollIntervalMs: Long = DEFAULT_VERIFY_POLL_INTERVAL_MS,
    private val verifyInitialSettleMs: Long = DEFAULT_VERIFY_INITIAL_SETTLE_MS,
    private val maxVerifyRetries: Int = DEFAULT_MAX_VERIFY_RETRIES,
    private val maxDetectionFailures: Int = DEFAULT_MAX_DETECTION_FAILURES,
    private val transientCooldownMs: Long = 400L,
    private val monotonicNowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val effectiveTracker: BoardTrackerPort? = trackerPort
        ?: tracker?.let(::NeuralBoardTrackerPort)
        ?: boardReader?.let { reader ->
            val initOrient = initialConfig.sanitized().orientation
            val initTurn = if (initOrient == BoardOrientation.BLACK_BOTTOM) "b" else "w"
            NeuralBoardTrackerPort(NeuralBoardTracker(initOrient, initTurn, reader))
        }

    // ---- Public reactive state ----
    private val _state = MutableStateFlow(MachineState.INIT)
    val state: StateFlow<MachineState> = _state.asStateFlow()

    private val _configFlow = MutableStateFlow(initialConfig.sanitized())
    val configFlow: StateFlow<ChessConfig> = _configFlow.asStateFlow()

    private val _boardRegion = MutableStateFlow(initialRegion?.takeIf { it.isValid })
    val boardRegion: StateFlow<ScreenRect?> = _boardRegion.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _telemetry = MutableStateFlow(
        TelemetrySnapshot(
            state = MachineState.INIT,
            resolvedOrientation = resolveInitialOrientation(initialConfig.sanitized().orientation),
            autoclickArmed = !initialConfig.sanitized().requireArm,
            overlayEnabled = initialConfig.sanitized().overlayEnabled,
            thermalStatus = thermalGovernor?.thermalLevel?.value?.label ?: "NONE",
        ),
    )
    val telemetry: StateFlow<TelemetrySnapshot> = _telemetry.asStateFlow()

    // ---- Command queue & wakeup ----
    private sealed interface FsmCommand {
        data object TogglePause : FsmCommand
        data class SetPaused(val paused: Boolean) : FsmCommand
        data class SetMode(val mode: AppMode) : FsmCommand
        data class SetOrientation(val orientation: BoardOrientation) : FsmCommand
        data class SetAutoclickArmed(val armed: Boolean) : FsmCommand
        data object EmergencyAbort : FsmCommand
        data class AutoDetectBoard(val excludeRects: List<ScreenRect>, val passive: Boolean = false) : FsmCommand
        data object RequestRegionSelect : FsmCommand
        data class ApplyManualRegion(val rect: ScreenRect) : FsmCommand
        data object Resync : FsmCommand
        data class SetOverlayEnabled(val enabled: Boolean) : FsmCommand
        data object ToggleOverlay : FsmCommand
        data class UpdateConfig(val transform: (ChessConfig) -> ChessConfig) : FsmCommand
        data class ForegroundPackageChanged(val packageName: String?) : FsmCommand
        data class ForceAppSwitchDisarm(val packageName: String) : FsmCommand
        data class DisplayGeometryChanged(val newBounds: ScreenRect) : FsmCommand
        data object ProjectionStopped : FsmCommand
        data object CaptureStarted : FsmCommand
    }

    private val commandQueue = ConcurrentLinkedQueue<FsmCommand>()
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)

    // ---- Loop lifecycle ----
    private val loopLock = Any()
    private var loopJob: Job? = null
    private var parentScope: CoroutineScope? = null
    private var fallbackAnalysisScope: CoroutineScope? = null
    private val stopRequested = AtomicBoolean(false)
    private val regionSelectInFlight = AtomicBoolean(false)
    private var prefsLoaded = false
    private var configExplicitlyModified = false
    private var regionExplicitlyModified = false

    // ---- Internal FSM state ----
    private var currentState: MachineState = MachineState.INIT
    private var config: ChessConfig = _configFlow.value
    private var resolvedOrientation: BoardOrientation = resolveInitialOrientation(config.orientation)
    private var ourColor: String = colorForOrientation(resolvedOrientation)

    private var paused: Boolean = false
    private var autoclickArmed: Boolean = !config.requireArm
    private var overlayEnabled: Boolean = config.overlayEnabled
    private var overlayVisible: Boolean = false

    private var lastStableFen: String? = null
    private var lastBaseFen: String? = null
    private var lastBestMoveUci: String? = null
    private var lastAnalysisResult: AnalysisResult? = null
    private var pendingFen: String? = null
    private var pendingCount: Int = 0

    // ---- Analysis state ----
    private val analysisLock = Any()
    private val analysisGeneration = AtomicLong(0L)
    private var activeCancelFlag = AtomicBoolean(false)
    private var activeAnalysisJob: Job? = null
    @Volatile
    private var analysisDone: Boolean = false
    @Volatile
    private var analysisMove: String? = null
    @Volatile
    private var analysisScore: Int? = null
    @Volatile
    private var analysisResult: AnalysisResult? = null
    private var analysisStartedAtMs: Long = 0L
    private var delayStartMs: Long = 0L
    private var lastLatencyMs: Float = 0f

    // ---- Verification & promotion state ----
    private var expectedFen: String? = null
    private var verifyRetries: Int = 0
    private var autoplayLocked: Boolean = false
    private var lastAutoclickedFen: String? = null
    private var lastArmedWaitingForOpponentAtMs: Long = 0L
    private var executeOnAnalysisReady: Boolean = false
    private var pendingPromotionMove: String? = null
    private var promoSlotRetries: Int = 0
    private var retryPromoSlotOnly: Boolean = false

    // ---- Safety & telemetry tracking ----
    private val safetyLock = Any()
    private var armedTargetPackage: String? = null
    private var latestForegroundPackage: String? = null
    private var lastDisplayBounds: ScreenRect? = null
    private var lastProcessedForegroundPackage: String? = null
    private val emergencyAbortFlag = AtomicBoolean(false)
    private val clockDetector = ClockDetector()
    private var latestClockSnapshot: ClockSnapshot = ClockSnapshot()
    private var latestClockUpdatedAtMs: Long = 0L
    private var lastClockDiagLogAtMs: Long = 0L
    @Volatile
    private var forcedClockSnapshotForTest: ClockSnapshot? = null
    @Volatile
    private var ownAppInForeground: Boolean = false
    private var transientIgnoreUntilMs: Long = 0L

    fun setOwnAppForeground(inForeground: Boolean) {
        val prev = ownAppInForeground
        ownAppInForeground = inForeground
        if (inForeground && !prev) {
            pendingFen = null
            pendingCount = 0
        } else if (!inForeground && prev) {
            frameSource?.invalidateCachedFrame()
        }
        wake()
    }

    fun setClockSnapshotForTest(snapshot: ClockSnapshot?) {
        if (snapshot == null) {
            forcedClockSnapshotForTest = null
            forcedClockSelfZeroFrames = 0
            forcedClockOppZeroFrames = 0
            latestClockSnapshot = ClockSnapshot()
            latestClockUpdatedAtMs = 0L
            effectiveTracker?.setClockTurnHint(ClockTurnState.UNKNOWN)
            emitTelemetry(force = true)
            return
        }
        val myMs = snapshot.myTimeMs
        val oppMs = snapshot.opponentTimeMs
        if (myMs == 0L && oppMs != null && oppMs > 0L) {
            forcedClockSelfZeroFrames++
            forcedClockOppZeroFrames = 0
        } else if (oppMs == 0L && myMs != null && myMs > 0L) {
            forcedClockOppZeroFrames++
            forcedClockSelfZeroFrames = 0
        } else {
            forcedClockSelfZeroFrames = 0
            forcedClockOppZeroFrames = 0
        }
        val effectiveFlagReason = when {
            snapshot.confirmedFlagReason != GameOverReason.NONE -> snapshot.confirmedFlagReason
            forcedClockSelfZeroFrames >= 2 -> GameOverReason.FLAGGED_SELF
            forcedClockOppZeroFrames >= 2 -> GameOverReason.FLAGGED_OPPONENT
            else -> GameOverReason.NONE
        }
        val resolved = if (effectiveFlagReason != snapshot.confirmedFlagReason) {
            snapshot.copy(confirmedFlagReason = effectiveFlagReason)
        } else {
            snapshot
        }
        forcedClockSnapshotForTest = resolved
        latestClockSnapshot = resolved
        latestClockUpdatedAtMs = monotonicNowMs()
        effectiveTracker?.setClockTurnHint(
            if (config.adaptiveClockEnabled) resolved.turnState else ClockTurnState.UNKNOWN,
        )
        emitTelemetry(force = true)
    }

    private var detectionFailures: Int = 0
    private var lowConfWarningActive: Boolean = false
    private var captureBlockedWarningActive: Boolean = false
    private var gameOverReason: GameOverReason = GameOverReason.NONE
    private var newGameResetFrames: Int = 0
    private var forcedClockSelfZeroFrames: Int = 0
    private var forcedClockOppZeroFrames: Int = 0
    private var statusMessage: String = "Initialized"
    private var lastTelemetryEmitMs: Long = 0L
    private var lastIdlePeekAtMs: Long = 0L
    private val fpsTimestamps = ArrayDeque<Long>(24)

    // ---- Log ring buffer ----
    private val logLock = Any()
    private val logRing = ArrayDeque<String>(MAX_LOG_LINES + 1)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    init {
        moveDispatcher?.setArmed(autoclickArmed)
        overlayController?.setOrientation(resolvedOrientation)
        overlayController?.updateDisplayConfig(config)
        effectiveTracker?.setPreferredTurn(ourColor)
        appendLog("INFO", "AnalysisStateMachine initialized (mode=${config.mode.id}, orient=$resolvedOrientation)")
    }

    // ------------------------------------------------------------------
    // Public lifecycle & controls
    // ------------------------------------------------------------------

    fun startLoop(scope: CoroutineScope) {
        synchronized(loopLock) {
            if (loopJob?.isActive == true) return
            stopRequested.set(false)
            parentScope = scope
            loopJob = scope.launch(ioDispatcher) {
                runLoopInternal()
            }
        }
    }

    fun stopLoop() {
        stopRequested.set(true)
        autoclickArmed = false
        paused = false
        autoplayLocked = false
        executeOnAnalysisReady = false
        verifyRetries = 0
        detectionFailures = 0
        captureBlockedWarningActive = false
        pendingFen = null
        pendingCount = 0
        expectedFen = null
        pendingPromotionMove = null
        promoSlotRetries = 0
        retryPromoSlotOnly = false
        clearGameOverState(resetClock = true)
        synchronized(safetyLock) {
            armedTargetPackage = null
        }
        moveDispatcher?.setArmed(false)
        cancelAnalysis()
        synchronized(loopLock) {
            loopJob?.cancel()
            loopJob = null
        }
        clearOverlay()
        currentState = MachineState.IDLE
        _state.value = MachineState.IDLE
        statusMessage = "Stopped"
        emitTelemetry(force = true)
        wake()
    }

    suspend fun stopEngine() {
        runCatching { enginePort?.stop() }
        emitTelemetry(force = true)
    }

    fun onCaptureStarted() {
        enqueue(FsmCommand.CaptureStarted)
    }

    fun togglePause() {
        enqueue(FsmCommand.TogglePause)
    }

    fun setPaused(paused: Boolean) {
        enqueue(FsmCommand.SetPaused(paused))
    }

    fun setMode(mode: AppMode) {
        enqueue(FsmCommand.SetMode(mode))
    }

    fun setOrientation(orient: BoardOrientation) {
        enqueue(FsmCommand.SetOrientation(orient))
    }

    fun armAutoclick() {
        setAutoclickArmed(true)
    }

    fun disarmAutoclick() {
        setAutoclickArmed(false)
    }

    fun setAutoclickArmed(armed: Boolean) {
        if (!armed) {
            moveDispatcher?.setArmed(false)
            synchronized(safetyLock) {
                armedTargetPackage = null
            }
        }
        enqueue(FsmCommand.SetAutoclickArmed(armed))
    }

    fun emergencyAbort() {
        emergencyAbortFlag.set(true)
        autoclickArmed = false
        executeOnAnalysisReady = false
        synchronized(safetyLock) {
            armedTargetPackage = null
        }
        moveDispatcher?.emergencyAbort()
        moveDispatcher?.setArmed(false)
        cancelAnalysis()
        enqueue(FsmCommand.EmergencyAbort)
    }

    fun autoDetectBoard(excludeRects: List<ScreenRect> = emptyList(), passive: Boolean = false) {
        enqueue(FsmCommand.AutoDetectBoard(excludeRects.toList(), passive = passive))
    }

    fun requestRegionSelect() {
        enqueue(FsmCommand.RequestRegionSelect)
    }

    fun applyManualRegion(rect: ScreenRect) {
        if (!rect.isValid) {
            appendLog("WARN", "Ignoring invalid manual board region: $rect")
            return
        }
        regionExplicitlyModified = true
        enqueue(FsmCommand.ApplyManualRegion(rect))
    }

    fun resync() {
        enqueue(FsmCommand.Resync)
    }

    fun toggleOverlay() {
        enqueue(FsmCommand.ToggleOverlay)
    }

    fun setOverlayEnabled(enabled: Boolean) {
        enqueue(FsmCommand.SetOverlayEnabled(enabled))
    }

    fun updateConfig(transform: (ChessConfig) -> ChessConfig) {
        configExplicitlyModified = true
        enqueue(FsmCommand.UpdateConfig(transform))
    }

    fun onForegroundPackageChanged(packageName: String?) {
        val pkg = packageName?.takeIf { it.isNotBlank() }
        if (pkg != null && isTransientForegroundPackage(pkg)) {
            return
        }
        var triggerImmediateAbort = false
        var pkgChanged = false
        synchronized(safetyLock) {
            if (pkg != null) {
                pkgChanged = latestForegroundPackage != pkg
                latestForegroundPackage = pkg
                if (autoclickArmed) {
                    val target = armedTargetPackage
                    if (target == null) {
                        // Allow arming inside our own app before switching to the chess app.
                        if (pkg != ownPackageName) {
                            armedTargetPackage = pkg
                        }
                    } else if (pkg != target) {
                        triggerImmediateAbort = true
                    }
                }
            }
        }
        if (pkgChanged) {
            frameSource?.invalidateCachedFrame()
        }
        if (triggerImmediateAbort && pkg != null) {
            autoclickArmed = false
            executeOnAnalysisReady = false
            moveDispatcher?.emergencyAbort()
            moveDispatcher?.setArmed(false)
            enqueue(FsmCommand.ForceAppSwitchDisarm(pkg))
        } else {
            enqueue(FsmCommand.ForegroundPackageChanged(pkg))
        }
    }

    fun onDisplayGeometryChanged(newBounds: ScreenRect) {
        if (!newBounds.isValid) return
        val changed = synchronized(safetyLock) {
            if (lastDisplayBounds == newBounds) {
                false
            } else {
                lastDisplayBounds = newBounds
                true
            }
        }
        if (!changed) return

        // Safety-first: synchronously disarm autoclick on any rotation/display resize.
        autoclickArmed = false
        executeOnAnalysisReady = false
        synchronized(safetyLock) { armedTargetPackage = null }
        moveDispatcher?.emergencyAbort()
        moveDispatcher?.setArmed(false)
        cancelAnalysis()
        enqueue(FsmCommand.DisplayGeometryChanged(newBounds))
    }

    fun onProjectionStopped() {
        autoclickArmed = false
        executeOnAnalysisReady = false
        synchronized(safetyLock) { armedTargetPackage = null }
        moveDispatcher?.emergencyAbort()
        moveDispatcher?.setArmed(false)
        cancelAnalysis()
        enqueue(FsmCommand.ProjectionStopped)
    }

    // ---- Testability entry points ----

    suspend fun processPendingCommands() {
        if (emergencyAbortFlag.getAndSet(false)) {
            handleEmergencyAbortCommand()
        }
        while (true) {
            val cmd = commandQueue.poll() ?: break
            processCommand(cmd)
        }
    }

    internal suspend fun stepOnce() {
        processPendingCommands()
        stepCurrentState()
    }

    internal fun isAutoplayLocked(): Boolean = autoplayLocked

    internal fun lastAutoclickedFenForTest(): String? = lastAutoclickedFen

    // ------------------------------------------------------------------
    // Loop runner
    // ------------------------------------------------------------------

    private suspend fun runLoopInternal() {
        appendLog("INFO", "State machine loop starting")
        loadPersistedStateIfNeeded()
        if (isCaptureActive()) {
            ensureEngineStarted()
        }
        emitTelemetry(force = true)

        try {
            while (currentCoroutineContext().isActive && !stopRequested.get()) {
                processPendingCommands()
                if (stopRequested.get()) break
                stepCurrentState()
            }
        } catch (_: CancellationException) {
            // Normal cancellation via stopLoop()
        } finally {
            withContext(NonCancellable) {
                clearOverlay()
                cancelAnalysis()
                appendLog("INFO", "State machine loop stopped")
            }
        }
    }

    private suspend fun loadPersistedStateIfNeeded() {
        val repo = preferencesRepository
        if (prefsLoaded || repo == null) {
            prefsLoaded = true
            return
        }
        prefsLoaded = true
        runCatching {
            if (!configExplicitlyModified) {
                val persistedCfg = repo.getConfig()
                applyConfigUpdate(persistedCfg, persist = false)
            }
            if (!regionExplicitlyModified && _boardRegion.value == null) {
                val persistedRegion = repo.getBoardRegion()
                if (persistedRegion != null && persistedRegion.isValid) {
                    _boardRegion.value = persistedRegion
                }
            }
        }.onFailure { exc ->
            appendLog("WARN", "Failed loading persisted preferences: ${exc.message}")
        }
    }

    private suspend fun ensureEngineStarted() {
        val engine = enginePort ?: return
        if (engine.isRunning) return
        if (engine.isCrashed) {
            runCatching { engine.restart() }
            return
        }
        runCatching {
            engine.start()
            reportStatus("Engine started: ${engine.engineName}")
        }.onFailure { exc ->
            appendLog("ERROR", "Failed to start engine: ${exc.message}")
            reportStatus("Engine failed to start")
        }
    }

    private suspend fun stepCurrentState() {
        when (currentState) {
            MachineState.INIT -> handleInit()
            MachineState.REGION_SELECT -> handleRegionSelect()
            MachineState.CALIBRATE -> handleCalibrate()
            MachineState.IDLE -> handleIdle()
            MachineState.PAUSED -> handlePaused()
            MachineState.WAITING_OPPONENT -> handleWaitingOpponent()
            MachineState.DETECTED_MOVE -> handleDetectedMove()
            MachineState.ANALYZING -> handleAnalyzing()
            MachineState.SHOWING_OVERLAY -> handleShowingOverlay()
            MachineState.CLICKING -> handleClicking()
            MachineState.VERIFYING -> handleVerifying()
        }
    }

    // ------------------------------------------------------------------
    // Command handling
    // ------------------------------------------------------------------

    private fun enqueue(cmd: FsmCommand) {
        commandQueue.offer(cmd)
        wake()
    }

    private fun wake() {
        wakeChannel.trySend(Unit)
    }

    private suspend fun processCommand(cmd: FsmCommand) {
        when (cmd) {
            is FsmCommand.EmergencyAbort -> handleEmergencyAbortCommand()
            is FsmCommand.TogglePause -> {
                if (!paused && autoplayLocked) {
                    runResync()
                } else {
                    setPausedInternal(!paused)
                }
            }
            is FsmCommand.SetPaused -> setPausedInternal(cmd.paused)
            is FsmCommand.SetMode -> applyModeInternal(cmd.mode)
            is FsmCommand.SetOrientation -> applyOrientationInternal(cmd.orientation)
            is FsmCommand.SetAutoclickArmed -> applyArmedInternal(cmd.armed)
            is FsmCommand.AutoDetectBoard -> {
                // Coalesce repeated Detect taps queued back-to-back into a single latest command
                var latestCmd = cmd
                while (true) {
                    val peek = commandQueue.peek()
                    if (peek is FsmCommand.AutoDetectBoard) {
                        latestCmd = commandQueue.poll() as FsmCommand.AutoDetectBoard
                    } else {
                        break
                    }
                }
                runAutoDetectBoard(latestCmd.excludeRects, passive = latestCmd.passive)
            }
            is FsmCommand.RequestRegionSelect -> enterRegionSelect()
            is FsmCommand.ApplyManualRegion -> applyManualRegionInternal(cmd.rect)
            is FsmCommand.Resync -> runResync()
            is FsmCommand.SetOverlayEnabled -> applyOverlayEnabledInternal(cmd.enabled)
            is FsmCommand.ToggleOverlay -> applyOverlayEnabledInternal(!overlayEnabled)
            is FsmCommand.UpdateConfig -> {
                val updated = cmd.transform(config).sanitized()
                applyConfigUpdate(updated, persist = true)
            }
            is FsmCommand.ForegroundPackageChanged -> handleForegroundPackageInternal(cmd.packageName)
            is FsmCommand.ForceAppSwitchDisarm -> handleForceAppSwitchDisarm(cmd.packageName)
            is FsmCommand.DisplayGeometryChanged -> handleDisplayGeometryInternal(cmd.newBounds)
            is FsmCommand.ProjectionStopped -> handleProjectionStoppedInternal()
            is FsmCommand.CaptureStarted -> handleCaptureStartedInternal()
        }
    }

    private fun handleEmergencyAbortCommand() {
        autoclickArmed = false
        executeOnAnalysisReady = false
        synchronized(safetyLock) { armedTargetPackage = null }
        moveDispatcher?.emergencyAbort()
        moveDispatcher?.setArmed(false)
        cancelAnalysis()
        clearOverlay()
        reportStatus("EMERGENCY ABORT — autoclick disarmed")
        if (currentState in setOf(
                MachineState.CLICKING,
                MachineState.VERIFYING,
                MachineState.ANALYZING,
                MachineState.SHOWING_OVERLAY,
            )
        ) {
            transitionTo(MachineState.IDLE)
        }
        emitTelemetry(force = true)
    }

    private suspend fun setPausedInternal(shouldPause: Boolean) {
        paused = shouldPause
        if (shouldPause) {
            cancelAnalysis()
            clearOverlay()
            reportStatus("Analysis paused")
            transitionTo(MachineState.PAUSED)
        } else {
            autoplayLocked = false
            verifyRetries = 0
            lastAutoclickedFen = null
            overlayController?.setWarning(null, _boardRegion.value)
            reportStatus("Analysis resumed")
            if (currentState == MachineState.PAUSED) {
                transitionTo(MachineState.IDLE)
            }
            val region = _boardRegion.value
            val tracker = effectiveTracker
            if (isCaptureActive() && !ownAppInForeground && region != null && region.isValid && tracker != null) {
                val frame = captureCleanFrame(allowTempHide = false)
                val freshFen = frame?.use { f -> tracker.detect(f, region) }
                if (freshFen != null) {
                    lastStableFen = freshFen
                    if (!checkGameOver(freshFen) && fenTurn(freshFen) == ourColor) {
                        lastBaseFen = freshFen
                        transitionTo(MachineState.DETECTED_MOVE)
                    }
                }
            }
        }
        emitTelemetry(force = true)
    }

    private suspend fun applyModeInternal(mode: AppMode) {
        if (mode == config.mode) return
        config = config.copy(mode = mode).sanitized()
        _configFlow.value = config
        persistConfigQuietly(config)

        autoplayLocked = false
        verifyRetries = 0
        if (mode == AppMode.OVERLAY) {
            autoclickArmed = false
            executeOnAnalysisReady = false
            synchronized(safetyLock) { armedTargetPackage = null }
            moveDispatcher?.setArmed(false)
            if (currentState == MachineState.CLICKING || currentState == MachineState.VERIFYING) {
                transitionTo(MachineState.IDLE)
            }
        } else if (currentState == MachineState.SHOWING_OVERLAY) {
            clearOverlay()
        }
        reportStatus("Mode: ${mode.id}")
        emitTelemetry(force = true)
    }

    private suspend fun applyArmedInternal(armed: Boolean) {
        val prevArmed = autoclickArmed
        autoclickArmed = armed
        moveDispatcher?.setArmed(armed)
        if (!armed) {
            executeOnAnalysisReady = false
            synchronized(safetyLock) { armedTargetPackage = null }
        } else {
            val wasLockedOrPaused = autoplayLocked || paused || currentState == MachineState.PAUSED
            autoplayLocked = false
            verifyRetries = 0
            promoSlotRetries = 0
            retryPromoSlotOnly = false
            if (paused || currentState == MachineState.PAUSED) {
                paused = false
                lastAutoclickedFen = null
                if (currentState == MachineState.PAUSED) {
                    transitionTo(MachineState.IDLE)
                }
            }
            if (wasLockedOrPaused) {
                lastAutoclickedFen = null
            }
            val wasFlagGameOver = gameOverReason == GameOverReason.FLAGGED_SELF ||
                gameOverReason == GameOverReason.FLAGGED_OPPONENT
            if (gameOverReason != GameOverReason.NONE) {
                clearGameOverState(resetClock = wasFlagGameOver)
            }
            overlayController?.setWarning(null, _boardRegion.value)
            if (config.mode != AppMode.AUTOCLICK) {
                config = config.copy(mode = AppMode.AUTOCLICK).sanitized()
                _configFlow.value = config
                persistConfigQuietly(config)
            }
            if (currentState == MachineState.SHOWING_OVERLAY) {
                clearOverlay()
            }
            synchronized(safetyLock) {
                val fg = latestForegroundPackage
                armedTargetPackage = if (fg != null && fg != ownPackageName) fg else null
            }
            val region = _boardRegion.value
            val tracker = effectiveTracker
            if (isCaptureActive() &&
                !ownAppInForeground &&
                region != null &&
                region.isValid &&
                tracker != null &&
                currentState in setOf(MachineState.IDLE, MachineState.PAUSED, MachineState.SHOWING_OVERLAY)
            ) {
                val frame = captureCleanFrame(allowTempHide = false)
                val freshFen = frame?.use { f ->
                    updateClockFromFrame(f, region)
                    tracker.detect(f, region)
                }
                if (freshFen != null) {
                    lastStableFen = freshFen
                }
            }
        }
        reportStatus(if (armed) "Autoclick ARMED" else "Autoclick disarmed")
        emitTelemetry(force = true)
        if (armed && !prevArmed) {
            handleArmedMidTurn()
        }
    }

    private suspend fun applyOverlayEnabledInternal(enabled: Boolean) {
        overlayEnabled = enabled
        config = config.copy(overlayEnabled = enabled).sanitized()
        _configFlow.value = config
        persistConfigQuietly(config)
        overlayController?.updateDisplayConfig(config)
        if (!enabled) {
            clearOverlay()
            if (currentState == MachineState.SHOWING_OVERLAY) {
                transitionTo(MachineState.IDLE)
            }
        }
        reportStatus(if (enabled) "Overlay enabled" else "Overlay hidden")
        emitTelemetry(force = true)
    }

    private suspend fun applyConfigUpdate(newConfig: ChessConfig, persist: Boolean) {
        val prev = config
        val sanitized = newConfig.sanitized()
        config = sanitized
        _configFlow.value = sanitized
        overlayEnabled = sanitized.overlayEnabled
        overlayController?.updateDisplayConfig(sanitized)
        if (persist) {
            persistConfigQuietly(sanitized)
        }

        if (sanitized.mode != prev.mode) {
            autoplayLocked = false
            verifyRetries = 0
            if (sanitized.mode == AppMode.OVERLAY) {
                autoclickArmed = false
                executeOnAnalysisReady = false
                moveDispatcher?.setArmed(false)
            }
        }
        if (sanitized.orientation != prev.orientation) {
            applyOrientationInternal(sanitized.orientation, persistConfig = false)
        }

        val engine = enginePort
        if (engine != null &&
            (sanitized.threads != prev.threads ||
                sanitized.hashMb != prev.hashMb ||
                sanitized.multipv != prev.multipv ||
                sanitized.skillLevel != prev.skillLevel ||
                sanitized.showWdl != prev.showWdl)
        ) {
            runCatching { engine.applyOptions(sanitized) }
        }
        emitTelemetry(force = true)
    }

    private fun enterRegionSelect() {
        if (regionSelectInFlight.get() || currentState == MachineState.REGION_SELECT) {
            return
        }
        paused = false
        autoplayLocked = false
        verifyRetries = 0
        pendingPromotionMove = null
        promoSlotRetries = 0
        retryPromoSlotOnly = false
        cancelAnalysis()
        clearOverlay()
        transitionTo(MachineState.REGION_SELECT)
    }

    private suspend fun applyManualRegionInternal(rect: ScreenRect) {
        paused = false
        autoplayLocked = false
        verifyRetries = 0
        detectionFailures = 0
        captureBlockedWarningActive = false
        lastAutoclickedFen = null
        pendingFen = null
        pendingCount = 0
        clearGameOverState(resetClock = true)
        cancelAnalysis()
        clearOverlay()
        saveRegionInternal(rect)
        effectiveTracker?.resetCalibration()
        frameChangeDetector.reset()
        overlayController?.flashBoardLocked(rect, 1200L)
        reportStatus("Board region saved (${rect.width}×${rect.height} px)")
        if (!isCaptureActive()) {
            transitionTo(MachineState.IDLE)
        } else if (!attemptImmediateCalibrationOnLiveFrame(rect)) {
            transitionTo(MachineState.CALIBRATE)
        }
        emitTelemetry(force = true)
    }

    private suspend fun handleCaptureStartedInternal() {
        ensureEngineStarted()
        paused = false
        autoplayLocked = false
        detectionFailures = 0
        lowConfWarningActive = false
        captureBlockedWarningActive = false
        clearGameOverState(resetClock = true)
        frameChangeDetector.reset()
        val region = _boardRegion.value
        if (region != null && region.isValid) {
            effectiveTracker?.resetCalibration()
            reportStatus("Capture started — calibrating board")
            transitionTo(MachineState.CALIBRATE)
        } else {
            reportStatus("Capture active — tap Auto-Detect or Select Region")
            transitionTo(MachineState.IDLE)
        }
        emitTelemetry(force = true)
    }

    private fun isCaptureActive(): Boolean = frameSource?.captureActive?.value == true

    private fun isTransientForegroundPackage(pkg: String): Boolean {
        val lower = pkg.trim().lowercase(Locale.US)
        return lower.isEmpty() ||
            lower == "android" ||
            lower == "com.android.systemui" ||
            lower == "com.oplus.uxdesign" ||
            lower == "com.oplus.screenshot" ||
            lower == "com.coloros.screenshot" ||
            lower == "com.oneplus.screenshot" ||
            lower == "com.miui.screenshot" ||
            lower == "com.samsung.android.app.smartcapture" ||
            lower == "com.google.android.markup" ||
            lower.contains("screenshot") ||
            lower.contains(".inputmethod.") ||
            lower.contains("honeyboard")
    }

    private fun handleForegroundPackageInternal(pkg: String?) {
        if (pkg == null) return
        if (isTransientForegroundPackage(pkg)) {
            return
        }
        val prevPkg = lastProcessedForegroundPackage
        val pkgChanged = prevPkg != pkg
        var clearedBlocked = false
        var clearedSwitchOverlay = false
        if (pkgChanged) {
            lastProcessedForegroundPackage = pkg
            transientIgnoreUntilMs = monotonicNowMs() + transientCooldownMs
            pendingFen = null
            pendingCount = 0
            frameSource?.invalidateCachedFrame()
            clearedBlocked = clearCaptureBlockedWarning(_boardRegion.value, clearStatusTo = "App switched — ready")
            if (prevPkg != null && (overlayVisible || currentState == MachineState.SHOWING_OVERLAY)) {
                clearOverlay()
                clearedSwitchOverlay = true
                if (currentState == MachineState.SHOWING_OVERLAY) {
                    transitionTo(MachineState.IDLE)
                }
            }
        }
        val shouldDisarm: Boolean
        synchronized(safetyLock) {
            latestForegroundPackage = pkg
            if (!autoclickArmed) {
                shouldDisarm = false
            } else {
                val target = armedTargetPackage
                if (target == null) {
                    if (pkg != ownPackageName) {
                        armedTargetPackage = pkg
                    }
                    shouldDisarm = false
                } else {
                    shouldDisarm = (pkg != target)
                    if (shouldDisarm) {
                        armedTargetPackage = null
                    }
                }
            }
        }
        if (shouldDisarm) {
            handleForceAppSwitchDisarm(pkg)
        } else if (clearedBlocked || clearedSwitchOverlay) {
            emitTelemetry(force = true)
        }
    }

    private fun handleForceAppSwitchDisarm(pkg: String) {
        if (lastProcessedForegroundPackage != pkg) {
            lastProcessedForegroundPackage = pkg
            frameSource?.invalidateCachedFrame()
        }
        clearCaptureBlockedWarning(_boardRegion.value)
        clearOverlay()
        autoclickArmed = false
        executeOnAnalysisReady = false
        synchronized(safetyLock) { armedTargetPackage = null }
        moveDispatcher?.emergencyAbort()
        moveDispatcher?.setArmed(false)
        reportStatus("App switched ($pkg) — autoclick disarmed")
        if (currentState == MachineState.CLICKING ||
            currentState == MachineState.VERIFYING ||
            currentState == MachineState.SHOWING_OVERLAY
        ) {
            transitionTo(MachineState.IDLE)
        }
        emitTelemetry(force = true)
    }

    private fun handleDisplayGeometryInternal(newBounds: ScreenRect) {
        autoclickArmed = false
        executeOnAnalysisReady = false
        synchronized(safetyLock) { armedTargetPackage = null }
        moveDispatcher?.emergencyAbort()
        moveDispatcher?.setArmed(false)
        cancelAnalysis()
        clearOverlay()
        frameChangeDetector.reset()
        effectiveTracker?.resetCalibration()
        pendingFen = null
        pendingCount = 0

        val region = _boardRegion.value
        val outOfBounds = region != null && (region.right > newBounds.right || region.bottom > newBounds.bottom)
        if (outOfBounds) {
            paused = true
            reportStatus("Display rotated — autoclick disarmed; re-select board region")
            overlayController?.setWarning("Display rotated — re-select region", null)
            transitionTo(MachineState.PAUSED)
        } else {
            reportStatus("Display geometry changed — autoclick disarmed")
            if (region != null && currentState != MachineState.PAUSED && currentState != MachineState.REGION_SELECT) {
                transitionTo(MachineState.CALIBRATE)
            }
        }
        emitTelemetry(force = true)
    }

    private fun handleProjectionStoppedInternal() {
        autoclickArmed = false
        executeOnAnalysisReady = false
        synchronized(safetyLock) { armedTargetPackage = null }
        moveDispatcher?.emergencyAbort()
        moveDispatcher?.setArmed(false)
        cancelAnalysis()
        clearOverlay()
        paused = true
        reportStatus("Screen capture stopped — grant Screen Capture permission to resume")
        overlayController?.setWarning("Screen capture stopped — re-grant permission", _boardRegion.value)
        transitionTo(MachineState.PAUSED)
        emitTelemetry(force = true)
    }

    // ------------------------------------------------------------------
    // State handlers
    // ------------------------------------------------------------------

    private fun handleInit() {
        val region = _boardRegion.value
        when {
            !isCaptureActive() -> {
                appendLog("INFO", "State INIT -> IDLE (Screen Capture inactive)")
                reportStatus("Idle — tap Start Capture to begin")
                transitionTo(MachineState.IDLE)
            }
            region != null && region.isValid -> {
                appendLog("INFO", "State INIT -> CALIBRATE with region=$region")
                transitionTo(MachineState.CALIBRATE)
            }
            else -> {
                appendLog("INFO", "State INIT -> IDLE (awaiting Auto-Detect or Select Region)")
                reportStatus("Capture active — tap Auto-Detect or Select Region")
                transitionTo(MachineState.IDLE)
            }
        }
    }

    private suspend fun handlePaused() {
        emitTelemetry()
        sleepInterruptible(PAUSED_POLL_MS)
    }

    private suspend fun handleRegionSelect() {
        appendLog("INFO", "State: REGION_SELECT")
        if (!regionSelectInFlight.compareAndSet(false, true)) {
            transitionTo(MachineState.IDLE)
            return
        }
        val wasOverlayVisible = overlayVisible
        if (wasOverlayVisible) {
            overlayController?.setOverlayVisible(false)
        }

        val selected = try {
            regionSelector?.selectRegion()
        } finally {
            regionSelectInFlight.set(false)
            if (wasOverlayVisible && currentState == MachineState.REGION_SELECT) {
                overlayController?.setOverlayVisible(true)
            }
        }

        if (currentState != MachineState.REGION_SELECT) {
            return
        }

        if (selected == null || !selected.isValid) {
            appendLog("INFO", "Region selection cancelled or unavailable")
            reportStatus("Region selection cancelled")
            transitionTo(MachineState.IDLE)
            return
        }

        val refined = if (isCaptureActive()) maybeRefineManualRegion(selected) else selected
        saveRegionInternal(refined)
        detectionFailures = 0
        lastAutoclickedFen = null
        clearGameOverState(resetClock = true)
        effectiveTracker?.resetCalibration()
        frameChangeDetector.reset()
        overlayController?.flashBoardLocked(refined, 1200L)
        reportStatus("Board region saved (${refined.width}×${refined.height} px)")
        if (!isCaptureActive()) {
            transitionTo(MachineState.IDLE)
            return
        }
        if (!attemptImmediateCalibrationOnLiveFrame(refined)) {
            transitionTo(MachineState.CALIBRATE)
        }
    }

    private suspend fun maybeRefineManualRegion(rect: ScreenRect): ScreenRect {
        val locator = yoloLocator ?: return rect
        if (!locator.isAvailable()) return rect
        val frame = frameSource?.acquireLatestFrame() ?: return rect
        return frame.use { f ->
            runCatching {
                locator.refineManualRegion(
                    rgba = f.buffer,
                    imgWidth = f.width,
                    imgHeight = f.height,
                    rowStride = f.rowStride,
                    pixelStride = f.pixelStride,
                    physRect = rect,
                    reader = boardReader,
                    sourceIsBgr = f.isBgr,
                )
            }.onFailure { err ->
                appendLog("WARN", "refineManualRegion failed: ${err.message}")
            }.getOrDefault(rect)
        }
    }

    private suspend fun runAutoDetectBoard(
        excludeRects: List<ScreenRect>,
        passive: Boolean = false,
    ) {
        if (!isCaptureActive()) {
            appendLog("WARN", "Auto-detect ignored — Screen Capture is inactive")
            reportStatus("Start Screen Capture first")
            emitTelemetry(force = true)
            return
        }
        if (ownAppInForeground) {
            appendLog("INFO", "Auto-detect skipped while own app is in foreground")
            reportStatus("Switch to your chess app, then tap Detect")
            emitTelemetry(force = true)
            return
        }

        // Unconditional hard reset before re-detecting
        cancelAnalysis()
        paused = false
        autoplayLocked = false
        lowConfWarningActive = false
        captureBlockedWarningActive = false
        verifyRetries = 0
        promoSlotRetries = 0
        retryPromoSlotOnly = false
        pendingPromotionMove = null
        expectedFen = null
        lastBestMoveUci = null
        lastAnalysisResult = null
        lastStableFen = null
        lastBaseFen = null
        lastAutoclickedFen = null
        pendingFen = null
        pendingCount = 0
        detectionFailures = 0
        lastArmedWaitingForOpponentAtMs = 0L
        latestClockUpdatedAtMs = 0L
        latestClockSnapshot = ClockSnapshot()
        _boardRegion.value = null
        effectiveTracker?.resetCalibration()
        frameChangeDetector.reset()
        clearGameOverState(resetClock = true)
        clearOverlay()
        overlayController?.setWarning(null, null)
        transitionTo(MachineState.IDLE)

        appendLog("INFO", "Running automatic board detection (passive=$passive)...")
        reportStatus("Auto-detecting chessboard...")

        val frame = frameSource?.acquireNextNonNullFrame(400L) ?: captureCleanFrame(allowTempHide = true)
        if (frame == null) {
            reportStatus("Auto-detect failed (capture unavailable)")
            emitTelemetry(force = true)
            return
        }

        val locator = yoloLocator
        if (locator == null || !locator.isAvailable()) {
            frame.close()
            reportStatus("Auto-detect unavailable — try Select Region")
            emitTelemetry(force = true)
            return
        }

        var (detected, frameStats) = frame.use { f ->
            val res = runCatching {
                locator.locateBoard(
                    rgba = f.buffer,
                    imgWidth = f.width,
                    imgHeight = f.height,
                    rowStride = f.rowStride,
                    pixelStride = f.pixelStride,
                    excludeRects = excludeRects,
                    reader = boardReader,
                    sourceIsBgr = f.isBgr,
                    passiveMode = passive,
                )
            }.onFailure { exc ->
                appendLog("ERROR", "Auto-detect locateBoard error: ${exc.message}")
            }.getOrNull()
            val stats = if (res == null || !res.rect.isValid) {
                locator.lastFrameStats ?: VisionPreprocessor.sampleFrameLuminanceStats(
                    rgba = f.buffer,
                    imgWidth = f.width,
                    imgHeight = f.height,
                    rowStride = f.rowStride,
                    pixelStride = f.pixelStride,
                    sourceIsBgr = f.isBgr,
                )
            } else {
                if (res.initialRead != null && !res.lowPieceConfidenceHint) {
                    updateClockFromFrame(f, res.rect)
                    frameChangeDetector.evaluate(
                        rgba = f.buffer,
                        imgWidth = f.width,
                        imgHeight = f.height,
                        rowStride = f.rowStride,
                        pixelStride = f.pixelStride,
                        boardRect = res.rect,
                        sourceIsBgr = f.isBgr,
                    )
                }
                null
            }
            res to stats
        }

        if ((detected == null || !detected.rect.isValid) && frameStats?.isBlankOrSecureBlocked == true) {
            frameSource?.invalidateCachedFrame()
            val retryFrame = frameSource?.acquireNextNonNullFrame(350L)
            if (retryFrame != null) {
                val (retryRes, retryStats) = retryFrame.use { rf ->
                    val res = runCatching {
                        locator.locateBoard(
                            rgba = rf.buffer,
                            imgWidth = rf.width,
                            imgHeight = rf.height,
                            rowStride = rf.rowStride,
                            pixelStride = rf.pixelStride,
                            excludeRects = excludeRects,
                            reader = boardReader,
                            sourceIsBgr = rf.isBgr,
                            passiveMode = passive,
                        )
                    }.onFailure { exc ->
                        appendLog("ERROR", "Auto-detect retry locateBoard error: ${exc.message}")
                    }.getOrNull()
                    val stats = if (res == null || !res.rect.isValid) {
                        locator.lastFrameStats ?: VisionPreprocessor.sampleFrameLuminanceStats(
                            rgba = rf.buffer,
                            imgWidth = rf.width,
                            imgHeight = rf.height,
                            rowStride = rf.rowStride,
                            pixelStride = rf.pixelStride,
                            sourceIsBgr = rf.isBgr,
                        )
                    } else {
                        if (res.initialRead != null && !res.lowPieceConfidenceHint) {
                            updateClockFromFrame(rf, res.rect)
                            frameChangeDetector.evaluate(
                                rgba = rf.buffer,
                                imgWidth = rf.width,
                                imgHeight = rf.height,
                                rowStride = rf.rowStride,
                                pixelStride = rf.pixelStride,
                                boardRect = res.rect,
                                sourceIsBgr = rf.isBgr,
                            )
                        }
                        null
                    }
                    res to stats
                }
                detected = retryRes
                if (retryStats != null) {
                    frameStats = retryStats
                }
            }
        }

        if (locator.lastDiagnosticMessage.isNotBlank()) {
            appendLog("INFO", locator.lastDiagnosticMessage)
        }

        if (detected == null || !detected.rect.isValid) {
            if (frameStats?.isBlankOrSecureBlocked == true) {
                val blockedMsg = resolveCaptureBlockedMessage()
                val fgPkg = synchronized(safetyLock) { latestForegroundPackage }
                val singleApp = frameSource?.singleAppDetected?.value == true
                captureBlockedWarningActive = true
                appendLog(
                    "WARN",
                    "Captured frame is blank/black (fgPkg=${fgPkg ?: "unknown"}, singleApp=$singleApp, meanLuma=${"%.1f".format(java.util.Locale.US, frameStats.meanLuma)}, p95Luma=${frameStats.p95Luma}, maxLuma=${frameStats.maxLuma}) — $blockedMsg",
                )
                reportStatus(blockedMsg)
                overlayController?.setWarning(blockedMsg, _boardRegion.value)
            } else {
                clearCaptureBlockedWarning(_boardRegion.value)
                appendLog("WARN", "Auto-detect could not locate a chessboard on screen")
                reportStatus("No chessboard detected — try Select Region")
            }
            emitTelemetry(force = true)
            return
        }
        clearCaptureBlockedWarning(detected.rect)

        val physRect = detected.rect
        saveRegionInternal(physRect)
        if (detected.lowPieceConfidenceHint) {
            appendLog("WARN", NOVELTY_SPRITE_HINT)
            reportStatus(NOVELTY_SPRITE_HINT)
            overlayController?.flashBoardLocked(physRect, 1400L)
        } else {
            reportStatus("Detected board (${physRect.width}×${physRect.height} px)")
            overlayController?.flashBoardLocked(physRect, 1400L)
            val initRead = detected.initialRead
            val orientCompatible = initRead != null &&
                (config.orientation == BoardOrientation.AUTO || initRead.resolvedOrientation == config.orientation)
            if (initRead != null && orientCompatible) {
                if (config.orientation == BoardOrientation.AUTO &&
                    (initRead.resolvedOrientation == BoardOrientation.WHITE_BOTTOM ||
                        initRead.resolvedOrientation == BoardOrientation.BLACK_BOTTOM)
                ) {
                    updateResolvedOrientation(initRead.resolvedOrientation)
                }
                val tracker = effectiveTracker
                val directFen = tracker?.detectFromRead(initRead)
                if (directFen != null && isPlausibleInitialCalibrationFen(directFen)) {
                    appendLog("INFO", "Auto-detect direct calibration committed: $directFen")
                    lastStableFen = directFen
                    lastBaseFen = directFen
                    detectionFailures = 0
                    if (config.orientation == BoardOrientation.AUTO) {
                        val detOrient = tracker.resolvedOrientation
                        if (detOrient == BoardOrientation.WHITE_BOTTOM || detOrient == BoardOrientation.BLACK_BOTTOM) {
                            updateResolvedOrientation(detOrient)
                        }
                    }
                    if (checkGameOver(directFen)) {
                        return
                    }
                    emitTelemetry(force = true)
                    if (fenTurn(directFen) == ourColor) {
                        transitionTo(MachineState.DETECTED_MOVE)
                    } else {
                        transitionTo(MachineState.IDLE)
                    }
                    return
                } else if (directFen != null) {
                    appendLog("WARN", "Rejected implausible direct auto-detect FEN ($directFen) — falling back to CALIBRATE")
                    tracker?.resetCalibration()
                }
            }
        }

        if (!attemptImmediateCalibrationOnLiveFrame(physRect)) {
            transitionTo(MachineState.CALIBRATE)
        }
        emitTelemetry(force = true)
    }

    private suspend fun runResync() {
        paused = false
        autoplayLocked = false
        verifyRetries = 0
        lowConfWarningActive = false
        captureBlockedWarningActive = false
        lastAutoclickedFen = null
        executeOnAnalysisReady = false
        pendingPromotionMove = null
        promoSlotRetries = 0
        retryPromoSlotOnly = false
        pendingFen = null
        pendingCount = 0
        val wasFlagGameOver = gameOverReason == GameOverReason.FLAGGED_SELF ||
            gameOverReason == GameOverReason.FLAGGED_OPPONENT
        clearGameOverState(resetClock = wasFlagGameOver)
        frameChangeDetector.reset()
        cancelAnalysis()
        clearOverlay()

        val region = _boardRegion.value
        overlayController?.setWarning(null, region)

        if (!isCaptureActive()) {
            reportStatus("Start Screen Capture first")
            transitionTo(MachineState.IDLE)
            return
        }

        if (region == null || !region.isValid) {
            reportStatus("No board region set — tap Auto-Detect or Select Region")
            transitionTo(MachineState.IDLE)
            return
        }

        val tracker = effectiveTracker
        lastArmedWaitingForOpponentAtMs = 0L
        if (tracker != null && tracker.calibrated) {
            val frame = captureCleanFrame(allowTempHide = false)
            val detectedFen = frame?.use { f ->
                updateClockFromFrame(f, region)
                tracker.detect(f, region)
            }
                ?: tracker.lastFen
                ?: lastStableFen
            if (detectedFen != null) {
                if (checkGameOver(detectedFen)) {
                    return
                }
                val effectiveFen = if (fenTurn(detectedFen) != ourColor) {
                    val overridden = forceFenTurn(detectedFen, ourColor)
                    if (overridden != null) {
                        tracker.forceSyncFen(overridden)
                        appendLog("INFO", "Resync turn override: forcing sideToMove=$ourColor")
                        overridden
                    } else {
                        detectedFen
                    }
                } else {
                    detectedFen
                }
                lastStableFen = effectiveFen
                lastBaseFen = effectiveFen
                if (checkGameOver(effectiveFen)) {
                    return
                }
                reportStatus("Resync successful — tracking resumed")
                emitTelemetry(force = true)
                if (fenTurn(effectiveFen) == ourColor) {
                    transitionTo(MachineState.DETECTED_MOVE)
                } else {
                    transitionTo(MachineState.IDLE)
                }
                return
            }
        }

        detectionFailures = 0
        reportStatus("Resyncing calibration in selected region...")
        emitTelemetry(force = true)
        transitionTo(MachineState.CALIBRATE)
    }

    private fun validateInitialCalibration(
        f: CapturedFrame,
        region: ScreenRect,
        detectedFen: String,
    ): Boolean {
        val cropStats = VisionPreprocessor.sampleFrameLuminanceStats(
            rgba = f.buffer,
            imgWidth = f.width,
            imgHeight = f.height,
            rowStride = f.rowStride,
            pixelStride = f.pixelStride,
            cropRect = region,
            sourceIsBgr = f.isBgr,
        )
        val has8x8Grid = if (cropStats.p95Luma - cropStats.minLuma >= 12 &&
            minOf(region.width, region.height) >= 96
        ) {
            CheckerboardFallbackLocator.scoreCheckerboard8x8(
                rgba = f.buffer,
                imgWidth = f.width,
                imgHeight = f.height,
                rowStride = f.rowStride,
                pixelStride = f.pixelStride,
                rect = region,
                sourceIsBgr = f.isBgr,
            ) >= 0.22f
        } else {
            true
        }
        val plausiblePieces = isPlausibleInitialCalibrationFen(detectedFen)
        if (!has8x8Grid || !plausiblePieces) {
            appendLog("WARN", "Rejected phantom calibration ($detectedFen): gridOk=$has8x8Grid piecesOk=$plausiblePieces")
            effectiveTracker?.resetCalibration()
            return false
        }
        return true
    }

    private suspend fun attemptImmediateCalibrationOnLiveFrame(region: ScreenRect): Boolean {
        val tracker = effectiveTracker ?: return false
        val frame = captureCleanFrame(allowTempHide = overlayVisible) ?: return false
        val (fen, cropStats) = frame.use { f ->
            recordFpsTick()
            updateClockFromFrame(f, region)
            val rawDetected = tracker.detect(f, region)
            val validDetected = if (rawDetected != null && validateInitialCalibration(f, region, rawDetected)) {
                rawDetected
            } else {
                null
            }
            val stats = if (validDetected != null) {
                frameChangeDetector.evaluate(
                    rgba = f.buffer,
                    imgWidth = f.width,
                    imgHeight = f.height,
                    rowStride = f.rowStride,
                    pixelStride = f.pixelStride,
                    boardRect = region,
                    sourceIsBgr = f.isBgr,
                )
                null
            } else {
                VisionPreprocessor.sampleFrameLuminanceStats(
                    rgba = f.buffer,
                    imgWidth = f.width,
                    imgHeight = f.height,
                    rowStride = f.rowStride,
                    pixelStride = f.pixelStride,
                    cropRect = region,
                    sourceIsBgr = f.isBgr,
                )
            }
            validDetected to stats
        }
        if (fen == null) {
            if (cropStats?.isBlankOrSecureBlocked == true) {
                val blockedMsg = resolveCaptureBlockedMessage()
                val fgPkg = synchronized(safetyLock) { latestForegroundPackage }
                val singleApp = frameSource?.singleAppDetected?.value == true
                captureBlockedWarningActive = true
                appendLog(
                    "WARN",
                    "Immediate calibration frame is blank/black (fgPkg=${fgPkg ?: "unknown"}, singleApp=$singleApp, meanLuma=${"%.1f".format(java.util.Locale.US, cropStats.meanLuma)}, maxLuma=${cropStats.maxLuma}) — $blockedMsg",
                )
                reportStatus(blockedMsg)
                overlayController?.setWarning(blockedMsg, region)
            } else {
                clearCaptureBlockedWarning(region, clearStatusTo = "Searching for chessboard in selected region...")
            }
            if (currentClockFlagReason() != GameOverReason.NONE) {
                enterGameOver(currentClockFlagReason(), lastStableFen)
                return true
            }
            return false
        }
        clearCaptureBlockedWarning(region)

        appendLog("INFO", "Immediate calibration detected: $fen")
        lastStableFen = fen
        lastBaseFen = fen
        detectionFailures = 0
        if (config.orientation == BoardOrientation.AUTO) {
            val detOrient = tracker.resolvedOrientation
            if (detOrient == BoardOrientation.WHITE_BOTTOM || detOrient == BoardOrientation.BLACK_BOTTOM) {
                updateResolvedOrientation(detOrient)
            }
        }
        if (checkGameOver(fen)) {
            return true
        }
        reportStatus("Calibration successful")
        emitTelemetry(force = true)
        if (fenTurn(fen) == ourColor) {
            transitionTo(MachineState.DETECTED_MOVE)
        } else {
            transitionTo(MachineState.IDLE)
        }
        return true
    }

    private suspend fun handleCalibrate() {
        if (!isCaptureActive()) {
            reportStatus("Screen Capture inactive — tap Start Capture")
            transitionTo(MachineState.IDLE)
            return
        }
        if (ownAppInForeground) {
            emitTelemetry()
            sleepInterruptible(PAUSED_POLL_MS)
            return
        }
        val region = _boardRegion.value
        if (region == null || !region.isValid) {
            reportStatus("No board region set — tap Auto-Detect or Select Region")
            transitionTo(MachineState.IDLE)
            return
        }
        val tracker = effectiveTracker
        if (detectionFailures == 0) {
            tracker?.resetCalibration()
        }

        val frame = captureCleanFrame(allowTempHide = overlayVisible)
        if (frame == null) {
            handleCalibrateFailure()
            return
        }

        val (fen, cropStats) = frame.use { f ->
            recordFpsTick()
            updateClockFromFrame(f, region)
            val rawDetected = tracker?.detect(f, region)
            val validDetected = if (rawDetected != null && validateInitialCalibration(f, region, rawDetected)) {
                rawDetected
            } else {
                null
            }
            val stats = if (validDetected != null) {
                frameChangeDetector.evaluate(
                    rgba = f.buffer,
                    imgWidth = f.width,
                    imgHeight = f.height,
                    rowStride = f.rowStride,
                    pixelStride = f.pixelStride,
                    boardRect = region,
                    sourceIsBgr = f.isBgr,
                )
                null
            } else {
                VisionPreprocessor.sampleFrameLuminanceStats(
                    rgba = f.buffer,
                    imgWidth = f.width,
                    imgHeight = f.height,
                    rowStride = f.rowStride,
                    pixelStride = f.pixelStride,
                    cropRect = region,
                    sourceIsBgr = f.isBgr,
                )
            }
            validDetected to stats
        }

        if (fen != null) {
            clearCaptureBlockedWarning(region)
            appendLog("INFO", "Calibration detected: $fen")
            lastStableFen = fen
            lastBaseFen = fen
            detectionFailures = 0

            if (config.orientation == BoardOrientation.AUTO && tracker != null) {
                val detOrient = tracker.resolvedOrientation
                if (detOrient == BoardOrientation.WHITE_BOTTOM || detOrient == BoardOrientation.BLACK_BOTTOM) {
                    updateResolvedOrientation(detOrient)
                }
            }

            if (checkGameOver(fen)) {
                return
            }
            reportStatus("Calibration successful")
            emitTelemetry(force = true)
            if (fenTurn(fen) == ourColor) {
                transitionTo(MachineState.DETECTED_MOVE)
            } else {
                transitionTo(MachineState.IDLE)
            }
        } else if (currentClockFlagReason() != GameOverReason.NONE) {
            enterGameOver(currentClockFlagReason(), lastStableFen)
        } else if (cropStats?.isBlankOrSecureBlocked == true) {
            val blockedMsg = resolveCaptureBlockedMessage()
            val fgPkg = synchronized(safetyLock) { latestForegroundPackage }
            val singleApp = frameSource?.singleAppDetected?.value == true
            captureBlockedWarningActive = true
            appendLog(
                "WARN",
                "Calibration frame is blank/black (fgPkg=${fgPkg ?: "unknown"}, singleApp=$singleApp, meanLuma=${"%.1f".format(java.util.Locale.US, cropStats.meanLuma)}, maxLuma=${cropStats.maxLuma}) — $blockedMsg",
            )
            overlayController?.setWarning(blockedMsg, region)
            reportStatus(blockedMsg)
            detectionFailures++
            sleepInterruptible(1000L)
        } else {
            clearCaptureBlockedWarning(region, clearStatusTo = "Searching for chessboard in selected region...")
            handleCalibrateFailure()
        }
    }

    private suspend fun handleCalibrateFailure() {
        if (!isCaptureActive()) {
            detectionFailures = 0
            reportStatus("Screen Capture inactive — tap Start Capture")
            transitionTo(MachineState.IDLE)
            return
        }
        detectionFailures++
        if (detectionFailures == 3) {
            reportStatus("No chessboard detected in selected region — click Select Region or Auto-Detect")
        } else if (detectionFailures >= CALIBRATE_MAX_FAILURES) {
            detectionFailures = 0
            if (_boardRegion.value == null) {
                reportStatus("Calibration failed — tap Auto-Detect or Select Region")
                transitionTo(MachineState.IDLE)
                return
            }
            reportStatus("Waiting for game start in selected region — select region or auto-detect if board moved")
        }
        sleepInterruptible(1000L)
    }

    private suspend fun handleIdle() {
        val tracker = effectiveTracker
        val region = _boardRegion.value
        val pollMs = computePollIntervalMs()
        if (!isCaptureActive() || ownAppInForeground || tracker == null || region == null || !region.isValid) {
            if (captureBlockedWarningActive && isCaptureActive() && !ownAppInForeground) {
                val peek = frameSource?.acquireLatestFrame()
                val isLit = peek?.use { pf ->
                    !VisionPreprocessor.sampleFrameLuminanceStats(
                        rgba = pf.buffer,
                        imgWidth = pf.width,
                        imgHeight = pf.height,
                        rowStride = pf.rowStride,
                        pixelStride = pf.pixelStride,
                        sourceIsBgr = pf.isBgr,
                    ).isBlankOrSecureBlocked
                } == true
                if (isLit) {
                    clearCaptureBlockedWarning(region, clearStatusTo = "Capture active — tap Auto-Detect or Select Region")
                }
            }
            emitTelemetry()
            sleepInterruptible(pollMs)
            return
        }

        if (monotonicNowMs() < transientIgnoreUntilMs) {
            emitTelemetry()
            sleepInterruptible(pollMs)
            return
        }

        if (gameOverReason == GameOverReason.NONE && currentClockFlagReason() != GameOverReason.NONE) {
            enterGameOver(currentClockFlagReason(), lastStableFen)
            return
        }

        val overlay = overlayController
        val maskCheckRequired = overlayVisible &&
            overlay != null &&
            overlay.flagSecureMode.value != FlagSecureMode.PASS_THROUGH

        var sawLitFrameInIdle = false
        val fen: String? = if (maskCheckRequired) {
            val rawFrame = frameSource?.acquireLatestFrame()
            if (rawFrame == null) {
                emitTelemetry()
                sleepInterruptible(pollMs)
                return
            }
            val now = monotonicNowMs()
            val strokes = overlay!!.currentOcclusionStrokes(region)
            var checkedClockOnRaw = false
            val needDetect = rawFrame.use { f ->
                recordFpsTick()
                if (captureBlockedWarningActive) {
                    sawLitFrameInIdle = !VisionPreprocessor.sampleFrameLuminanceStats(
                        rgba = f.buffer,
                        imgWidth = f.width,
                        imgHeight = f.height,
                        rowStride = f.rowStride,
                        pixelStride = f.pixelStride,
                        cropRect = region,
                        sourceIsBgr = f.isBgr,
                    ).isBlankOrSecureBlocked
                }
                val mask = frameChangeDetector.buildSampleMask(
                    imgWidth = f.width,
                    imgHeight = f.height,
                    boardRect = region,
                    occlusionStrokes = strokes,
                )
                val eval = frameChangeDetector.evaluate(
                    rgba = f.buffer,
                    imgWidth = f.width,
                    imgHeight = f.height,
                    rowStride = f.rowStride,
                    pixelStride = f.pixelStride,
                    boardRect = region,
                    sampleMask = mask,
                    sourceIsBgr = f.isBgr,
                )
                val need = eval.decision == FrameChangeDecision.CHANGED ||
                    eval.decision == FrameChangeDecision.FIRST_FRAME ||
                    pendingCount > 0 ||
                    detectionFailures > 0 ||
                    lastStableFen == null ||
                    newGameResetFrames > 0 ||
                    (eval.needsPeriodicPeek && (now - lastIdlePeekAtMs) >= PERIODIC_PEEK_INTERVAL_MS)
                if (!need) {
                    updateClockFromFrame(f, region)
                    checkedClockOnRaw = true
                }
                need
            }
            if (!needDetect) {
                if (sawLitFrameInIdle && clearCaptureBlockedWarning(region, clearStatusTo = "Tracking resumed")) {
                    emitTelemetry(force = true)
                }
                if (checkedClockOnRaw &&
                    gameOverReason == GameOverReason.NONE &&
                    currentClockFlagReason() != GameOverReason.NONE
                ) {
                    enterGameOver(currentClockFlagReason(), lastStableFen)
                    return
                }
                emitTelemetry()
                sleepInterruptible(pollMs)
                return
            }
            lastIdlePeekAtMs = now
            val cleanFrame = captureCleanFrame(allowTempHide = true)
            if (cleanFrame == null) {
                emitTelemetry()
                sleepInterruptible(pollMs)
                return
            }
            cleanFrame.use { cf ->
                if (captureBlockedWarningActive && !sawLitFrameInIdle) {
                    sawLitFrameInIdle = !VisionPreprocessor.sampleFrameLuminanceStats(
                        rgba = cf.buffer,
                        imgWidth = cf.width,
                        imgHeight = cf.height,
                        rowStride = cf.rowStride,
                        pixelStride = cf.pixelStride,
                        cropRect = region,
                        sourceIsBgr = cf.isBgr,
                    ).isBlankOrSecureBlocked
                }
                updateClockFromFrame(cf, region)
                if (gameOverReason == GameOverReason.NONE && currentClockFlagReason() != GameOverReason.NONE) {
                    null
                } else {
                    tracker.detect(cf, region)
                }
            }
        } else {
            val frame = captureCleanFrame(allowTempHide = false)
            if (frame == null) {
                emitTelemetry()
                sleepInterruptible(pollMs)
                return
            }
            var gatedReturn = false
            val det = frame.use { f ->
                recordFpsTick()
                if (captureBlockedWarningActive) {
                    sawLitFrameInIdle = !VisionPreprocessor.sampleFrameLuminanceStats(
                        rgba = f.buffer,
                        imgWidth = f.width,
                        imgHeight = f.height,
                        rowStride = f.rowStride,
                        pixelStride = f.pixelStride,
                        cropRect = region,
                        sourceIsBgr = f.isBgr,
                    ).isBlankOrSecureBlocked
                }
                updateClockFromFrame(f, region)
                if (gameOverReason == GameOverReason.NONE && currentClockFlagReason() != GameOverReason.NONE) {
                    return@use null
                }
                val shouldGate = gateIdleOnFrameChange &&
                    pendingCount == 0 &&
                    lastStableFen != null &&
                    detectionFailures == 0 &&
                    newGameResetFrames == 0
                if (shouldGate) {
                    val eval = frameChangeDetector.evaluate(
                        rgba = f.buffer,
                        imgWidth = f.width,
                        imgHeight = f.height,
                        rowStride = f.rowStride,
                        pixelStride = f.pixelStride,
                        boardRect = region,
                        sourceIsBgr = f.isBgr,
                    )
                    if (eval.decision == FrameChangeDecision.UNCHANGED || eval.decision == FrameChangeDecision.SETTLING) {
                        gatedReturn = true
                        return@use null
                    }
                }
                tracker.detect(f, region)
            }
            if (gameOverReason == GameOverReason.NONE && currentClockFlagReason() != GameOverReason.NONE) {
                enterGameOver(currentClockFlagReason(), lastStableFen)
                return
            }
            if (gatedReturn) {
                if (sawLitFrameInIdle && clearCaptureBlockedWarning(region, clearStatusTo = "Tracking resumed")) {
                    emitTelemetry(force = true)
                }
                emitTelemetry()
                sleepInterruptible(pollMs)
                return
            }
            det
        }

        if ((sawLitFrameInIdle || fen != null) && captureBlockedWarningActive) {
            if (clearCaptureBlockedWarning(region, clearStatusTo = "Tracking resumed")) {
                emitTelemetry(force = true)
            }
        }

        if (gameOverReason == GameOverReason.NONE && currentClockFlagReason() != GameOverReason.NONE) {
            enterGameOver(currentClockFlagReason(), lastStableFen)
            return
        }

        if (fen == null) {
            pendingCount = 0
            pendingFen = null
            detectionFailures++
            if (gameOverReason != GameOverReason.NONE) {
                newGameResetFrames = 0
                emitTelemetry()
                sleepInterruptible(pollMs)
                return
            }
            if (detectionFailures >= 6) {
                lastAutoclickedFen = null
            }
            if (detectionFailures >= maxDetectionFailures) {
                detectionFailures = 0
                appendLog("WARN", "Detection failing for $maxDetectionFailures polls; board may be occluded")
                if (overlayEnabled) {
                    overlayController?.setWarning("Board tracking lost — verify region", region)
                    lowConfWarningActive = true
                }
            }
            emitTelemetry()
            sleepInterruptible(pollMs)
            return
        }

        detectionFailures = 0

        if (tracker.calibrated) {
            val conf = tracker.lastConfidence
            if (conf < config.confidenceThreshold) {
                pendingCount = 0
                pendingFen = null
                if (gameOverReason != GameOverReason.NONE) {
                    newGameResetFrames = 0
                } else if (!lowConfWarningActive && overlayEnabled) {
                    overlayController?.setWarning(
                        "Low vision confidence (${(conf * 100).toInt()}%)",
                        region,
                    )
                    lowConfWarningActive = true
                }
                emitTelemetry()
                sleepInterruptible(pollMs)
                return
            } else if (lowConfWarningActive) {
                lowConfWarningActive = false
                overlayController?.setWarning(null, region)
            }
        }

        if (gameOverReason != GameOverReason.NONE) {
            pendingCount = 0
            pendingFen = null
            val placement = fen.trim().substringBefore(' ')
            val flagActive = currentClockFlagReason() != GameOverReason.NONE
            if (placement == ChessBoard.STARTING_BOARD_FEN && !flagActive) {
                newGameResetFrames++
                if (newGameResetFrames >= 2) {
                    clearGameOverState(resetClock = true)
                    lastAutoclickedFen = null
                    pendingFen = null
                    pendingCount = 0
                    lastStableFen = null
                    lastBaseFen = null
                    appendLog("INFO", "New game detected — resuming board tracking")
                    reportStatus("New game detected")
                    return
                }
            } else {
                newGameResetFrames = 0
            }
            emitTelemetry()
            sleepInterruptible(pollMs)
            return
        }

        if (checkGameOver(fen)) {
            return
        }

        if (config.orientation == BoardOrientation.AUTO) {
            val detOrient = tracker.resolvedOrientation
            if ((detOrient == BoardOrientation.WHITE_BOTTOM || detOrient == BoardOrientation.BLACK_BOTTOM) &&
                detOrient != resolvedOrientation
            ) {
                updateResolvedOrientation(detOrient)
            }
        }

        // Stability gate (consecutive identical FEN frames >= effectiveStabilityFrames)
        if (fen == pendingFen) {
            pendingCount++
        } else {
            pendingFen = fen
            pendingCount = 1
        }

        if (pendingCount >= effectiveStabilityFrames(tracker)) {
            pendingCount = 0
            pendingFen = null
            if (fen != lastStableFen) {
                // Same-placement guard: never flip turn on an identical 64-square placement
                val prevPlacement = lastStableFen?.substringBefore(' ')
                if (prevPlacement != null && fen.substringBefore(' ') == prevPlacement) {
                    emitTelemetry()
                    sleepInterruptible(pollMs)
                    return
                }
                appendLog("INFO", "Stable position change: $fen")
                lastAutoclickedFen = null
                emitTelemetry(force = true)
                transitionTo(MachineState.WAITING_OPPONENT)
                return
            }
        }

        emitTelemetry()
        sleepInterruptible(pollMs)
    }

    private fun handleWaitingOpponent() {
        val fen = effectiveTracker?.lastFen
        if (fen == null) {
            transitionTo(MachineState.IDLE)
            return
        }
        val turn = fenTurn(fen)
        if (turn == null) {
            appendLog("WARN", "Invalid FEN in WAITING_OPPONENT: $fen")
            transitionTo(MachineState.IDLE)
            return
        }
        if (turn == ourColor) {
            appendLog("INFO", "Our turn (side=$turn) – opponent moved")
            transitionTo(MachineState.DETECTED_MOVE)
        } else {
            lastStableFen = fen
            transitionTo(MachineState.IDLE)
        }
    }

    private fun handleDetectedMove() {
        appendLog("INFO", "State: DETECTED_MOVE")
        val fen = effectiveTracker?.lastFen
        if (fen == null) {
            transitionTo(MachineState.IDLE)
            return
        }
        if (checkGameOver(fen)) {
            return
        }

        effectiveTracker?.setExpectedPromotion(null)

        if (lastBaseFen != null && !fensMatch(fen, lastBaseFen!!)) {
            lastAutoclickedFen = null
        }
        lastBaseFen = fen
        lastStableFen = fen
        expectedFen = null
        pendingPromotionMove = null
        promoSlotRetries = 0
        retryPromoSlotOnly = false
        emitTelemetry(force = true)

        delayStartMs = monotonicNowMs()
        startAnalysis(fen)
        transitionTo(MachineState.ANALYZING)
    }

    private suspend fun handleAnalyzing() {
        var premoveCounter = 0
        var premoveConfirmCount = 0
        var premoveCandidatePlacement: String? = null

        while (!stopRequested.get()) {
            processPendingCommands()
            if (currentState != MachineState.ANALYZING) {
                return
            }

            premoveCounter++
            if (!ownAppInForeground && premoveCounter >= 5) {
                val changedPlacement = detectChangedPlacementDuringAnalysis()
                if (changedPlacement != null) {
                    if (changedPlacement == premoveCandidatePlacement) {
                        premoveConfirmCount++
                    } else {
                        premoveCandidatePlacement = changedPlacement
                        premoveConfirmCount = 1
                    }
                    if (premoveConfirmCount >= 2) {
                        appendLog("INFO", "Premove detected during analysis – cancelling")
                        cancelAnalysis()
                        transitionTo(MachineState.IDLE)
                        return
                    }
                    premoveCounter = 4
                } else {
                    premoveConfirmCount = 0
                    premoveCandidatePlacement = null
                    premoveCounter = 0
                }
            }

            val latestFen = effectiveTracker?.lastFen
            if (checkGameOver(latestFen)) {
                appendLog("INFO", "Game over during analysis")
                return
            }

            if (!analysisDone) {
                val budgetMs = thermalGovernor?.budgetFor(config)?.analysisTimeMs ?: config.analysisTimeMs
                val timeoutMs = minOf(budgetMs * 3L + 5_000L, 15_000L).coerceAtLeast(6_000L)
                if (monotonicNowMs() - analysisStartedAtMs > timeoutMs) {
                    appendLog("ERROR", "Engine analysis timed out (${timeoutMs}ms) – abandoning")
                    cancelAnalysis()
                    reportStatus("Engine timed out")
                    transitionTo(MachineState.IDLE)
                    return
                }
            }

            val timing = currentTimingProfile()
            val delayTargetMs = if (timing.isTimeScramble) {
                0L
            } else {
                (config.delaySeconds * 1000.0f).toLong().coerceAtLeast(0L)
            }
            val delayOk = (monotonicNowMs() - delayStartMs) >= delayTargetMs
            if (analysisDone && delayOk) {
                break
            }

            sleepInterruptible(ANALYZING_POLL_MS)
        }

        if (stopRequested.get() || currentState != MachineState.ANALYZING) {
            return
        }

        if (!boardMatchesBase()) {
            appendLog("INFO", "Position changed during analysis window – discarding stale result")
            cancelAnalysis()
            transitionTo(MachineState.IDLE)
            return
        }

        val bestMove = analysisMove
        val baseFen = lastBaseFen
        if (checkGameOver(baseFen)) {
            return
        }
        if (bestMove == null || baseFen == null) {
            appendLog("WARN", "Engine returned no move – going idle")
            transitionTo(MachineState.IDLE)
            return
        }

        val board = ChessBoard.fromFenOrNull(baseFen)
        if (board == null) {
            appendLog("WARN", "Invalid base FEN in ANALYZING: $baseFen")
            transitionTo(MachineState.IDLE)
            return
        }

        val legalMoves = board.legalMoves()
        val parsedMove = legalMoves.firstOrNull { it.toUci() == bestMove }
        if (parsedMove == null) {
            appendLog("WARN", "Engine produced illegal move $bestMove for $baseFen")
            transitionTo(MachineState.IDLE)
            return
        }

        val legalUcis = legalMoves.mapTo(HashSet(legalMoves.size)) { it.toUci() }
        val filteredResult = analysisResult?.let { res ->
            res.copy(lines = res.lines.filter { it.move in legalUcis })
        }
        analysisResult = filteredResult
        lastAnalysisResult = filteredResult

        board.push(parsedMove)
        expectedFen = board.fen()

        lastBestMoveUci = bestMove
        reportStatus("Analysis complete")
        emitTelemetry(force = true)

        val shouldClick = autoclickArmed || (config.mode == AppMode.AUTOCLICK) || executeOnAnalysisReady
        executeOnAnalysisReady = false

        when {
            !shouldClick -> {
                transitionTo(MachineState.SHOWING_OVERLAY)
            }
            autoplayLocked -> {
                appendLog("WARN", "Autoplay paused (previous verification failed) — resync to re-enable")
                reportStatus("Autoplay paused — resync to re-enable")
                transitionTo(MachineState.IDLE)
            }
            !autoclickArmed -> {
                appendLog("WARN", "Autoclick is disarmed — showing overlay/idle instead of clicking")
                reportStatus("Autoclick disarmed — arm autoclick to execute moves")
                if (overlayEnabled && overlayController != null) {
                    transitionTo(MachineState.SHOWING_OVERLAY)
                } else {
                    transitionTo(MachineState.IDLE)
                }
            }
            lastAutoclickedFen != null && fensMatch(baseFen, lastAutoclickedFen!!) -> {
                appendLog("INFO", "Skipping duplicate autoclick for already-played position")
                transitionTo(MachineState.IDLE)
            }
            !canExecuteAutoclickMove(baseFen, bestMove) -> {
                appendLog("WARN", "Blocked autoclick: turn/piece/clock guard prevented premove ($bestMove)")
                lastStableFen = baseFen
                transitionTo(MachineState.IDLE)
            }
            else -> {
                if (bestMove.length > 4) {
                    effectiveTracker?.setExpectedPromotion(bestMove[4])
                }
                transitionTo(MachineState.CLICKING)
            }
        }
    }

    private suspend fun handleShowingOverlay() {
        appendLog("INFO", "State: SHOWING_OVERLAY")
        val overlay = overlayController
        if (overlay == null) {
            appendLog("INFO", "Headless mode – no overlay controller; returning to IDLE")
            transitionTo(MachineState.IDLE)
            return
        }
        if (!overlayEnabled) {
            transitionTo(MachineState.IDLE)
            return
        }

        val move = analysisMove
        val region = _boardRegion.value
        if (move == null || move.length < 4 || region == null || !region.isValid) {
            transitionTo(MachineState.IDLE)
            return
        }

        val fromSq = move.substring(0, 2)
        val toSq = move.substring(2, 4)

        overlay.showBestMove(fromSq, toSq, region, analysisResult, resolvedOrientation)
        overlay.setOverlayVisible(true)
        overlayVisible = true
        lastBestMoveUci = move
        emitTelemetry(force = true)

        val dismissMs = (config.dismissSeconds * 1000.0f).toLong().coerceAtLeast(100L)
        val shownAtMs = monotonicNowMs()
        var lastPeekAtMs = shownAtMs
        val pollMs = computePollIntervalMs().coerceAtMost(250L)

        while (!stopRequested.get()) {
            processPendingCommands()
            if (currentState != MachineState.SHOWING_OVERLAY) {
                return
            }
            if (currentClockFlagReason() != GameOverReason.NONE) {
                enterGameOver(currentClockFlagReason(), lastStableFen)
                return
            }

            val now = monotonicNowMs()
            if (now - shownAtMs >= dismissMs) {
                break
            }

            // Mask-aware zero-idle-strobing monitoring during SHOWING_OVERLAY
            val frame = if (ownAppInForeground) null else frameSource?.acquireLatestFrame()
            if (frame != null) {
                val strokes = overlay.currentOcclusionStrokes(region)
                val eval = frame.use { f ->
                    val mask = frameChangeDetector.buildSampleMask(
                        imgWidth = f.width,
                        imgHeight = f.height,
                        boardRect = region,
                        occlusionStrokes = strokes,
                    )
                    frameChangeDetector.evaluate(
                        rgba = f.buffer,
                        imgWidth = f.width,
                        imgHeight = f.height,
                        rowStride = f.rowStride,
                        pixelStride = f.pixelStride,
                        boardRect = region,
                        sampleMask = mask,
                        sourceIsBgr = f.isBgr,
                    )
                }

                val changedTileTriggered = eval.decision == FrameChangeDecision.CHANGED
                val fallbackPeekTriggered = eval.needsPeriodicPeek &&
                    (now - lastPeekAtMs >= PERIODIC_PEEK_INTERVAL_MS)

                if (changedTileTriggered || fallbackPeekTriggered) {
                    lastPeekAtMs = now
                    val cleanFrame = captureCleanFrame(allowTempHide = true)
                    val newFen = cleanFrame?.use { cf ->
                        updateClockFromFrame(cf, region)
                        effectiveTracker?.detect(cf, region)
                    }
                    if (checkGameOver(newFen)) {
                        return
                    }
                    if (newFen != null && newFen != lastStableFen) {
                        clearOverlay()
                        transientIgnoreUntilMs = monotonicNowMs() + transientCooldownMs
                        if (fenTurn(newFen) != ourColor) {
                            appendLog("INFO", "Manual/own move detected while overlay visible ($newFen) — waiting for opponent")
                            lastStableFen = newFen
                            lastBaseFen = newFen
                            lastAutoclickedFen = newFen
                            pendingFen = null
                            pendingCount = 0
                            transitionTo(MachineState.IDLE)
                        } else {
                            appendLog("INFO", "Board changed while overlay visible ($newFen) — dismissing overlay")
                            pendingFen = newFen
                            pendingCount = 1
                            if (effectiveStabilityFrames(effectiveTracker) <= 1) {
                                pendingCount = 0
                                pendingFen = null
                                lastAutoclickedFen = null
                                transitionTo(MachineState.WAITING_OPPONENT)
                            } else {
                                transitionTo(MachineState.IDLE)
                            }
                        }
                        return
                    }
                }
            }

            val remaining = dismissMs - (monotonicNowMs() - shownAtMs)
            if (remaining <= 0L) break
            sleepInterruptible(minOf(pollMs, remaining))
        }

        clearOverlay()
        transitionTo(MachineState.IDLE)
    }

    private suspend fun handleClicking() {
        appendLog("INFO", "State: CLICKING")
        val activeFen = lastBaseFen ?: effectiveTracker?.lastFen
        if (checkGameOver(activeFen)) {
            return
        }
        if (!autoclickArmed) {
            reportStatus("Autoclick disarmed")
            transitionTo(MachineState.IDLE)
            return
        }

        val dispatcher = moveDispatcher
        val region = _boardRegion.value
        val move = analysisMove
        if (dispatcher == null || region == null || !region.isValid || move == null || move.length < 4) {
            transitionTo(MachineState.IDLE)
            return
        }
        if (!canExecuteAutoclickMove(activeFen, move)) {
            appendLog("WARN", "Blocked autoclick in CLICKING: turn/piece/clock guard prevented premove ($move)")
            transitionTo(MachineState.IDLE)
            return
        }

        val fromSq = move.substring(0, 2)
        val toSq = move.substring(2, 4)
        val promotion: Char? = if (move.length > 4) move[4] else null
        pendingPromotionMove = if (promotion != null) move else null
        val profileOverride = dispatcher.inferredAppProfile.value

        // Slot-only promotion retry (never re-drag fromSq -> toSq while picker scrim is open)
        if (retryPromoSlotOnly && promotion != null) {
            retryPromoSlotOnly = false
            val okSlot = withTimeoutOrNull(8_000L) {
                dispatcher.clickPromotionSlot(
                    toSq = toSq,
                    promotion = promotion,
                    frameSource = frameSource,
                    reader = boardReader,
                    preBoardFen = lastBaseFen,
                    region = region,
                    orientation = resolvedOrientation,
                    config = config,
                    profileOverride = profileOverride,
                )
            } ?: false
            if (okSlot) {
                reportStatus("Retried promotion slot: $move")
                transitionTo(MachineState.VERIFYING)
                return
            }
            appendLog("WARN", "Promotion slot retry failed for $move")
            autoplayLocked = true
            autoclickArmed = false
            moveDispatcher?.setArmed(false)
            pendingPromotionMove = null
            reportStatus("AUTOPLAY PAUSED: promotion picker unresolved — check the board and resync")
            overlayController?.notifyAutoDisarmAlert(statusMessage)
            transitionTo(MachineState.IDLE)
            return
        }

        // Pre-retry verification check to avoid double-clicking a move that actually landed
        if (verifyRetries > 0 && effectiveTracker != null) {
            val frame = captureCleanFrame(allowTempHide = overlayVisible)
            if (frame != null) {
                if (promotion != null) {
                    val detFen = frame.use { f -> effectiveTracker.detect(f, region) }
                    if (detFen != null && (
                            (expectedFen != null && fensMatch(detFen, expectedFen!!)) ||
                                isCompletedPromotionFen(lastBaseFen, fromSq, toSq, detFen)
                            )
                    ) {
                        appendLog("INFO", "Promotion $move already completed on board — skipping retry click")
                        verifySuccess(detFen)
                        return
                    }
                } else {
                    val played = frame.use { f -> effectiveTracker.isMovePlayed(f, region, fromSq, toSq) }
                    if (played) {
                        appendLog("WARN", "Move $move already played on board (false negative) — skipping retry")
                        verifySuccess(effectiveTracker.lastFen ?: lastStableFen)
                        return
                    }
                }
            }
        }

        // On Tap-Tap retry failure for non-promotion moves, switch 1st retry to Drag fallback
        val dispatchConfig = if (verifyRetries > 0 && promotion == null && config.gestureStyle == GestureStyle.TAP_TAP) {
            config.copy(gestureStyle = GestureStyle.DRAG)
        } else {
            config
        }

        val timing = currentTimingProfile()
        val result = withTimeoutOrNull(8_000L) {
            dispatcher.executeMove(
                fromSq = fromSq,
                toSq = toSq,
                promotion = promotion,
                frameSource = frameSource,
                reader = boardReader,
                preBoardFen = lastBaseFen,
                region = region,
                orientation = resolvedOrientation,
                config = dispatchConfig,
                profileOverride = profileOverride,
                timingProfile = timing,
            )
        } ?: MoveDispatchResult(MoveDispatchStatus.FAILED, didClickMove = false)

        when (result.status) {
            MoveDispatchStatus.LANDED_OR_CLICKED -> {
                reportStatus("Move executed: $move")
                transitionTo(MachineState.VERIFYING)
            }
            MoveDispatchStatus.ABORTED_OR_DISARMED -> {
                autoclickArmed = false
                emitTelemetry(force = true)
                transitionTo(MachineState.IDLE)
            }
            MoveDispatchStatus.PROMOTION_UNRESOLVED -> {
                appendLog("WARN", "Promotion picker unresolved during click ($move) — inspecting board in VERIFYING")
                transitionTo(MachineState.VERIFYING)
            }
            MoveDispatchStatus.FAILED -> {
                if (!dispatcher.armed.value) {
                    autoclickArmed = false
                    emitTelemetry(force = true)
                    transitionTo(MachineState.IDLE)
                    return
                }
                appendLog("ERROR", "Move execution failed for $move")
                if (incVerifyRetries()) {
                    sleepInterruptible(500L)
                } else {
                    autoplayLocked = true
                    autoclickArmed = false
                    moveDispatcher?.setArmed(false)
                    pendingPromotionMove = null
                    reportStatus("AUTOPLAY PAUSED: move dispatch failed — check the board and resync")
                    overlayController?.notifyAutoDisarmAlert(statusMessage)
                    transitionTo(MachineState.IDLE)
                }
            }
        }
    }

    private suspend fun handleVerifying() {
        appendLog("INFO", "State: VERIFYING")
        reportStatus("Verifying move...")

        if (currentClockFlagReason() != GameOverReason.NONE) {
            enterGameOver(currentClockFlagReason(), lastStableFen)
            return
        }

        val move = analysisMove
        val fromSq = move?.takeIf { it.length >= 4 }?.substring(0, 2)
        val toSq = move?.takeIf { it.length >= 4 }?.substring(2, 4)
        val promoPending = (pendingPromotionMove?.length ?: 0) > 4
        val region = _boardRegion.value
        val timing = currentTimingProfile()
        val effectiveInitialSettleMs = minOf(verifyInitialSettleMs, timing.verifyInitialSettleMs)

        while (wakeChannel.tryReceive().isSuccess) {
            // Discard stale wakeup tokens from prior analysis/commands before settle sleep
        }
        processPendingCommands()
        if (stopRequested.get() || currentState != MachineState.VERIFYING) {
            return
        }

        if (!promoPending && effectiveInitialSettleMs > 0L) {
            sleepInterruptible(effectiveInitialSettleMs)
            processPendingCommands()
            if (stopRequested.get() || currentState != MachineState.VERIFYING) {
                return
            }
            if (currentClockFlagReason() != GameOverReason.NONE) {
                enterGameOver(currentClockFlagReason(), lastStableFen)
                return
            }
        }

        val deadlineMs = monotonicNowMs() + verifyTimeoutMs
        var sawCapture = false
        var sawFen = false
        var pollIndex = 0

        while (!stopRequested.get()) {
            processPendingCommands()
            if (currentState != MachineState.VERIFYING) {
                return
            }
            if (currentClockFlagReason() != GameOverReason.NONE) {
                enterGameOver(currentClockFlagReason(), lastStableFen)
                return
            }

            val frame = if (region != null && region.isValid) {
                captureCleanFrame(allowTempHide = overlayVisible)
            } else {
                null
            }

            if (frame != null) {
                sawCapture = true
                val allowOccupancyFallback =
                    !promoPending && (pollIndex >= 1 || effectiveInitialSettleMs >= 100L || timing.allowImmediateOccupancyFallback)
                val (fen, movePlayedOcc) = frame.use { f ->
                    updateClockFromFrame(f, region!!)
                    if (currentClockFlagReason() != GameOverReason.NONE) {
                        null to false
                    } else {
                        val detFen = effectiveTracker?.detect(f, region)
                        val fenMismatch = detFen != null && expectedFen != null && !fensMatch(detFen, expectedFen!!)
                        val occ = if ((detFen == null || fenMismatch) && allowOccupancyFallback && fromSq != null && toSq != null) {
                            effectiveTracker?.isMovePlayedFromLastRead(fromSq, toSq) == true ||
                                effectiveTracker?.isMovePlayed(f, region, fromSq, toSq) == true
                        } else {
                            false
                        }
                        detFen to occ
                    }
                }

                if (currentClockFlagReason() != GameOverReason.NONE) {
                    enterGameOver(currentClockFlagReason(), lastStableFen)
                    return
                }

                if (fen != null) {
                    sawFen = true
                    if (expectedFen != null && fensMatch(fen, expectedFen!!)) {
                        appendLog("INFO", "Move verified successfully")
                        verifySuccess(fen)
                        checkGameOver(fen)
                        return
                    }
                    if (promoPending && fromSq != null && toSq != null &&
                        isCompletedPromotionFen(lastBaseFen, fromSq, toSq, fen)
                    ) {
                        appendLog("INFO", "Auto-Queen / completed promotion verified — adopting real FEN")
                        verifySuccess(fen)
                        checkGameOver(fen)
                        return
                    }
                    if (move != null && lastBaseFen != null &&
                        isTwoPlyCompletedWithOurMove(lastBaseFen!!, move, fen)
                    ) {
                        appendLog("INFO", "Our move + immediate opponent premove verified ($move)")
                        verifySuccess(fen)
                        checkGameOver(fen)
                        return
                    }
                    if (checkGameOver(fen)) {
                        return
                    }
                    if (allowOccupancyFallback && fromSq != null && toSq != null &&
                        (movePlayedOcc || captureCleanCheckMovePlayed(region!!, fromSq, toSq))
                    ) {
                        appendLog("WARN", "Verification FEN mismatch, but occupancy confirms move landed")
                        val synced = expectedFen ?: effectiveTracker?.lastFen ?: lastStableFen
                        verifySuccess(synced)
                        checkGameOver(synced)
                        return
                    }
                } else if (movePlayedOcc) {
                    appendLog("WARN", "Verification FEN null, but occupancy confirms non-promotion move landed")
                    val synced = expectedFen ?: effectiveTracker?.lastFen ?: lastStableFen
                    verifySuccess(synced)
                    checkGameOver(synced)
                    return
                }
            }

            pollIndex++
            val rem = deadlineMs - monotonicNowMs()
            if (rem <= 0L) break
            sleepInterruptible(minOf(verifyPollIntervalMs, rem))
        }

        if (currentClockFlagReason() != GameOverReason.NONE) {
            enterGameOver(currentClockFlagReason(), lastStableFen)
            return
        }

        if (!sawCapture) {
            appendLog("WARN", "Verification capture failed")
            verifyRetries = 0
            pendingPromotionMove = null
            promoSlotRetries = 0
            retryPromoSlotOnly = false
            transitionTo(MachineState.IDLE)
            return
        }

        if (promoPending) {
            if (promoSlotRetries < 1 && moveDispatcher != null) {
                promoSlotRetries++
                retryPromoSlotOnly = true
                appendLog("WARN", "Promotion picker unresolved (sawFen=$sawFen) — retrying promotion slot only")
                reportStatus("Retrying promotion slot click...")
                transitionTo(MachineState.CLICKING)
                return
            }
            appendLog("ERROR", "Promotion picker unresolved after slot retry — pausing autoplay until resync")
            reportStatus("AUTOPLAY PAUSED: promotion picker unresolved — check the board and resync")
            autoplayLocked = true
            autoclickArmed = false
            moveDispatcher?.setArmed(false)
            pendingPromotionMove = null
            promoSlotRetries = 0
            retryPromoSlotOnly = false
            effectiveTracker?.setExpectedPromotion(null)
            overlayController?.notifyAutoDisarmAlert(statusMessage)
            transitionTo(MachineState.IDLE)
            return
        }

        if (!sawFen) {
            appendLog("WARN", "Verification detection returned null")
            verifyRetries = 0
            transitionTo(MachineState.IDLE)
            return
        }

        appendLog("WARN", "Move verification mismatch – expected: $expectedFen")
        reportStatus("Verification failed")
        if (incVerifyRetries()) {
            transitionTo(MachineState.CLICKING)
            return
        }

        appendLog("ERROR", "Move verification failed after ${maxVerifyRetries + 1} attempts — autoplay paused")
        reportStatus("AUTOPLAY PAUSED: verification failed — check the board and resync")
        autoplayLocked = true
        autoclickArmed = false
        moveDispatcher?.setArmed(false)
        pendingPromotionMove = null
        promoSlotRetries = 0
        retryPromoSlotOnly = false
        effectiveTracker?.setExpectedPromotion(null)
        overlayController?.notifyAutoDisarmAlert(statusMessage)
        transitionTo(MachineState.IDLE)
    }

    private suspend fun captureCleanCheckMovePlayed(
        region: ScreenRect,
        fromSq: String,
        toSq: String,
    ): Boolean {
        val tracker = effectiveTracker ?: return false
        val frame = captureCleanFrame(allowTempHide = overlayVisible) ?: return false
        return frame.use { f -> tracker.isMovePlayed(f, region, fromSq, toSq) }
    }

    private fun verifySuccess(fen: String?) {
        lastAutoclickedFen = lastBaseFen ?: lastStableFen
        val targetFen = fen ?: expectedFen ?: effectiveTracker?.lastFen ?: lastStableFen
        if (targetFen != null) {
            effectiveTracker?.forceSyncFen(targetFen)
            lastStableFen = targetFen
            lastBaseFen = targetFen
        }
        frameChangeDetector.reset()
        verifyRetries = 0
        pendingPromotionMove = null
        promoSlotRetries = 0
        retryPromoSlotOnly = false
        reportStatus("Move verified")
        transitionTo(MachineState.IDLE)
    }

    // ------------------------------------------------------------------
    // Mid-turn arming Cases A / B / C
    // ------------------------------------------------------------------

    private fun handleArmedMidTurn() {
        if (paused || autoplayLocked) return
        if (currentState in setOf(
                MachineState.INIT,
                MachineState.REGION_SELECT,
                MachineState.CALIBRATE,
                MachineState.CLICKING,
                MachineState.VERIFYING,
                MachineState.PAUSED,
            )
        ) {
            return
        }
        val tracker = effectiveTracker
        if (tracker != null && tracker.calibrated && tracker.lastConfidence < config.confidenceThreshold) {
            appendLog("INFO", "Autoclick armed — waiting for higher vision confidence")
            return
        }

        var curFen = tracker?.lastFen ?: lastBaseFen ?: lastStableFen
        if (curFen == null || checkGameOver(curFen)) return

        if (fenTurn(curFen) != ourColor) {
            val now = monotonicNowMs()
            val isDoubleArmOverride = lastArmedWaitingForOpponentAtMs > 0L &&
                (now - lastArmedWaitingForOpponentAtMs) <= 3_000L
            val forcedFen = if (isDoubleArmOverride) forceFenTurn(curFen, ourColor) else null
            if (forcedFen != null) {
                lastArmedWaitingForOpponentAtMs = 0L
                tracker?.forceSyncFen(forcedFen)
                lastStableFen = forcedFen
                lastBaseFen = forcedFen
                lastAutoclickedFen = null
                appendLog("INFO", "Double-Arm turn override: forcing sideToMove=$ourColor on $forcedFen")
                reportStatus("Turn override ($ourColor) — analyzing now")
                curFen = forcedFen
            } else {
                lastArmedWaitingForOpponentAtMs = now
                reportStatus("Autoclick ARMED — waiting for opponent move")
                return
            }
        } else {
            lastArmedWaitingForOpponentAtMs = 0L
        }

        if (lastAutoclickedFen != null && fensMatch(curFen, lastAutoclickedFen!!)) {
            reportStatus("Position already played — waiting for opponent")
            return
        }

        // Case B: analysis already in flight for this position
        if (currentState == MachineState.ANALYZING &&
            !analysisDone &&
            lastBaseFen != null &&
            fensMatch(curFen, lastBaseFen!!)
        ) {
            executeOnAnalysisReady = true
            reportStatus("Autoclick ARMED — will execute when analysis finishes")
            return
        }

        // Case A: best move already computed & legal for the current FEN
        val candidate = analysisMove ?: lastBestMoveUci
        if (candidate != null && lastBaseFen != null && fensMatch(curFen, lastBaseFen!!)) {
            val board = ChessBoard.fromFenOrNull(curFen)
            val legalMove = board?.legalMoves()?.firstOrNull { it.toUci() == candidate }
            if (board != null && legalMove != null && canExecuteAutoclickMove(curFen, candidate)) {
                board.push(legalMove)
                expectedFen = board.fen()
                analysisMove = candidate
                executeOnAnalysisReady = false
                if (candidate.length > 4) {
                    tracker?.setExpectedPromotion(candidate[4])
                }
                clearOverlay()
                moveDispatcher?.setArmed(true)
                appendLog("INFO", "Mid-turn Case A: executing computed best move $candidate")
                transitionTo(MachineState.CLICKING)
                return
            }
        }

        // Case C: on our turn with no move computed yet -> analyze immediately & click
        executeOnAnalysisReady = true
        lastBaseFen = curFen
        lastStableFen = curFen
        clearOverlay()
        moveDispatcher?.setArmed(true)
        appendLog("INFO", "Mid-turn Case C: starting immediate analysis & execution")
        transitionTo(MachineState.DETECTED_MOVE)
    }

    // ------------------------------------------------------------------
    // Orientation
    // ------------------------------------------------------------------

    private suspend fun applyOrientationInternal(
        requested: BoardOrientation,
        persistConfig: Boolean = true,
    ) {
        config = config.copy(orientation = requested).sanitized()
        _configFlow.value = config
        if (persistConfig) {
            persistConfigQuietly(config)
        }

        val prevDisplay = resolvedOrientation
        val resolved: BoardOrientation = if (requested == BoardOrientation.AUTO) {
            effectiveTracker?.setOrientation(BoardOrientation.AUTO)
            val region = _boardRegion.value
            val inferred = if (region != null && region.isValid && effectiveTracker != null) {
                val frame = captureCleanFrame(allowTempHide = overlayVisible)
                frame?.use { f -> effectiveTracker.inferOrientation(f, region) }
            } else {
                null
            }
            when (inferred) {
                BoardOrientation.WHITE_BOTTOM, BoardOrientation.BLACK_BOTTOM -> inferred
                else -> prevDisplay
            }
        } else {
            effectiveTracker?.setOrientation(requested)
            requested
        }

        updateResolvedOrientation(resolved)
        val sideTxt = if (resolved == BoardOrientation.BLACK_BOTTOM) "Black" else "White"
        reportStatus(if (requested == BoardOrientation.AUTO) "Playing as Auto ($sideTxt)" else "Playing as $sideTxt")

        if (currentState !in setOf(MachineState.INIT, MachineState.REGION_SELECT, MachineState.PAUSED)) {
            cancelAnalysis()
            clearOverlay()
            lastAutoclickedFen = null
            executeOnAnalysisReady = false
            pendingFen = null
            pendingCount = 0
            if (prevDisplay != resolved && effectiveTracker != null) {
                effectiveTracker.resetCalibration()
                detectionFailures = 0
                transitionTo(MachineState.CALIBRATE)
            } else {
                val curFen = effectiveTracker?.lastFen ?: lastBaseFen ?: lastStableFen
                if (curFen != null && !checkGameOver(curFen) && fenTurn(curFen) == ourColor) {
                    transitionTo(MachineState.DETECTED_MOVE)
                }
            }
        }
        emitTelemetry(force = true)
    }

    private fun updateResolvedOrientation(orient: BoardOrientation) {
        val normalized = if (orient == BoardOrientation.BLACK_BOTTOM) {
            BoardOrientation.BLACK_BOTTOM
        } else {
            BoardOrientation.WHITE_BOTTOM
        }
        resolvedOrientation = normalized
        ourColor = colorForOrientation(normalized)
        effectiveTracker?.setPreferredTurn(ourColor)
        overlayController?.setOrientation(normalized)
    }

    // ------------------------------------------------------------------
    // Analysis & capture helpers
    // ------------------------------------------------------------------

    private fun startAnalysis(fen: String) {
        val cancelFlag: AtomicBoolean
        val gen: Long
        synchronized(analysisLock) {
            activeCancelFlag.set(true)
            activeAnalysisJob?.cancel()
            gen = analysisGeneration.incrementAndGet()
            cancelFlag = AtomicBoolean(false)
            activeCancelFlag = cancelFlag
            analysisDone = false
            analysisMove = null
            analysisScore = null
            analysisResult = null
        }

        val engine = enginePort
        if (engine == null) {
            analysisDone = true
            wake()
            return
        }

        val scope = parentScope ?: fallbackAnalysisScope ?: CoroutineScope(SupervisorJob() + ioDispatcher).also {
            fallbackAnalysisScope = it
        }

        analysisStartedAtMs = monotonicNowMs()
        reportStatus("Analysis started")

        val cfgSnapshot = config
        val timing = ClockTimeManager.computeTimingProfile(cfgSnapshot, effectiveClockSnapshot().myTimeMs)
        val multipv = minOf(3, maxOf(cfgSnapshot.showTopMoves, cfgSnapshot.multipv)).coerceAtLeast(1)
        val depth = timing.maxDepth.takeIf { it > 0 }
        val timeMs = timing.movetimeMs.takeIf { it > 0L }
        val skill = cfgSnapshot.skillLevel

        val job = scope.launch(ioDispatcher) {
            try {
                if (engine.isCrashed) {
                    appendLog("WARN", "Engine crashed – attempting restart")
                    val restarted = runCatching { engine.restart() }.getOrDefault(false)
                    if (!restarted) {
                        synchronized(analysisLock) {
                            if (gen == analysisGeneration.get()) {
                                analysisDone = true
                            }
                        }
                        wake()
                        return@launch
                    }
                }

                if (!engine.isRunning) {
                    ensureEngineStarted()
                }

                if (!engine.isRunning) {
                    appendLog("WARN", "Engine unavailable – skipping analysis")
                    synchronized(analysisLock) {
                        if (gen == analysisGeneration.get()) {
                            analysisDone = true
                        }
                    }
                    wake()
                    return@launch
                }

                val res = engine.analysePosition(
                    fen = fen,
                    depth = depth,
                    timeLimitMs = timeMs,
                    multipv = multipv,
                    skillLevel = skill,
                )

                synchronized(analysisLock) {
                    if (gen != analysisGeneration.get() || cancelFlag.get()) {
                        return@launch
                    }
                    analysisResult = res
                    analysisMove = res?.bestMove
                    analysisScore = res?.scoreCp
                    lastLatencyMs = if (res != null && res.elapsedMs > 0L) {
                        res.elapsedMs.toFloat()
                    } else {
                        (monotonicNowMs() - analysisStartedAtMs).toFloat()
                    }
                }
            } catch (_: CancellationException) {
                // Cancelled cleanly
            } catch (t: Throwable) {
                appendLog("ERROR", "Analysis coroutine failed: ${t.message}")
            } finally {
                synchronized(analysisLock) {
                    if (gen == analysisGeneration.get()) {
                        analysisDone = true
                    }
                }
                wake()
            }
        }

        synchronized(analysisLock) {
            if (gen == analysisGeneration.get() && !cancelFlag.get()) {
                activeAnalysisJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun cancelAnalysis(updateStatus: Boolean = true) {
        synchronized(analysisLock) {
            analysisGeneration.incrementAndGet()
            activeCancelFlag.set(true)
            activeAnalysisJob?.cancel()
            activeAnalysisJob = null
            analysisDone = true
            analysisMove = null
            analysisScore = null
            analysisResult = null
        }
        enginePort?.cancelActiveAnalysis()
        if (updateStatus) {
            reportStatus("Analysis cancelled")
        }
    }

    private suspend fun captureCleanFrame(allowTempHide: Boolean): CapturedFrame? {
        if (!isCaptureActive()) return null
        val src = frameSource ?: return null
        val overlay = overlayController
        val mustHide = allowTempHide &&
            overlayVisible &&
            overlay != null &&
            overlay.flagSecureMode.value != FlagSecureMode.PASS_THROUGH

        if (!mustHide) {
            return src.acquireLatestFrame() ?: src.acquireNextNonNullFrame(FIRST_FRAME_WAIT_MS)
        }

        overlay.setOverlayTemporarilyHidden(hidden = true, waitSentinelCheck = true)
        return try {
            src.acquireNextNonNullFrame(TEMP_HIDE_FRAME_TIMEOUT_MS) ?: src.acquireLatestFrame()
        } finally {
            withContext(NonCancellable) {
                overlay.setOverlayTemporarilyHidden(hidden = false, waitSentinelCheck = false)
            }
        }
    }

    private suspend fun boardMatchesBase(): Boolean {
        val base = lastBaseFen ?: return false
        val tracker = effectiveTracker ?: return false
        val region = _boardRegion.value ?: return false
        val frame = captureCleanFrame(allowTempHide = overlayVisible) ?: return false
        val fen = frame.use { f ->
            updateClockFromFrame(f, region)
            tracker.detect(f, region)
        } ?: return false
        if (fensMatch(fen, base)) return true

        // Require a 2nd agreeing non-matching frame before discarding a completed analysis
        val confirmFrame = captureCleanFrame(allowTempHide = overlayVisible) ?: return false
        val confirmFen = confirmFrame.use { f ->
            updateClockFromFrame(f, region)
            tracker.detect(f, region)
        } ?: return false
        return fensMatch(confirmFen, base)
    }

    private suspend fun detectChangedPlacementDuringAnalysis(): String? {
        val tracker = effectiveTracker ?: return null
        val region = _boardRegion.value ?: return null
        val frame = captureCleanFrame(allowTempHide = overlayVisible) ?: return null
        val fen = frame.use { f ->
            updateClockFromFrame(f, region)
            tracker.detect(f, region)
        } ?: return null
        if (expectedFen != null && fensMatch(fen, expectedFen!!)) return null
        if (fen == lastStableFen) return null
        return fen.trim().substringBefore(' ')
    }

    private fun forceFenTurn(fen: String, targetTurn: String): String? {
        val pieces = FenValidator.parseFenPlacement(fen) ?: return null
        val parts = fen.trim().split(Regex("\\s+"))
        val castling = parts.getOrNull(2) ?: "-"
        val fullmove = parts.getOrNull(5)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val cand = FenValidator.buildFen(pieces, targetTurn, castling, "-", 0, fullmove)
        if (!FenValidator.validate(cand).isValid) return null
        return ChessBoard.fromFenOrNull(cand)?.fen()
    }

    private fun clearOverlay() {
        val overlay = overlayController ?: return
        if (overlayVisible) {
            overlay.clearOverlay()
            overlay.setOverlayVisible(false)
            overlayVisible = false
        }
    }

    private fun currentTimingProfile(): ScrambleTimingProfile =
        ClockTimeManager.computeTimingProfile(config, effectiveClockSnapshot().myTimeMs)

    private fun currentClockFlagReason(): GameOverReason =
        effectiveClockSnapshot().confirmedFlagReason

    private fun terminalReasonForFen(fen: String?): GameOverReason {
        if (fen.isNullOrBlank()) return GameOverReason.NONE
        val board = ChessBoard.fromFenOrNull(fen) ?: return GameOverReason.NONE
        return when {
            board.isCheckmate() -> GameOverReason.CHECKMATE
            board.isStalemate() -> GameOverReason.STALEMATE
            board.isInsufficientMaterial() -> GameOverReason.INSUFFICIENT_MATERIAL
            else -> GameOverReason.NONE
        }
    }

    private fun clearGameOverState(resetClock: Boolean = false) {
        gameOverReason = GameOverReason.NONE
        newGameResetFrames = 0
        if (resetClock) {
            clockDetector.reset()
            forcedClockSelfZeroFrames = 0
            forcedClockOppZeroFrames = 0
            if (forcedClockSnapshotForTest?.confirmedFlagReason != GameOverReason.NONE) {
                forcedClockSnapshotForTest = null
            }
            latestClockSnapshot = ClockSnapshot()
            latestClockUpdatedAtMs = 0L
            effectiveTracker?.setClockTurnHint(ClockTurnState.UNKNOWN)
        }
    }

    private fun enterGameOver(reason: GameOverReason, fen: String? = null) {
        if (reason == GameOverReason.NONE) return
        val alreadySame = gameOverReason == reason
        gameOverReason = reason
        newGameResetFrames = 0

        autoclickArmed = false
        executeOnAnalysisReady = false
        autoplayLocked = false
        verifyRetries = 0
        promoSlotRetries = 0
        retryPromoSlotOnly = false
        pendingPromotionMove = null
        expectedFen = null
        pendingFen = null
        pendingCount = 0
        synchronized(safetyLock) {
            armedTargetPackage = null
        }
        moveDispatcher?.setArmed(false)
        effectiveTracker?.setExpectedPromotion(null)
        cancelAnalysis(updateStatus = false)
        clearOverlay()
        captureBlockedWarningActive = false
        overlayController?.setWarning(null, _boardRegion.value)

        if (fen != null) {
            lastStableFen = fen
        }

        val statusMsg = when (reason) {
            GameOverReason.FLAGGED_SELF -> "Game over: Time expired (00:00)"
            GameOverReason.FLAGGED_OPPONENT -> "Game over: Opponent flagged (00:00)"
            GameOverReason.CHECKMATE -> "Game over: Checkmate"
            GameOverReason.STALEMATE -> "Game over: Stalemate"
            GameOverReason.INSUFFICIENT_MATERIAL -> "Game over: Insufficient material"
            GameOverReason.NONE -> return
        }
        if (!alreadySame || statusMessage != statusMsg) {
            statusMessage = statusMsg
            appendLog("INFO", statusMsg)
        }
        transitionTo(MachineState.IDLE)
        emitTelemetry(force = true)
    }

    private fun checkGameOver(fen: String? = null): Boolean {
        if (gameOverReason != GameOverReason.NONE) {
            return true
        }
        val flagReason = currentClockFlagReason()
        if (flagReason != GameOverReason.NONE) {
            enterGameOver(flagReason, fen)
            return true
        }
        val boardReason = terminalReasonForFen(fen)
        if (boardReason != GameOverReason.NONE) {
            enterGameOver(boardReason, fen)
            return true
        }
        return false
    }

    private fun incVerifyRetries(): Boolean {
        verifyRetries++
        return verifyRetries <= maxVerifyRetries
    }

    private suspend fun saveRegionInternal(rect: ScreenRect) {
        _boardRegion.value = rect
        runCatching { preferencesRepository?.saveBoardRegion(rect) }
    }

    private suspend fun persistConfigQuietly(cfg: ChessConfig) {
        runCatching { preferencesRepository?.saveConfig(cfg) }
    }

    private suspend fun sleepInterruptible(ms: Long) {
        if (ms <= 0L) return
        withTimeoutOrNull(ms) {
            wakeChannel.receive()
        }
    }

    private fun effectiveClockSnapshot(): ClockSnapshot {
        forcedClockSnapshotForTest?.let { return it }
        if (latestClockUpdatedAtMs <= 0L || (monotonicNowMs() - latestClockUpdatedAtMs) > 2_500L) {
            return ClockSnapshot()
        }
        return latestClockSnapshot
    }

    private fun updateClockFromFrame(frame: CapturedFrame, region: ScreenRect) {
        forcedClockSnapshotForTest?.let { forced ->
            latestClockSnapshot = forced
            latestClockUpdatedAtMs = monotonicNowMs()
            effectiveTracker?.setClockTurnHint(
                if (config.adaptiveClockEnabled) forced.turnState else ClockTurnState.UNKNOWN,
            )
            return
        }
        val now = monotonicNowMs()
        val detected = clockDetector.detect(
            rgba = frame.buffer,
            imgWidth = frame.width,
            imgHeight = frame.height,
            rowStride = frame.rowStride,
            pixelStride = frame.pixelStride,
            boardRect = region,
            sourceIsBgr = frame.isBgr,
            nowMs = now,
        )
        val prevSnap = latestClockSnapshot
        latestClockSnapshot = detected
        latestClockUpdatedAtMs = now
        val diag = clockDetector.lastDiagnosticMessage
        if (diag.isNotBlank() &&
            (detected.turnState != prevSnap.turnState ||
                detected.confirmedFlagReason != GameOverReason.NONE ||
                now - lastClockDiagLogAtMs >= 5_000L)
        ) {
            lastClockDiagLogAtMs = now
            appendLog("DEBUG", "Clock: $diag")
        }
        effectiveTracker?.setClockTurnHint(
            if (config.adaptiveClockEnabled) detected.turnState else ClockTurnState.UNKNOWN,
        )
    }

    private fun effectiveStabilityFrames(tracker: BoardTrackerPort?): Int {
        val timing = currentTimingProfile()
        return if (timing.stabilityFramesRequired == 1 && (tracker?.lastConfidence ?: 0f) >= 0.90f) {
            1
        } else {
            config.stabilityFrames
        }
    }

    private fun canExecuteAutoclickMove(baseFen: String?, uciMove: String?): Boolean {
        if (baseFen == null || uciMove == null || uciMove.length < 4) return false
        if (fenTurn(baseFen) != ourColor) return false
        val board = ChessBoard.fromFenOrNull(baseFen) ?: return false
        val legalMove = board.legalMoves().firstOrNull { it.toUci() == uciMove } ?: return false
        val fromPiece = board.pieceAt(legalMove.from) ?: return false
        val expectedColor = if (ourColor == "b") Piece.BLACK else Piece.WHITE
        return Piece.colorOf(fromPiece) == expectedColor
    }

    private fun computePollIntervalMs(): Long =
        (1000.0f / config.fps.coerceAtLeast(0.5f)).toLong().coerceAtLeast(50L)

    private fun transitionTo(newState: MachineState) {
        if (newState == MachineState.IDLE ||
            newState == MachineState.REGION_SELECT ||
            newState == MachineState.PAUSED
        ) {
            expectedFen = null
            pendingPromotionMove = null
            promoSlotRetries = 0
            retryPromoSlotOnly = false
        }
        if (newState != currentState) {
            appendLog("DEBUG", "State: $currentState -> $newState")
            currentState = newState
            _state.value = newState
            emitTelemetry(force = true)
        }
    }

    private fun reportStatus(msg: String) {
        statusMessage = msg
        appendLog("INFO", msg)
        emitTelemetry(force = true)
    }

    private fun recordFpsTick() {
        val now = monotonicNowMs()
        fpsTimestamps.addLast(now)
        while (fpsTimestamps.size > 20) {
            fpsTimestamps.removeFirst()
        }
    }

    private fun isBrowserPackage(pkg: String?): Boolean {
        val lower = pkg?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return false
        return lower == "com.android.chrome" ||
            lower.startsWith("com.chrome.") ||
            lower.startsWith("com.brave.browser") ||
            lower.startsWith("org.mozilla.") ||
            lower.startsWith("com.sec.android.app.sbrowser") ||
            lower.startsWith("com.opera.") ||
            lower.startsWith("com.microsoft.emmx") ||
            lower.startsWith("com.vivaldi.browser") ||
            lower.startsWith("com.duckduckgo.mobile.android") ||
            lower.startsWith("com.kiwibrowser.browser") ||
            lower.startsWith("com.heytap.browser") ||
            lower.startsWith("com.coloros.browser") ||
            lower.startsWith("com.oplus.browser")
    }

    private fun resolveCaptureBlockedMessage(): String {
        if (frameSource?.singleAppDetected?.value == true) {
            return CAPTURE_BLOCKED_SINGLE_APP_STATUS
        }
        val fgPkg = synchronized(safetyLock) { latestForegroundPackage }
        return if (isBrowserPackage(fgPkg)) {
            CAPTURE_BLOCKED_BROWSER_STATUS
        } else {
            CAPTURE_BLOCKED_STATUS
        }
    }

    private fun isAnyCaptureBlockedStatus(msg: String?): Boolean =
        msg == CAPTURE_BLOCKED_STATUS ||
            msg == CAPTURE_BLOCKED_BROWSER_STATUS ||
            msg == CAPTURE_BLOCKED_SINGLE_APP_STATUS

    private fun clearCaptureBlockedWarning(
        region: ScreenRect? = _boardRegion.value,
        clearStatusTo: String? = null,
    ): Boolean {
        val wasActive = captureBlockedWarningActive || isAnyCaptureBlockedStatus(statusMessage)
        if (!wasActive) return false
        captureBlockedWarningActive = false
        overlayController?.setWarning(null, region)
        if (clearStatusTo != null && isAnyCaptureBlockedStatus(statusMessage)) {
            statusMessage = clearStatusTo
            emitTelemetry(force = true)
        }
        return true
    }

    private fun computeFps(): Float {
        if (fpsTimestamps.size < 2) return 0f
        val spanMs = fpsTimestamps.last() - fpsTimestamps.first()
        if (spanMs <= 0L) return 0f
        return ((fpsTimestamps.size - 1) * 1000.0f) / spanMs.toFloat()
    }

    private fun emitTelemetry(force: Boolean = false) {
        val now = monotonicNowMs()
        if (!force && (now - lastTelemetryEmitMs) < TELEMETRY_THROTTLE_MS) {
            return
        }
        lastTelemetryEmitMs = now

        val tracker = effectiveTracker
        val res = lastAnalysisResult
        val evalText = if (res != null) {
            AnalysisResult.formatScoreWhite(res.scoreWhiteCp, res.mateWhite)
        } else {
            "?"
        }

        val clockSnap = effectiveClockSnapshot()
        _telemetry.value = TelemetrySnapshot(
            state = currentState,
            statusMessage = statusMessage,
            currentFen = tracker?.lastFen ?: lastStableFen,
            lastBestMoveUci = lastBestMoveUci,
            evalText = evalText,
            evalWhiteCp = res?.scoreWhiteCp,
            mateWhite = res?.mateWhite,
            multipvLines = res?.lines.orEmpty(),
            threatMove = res?.effectiveThreatMove,
            wdl = res?.lines?.firstOrNull()?.wdl,
            visionBackend = if (tracker != null) "ONNX" else "",
            visionProvider = tracker?.providerShort.orEmpty(),
            visionLatencyMs = tracker?.lastLatencyMs ?: 0f,
            confidence = tracker?.lastConfidence ?: 0f,
            fps = computeFps(),
            resolvedOrientation = resolvedOrientation,
            autoclickArmed = autoclickArmed,
            overlayEnabled = overlayEnabled,
            paused = paused,
            engineRunning = enginePort?.isRunning == true,
            thermalStatus = thermalGovernor?.thermalLevel?.value?.label ?: "NONE",
            myClockMs = clockSnap.myTimeMs,
            opponentClockMs = clockSnap.opponentTimeMs,
            clockTurnState = clockSnap.turnState,
            clockLabel = clockSnap.formatDashboardLabel(),
            gameOverReason = gameOverReason,
        )
    }

    fun recordDiagnostic(level: String, message: String) {
        appendLog(level, message)
    }

    private fun appendLog(level: String, message: String) {
        runCatching {
            when (level.uppercase(java.util.Locale.US)) {
                "ERROR" -> android.util.Log.e("ChessScreenAnalyzer", "[$level] $message")
                "WARN" -> android.util.Log.w("ChessScreenAnalyzer", "[$level] $message")
                "DEBUG" -> android.util.Log.d("ChessScreenAnalyzer", "[$level] $message")
                else -> android.util.Log.i("ChessScreenAnalyzer", "[$level] $message")
            }
        }
        val now = Date()
        val snapshot = synchronized(logLock) {
            val line = "${timeFmt.format(now)} [$level] $message"
            logRing.addLast(line)
            while (logRing.size > MAX_LOG_LINES) {
                logRing.removeFirst()
            }
            logRing.toList()
        }
        _logs.value = snapshot
    }

    companion object {
        const val MAX_LOG_LINES = 250
        const val DEFAULT_VERIFY_TIMEOUT_MS = 1_500L
        const val DEFAULT_VERIFY_POLL_INTERVAL_MS = 150L
        const val DEFAULT_VERIFY_INITIAL_SETTLE_MS = 320L
        const val DEFAULT_MAX_VERIFY_RETRIES = 2
        const val DEFAULT_MAX_DETECTION_FAILURES = 20
        const val CALIBRATE_MAX_FAILURES = 10
        const val PAUSED_POLL_MS = 150L
        const val ANALYZING_POLL_MS = 100L
        const val PERIODIC_PEEK_INTERVAL_MS = 1_000L
        const val TEMP_HIDE_FRAME_TIMEOUT_MS = 350L
        const val FIRST_FRAME_WAIT_MS = 600L
        const val TELEMETRY_THROTTLE_MS = 250L
        const val DEFAULT_OWN_PACKAGE = "com.chessscreenanalyzer.android"
        const val CAPTURE_BLOCKED_STATUS =
            "Capture blocked by app (FLAG_SECURE) — open Chess.com in Chrome"
        const val CAPTURE_BLOCKED_BROWSER_STATUS =
            "Blank frame captured in browser — grant 'Entire screen' capture, close Incognito/protected tabs, or check ColorOS screen-share protection"
        const val CAPTURE_BLOCKED_SINGLE_APP_STATUS =
            "Single-App capture blocked screen — stop and re-grant capture choosing 'Entire screen'"
        const val NOVELTY_SPRITE_HINT =
            "Board found, but custom piece artwork has low confidence — switch to standard 2D pieces (Neo/Classic) for reliable tracking"

        fun resolveInitialOrientation(configured: BoardOrientation): BoardOrientation =
            if (configured == BoardOrientation.BLACK_BOTTOM) {
                BoardOrientation.BLACK_BOTTOM
            } else {
                BoardOrientation.WHITE_BOTTOM
            }

        fun colorForOrientation(orientation: BoardOrientation): String =
            if (orientation == BoardOrientation.BLACK_BOTTOM) "b" else "w"

        fun fenTurn(fen: String?): String? {
            if (fen.isNullOrBlank()) return null
            val parts = fen.trim().split(Regex("\\s+"))
            return parts.getOrNull(1)?.takeIf { it == "w" || it == "b" }
        }

        /** Piece-placement-only FEN comparison matching desktop `_fens_match`. */
        fun fensMatch(fenA: String, fenB: String): Boolean {
            val boardA = ChessBoard.fromFenOrNull(fenA)?.boardFen()
            val boardB = ChessBoard.fromFenOrNull(fenB)?.boardFen()
            if (boardA != null && boardB != null) {
                return boardA == boardB
            }
            return fenA.trim().substringBefore(' ') == fenB.trim().substringBefore(' ')
        }

        /**
         * Returns true if [candidateFen] matches any legal 1-ply or 2-ply promotion completion
         * from [fromSq] -> [toSq] (handling Auto-Queen forcing 'q' when engine chose 'n'/'r'/'b').
         */
        fun isCompletedPromotionFen(
            baseFen: String?,
            fromSq: String,
            toSq: String,
            candidateFen: String?,
        ): Boolean {
            if (baseFen.isNullOrBlank() || candidateFen.isNullOrBlank()) return false
            val baseBoard = ChessBoard.fromFenOrNull(baseFen) ?: return false
            val targetPlacement = ChessBoard.fromFenOrNull(candidateFen)?.boardFen()
                ?: candidateFen.trim().substringBefore(' ')
            return BoardDiffMatcher.matchPromotionMove(baseBoard, fromSq, toSq, targetPlacement) != null
        }

        /**
         * Returns true if [candidateFen] is a legal 2-ply continuation from [baseFen] whose
         * first move equals [expectedMoveUci] (e.g., instant opponent premove reply).
         */
        fun isTwoPlyCompletedWithOurMove(
            baseFen: String,
            expectedMoveUci: String,
            candidateFen: String,
        ): Boolean {
            val baseBoard = ChessBoard.fromFenOrNull(baseFen) ?: return false
            val targetPlacement = ChessBoard.fromFenOrNull(candidateFen)?.boardFen()
                ?: candidateFen.trim().substringBefore(' ')
            val matched = BoardDiffMatcher.matchTwoPlyWithMoves(baseBoard, targetPlacement) ?: return false
            return matched.second.firstOrNull()?.toUci() == expectedMoveUci
        }

        fun isPlausibleInitialCalibrationFen(fen: String): Boolean {
            val pieces = FenValidator.parseFenPlacement(fen) ?: return false
            if (FenifyBoardReader.isUpsideDownBoardPlacement(pieces)) return false
            val wk = pieces.count { it == 'K' }
            val bk = pieces.count { it == 'k' }
            if (wk != 1 || bk != 1) return false
            val total = pieces.count { it != null }
            if (total !in 2..32) return false
            return pieces.count { it == 'N' } <= 2 &&
                pieces.count { it == 'n' } <= 2 &&
                pieces.count { it == 'B' } <= 2 &&
                pieces.count { it == 'b' } <= 2 &&
                pieces.count { it == 'R' } <= 2 &&
                pieces.count { it == 'r' } <= 2 &&
                pieces.count { it == 'Q' } <= 1 &&
                pieces.count { it == 'q' } <= 1
        }
    }
}
