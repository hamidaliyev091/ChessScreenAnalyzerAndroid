package com.chessscreenanalyzer.android.service.autoclick

import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.GestureStyle
import com.chessscreenanalyzer.android.core.model.ScrambleTimingProfile
import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class GestureExecutorTest {
    private val region = ScreenRect(left = 100, top = 200, width = 800, height = 800)

    @Test
    fun tapTapDispatches50msFromAndToWith75To115msPauseAndClamping() = runTest {
        val dispatched = mutableListOf<Pair<Long, GestureStrokeSpec>>()
        val executor = GestureExecutor(
            dispatcher = GestureDispatcher { p1, p2 ->
                assertEquals(null, p2)
                dispatched.add(testScheduler.currentTime to p1)
                true
            },
            random = Random(42),
        )
        executor.setArmed(true)

        val config = ChessConfig(
            gestureStyle = GestureStyle.TAP_TAP,
            jitterMs = 0,
            pixelJitter = 4,
        )
        val ok = executor.executePrimaryMove("g2", "g1", region, BoardOrientation.BLACK_BOTTOM, config)
        assertTrue(ok)
        assertEquals(2, dispatched.size)

        val (t1, s1) = dispatched[0]
        val (t2, s2) = dispatched[1]
        assertTrue(s1.isTap)
        assertTrue(s2.isTap)
        assertEquals(50L, s1.durationMs)
        assertEquals(50L, s2.durationMs)
        val pause = t2 - t1
        assertTrue("Pause $pause must be in 75..115 ms", pause in 75L..115L)

        // BLACK_BOTTOM: g2 is col=1, row=1 -> center=(250, 350); g1 is col=1, row=0 -> center=(250, 250)
        assertTrue(s1.startX in 246f..254f && s1.startY in 346f..354f)
        assertTrue(s2.startX in 246f..254f && s2.startY in 246f..254f)

        // WHITE_BOTTOM clamping check on edge square h1 -> col=7, row=7 -> center=(850, 950)
        dispatched.clear()
        assertTrue(executor.tapSquare("h1", region, BoardOrientation.WHITE_BOTTOM, config.copy(pixelJitter = 500)))
        val (_, edgeTap) = dispatched.single()
        val margin = region.defaultBoardMargin()
        assertTrue(edgeTap.startX in (region.left + margin).toFloat()..(region.right - 1 - margin).toFloat())
        assertTrue(edgeTap.startY in (region.top + margin).toFloat()..(region.bottom - 1 - margin).toFloat())
        // 25% of 100px square = 25px cap around center (850, 950)
        assertTrue(edgeTap.startX in 825f..875f)
        assertTrue(edgeTap.startY in 925f..975f)
    }

    @Test
    fun dragUsesCurvedArcAndBiasesFileAAndFileHInwardAwayFromEdgeBackZone() = runTest {
        val strokes = mutableListOf<GestureStrokeSpec>()
        val screenWidth = 1080
        val density = 3.0f // 28dp = 84px edge zone
        val backZonePx = 84
        val edgeToEdgeBoard = ScreenRect(left = 0, top = 400, width = screenWidth, height = screenWidth)

        val executor = GestureExecutor(
            dispatcher = GestureDispatcher { p1, _ ->
                strokes.add(p1)
                true
            },
            displayGeometryProvider = { DisplayGeometry(screenWidth, 2400, density) },
            random = Random(7),
        )
        executor.setArmed(true)

        val dragConfig = ChessConfig(
            gestureStyle = GestureStyle.DRAG,
            jitterMs = 0,
            pixelJitter = 10,
        )

        // 1. WHITE_BOTTOM: file a is at left screen edge (col 0), file h is at right screen edge (col 7)
        assertTrue(executor.executePrimaryMove("a2", "a4", edgeToEdgeBoard, BoardOrientation.WHITE_BOTTOM, dragConfig))
        assertTrue(executor.executePrimaryMove("h7", "h5", edgeToEdgeBoard, BoardOrientation.WHITE_BOTTOM, dragConfig))
        // 2. BLACK_BOTTOM: file h is at left screen edge (col 0), file a is at right screen edge (col 7)
        assertTrue(executor.executePrimaryMove("h2", "h4", edgeToEdgeBoard, BoardOrientation.BLACK_BOTTOM, dragConfig))
        assertTrue(executor.executePrimaryMove("a7", "a5", edgeToEdgeBoard, BoardOrientation.BLACK_BOTTOM, dragConfig))

        assertEquals(4, strokes.size)
        for ((idx, stroke) in strokes.withIndex()) {
            assertTrue("Stroke $idx should be curved drag", stroke.isCurvedDrag)
            assertTrue("Drag duration ${stroke.durationMs} should be 160..220ms", stroke.durationMs in 160L..220L)
            assertNotNull(stroke.controlX)
            assertNotNull(stroke.controlY)
            val midX = (stroke.startX + stroke.endX) * 0.5f
            val midY = (stroke.startY + stroke.endY) * 0.5f
            val bow = hypot(stroke.controlX!! - midX, stroke.controlY!! - midY)
            assertTrue("Bow $bow px should be <= 8.5px", bow in 2.5f..8.5f)
        }

        // Verify left-edge endpoints stay >= backZonePx (84px) and inside col 0 (< 135px)
        val whiteA = strokes[0]
        assertTrue("White file-a startX=${whiteA.startX} must clear left 28dp zone", whiteA.startX >= backZonePx)
        assertTrue("White file-a startX=${whiteA.startX} must stay in file a", whiteA.startX < 135f)
        assertTrue(whiteA.endX >= backZonePx && whiteA.controlX!! >= backZonePx)

        val blackH = strokes[2]
        assertTrue("Black file-h startX=${blackH.startX} must clear left 28dp zone", blackH.startX >= backZonePx)
        assertTrue(blackH.startX < 135f)

        // Verify right-edge endpoints stay <= screenWidth - backZonePx (996px) and inside col 7 (>= 945px)
        val whiteH = strokes[1]
        assertTrue("White file-h startX=${whiteH.startX} must clear right 28dp zone", whiteH.startX <= screenWidth - backZonePx)
        assertTrue("White file-h startX=${whiteH.startX} must stay in file h", whiteH.startX >= 945f)
        assertTrue(whiteH.endX <= screenWidth - backZonePx && whiteH.controlX!! <= screenWidth - backZonePx)

        val blackA = strokes[3]
        assertTrue("Black file-a startX=${blackA.startX} must clear right 28dp zone", blackA.startX <= screenWidth - backZonePx)
        assertTrue(blackA.startX >= 945f)

        // Centered board far from screen edges should NOT bias file a
        val centeredExecutor = GestureExecutor(
            dispatcher = GestureDispatcher { p1, _ ->
                strokes.add(p1)
                true
            },
            displayGeometryProvider = { DisplayGeometry(2560, 1600, density) },
            random = Random(7),
        )
        centeredExecutor.setArmed(true)
        val centeredBoard = ScreenRect(left = 600, top = 200, width = 800, height = 800)
        assertTrue(
            centeredExecutor.executePrimaryMove(
                "a2",
                "a4",
                centeredBoard,
                BoardOrientation.WHITE_BOTTOM,
                dragConfig.copy(pixelJitter = 0),
            ),
        )
        assertEquals(650f, strokes.last().startX, 0.5f)
    }

    @Test
    fun emergencyAbortBlocksDispatchAndCancelsMidPauseAndHelpersRespectArm() = runTest {
        val dispatched = mutableListOf<GestureStrokeSpec>()
        val executor = GestureExecutor(
            dispatcher = GestureDispatcher { p1, _ ->
                dispatched.add(p1)
                true
            },
            random = Random(1),
        )

        // Disarmed refuses
        assertFalse(executor.executePrimaryMove("e2", "e4", region, BoardOrientation.WHITE_BOTTOM, ChessConfig()))
        assertFalse(executor.executeDragRetry("e2", "e4", region, BoardOrientation.WHITE_BOTTOM, ChessConfig()))
        assertFalse(executor.confirmTapFallback("e4", region, BoardOrientation.WHITE_BOTTOM, ChessConfig()))
        assertTrue(dispatched.isEmpty())

        // Emergency abort mid Tap-Tap pause prevents second tap
        executor.setArmed(true)
        val job = launch {
            val ok = executor.executePrimaryMove(
                "e2",
                "e4",
                region,
                BoardOrientation.WHITE_BOTTOM,
                ChessConfig(gestureStyle = GestureStyle.TAP_TAP, jitterMs = 0),
            )
            assertFalse(ok)
        }
        runCurrent()
        assertEquals(1, dispatched.size) // fromSq tap sent
        executor.emergencyAbort()
        advanceTimeBy(200)
        job.join()
        assertEquals(1, dispatched.size) // toSq tap MUST NOT fire after emergencyAbort
        assertFalse(executor.armed.value)
        assertTrue(executor.emergencyAbort.get())

        // executeDragRetry and confirmTapFallback work after re-arming
        executor.setArmed(true)
        assertTrue(executor.executeDragRetry("e2", "e4", region, BoardOrientation.WHITE_BOTTOM, ChessConfig()))
        assertTrue(dispatched.last().isCurvedDrag)
        assertTrue(executor.confirmTapFallback("e4", region, BoardOrientation.WHITE_BOTTOM, ChessConfig()))
        assertTrue(dispatched.last().isTap)
    }

    @Test
    fun scrambleAndUltraBulletTimingProfilesSkipJitterAndAccelerateTapsAndDrags() = runTest {
        val dispatched = mutableListOf<Pair<Long, GestureStrokeSpec>>()
        val executor = GestureExecutor(
            dispatcher = GestureDispatcher { p1, _ ->
                dispatched.add(testScheduler.currentTime to p1)
                true
            },
            random = Random(9),
        )
        executor.setArmed(true)

        val scramble = ScrambleTimingProfile(
            movetimeMs = 75L,
            maxDepth = 10,
            verifyInitialSettleMs = 150L,
            tapDurationMs = 35L,
            interTapDelayMs = 30L,
            stabilityFramesRequired = 1,
            allowImmediateOccupancyFallback = false,
        )
        val ultra = ScrambleTimingProfile(
            movetimeMs = 40L,
            maxDepth = 8,
            verifyInitialSettleMs = 100L,
            tapDurationMs = 28L,
            interTapDelayMs = 22L,
            stabilityFramesRequired = 1,
            allowImmediateOccupancyFallback = true,
        )
        val normal = ScrambleTimingProfile(
            movetimeMs = 800L,
            maxDepth = 16,
            verifyInitialSettleMs = 320L,
            tapDurationMs = 50L,
            interTapDelayMs = 95L,
            stabilityFramesRequired = 2,
            allowImmediateOccupancyFallback = false,
        )

        val tapCfg = ChessConfig(gestureStyle = GestureStyle.TAP_TAP, jitterMs = 500, pixelJitter = 0)
        val dragCfg = ChessConfig(gestureStyle = GestureStyle.DRAG, jitterMs = 500, pixelJitter = 0)

        // 1. SCRAMBLE Tap-Tap: skips 500ms jitter, 35ms tap, 30ms pause
        val tStartScramble = testScheduler.currentTime
        assertTrue(executor.executePrimaryMove("e2", "e4", region, BoardOrientation.WHITE_BOTTOM, tapCfg, scramble))
        assertEquals(2, dispatched.size)
        assertEquals(tStartScramble, dispatched[0].first)
        assertEquals(35L, dispatched[0].second.durationMs)
        assertEquals(35L, dispatched[1].second.durationMs)
        assertEquals(30L, dispatched[1].first - dispatched[0].first)

        // 2. SCRAMBLE Drag: skips jitter, 110..145ms duration
        dispatched.clear()
        val tStartScrambleDrag = testScheduler.currentTime
        assertTrue(executor.executePrimaryMove("e2", "e4", region, BoardOrientation.WHITE_BOTTOM, dragCfg, scramble))
        assertEquals(tStartScrambleDrag, dispatched.single().first)
        assertTrue(
            "Scramble drag ${dispatched.single().second.durationMs} must be 110..145ms",
            dispatched.single().second.durationMs in 110L..145L,
        )

        // 3. ULTRA_BULLET Tap-Tap: skips 500ms jitter, 28ms tap, 22ms pause
        dispatched.clear()
        val tStartUltra = testScheduler.currentTime
        assertTrue(executor.executePrimaryMove("d2", "d4", region, BoardOrientation.WHITE_BOTTOM, tapCfg, ultra))
        assertEquals(2, dispatched.size)
        assertEquals(tStartUltra, dispatched[0].first)
        assertEquals(28L, dispatched[0].second.durationMs)
        assertEquals(28L, dispatched[1].second.durationMs)
        assertEquals(22L, dispatched[1].first - dispatched[0].first)

        // 4. ULTRA_BULLET Drag: skips jitter, 85..115ms duration
        dispatched.clear()
        val tStartUltraDrag = testScheduler.currentTime
        assertTrue(executor.executePrimaryMove("d2", "d4", region, BoardOrientation.WHITE_BOTTOM, dragCfg, ultra))
        assertEquals(tStartUltraDrag, dispatched.single().first)
        assertTrue(
            "Ultra drag ${dispatched.single().second.durationMs} must be 85..115ms",
            dispatched.single().second.durationMs in 85L..115L,
        )

        // 5. NORMAL explicit profile preserves 50ms tap + 75..115ms pause + 160..220ms drag + jitterMs
        dispatched.clear()
        val tStartNormal = testScheduler.currentTime
        assertTrue(
            executor.executePrimaryMove(
                "g1",
                "f3",
                region,
                BoardOrientation.WHITE_BOTTOM,
                tapCfg.copy(jitterMs = 100),
                normal,
            ),
        )
        assertEquals(2, dispatched.size)
        assertTrue((dispatched[0].first - tStartNormal) in 0L..100L)
        assertEquals(50L, dispatched[0].second.durationMs)
        assertEquals(50L, dispatched[1].second.durationMs)
        assertTrue((dispatched[1].first - dispatched[0].first) in 75L..115L)

        dispatched.clear()
        assertTrue(
            executor.executePrimaryMove(
                "g1",
                "f3",
                region,
                BoardOrientation.WHITE_BOTTOM,
                dragCfg.copy(jitterMs = 0),
                normal,
            ),
        )
        assertTrue(dispatched.single().second.durationMs in 160L..220L)
    }
}
