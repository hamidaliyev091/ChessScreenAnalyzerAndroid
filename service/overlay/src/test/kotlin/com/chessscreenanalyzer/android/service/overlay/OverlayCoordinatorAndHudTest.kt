package com.chessscreenanalyzer.android.service.overlay

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.chessscreenanalyzer.android.core.model.AnalysisLine
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.AppThemeMode
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.GameOverReason
import com.chessscreenanalyzer.android.core.model.MachineState
import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h800dp-xxhdpi")
class OverlayCoordinatorAndHudTest {

    private val context: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `OverlayWindowManager builds universal non-touchable TYPE_APPLICATION_OVERLAY params`() {
        val bounds = OverlayWindowManager.physicalDisplayBounds(context)
        assertTrue(bounds.width > 0 && bounds.height > 0)

        val lp = OverlayWindowManager.createBoardOverlayParams(bounds, flagSecure = true)
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, lp.type)
        assertEquals(PixelFormat.TRANSLUCENT, lp.format)
        assertTrue((lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)
        assertTrue((lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)
        assertTrue((lp.flags and WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN) != 0)
        assertTrue((lp.flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS) != 0)
        assertTrue((lp.flags and WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED) != 0)
        assertTrue((lp.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
        assertEquals(
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS,
            lp.layoutInDisplayCutoutMode,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            assertEquals(0, lp.fitInsetsTypes)
        }
    }

    @Test
    fun `FloatingHudPillView expands, triggers callbacks, caps exclusion rects, and avoids boardRegion`() {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = ScreenRect(0, 0, 1080, 2400)
        val board = ScreenRect(40, 600, 1000, 1000)

        var pausedClicked = false
        var detectClicked = false
        var regionClicked = false
        var armClicked = false
        var sideClicked = false
        var stopClicked = false
        var closeAllClicked = false

        val lp = OverlayWindowManager.createHudPillParams(200, 900, flagSecure = false)
        val hud = FloatingHudPillView(
            context = context,
            windowManager = wm,
            displayBounds = display,
            layoutParams = lp,
            callbacks = HudActionCallbacks(
                onTogglePause = { pausedClicked = true },
                onAutoDetect = { detectClicked = true },
                onSelectRegion = { regionClicked = true },
                onToggleArm = { armClicked = true },
                onCycleOrientation = { sideClicked = true },
                onStopCapture = { stopClicked = true },
                onCloseAll = { closeAllClicked = true },
            ),
        )

        assertFalse(hud.isExpanded)
        hud.setExpanded(true)
        assertTrue(hud.isExpanded)

        hud.performStartPauseClick()
        hud.performAutoDetectClick()
        hud.performRegionClick()
        hud.performArmClick()
        hud.performSideClick()
        hud.performStopClick()
        hud.performCloseAllClick()
        assertTrue(pausedClicked && detectClicked && regionClicked && armClicked && sideClicked && stopClicked && closeAllClicked)

        // Verify repositionOutsideBoard geometry keeps pill cleanly outside locked boardRegion
        val moved = FloatingHudPillView.computeNonOverlappingPosition(
            currentX = 200,
            currentY = 900,
            pillWidth = 420,
            pillHeight = 90,
            boardRegion = board,
            displayBounds = display,
            marginPx = 12,
        )
        val pillRect = Rect(moved.first, moved.second, moved.first + 420, moved.second + 90)
        val boardRect = Rect(board.left, board.top, board.right, board.bottom)
        assertFalse("HUD must not overlap locked board", Rect.intersects(pillRect, boardRect))

        // Verify gesture exclusion clamping stays safely under 200 dp
        val maxExclPx = OverlayWindowManager.dpToPx(context, 199f)
        val rects = OverlayWindowManager.clampGestureExclusionRect(
            viewWidth = 900,
            viewHeight = 800,
            maxEdgePx = OverlayWindowManager.dpToPx(context, FloatingHudPillView.MAX_GESTURE_EXCLUSION_DP),
        )
        assertEquals(1, rects.size)
        assertTrue(rects[0].height() <= maxExclPx)
        assertTrue(rects[0].width() <= maxExclPx)
    }

    @Test
    fun `RegionSelectorOverlayView maps physical rect subtracting origin offset and handles confirm or cancel`() {
        val display = ScreenRect(0, 0, 1080, 2400)
        val mapped = RegionSelectorOverlayView.toPhysicalRect(
            localRect = RectF(100f, 300f, 900f, 1100f),
            originDx = 0,
            originDy = 40,
            displayBounds = display,
        )
        assertEquals(ScreenRect(100, 340, 800, 800), mapped)

        var selected: ScreenRect? = ScreenRect(0, 0, 1, 1)
        val selector = RegionSelectorOverlayView(
            context = context,
            displayBounds = display,
            onResult = { selected = it },
        )
        selector.setSelectionForTest(ScreenRect(120, 420, 760, 760))
        selector.confirmLock()
        assertEquals(ScreenRect(120, 420, 760, 760), selected)

        var cancelledResult: ScreenRect? = ScreenRect(0, 0, 10, 10)
        val cancelSelector = RegionSelectorOverlayView(
            context = context,
            displayBounds = display,
            onResult = { cancelledResult = it },
        )
        cancelSelector.cancelSelection()
        assertNull(cancelledResult)

        var topCancelledResult: ScreenRect? = ScreenRect(0, 0, 10, 10)
        val topCancelSelector = RegionSelectorOverlayView(
            context = context,
            displayBounds = display,
            onResult = { topCancelledResult = it },
        )
        topCancelSelector.performTopCancelClick()
        assertNull(topCancelledResult)

        var backResult: ScreenRect? = ScreenRect(0, 0, 10, 10)
        val backSelector = RegionSelectorOverlayView(
            context = context,
            displayBounds = display,
            onResult = { backResult = it },
        )
        assertTrue(backSelector.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)))
        assertNull(backResult)
    }

    @Test
    fun `OverlayCoordinator updates render state, occlusion strokes, and skips hide when PASS_THROUGH`() = runBlocking {
        val coordinator = OverlayCoordinator(
            context = context,
            canDrawOverlaysProvider = { true },
        )
        val region = ScreenRect(80, 400, 800, 800)
        val analysis = AnalysisResult(
            fen = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1",
            lines = listOf(
                AnalysisLine(multipv = 1, move = "c7c5", scoreWhiteCp = 32),
                AnalysisLine(multipv = 2, move = "e7e5", scoreWhiteCp = 45),
            ),
            threatMove = "g1f3",
        )

        coordinator.showBestMove("c7", "c5", region, analysis, BoardOrientation.WHITE_BOTTOM)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val state = coordinator.getCurrentRenderState()
        assertEquals("c7", state.fromSq)
        assertEquals("c5", state.toSq)
        assertEquals("+0.32", state.evalText)
        assertNotNull(state.sentinelPoint)

        val strokes = coordinator.currentOcclusionStrokes(region)
        assertTrue(strokes.size >= 2)

        coordinator.setFlagSecureModeForTest(FlagSecureMode.PASS_THROUGH)
        // Should return immediately with zero hide when PASS_THROUGH is verified
        coordinator.setOverlayTemporarilyHidden(true, waitSentinelCheck = true)

        coordinator.updateHudState(
            state = MachineState.SHOWING_OVERLAY,
            evalText = "+0.32",
            paused = false,
            armed = false,
            orientation = BoardOrientation.WHITE_BOTTOM,
            boardRegion = region,
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        coordinator.clearOverlay()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull(coordinator.getCurrentRenderState().fromSq)
        assertFalse(coordinator.isRegionSelectorShowing)
        coordinator.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `OverlayCoordinator rejects re-entrant selectRegion while selector is already showing`() {
        val coordinator = OverlayCoordinator(
            context = context,
            canDrawOverlaysProvider = { true },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val first = scope.launch { coordinator.selectRegion() }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(coordinator.isRegionSelectorShowing)

        // Duplicate call must immediately return null without replacing open selector
        var dupDone = false
        var dupResult: ScreenRect? = null
        scope.launch {
            dupResult = coordinator.selectRegion()
            dupDone = true
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(dupDone)
        assertNull(dupResult)
        assertTrue(coordinator.isRegionSelectorShowing)

        first.cancel()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(coordinator.isRegionSelectorShowing)
        scope.cancel()
        coordinator.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `FloatingHudPillView syncs Resume label and suppresses crimson ARMED when paused or disarmAlertActive`() {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = ScreenRect(0, 0, 1080, 2400)
        val board = ScreenRect(40, 600, 1000, 1000)
        val lp = OverlayWindowManager.createHudPillParams(20, 200, flagSecure = false)
        val hud = FloatingHudPillView(
            context = context,
            windowManager = wm,
            displayBounds = display,
            layoutParams = lp,
        )

        hud.updateHudState(
            state = MachineState.IDLE,
            evalText = "+0.25",
            paused = false,
            armed = true,
            orientation = BoardOrientation.WHITE_BOTTOM,
            boardRegion = board,
        )
        assertEquals("Pause", hud.getStartPauseButtonTextForTest())
        assertEquals("ARMED", hud.getArmButtonTextForTest())

        // Auto-disarm alert must show Resume (never Pause) and suppress ARMED
        hud.showDisarmAlert("AUTOPLAY PAUSED: verification failed")
        assertEquals("⚠ Verify failed", hud.getEvalLabelTextForTest())
        assertEquals("Resume", hud.getStartPauseButtonTextForTest())
        assertEquals("Arm", hud.getArmButtonTextForTest())

        // Resuming via Start/Resume click clears alert and restores Pause
        hud.performStartPauseClick()
        assertEquals("Pause", hud.getStartPauseButtonTextForTest())
        assertEquals("+0.25", hud.getEvalLabelTextForTest())

        // Explicit PAUSED state also shows Resume and suppresses crimson ARMED
        hud.updateHudState(
            state = MachineState.PAUSED,
            evalText = "+0.25",
            paused = true,
            armed = true,
            orientation = BoardOrientation.WHITE_BOTTOM,
            boardRegion = board,
        )
        assertEquals("Resume", hud.getStartPauseButtonTextForTest())
        assertEquals("Arm", hud.getArmButtonTextForTest())
    }

    @Test
    fun `FloatingHudPillView renders calm Game Over status distinct from disarm alerts and clears cleanly`() {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = ScreenRect(0, 0, 1080, 2400)
        val board = ScreenRect(40, 600, 1000, 1000)
        val lp = OverlayWindowManager.createHudPillParams(20, 200, flagSecure = false)
        val hud = FloatingHudPillView(
            context = context,
            windowManager = wm,
            displayBounds = display,
            layoutParams = lp,
        )

        hud.showDisarmAlert("AUTOPLAY PAUSED: verification failed")
        assertTrue(hud.isDisarmAlertActiveForTest())
        assertEquals("⚠ Verify failed", hud.getEvalLabelTextForTest())
        val alertDotColor = hud.getCurrentDotColorForTest()
        val alertTextColor = hud.getEvalLabelTextColorForTest()

        // Clear alert via Start/Pause click, then enter GameOverReason.FLAGGED_SELF
        hud.performStartPauseClick()
        assertFalse(hud.isDisarmAlertActiveForTest())

        hud.updateHudState(
            state = MachineState.IDLE,
            evalText = "+0.25",
            paused = false,
            armed = false,
            orientation = BoardOrientation.WHITE_BOTTOM,
            boardRegion = board,
            gameOverReason = GameOverReason.FLAGGED_SELF,
        )

        val gameOverLabelColor = FloatingHudPillView.LIGHT_GAME_OVER_TEXT
        val gameOverDotColor = FloatingHudPillView.LIGHT_GAME_OVER_DOT
        val amberColor = FloatingHudPillView.LIGHT_AMBER
        val crimsonColor = FloatingHudPillView.LIGHT_CRIMSON

        assertEquals("Game Over", hud.getEvalLabelTextForTest())
        assertFalse(hud.isDisarmAlertActiveForTest())
        assertEquals("Arm", hud.getArmButtonTextForTest())
        assertEquals("Pause", hud.getStartPauseButtonTextForTest())
        assertEquals(gameOverLabelColor, hud.getEvalLabelTextColorForTest())
        assertEquals(gameOverDotColor, hud.getCurrentDotColorForTest())
        assertNotEquals(alertDotColor, hud.getCurrentDotColorForTest())
        assertNotEquals(alertTextColor, hud.getEvalLabelTextColorForTest())
        assertNotEquals(amberColor, hud.getCurrentDotColorForTest())
        assertNotEquals(crimsonColor, hud.getCurrentDotColorForTest())

        // Clearing back to GameOverReason.NONE restores Gruvbox Light text & olive dot
        hud.updateHudState(
            state = MachineState.IDLE,
            evalText = "+0.25",
            paused = false,
            armed = false,
            orientation = BoardOrientation.WHITE_BOTTOM,
            boardRegion = board,
            gameOverReason = GameOverReason.NONE,
        )
        assertEquals("+0.25", hud.getEvalLabelTextForTest())
        assertFalse(hud.isDisarmAlertActiveForTest())
        assertEquals(FloatingHudPillView.LIGHT_TEXT_PRIMARY, hud.getEvalLabelTextColorForTest())
        assertEquals(FloatingHudPillView.LIGHT_POSITIVE, hud.getCurrentDotColorForTest())

        // Verify OverlayCoordinator forwards GameOverReason.CHECKMATE, clears cleanly, and switches Dark theme
        val coordinator = OverlayCoordinator(
            context = context,
            canDrawOverlaysProvider = { true },
        )
        coordinator.showHudPill()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        coordinator.updateHudState(
            state = MachineState.IDLE,
            evalText = "+1.40",
            paused = false,
            armed = true,
            orientation = BoardOrientation.WHITE_BOTTOM,
            boardRegion = board,
            gameOverReason = GameOverReason.CHECKMATE,
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val attachedPill = coordinator.getHudPillViewForTest()
        assertNotNull(attachedPill)
        assertEquals("Game Over", attachedPill!!.getEvalLabelTextForTest())
        assertFalse(attachedPill.isDisarmAlertActiveForTest())
        assertEquals("Arm", attachedPill.getArmButtonTextForTest())
        assertEquals(gameOverLabelColor, attachedPill.getEvalLabelTextColorForTest())
        assertEquals(gameOverDotColor, attachedPill.getCurrentDotColorForTest())

        coordinator.updateHudState(
            state = MachineState.IDLE,
            evalText = "0.0",
            paused = false,
            armed = false,
            orientation = BoardOrientation.WHITE_BOTTOM,
            boardRegion = board,
            gameOverReason = GameOverReason.NONE,
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("0.0", attachedPill.getEvalLabelTextForTest())
        assertEquals(FloatingHudPillView.LIGHT_POSITIVE, attachedPill.getCurrentDotColorForTest())

        coordinator.updateDisplayConfig(ChessConfig(themeMode = AppThemeMode.DARK))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(FloatingHudPillView.DARK_TEXT_PRIMARY, attachedPill.getEvalLabelTextColorForTest())
        assertEquals(FloatingHudPillView.DARK_POSITIVE, attachedPill.getCurrentDotColorForTest())
        assertTrue(coordinator.getCurrentRenderState().isDarkTheme)

        coordinator.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `OverlayTouchSafety clamps passthrough alpha below system threshold and handles edge inputs`() {
        assertEquals(0.78f, OverlayTouchSafety.clampPassthroughAlpha(0.80f), 0.0001f)
        assertEquals(0.48f, OverlayTouchSafety.clampPassthroughAlpha(0.50f), 0.0001f)
        assertEquals(0.78f, OverlayTouchSafety.clampPassthroughAlpha(1.00f), 0.0001f)
        assertEquals(
            0.78f,
            OverlayTouchSafety.clampPassthroughAlpha(0.80f, requestedAlpha = 0.99f),
            0.0001f,
        )
        assertEquals(
            0.45f,
            OverlayTouchSafety.clampPassthroughAlpha(0.80f, requestedAlpha = 0.45f),
            0.0001f,
        )
        assertEquals(
            0.78f,
            OverlayTouchSafety.clampPassthroughAlpha(Float.NaN, Float.NaN),
            0.0001f,
        )

        val context = ApplicationProvider.getApplicationContext<Application>()
        val safeAlpha = OverlayTouchSafety.safePassthroughAlpha(context)
        assertTrue(safeAlpha in OverlayTouchSafety.MIN_PASSTHROUGH_ALPHA..OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA)
    }

    @Test
    fun `passthrough overlay params enforce FLAG_NOT_TOUCHABLE and safe alpha while HUD pill remains touchable`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val boardParams = OverlayWindowManager.createBoardOverlayParams(
            bounds = ScreenRect(0, 0, 1080, 2400),
            flagSecure = false,
            context = context,
        )
        assertTrue((boardParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)
        assertEquals(PixelFormat.TRANSLUCENT, boardParams.format)
        assertTrue(boardParams.alpha <= OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA + 0.0001f)
        assertTrue(boardParams.alpha < OverlayTouchSafety.DEFAULT_MAX_OPACITY)

        val probePassthrough = OverlayWindowManager.createProbeParams(
            rect = ScreenRect(0, 0, 64, 64),
            flagSecure = true,
            touchable = false,
            context = context,
        )
        assertTrue((probePassthrough.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)
        assertTrue(probePassthrough.alpha <= OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA + 0.0001f)

        val probeTouchable = OverlayWindowManager.createProbeParams(
            rect = ScreenRect(0, 0, 64, 64),
            flagSecure = true,
            touchable = true,
            context = context,
        )
        assertEquals(0, probeTouchable.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)

        val hudParams = OverlayWindowManager.createHudPillParams(16, 84, flagSecure = false)
        assertEquals(0, hudParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertEquals(WindowManager.LayoutParams.WRAP_CONTENT, hudParams.width)
        assertEquals(WindowManager.LayoutParams.WRAP_CONTENT, hudParams.height)
    }

    @Test
    fun `OverlayCoordinator preserves touch-safe alpha on attach, bounds change, and probe isolation`() {
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val coordinator = OverlayCoordinator(
            context = context,
            windowManager = windowManager,
            canDrawOverlaysProvider = { true },
        )

        val board = ScreenRect(40, 300, 1000, 1000)
        coordinator.showBestMove("e2", "e4", board, null, BoardOrientation.WHITE_BOTTOM)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val initialView = coordinator.getBoardOverlayViewForTest()
        val initialLp = coordinator.getBoardOverlayLayoutParamsForTest()
        assertNotNull(initialView)
        assertNull(initialView!!.getActiveSurfaceView())
        assertEquals(0, initialView.childCount)
        assertNotNull(initialLp)
        assertTrue(initialLp!!.alpha <= OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA + 0.0001f)
        assertTrue((initialLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)

        // Mutate alpha above limit and verify bounds update re-clamps alpha and crops around board
        initialLp.alpha = 1.0f
        coordinator.onDisplayBoundsChanged(ScreenRect(0, 0, 1440, 3120))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(initialLp.alpha <= OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA + 0.0001f)
        assertEquals(0, initialLp.x)
        assertEquals(196, initialLp.y)
        assertEquals(1104, initialLp.width)
        assertEquals(1136, initialLp.height)
        assertTrue(initialLp.width < 1440 && initialLp.height < 3120)

        // Verify updateFlagSecure also re-enforces passthrough alpha
        initialLp.alpha = 1.0f
        OverlayWindowManager.updateFlagSecure(
            windowManager = windowManager,
            view = initialView,
            params = initialLp,
            secure = false,
            context = context,
        )
        assertTrue(initialLp.alpha <= OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA + 0.0001f)

        // Verify runFlagSecureProbe detaches BoardOverlayView while running and re-attaches afterward
        val sampleEntered = java.util.concurrent.CountDownLatch(1)
        val allowSampleContinue = java.util.concurrent.CountDownLatch(1)
        val probeDone = java.util.concurrent.CountDownLatch(1)
        var attachedDuringProbe: Boolean? = null
        var probeResult: FlagSecureMode? = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            probeResult = coordinator.runFlagSecureProbe { _, _ ->
                sampleEntered.countDown()
                allowSampleContinue.await(5, java.util.concurrent.TimeUnit.SECONDS)
                FlagSecurePixelSample(red = 16, green = 185, blue = 129)
            }
            probeDone.countDown()
        }

        val deadline1 = System.currentTimeMillis() + 5000L
        while (sampleEntered.count > 0 && System.currentTimeMillis() < deadline1) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals(0L, sampleEntered.count)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        attachedDuringProbe = coordinator.getBoardOverlayViewForTest()?.isAttachedToWindow
        assertFalse("BoardOverlayView must detach during FlagSecure probe", attachedDuringProbe == true)

        allowSampleContinue.countDown()
        val deadline2 = System.currentTimeMillis() + 5000L
        while (probeDone.count > 0 && System.currentTimeMillis() < deadline2) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals(0L, probeDone.count)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        scope.cancel()

        assertEquals(FlagSecureMode.PASS_THROUGH, probeResult)
        val afterLp = coordinator.getBoardOverlayLayoutParamsForTest()
        assertNotNull(afterLp)
        assertTrue(afterLp!!.alpha <= OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA + 0.0001f)
        assertTrue((afterLp.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)

        coordinator.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `BoardOverlayView uses single view layer without child SurfaceView and draws directly`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val bounds = ScreenRect(0, 0, 1080, 2400)
        val region = ScreenRect(40, 400, 800, 800)
        val view = BoardOverlayView(context, bounds, initialSecure = false)
        assertNull(view.getActiveSurfaceView())
        assertEquals(0, view.childCount)
        assertFalse(view.willNotDraw())

        view.updateState(
            OverlayRenderState(
                region = region,
                orientation = BoardOrientation.WHITE_BOTTOM,
                fromSq = "e2",
                toSq = "e4",
                rankedMoves = listOf(RankedMoveArrow(1, "e2", "e4")),
                overlayVisible = true,
            ),
        )
        val bmp = view.renderToBitmap()
        assertEquals(1080, bmp.width)
        assertEquals(2400, bmp.height)
        view.layout(0, 0, 1080, 2400)
        view.draw(android.graphics.Canvas(bmp))
        view.renderNow()
    }

    @Test
    fun `OverlayCoordinator uses TYPE_ACCESSIBILITY_OVERLAY when trusted WM active and swaps cleanly on disconnect`() {
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val realWm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val appWm = TrackingWindowManager(realWm)
        val trustedWm = TrackingWindowManager(realWm)
        var trustedAvailable = true

        val coordinator = OverlayCoordinator(
            context = context,
            windowManager = appWm,
            canDrawOverlaysProvider = { true },
            trustedWindowManagerProvider = { if (trustedAvailable) trustedWm else null },
        )

        val board = ScreenRect(40, 400, 1000, 1000)
        coordinator.showBestMove("e2", "e4", board, null, BoardOrientation.WHITE_BOTTOM)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, trustedWm.addCount)
        assertEquals(0, appWm.addCount)
        assertTrue(coordinator.isBoardOverlayTrustedForTest())
        val trustedLp = coordinator.getBoardOverlayLayoutParamsForTest()!!
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, trustedLp.type)
        assertEquals(1.0f, trustedLp.alpha, 0.0001f)

        // Disconnect Accessibility mid-session -> must detach via trustedWm and re-attach on appWm
        trustedAvailable = false
        coordinator.onTrustedOverlayAvailabilityChanged()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, trustedWm.removeCount)
        assertEquals(1, appWm.addCount)
        assertFalse(coordinator.isBoardOverlayTrustedForTest())
        val fallbackLp = coordinator.getBoardOverlayLayoutParamsForTest()!!
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, fallbackLp.type)
        assertTrue(fallbackLp.alpha <= OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA + 0.0001f)

        // clearOverlay detaches fallback window immediately so nothing lingers over other apps
        coordinator.clearOverlay()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, appWm.removeCount)
        assertNull(coordinator.getBoardOverlayViewForTest())

        coordinator.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `OverlayCoordinator falls back to TYPE_APPLICATION_OVERLAY when trusted WM throws BadTokenException`() {
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val realWm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val appWm = TrackingWindowManager(realWm)
        val failingTrustedWm = TrackingWindowManager(
            delegate = realWm,
            throwOnAdd = { WindowManager.BadTokenException("stale accessibility token") },
        )

        val coordinator = OverlayCoordinator(
            context = context,
            windowManager = appWm,
            canDrawOverlaysProvider = { true },
            trustedWindowManagerProvider = { failingTrustedWm },
        )

        val board = ScreenRect(40, 400, 1000, 1000)
        coordinator.showBestMove("d2", "d4", board, null, BoardOrientation.WHITE_BOTTOM)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, failingTrustedWm.addAttemptCount)
        assertEquals(0, failingTrustedWm.addCount)
        assertEquals(1, appWm.addCount)
        assertFalse(coordinator.isBoardOverlayTrustedForTest())
        val lp = coordinator.getBoardOverlayLayoutParamsForTest()!!
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, lp.type)
        assertTrue(lp.alpha <= OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA + 0.0001f)

        coordinator.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `OverlayCoordinator clearOverlay clears flashRect and detaches window completely`() {
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val realWm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val appWm = TrackingWindowManager(realWm)

        val coordinator = OverlayCoordinator(
            context = context,
            windowManager = appWm,
            canDrawOverlaysProvider = { true },
        )

        val board = ScreenRect(0, 758, 1440, 1440)
        coordinator.flashBoardLocked(board, 1200L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(coordinator.getBoardOverlayViewForTest())
        assertEquals(1, appWm.addCount)

        coordinator.clearOverlay()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(coordinator.getCurrentRenderState().hasActiveGraphics)
        assertNull(coordinator.getCurrentRenderState().flashRect)
        assertNull(coordinator.getBoardOverlayViewForTest())
        assertEquals(1, appWm.removeCount)

        coordinator.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `computeBoardOverlayWindowBounds crops around board and OverlayTouchSafety skips TYPE_ACCESSIBILITY_OVERLAY`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val display = ScreenRect(0, 0, 1440, 3120)
        val s24Board = ScreenRect(0, 758, 1440, 1440)
        val cropped = OverlayWindowManager.computeBoardOverlayWindowBounds(display, s24Board, null)
        assertEquals(0, cropped.left)
        assertEquals(654, cropped.top)
        assertEquals(1440, cropped.width)
        assertEquals(1576, cropped.height)

        val fallbackOnly = OverlayWindowManager.computeBoardOverlayWindowBounds(display, null, null)
        assertEquals(display, fallbackOnly)

        val trustedParams = OverlayWindowManager.createBoardOverlayParams(
            bounds = cropped,
            flagSecure = false,
            context = context,
            trustedAccessibilityOverlay = true,
        )
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, trustedParams.type)
        assertEquals(1.0f, trustedParams.alpha, 0.0001f)
        assertFalse(OverlayTouchSafety.enforceIfPassthrough(context, trustedParams))
        assertEquals(1.0f, trustedParams.alpha, 0.0001f)

        val appParams = OverlayWindowManager.createBoardOverlayParams(
            bounds = cropped,
            flagSecure = false,
            context = context,
            trustedAccessibilityOverlay = false,
        )
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, appParams.type)
        assertTrue(appParams.alpha <= OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA + 0.0001f)
        appParams.alpha = 1.0f
        assertTrue(OverlayTouchSafety.enforceIfPassthrough(context, appParams))
        assertTrue(appParams.alpha <= OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA + 0.0001f)
    }

    @Test
    fun `OverlayCoordinator avoids duplicate windows on same-frame showBestMove plus setOverlayVisible and redraws every move`() {
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val realWm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val appWm = TrackingWindowManager(realWm)
        val trustedWm = TrackingWindowManager(realWm)

        val coordinator = OverlayCoordinator(
            context = context,
            windowManager = appWm,
            canDrawOverlaysProvider = { true },
            trustedWindowManagerProvider = { trustedWm },
        )

        val board = ScreenRect(0, 747, 1440, 1440)
        // Fire showBestMove + setOverlayVisible(true) back-to-back BEFORE main looper idles (same-frame race!)
        coordinator.showBestMove(
            fromSq = "g8",
            toSq = "f6",
            region = board,
            result = AnalysisResult(
                fen = "rnbqkb1r/pppppppp/8/8/8/5N2/PPPPPPPP/RNBQKB1R b KQkq - 0 1",
                lines = listOf(AnalysisLine(multipv = 1, move = "g8f6", scoreWhiteCp = 21)),
            ),
            orientation = BoardOrientation.BLACK_BOTTOM,
        )
        coordinator.setOverlayVisible(true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Must attach only a single TYPE_ACCESSIBILITY_OVERLAY window", 1, trustedWm.addCount)
        assertEquals(0, appWm.addCount)
        assertEquals(1, coordinator.getAttachedBoardWindowCountForTest())
        val view = coordinator.getBoardOverlayViewForTest()!!
        val trustedLp = coordinator.getBoardOverlayLayoutParamsForTest()!!
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, trustedLp.type)
        assertEquals(coordinator.getCurrentDisplayBounds().width, trustedLp.width)
        assertEquals(coordinator.getCurrentDisplayBounds().height, trustedLp.height)
        assertEquals("g8", view.renderState.fromSq)
        assertEquals("f6", view.renderState.toSq)
        assertEquals("+0.21", view.renderState.evalText)
        val inv1 = view.invalidateCountForTest

        // Move 2
        coordinator.showBestMove(
            fromSq = "d7",
            toSq = "d5",
            region = board,
            result = AnalysisResult(
                fen = "rnbqkb1r/pppppppp/5n2/8/3P4/5N2/PPP1PPPP/RNBQKB1R b KQkq - 0 2",
                lines = listOf(AnalysisLine(multipv = 1, move = "d7d5", scoreWhiteCp = 12)),
            ),
            orientation = BoardOrientation.BLACK_BOTTOM,
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val inv2 = view.invalidateCountForTest
        assertTrue("Expected redraw on move 2 ($inv2 vs $inv1)", inv2 > inv1)
        assertEquals("d7", view.renderState.fromSq)
        assertEquals("d5", view.renderState.toSq)
        assertEquals(1, trustedWm.addCount)

        // Move 4 (-0.06)
        coordinator.showBestMove(
            fromSq = "b8",
            toSq = "c6",
            region = board,
            result = AnalysisResult(
                fen = "rnbqkb1r/ppp1pppp/8/3p4/3Pn2B/5N2/PPP1PPPP/RN1QKB1R b KQkq - 3 4",
                lines = listOf(AnalysisLine(multipv = 1, move = "b8c6", scoreWhiteCp = -6)),
            ),
            orientation = BoardOrientation.BLACK_BOTTOM,
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val inv4 = view.invalidateCountForTest
        assertTrue("Expected redraw on move 4 ($inv4 vs $inv2)", inv4 > inv2)
        assertEquals("b8", view.renderState.fromSq)
        assertEquals("c6", view.renderState.toSq)
        assertEquals("-0.06", view.renderState.evalText)
        assertEquals(1, trustedWm.addCount)
        assertEquals(1, coordinator.getAttachedBoardWindowCountForTest())

        coordinator.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, coordinator.getAttachedBoardWindowCountForTest())
    }

    @Test
    fun `OverlayCoordinator detaches via exact attaching WindowManager even after provider becomes null or changes`() {
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val realWm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val appWm = TrackingWindowManager(realWm)
        val trustedWm1 = TrackingWindowManager(realWm)
        val trustedWm2 = TrackingWindowManager(realWm)
        var currentTrusted: WindowManager? = trustedWm1

        val coordinator = OverlayCoordinator(
            context = context,
            windowManager = appWm,
            canDrawOverlaysProvider = { true },
            trustedWindowManagerProvider = { currentTrusted },
        )

        val board = ScreenRect(0, 747, 1440, 1440)
        coordinator.showBestMove("e2", "e4", board, null, BoardOrientation.WHITE_BOTTOM)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, trustedWm1.addCount)
        assertEquals(1, coordinator.getAttachedBoardWindowCountForTest())

        // Provider turns null BEFORE clearOverlay() runs -> must still detach from trustedWm1!
        currentTrusted = null
        coordinator.clearOverlay()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, trustedWm1.removeCount)
        assertEquals(0, appWm.removeCount)
        assertEquals(0, coordinator.getAttachedBoardWindowCountForTest())
        assertNull(coordinator.getBoardOverlayViewForTest())

        // Re-attach with trustedWm1, then provider switches to trustedWm2 BEFORE clearOverlay() -> still removes from trustedWm1!
        currentTrusted = trustedWm1
        coordinator.showBestMove("d2", "d4", board, null, BoardOrientation.WHITE_BOTTOM)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, trustedWm1.addCount)

        currentTrusted = trustedWm2
        coordinator.clearOverlay()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, trustedWm1.removeCount)
        assertEquals(0, trustedWm2.removeCount)
        assertEquals(0, appWm.removeCount)
        assertEquals(0, coordinator.getAttachedBoardWindowCountForTest())

        coordinator.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `OverlayCoordinator hideAll, onTrustedOverlayDisconnecting, and removeView fallback leave zero orphaned windows`() {
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val realWm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val appWm = TrackingWindowManager(realWm)
        val trustedWm = TrackingWindowManager(
            delegate = realWm,
            throwOnRemoveImmediate = { IllegalArgumentException("simulated removeViewImmediate failure") },
        )

        val coordinator = OverlayCoordinator(
            context = context,
            windowManager = appWm,
            canDrawOverlaysProvider = { true },
            trustedWindowManagerProvider = { trustedWm },
        )

        val board = ScreenRect(0, 747, 1440, 1440)
        // 1. Disconnecting synchronously tears down pre-vsync trusted window & falls back to removeView
        coordinator.showHudPill()
        coordinator.showBestMove("g8", "f6", board, null, BoardOrientation.BLACK_BOTTOM)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val firstView = coordinator.getBoardOverlayViewForTest()!!
        assertEquals(1, trustedWm.addCount)
        assertTrue(coordinator.hudVisible.value)

        coordinator.onTrustedOverlayDisconnecting()
        assertEquals(android.view.View.GONE, firstView.visibility)
        assertEquals(1, trustedWm.removeCount)
        assertEquals(0, coordinator.getAttachedBoardWindowCountForTest())
        assertNull(coordinator.getBoardOverlayViewForTest())

        // 2. hideAll() clears and removes both BoardOverlayView and FloatingHudPillView cleanly
        coordinator.showBestMove("e2", "e4", board, null, BoardOrientation.WHITE_BOTTOM)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, trustedWm.addCount)

        coordinator.hideAll()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, trustedWm.removeCount)
        assertEquals(0, coordinator.getAttachedBoardWindowCountForTest())
        assertNull(coordinator.getBoardOverlayViewForTest())
        assertNull(coordinator.getHudPillViewForTest())
        assertFalse(coordinator.hudVisible.value)
        assertFalse(coordinator.getCurrentRenderState().hasActiveGraphics)

        coordinator.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private class TrackingWindowManager(
        private val delegate: WindowManager,
        private val throwOnAdd: (() -> Throwable)? = null,
        private val throwOnRemoveImmediate: (() -> Throwable)? = null,
    ) : WindowManager by delegate {
        var addAttemptCount = 0
        var addCount = 0
        var removeCount = 0

        override fun addView(view: android.view.View?, params: android.view.ViewGroup.LayoutParams?) {
            addAttemptCount++
            throwOnAdd?.invoke()?.let { throw it }
            delegate.addView(view, params)
            addCount++
        }

        override fun removeViewImmediate(view: android.view.View?) {
            throwOnRemoveImmediate?.invoke()?.let { throw it }
            delegate.removeViewImmediate(view)
            removeCount++
        }

        override fun removeView(view: android.view.View?) {
            delegate.removeView(view)
            removeCount++
        }
    }
}