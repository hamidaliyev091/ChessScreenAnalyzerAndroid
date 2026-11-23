package com.chessscreenanalyzer.android.service.overlay

import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.AppThemeMode
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.GameOverReason
import com.chessscreenanalyzer.android.core.model.MachineState
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.OcclusionStroke
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Coordinates the fullscreen non-touchable `BoardOverlayView`, draggable `FloatingHudPillView`,
 * `RegionSelectorOverlayView`, and `FlagSecureProbeOverlay` within `:service:overlay`.
 */
class OverlayCoordinator(
    private val context: Context,
    private val windowManager: WindowManager = context.getSystemService(WindowManager::class.java),
    private val canDrawOverlaysProvider: () -> Boolean = { OverlayWindowManager.canDrawOverlays(context) },
    private val sentinelClearedCheck: (suspend (sx: Int, sy: Int) -> Boolean)? = null,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _flagSecureMode = MutableStateFlow(FlagSecureMode.UNKNOWN)
    val flagSecureMode: StateFlow<FlagSecureMode> = _flagSecureMode.asStateFlow()

    private val _hudVisible = MutableStateFlow(false)
    val hudVisible: StateFlow<Boolean> = _hudVisible.asStateFlow()

    @Volatile
    private var currentConfig: ChessConfig = ChessConfig()

    @Volatile
    private var renderState: OverlayRenderState = OverlayRenderState()

    @Volatile
    private var temporarilyHidden: Boolean = false

    @Volatile
    private var flagSecureProbeRunning: Boolean = false

    @Volatile
    private var displayBounds: ScreenRect = OverlayWindowManager.physicalDisplayBounds(context)

    private var boardOverlayView: BoardOverlayView? = null
    private var boardOverlayParams: WindowManager.LayoutParams? = null

    private var hudPillView: FloatingHudPillView? = null
    private var hudPillParams: WindowManager.LayoutParams? = null
    private var hudCallbacks: HudActionCallbacks = HudActionCallbacks()

    private data class CachedHudState(
        val state: MachineState,
        val evalText: String,
        val paused: Boolean,
        val armed: Boolean,
        val orientation: BoardOrientation,
        val boardRegion: ScreenRect?,
        val gameOverReason: GameOverReason,
    )

    @Volatile
    private var lastHudState: CachedHudState? = null

    private var activeSelectorView: RegionSelectorOverlayView? = null

    val isRegionSelectorShowing: Boolean
        get() = activeSelectorView != null

    private val dismissRunnable = Runnable {
        clearMoveGraphicsOnly()
    }
    private val flashClearRunnable = Runnable {
        updateRenderState { it.copy(flashRect = null, flashLabel = "") }
    }

    fun canDrawOverlays(): Boolean = canDrawOverlaysProvider()

    fun getCurrentDisplayBounds(): ScreenRect = displayBounds

    fun getCurrentRenderState(): OverlayRenderState = renderState

    fun getBoardOverlayViewForTest(): BoardOverlayView? = boardOverlayView

    fun getBoardOverlayLayoutParamsForTest(): WindowManager.LayoutParams? = boardOverlayParams

    fun getHudPillViewForTest(): FloatingHudPillView? = hudPillView

    fun setHudCallbacks(callbacks: HudActionCallbacks) {
        hudCallbacks = callbacks
        runOnMain {
            hudPillView?.setCallbacks(callbacks)
        }
    }

    fun showBestMove(
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        result: AnalysisResult?,
        orientation: BoardOrientation,
    ) {
        val effOrient = if (orientation == BoardOrientation.AUTO) {
            BoardOrientation.WHITE_BOTTOM
        } else {
            orientation
        }
        val ranked = result?.lines.orEmpty().mapNotNull { line ->
            val endpoints = OverlayCanvasRenderer.parseUciEndpoints(line.move) ?: return@mapNotNull null
            RankedMoveArrow(line.multipv, endpoints.first, endpoints.second)
        }.ifEmpty {
            listOf(RankedMoveArrow(1, fromSq, toSq))
        }

        val threat = OverlayCanvasRenderer.parseUciEndpoints(result?.effectiveThreatMove)
        val evalStr = AnalysisResult.formatScoreWhite(result?.scoreWhiteCp, result?.mateWhite)
            .takeIf { it != "?" }
            ?: AnalysisResult.formatScore(result?.scoreCp)
        val sentinel = if (_flagSecureMode.value == FlagSecureMode.PASS_THROUGH) {
            null
        } else {
            OverlayCanvasRenderer.pickOffBoardSentinelPoint(displayBounds, region)
        }

        updateRenderState { prev ->
            prev.copy(
                region = region,
                orientation = effOrient,
                fromSq = fromSq,
                toSq = toSq,
                rankedMoves = ranked,
                threatMove = threat,
                evalText = evalStr.takeIf { it != "?" },
                scoreWhiteCp = result?.scoreWhiteCp,
                mateWhite = result?.mateWhite,
                warningMessage = null,
                warningIsError = false,
                sentinelPoint = sentinel,
            )
        }

        mainHandler.removeCallbacks(dismissRunnable)
        val dismissSec = currentConfig.dismissSeconds
        if (dismissSec > 0f) {
            mainHandler.postDelayed(dismissRunnable, (dismissSec * 1000f).toLong().coerceAtLeast(300L))
        }
    }

    fun setOrientation(orientation: BoardOrientation) {
        val eff = if (orientation == BoardOrientation.AUTO) {
            BoardOrientation.WHITE_BOTTOM
        } else {
            orientation
        }
        updateRenderState { it.copy(orientation = eff) }
    }

    fun setWarning(message: String?, region: ScreenRect?) {
        val isError = message != null && (
            message.contains("error", ignoreCase = true) ||
                message.contains("stopped", ignoreCase = true) ||
                message.contains("single-app", ignoreCase = true) ||
                message.contains("blocked", ignoreCase = true) ||
                message.contains("blank", ignoreCase = true) ||
                message.contains("lost", ignoreCase = true) ||
                message.contains("paused", ignoreCase = true) ||
                message.contains("failed", ignoreCase = true)
            )
        val effectiveRegion = region ?: renderState.region
        val sentinel = if (message != null && _flagSecureMode.value != FlagSecureMode.PASS_THROUGH) {
            OverlayCanvasRenderer.pickOffBoardSentinelPoint(displayBounds, effectiveRegion)
        } else {
            null
        }
        updateRenderState { prev ->
            if (message.isNullOrBlank()) {
                prev.copy(warningMessage = null, warningIsError = false)
            } else {
                prev.copy(
                    region = effectiveRegion,
                    fromSq = null,
                    toSq = null,
                    rankedMoves = emptyList(),
                    threatMove = null,
                    evalText = null,
                    warningMessage = message,
                    warningIsError = isError,
                    sentinelPoint = sentinel,
                )
            }
        }
    }

    fun notifyAutoDisarmAlert(reason: String) {
        runCatching {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                context.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                vibrator.vibrate(
                    android.os.VibrationEffect.createWaveform(longArrayOf(0L, 120L, 80L, 160L), -1),
                )
            }
        }
        runOnMain {
            hudPillView?.showDisarmAlert(reason)
            setWarning(reason, null)
        }
    }

    fun flashBoardLocked(region: ScreenRect, durationMs: Long = 1400L) {
        val label = "Board Locked · ${region.width}×${region.height} px"
        updateRenderState { prev ->
            prev.copy(
                flashRect = region,
                flashLabel = label,
            )
        }
        mainHandler.removeCallbacks(flashClearRunnable)
        mainHandler.postDelayed(flashClearRunnable, durationMs.coerceAtLeast(300L))
    }

    fun clearOverlay() {
        mainHandler.removeCallbacks(dismissRunnable)
        updateRenderState { prev ->
            prev.copy(
                fromSq = null,
                toSq = null,
                rankedMoves = emptyList(),
                threatMove = null,
                evalText = null,
                scoreWhiteCp = null,
                mateWhite = null,
                warningMessage = null,
                warningIsError = false,
                sentinelPoint = null,
            )
        }
    }

    fun setOverlayVisible(visible: Boolean) {
        updateRenderState { it.copy(overlayVisible = visible) }
    }

    suspend fun setOverlayTemporarilyHidden(hidden: Boolean, waitSentinelCheck: Boolean = true) {
        if (temporarilyHidden == hidden) return
        if (_flagSecureMode.value == FlagSecureMode.PASS_THROUGH) {
            // FLAG_SECURE already omits overlay from MediaProjection -> zero hide needed!
            temporarilyHidden = false
            return
        }
        temporarilyHidden = hidden
        val view = boardOverlayView ?: return

        withContext(Dispatchers.Main) {
            withTimeoutOrNull(SURFACE_COMMIT_TIMEOUT_MS) {
                suspendCancellableCoroutine<Unit> { cont ->
                    view.setSurfaceHidden(hidden) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
        }

        if (hidden && waitSentinelCheck) {
            val sp = renderState.sentinelPoint
            val checker = sentinelClearedCheck
            if (sp != null && checker != null) {
                for (attempt in 0 until MAX_SENTINEL_POLLS) {
                    if (checker(sp.first, sp.second)) break
                    delay(SENTINEL_POLL_MS)
                }
            }
        }
    }

    fun currentOcclusionStrokes(region: ScreenRect): List<OcclusionStroke> {
        val snapshot = renderState.copy(region = region)
        return OverlayCanvasRenderer.computeOcclusionStrokes(snapshot)
    }

    fun updateDisplayConfig(config: ChessConfig) {
        currentConfig = config.sanitized()
        val dark = resolveIsDarkTheme()
        updateRenderState {
            it.copy(
                config = currentConfig,
                overlayVisible = currentConfig.overlayEnabled,
                isDarkTheme = dark,
            )
        }
        runOnMain {
            hudPillView?.setDarkTheme(dark)
        }
    }

    private fun resolveIsDarkTheme(): Boolean = when (currentConfig.themeMode) {
        AppThemeMode.DARK -> true
        AppThemeMode.LIGHT -> false
        AppThemeMode.SYSTEM -> {
            val nightMask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            nightMask == Configuration.UI_MODE_NIGHT_YES
        }
    }

    suspend fun runFlagSecureProbe(
        activitySwatchRect: ScreenRect? = null,
        acquireSample: suspend (probeCenterX: Int, probeCenterY: Int) -> FlagSecurePixelSample?,
    ): FlagSecureMode {
        withContext(Dispatchers.Main) {
            flagSecureProbeRunning = true
            boardOverlayView?.let { bv ->
                if (bv.isAttachedToWindow) {
                    runCatching { windowManager.removeViewImmediate(bv) }
                }
            }
        }
        return try {
            val result = FlagSecureProbeOverlay.runProbe(
                context = context,
                windowManager = windowManager,
                displayBounds = displayBounds,
                activitySwatchRect = activitySwatchRect,
                acquireSample = acquireSample,
            )
            _flagSecureMode.value = result
            val useSecure = result == FlagSecureMode.PASS_THROUGH
            withContext(Dispatchers.Main) {
                flagSecureProbeRunning = false
                if (renderState.hasActiveGraphics && canDrawOverlays()) {
                    ensureBoardOverlayAttached()
                }
                boardOverlayView?.let { bv ->
                    boardOverlayParams?.let { lp ->
                        OverlayWindowManager.updateFlagSecure(
                            windowManager = windowManager,
                            view = bv,
                            params = lp,
                            secure = useSecure,
                            context = context,
                        )
                    }
                    bv.updateSecureFlag(useSecure)
                }
                hudPillView?.let { hv ->
                    hudPillParams?.let { lp ->
                        OverlayWindowManager.updateFlagSecure(
                            windowManager = windowManager,
                            view = hv,
                            params = lp,
                            secure = useSecure,
                            context = context,
                        )
                    }
                }
            }
            result
        } finally {
            if (flagSecureProbeRunning) {
                withContext(Dispatchers.Main + kotlinx.coroutines.NonCancellable) {
                    flagSecureProbeRunning = false
                    if (renderState.hasActiveGraphics && canDrawOverlays()) {
                        ensureBoardOverlayAttached()
                    }
                }
            }
        }
    }

    fun setFlagSecureModeForTest(mode: FlagSecureMode) {
        _flagSecureMode.value = mode
    }

    fun showHudPill() {
        runOnMain {
            if (!canDrawOverlays()) return@runOnMain
            ensureHudPillAttached()
            lastHudState?.let { snap ->
                hudPillView?.updateHudState(
                    state = snap.state,
                    evalText = snap.evalText,
                    paused = snap.paused,
                    armed = snap.armed,
                    orientation = snap.orientation,
                    boardRegion = snap.boardRegion,
                    gameOverReason = snap.gameOverReason,
                )
            }
            hudPillView?.visibility = android.view.View.VISIBLE
            _hudVisible.value = hudPillView != null
        }
    }

    fun hideHudPill() {
        runOnMain {
            hudPillView?.let { hv ->
                if (hv.isAttachedToWindow) {
                    runCatching { windowManager.removeViewImmediate(hv) }
                }
            }
            hudPillView = null
            hudPillParams = null
            _hudVisible.value = false
        }
    }

    fun updateHudState(
        state: MachineState,
        evalText: String,
        paused: Boolean,
        armed: Boolean,
        orientation: BoardOrientation,
        boardRegion: ScreenRect?,
        gameOverReason: GameOverReason = GameOverReason.NONE,
    ) {
        lastHudState = CachedHudState(
            state = state,
            evalText = evalText,
            paused = paused,
            armed = armed,
            orientation = orientation,
            boardRegion = boardRegion,
            gameOverReason = gameOverReason,
        )
        runOnMain {
            hudPillView?.updateHudState(
                state = state,
                evalText = evalText,
                paused = paused,
                armed = armed,
                orientation = orientation,
                boardRegion = boardRegion,
                gameOverReason = gameOverReason,
            )
        }
    }

    fun getHudVisibilityProbeTarget(): HudProbeTarget? =
        hudPillView?.getHudVisibilityProbeTarget()

    fun getHudStatusDotProbeRegion(): Pair<ScreenRect, Int>? =
        hudPillView?.getHudStatusDotProbeRegion()

    suspend fun selectRegion(initialSelection: ScreenRect? = null): ScreenRect? =
        withContext(Dispatchers.Main) {
            if (!canDrawOverlays() || activeSelectorView != null) return@withContext null

            val restoreHudVisibility = (hudPillView?.visibility == android.view.View.VISIBLE) && _hudVisible.value
            if (restoreHudVisibility) {
                hudPillView?.visibility = android.view.View.GONE
            }

            displayBounds = OverlayWindowManager.physicalDisplayBounds(context)
            suspendCancellableCoroutine { cont ->
                lateinit var selector: RegionSelectorOverlayView
                val finish: (ScreenRect?) -> Unit = { result ->
                    if (selector.isAttachedToWindow) {
                        runCatching { windowManager.removeViewImmediate(selector) }
                    }
                    if (activeSelectorView === selector) {
                        activeSelectorView = null
                    }
                    if (restoreHudVisibility && _hudVisible.value) {
                        hudPillView?.visibility = android.view.View.VISIBLE
                    }
                    if (cont.isActive) cont.resume(result)
                }
                selector = RegionSelectorOverlayView(
                    context = context,
                    displayBounds = displayBounds,
                    initialSelection = initialSelection,
                    isDarkTheme = resolveIsDarkTheme(),
                    onResult = finish,
                )
                activeSelectorView = selector
                val lp = OverlayWindowManager.createRegionSelectorParams(displayBounds)
                try {
                    windowManager.addView(selector, lp)
                } catch (_: Throwable) {
                    activeSelectorView = null
                    if (restoreHudVisibility && _hudVisible.value) {
                        hudPillView?.visibility = android.view.View.VISIBLE
                    }
                    if (cont.isActive) cont.resume(null)
                    return@suspendCancellableCoroutine
                }

                cont.invokeOnCancellation {
                    runOnMain {
                        if (selector.isAttachedToWindow) {
                            runCatching { windowManager.removeViewImmediate(selector) }
                        }
                        if (activeSelectorView === selector) {
                            activeSelectorView = null
                        }
                        if (restoreHudVisibility && _hudVisible.value) {
                            hudPillView?.visibility = android.view.View.VISIBLE
                        }
                    }
                }
            }
        }

    fun onDisplayBoundsChanged(newBounds: ScreenRect? = null) {
        runOnMain {
            val resolved = newBounds ?: OverlayWindowManager.physicalDisplayBounds(context)
            displayBounds = resolved
            boardOverlayView?.let { bv ->
                bv.updateDisplayBounds(resolved)
                boardOverlayParams?.let { lp ->
                    lp.x = resolved.left
                    lp.y = resolved.top
                    lp.width = resolved.width
                    lp.height = resolved.height
                    OverlayTouchSafety.enforceIfPassthrough(context, lp)
                    if (bv.isAttachedToWindow) {
                        runCatching { windowManager.updateViewLayout(bv, lp) }
                    }
                }
            }
            hudPillView?.updateDisplayBounds(resolved)
        }
    }

    fun destroy() {
        mainHandler.removeCallbacks(dismissRunnable)
        mainHandler.removeCallbacks(flashClearRunnable)
        runOnMain {
            activeSelectorView?.let { sv ->
                if (sv.isAttachedToWindow) runCatching { windowManager.removeViewImmediate(sv) }
            }
            activeSelectorView = null
            boardOverlayView?.let { bv ->
                if (bv.isAttachedToWindow) runCatching { windowManager.removeViewImmediate(bv) }
            }
            boardOverlayView = null
            boardOverlayParams = null
            hudPillView?.let { hv ->
                if (hv.isAttachedToWindow) runCatching { windowManager.removeViewImmediate(hv) }
            }
            hudPillView = null
            hudPillParams = null
            _hudVisible.value = false
        }
    }

    private fun clearMoveGraphicsOnly() {
        updateRenderState { prev ->
            prev.copy(
                fromSq = null,
                toSq = null,
                rankedMoves = emptyList(),
                threatMove = null,
                evalText = null,
                sentinelPoint = null,
            )
        }
    }

    private inline fun updateRenderState(crossinline transform: (OverlayRenderState) -> OverlayRenderState) {
        val next = transform(renderState)
        renderState = next
        runOnMain {
            if (!next.hasActiveGraphics) {
                boardOverlayView?.updateState(next)
                return@runOnMain
            }
            if (!canDrawOverlays()) return@runOnMain
            if (flagSecureProbeRunning) {
                boardOverlayView?.updateState(next)
                return@runOnMain
            }
            ensureBoardOverlayAttached()
            boardOverlayView?.updateState(next)
        }
    }

    private fun ensureBoardOverlayAttached() {
        val existing = boardOverlayView
        if (existing != null && existing.isAttachedToWindow) {
            boardOverlayParams?.let { lp ->
                if (OverlayTouchSafety.enforceIfPassthrough(context, lp)) {
                    runCatching { windowManager.updateViewLayout(existing, lp) }
                }
            }
            return
        }
        val bounds = OverlayWindowManager.physicalDisplayBounds(context)
        displayBounds = bounds
        val useSecure = _flagSecureMode.value == FlagSecureMode.PASS_THROUGH
        val lp = OverlayWindowManager.createBoardOverlayParams(
            bounds = bounds,
            flagSecure = useSecure,
            context = context,
        )
        OverlayTouchSafety.enforceIfPassthrough(context, lp)
        val view = existing ?: BoardOverlayView(context, bounds, initialSecure = useSecure)
        view.updateDisplayBounds(bounds)
        boardOverlayView = view
        boardOverlayParams = lp
        if (!view.isAttachedToWindow) {
            runCatching { windowManager.addView(view, lp) }
        }
    }

    private fun ensureHudPillAttached() {
        val existing = hudPillView
        if (existing != null && existing.isAttachedToWindow) return
        val bounds = OverlayWindowManager.physicalDisplayBounds(context)
        displayBounds = bounds
        val useSecure = _flagSecureMode.value == FlagSecureMode.PASS_THROUGH
        val startX = bounds.left + OverlayWindowManager.dpToPx(context, 16f)
        val startY = bounds.top + OverlayWindowManager.dpToPx(context, 84f)
        val lp = OverlayWindowManager.createHudPillParams(startX, startY, flagSecure = useSecure)
        val dark = resolveIsDarkTheme()
        val pill = existing ?: FloatingHudPillView(
            context = context,
            windowManager = windowManager,
            displayBounds = bounds,
            layoutParams = lp,
            callbacks = hudCallbacks,
            initialDarkTheme = dark,
        )
        pill.setDarkTheme(dark)
        hudPillView = pill
        hudPillParams = lp
        if (!pill.isAttachedToWindow) {
            runCatching { windowManager.addView(pill, lp) }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val SURFACE_COMMIT_TIMEOUT_MS = 45L
        private const val MAX_SENTINEL_POLLS = 2
        private const val SENTINEL_POLL_MS = 20L
    }
}
