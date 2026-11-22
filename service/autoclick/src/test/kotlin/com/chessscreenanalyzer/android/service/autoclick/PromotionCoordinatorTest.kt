package com.chessscreenanalyzer.android.service.autoclick

import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.controller.CapturedFrame
import com.chessscreenanalyzer.android.core.controller.MoveDispatchStatus
import com.chessscreenanalyzer.android.core.controller.ScreenFrameSource
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.GestureStyle
import com.chessscreenanalyzer.android.core.model.PromotionProfile
import com.chessscreenanalyzer.android.core.model.ScrambleTimingProfile
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.BoardReaderBackend
import com.chessscreenanalyzer.android.core.vision.FenifyBoardReader
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.random.Random

private class ScriptedFrameSource(
    frames: List<CapturedFrame?>,
) : ScreenFrameSource {
    private val queue = ArrayDeque(frames)
    override val captureBounds: StateFlow<ScreenRect?> = MutableStateFlow(ScreenRect(0, 0, 800, 800))
    override val singleAppDetected: StateFlow<Boolean> = MutableStateFlow(false)
    override val captureActive: StateFlow<Boolean> = MutableStateFlow(true)

    override suspend fun acquireLatestFrame(): CapturedFrame? =
        if (queue.size > 1) queue.removeFirst() else queue.firstOrNull()

    override suspend fun acquireNextNonNullFrame(timeoutMs: Long): CapturedFrame? = acquireLatestFrame()
}

private class ScriptedPromoBackend(
    private val outputs: List<FloatArray>,
) : BoardReaderBackend {
    private var idx = 0
    override val providerName: String = "TEST"
    override fun isReady(): Boolean = true

    override fun run(inputTensor: FloatBuffer): FloatArray {
        val out = outputs[minOf(idx, outputs.lastIndex)]
        idx++
        return out
    }

    companion object {
        fun fromFenOrPieces(
            pieces: List<Char?>,
            primaryProb: Float = 0.998f,
        ): FloatArray {
            val out = FloatArray(64 * 13) { 1e-4f }
            for (r in 0 until 8) {
                for (c in 0 until 8) {
                    val modelSq = (7 - r) * 8 + c
                    val ch = pieces[r * 8 + c]
                    val cls = FenifyBoardReader.READER_CLASSES.indexOf(ch)
                    out[modelSq * 13 + cls] = primaryProb
                }
            }
            return out
        }

        fun uniformLowConfidence(): FloatArray = FloatArray(64 * 13) { 1f / 13f }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PromotionCoordinatorTest {
    private val region = ScreenRect(left = 0, top = 0, width = 800, height = 800)

    private fun solidRgbaFrame(
        fillLuma: Int = 140,
        changedSquares: Map<Pair<Int, Int>, Int> = emptyMap(),
    ): CapturedFrame {
        val w = 800
        val h = 800
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        val arr = ByteArray(w * h * 4)
        for (y in 0 until h) {
            val sr = y / 100
            for (x in 0 until w) {
                val sc = x / 100
                val v = (changedSquares[sr to sc] ?: fillLuma).toByte()
                val off = (y * w + x) * 4
                arr[off] = v
                arr[off + 1] = v
                arr[off + 2] = v
                arr[off + 3] = 0xFF.toByte()
            }
        }
        buf.put(arr)
        buf.rewind()
        return CapturedFrame(buf, w, h, w * 4, 4, timestampNs = 1L)
    }

    private fun TestScope.newCoordinator(
        dispatched: MutableList<GestureStrokeSpec>,
        timeoutMs: Long = 350L,
    ): Pair<GestureExecutor, PromotionCoordinator> {
        val exec = GestureExecutor(
            dispatcher = GestureDispatcher { p1, _ ->
                dispatched.add(p1)
                true
            },
            random = Random(3),
        )
        exec.setArmed(true)
        val coord = PromotionCoordinator(
            gestureExecutor = exec,
            settleDelayMs = 40L,
            pollTimeoutMs = timeoutMs,
            pollIntervalMs = 50L,
            displayGeometryProvider = { DisplayGeometry(800, 1600, 2.5f) },
            clockMs = { testScheduler.currentTime },
        )
        return exec to coord
    }

    @Test
    fun autoQueenAndInstantTwoPlyPremoveSkipSecondPromotionTap() = runTest {
        val preFen = "8/4K3/8/1B6/6b1/4k3/6p1/8 b - - 3 36"
        val aq1Ply = "8/4K3/8/1B6/6b1/4k3/8/6q1 w - - 0 37"
        val aq2Ply = "8/8/3K4/1B6/6b1/4k3/8/6q1 b - - 1 37"

        for (targetFen in listOf(aq1Ply, aq2Ply)) {
            val dispatched = mutableListOf<GestureStrokeSpec>()
            val (_, coord) = newCoordinator(dispatched)
            val preFrame = solidRgbaFrame(130)
            val postFrame = solidRgbaFrame(130, mapOf((0 to 1) to 210, (1 to 1) to 70))
            val reader = FenifyBoardReader(
                ScriptedPromoBackend(listOf(ScriptedPromoBackend.fromFenOrPieces(FenValidator.parseFenPlacement(targetFen)!!))),
            )
            val res = coord.executeMove(
                fromSq = "g2",
                toSq = "g1",
                promotion = 'n',
                frameSource = ScriptedFrameSource(listOf(preFrame, postFrame)),
                reader = reader,
                preBoardFen = preFen,
                region = region,
                orientation = BoardOrientation.BLACK_BOTTOM,
                config = ChessConfig(gestureStyle = GestureStyle.TAP_TAP, jitterMs = 0, pixelJitter = 0, autoQueen = true),
            )
            assertEquals(MoveDispatchStatus.LANDED_OR_CLICKED, res.status)
            assertTrue(res.didClickMove)
            // Only fromSq + toSq taps; ZERO second promotion slot tap
            assertEquals(2, dispatched.size)
        }
    }

    @Test
    fun pushPromotionG2G1WithFromSqOccupiedSelectsNeuralSlotForLichessAndChessCom() = runTest {
        val preFen = "8/4K3/8/1B6/6b1/4k3/6p1/8 b - - 3 36"
        val base = FenValidator.parseFenPlacement(preFen)!!

        // Lichess vertical column on BLACK_BOTTOM: g1='q', g2='n', g3='r', g4='b' -> 'n' at g2 (150, 150)
        val lichessPieces = base.toMutableList().apply {
            this[FenValidator.squareToIndex("g1")] = 'q'
            this[FenValidator.squareToIndex("g2")] = 'n'
            this[FenValidator.squareToIndex("g3")] = 'r'
            this[FenValidator.squareToIndex("g4")] = 'b'
        }
        val dispatchedL = mutableListOf<GestureStrokeSpec>()
        val (_, coordL) = newCoordinator(dispatchedL)
        val pickerFrame = solidRgbaFrame(130, mapOf((0 to 1) to 220, (1 to 1) to 220, (2 to 1) to 220, (3 to 1) to 220))
        val resL = coordL.executeMove(
            fromSq = "g2",
            toSq = "g1",
            promotion = 'n',
            frameSource = ScriptedFrameSource(listOf(solidRgbaFrame(130), pickerFrame)),
            reader = FenifyBoardReader(ScriptedPromoBackend(listOf(ScriptedPromoBackend.fromFenOrPieces(lichessPieces)))),
            preBoardFen = preFen,
            region = region,
            orientation = BoardOrientation.BLACK_BOTTOM,
            config = ChessConfig(gestureStyle = GestureStyle.TAP_TAP, jitterMs = 0, pixelJitter = 0),
        )
        assertEquals(MoveDispatchStatus.LANDED_OR_CLICKED, resL.status)
        assertEquals(3, dispatchedL.size)
        assertEquals(150f, dispatchedL.last().startX, 1f)
        assertEquals(150f, dispatchedL.last().startY, 1f)

        // Chess.com vertical column: g1='q', g2='r', g3='b', g4='n' -> 'n' at g4 (150, 350)
        val chessComPieces = base.toMutableList().apply {
            this[FenValidator.squareToIndex("g1")] = 'q'
            this[FenValidator.squareToIndex("g2")] = 'r'
            this[FenValidator.squareToIndex("g3")] = 'b'
            this[FenValidator.squareToIndex("g4")] = 'n'
        }
        val dispatchedC = mutableListOf<GestureStrokeSpec>()
        val (_, coordC) = newCoordinator(dispatchedC)
        val resC = coordC.executeMove(
            fromSq = "g2",
            toSq = "g1",
            promotion = 'n',
            frameSource = ScriptedFrameSource(listOf(solidRgbaFrame(130), pickerFrame)),
            reader = FenifyBoardReader(ScriptedPromoBackend(listOf(ScriptedPromoBackend.fromFenOrPieces(chessComPieces)))),
            preBoardFen = preFen,
            region = region,
            orientation = BoardOrientation.BLACK_BOTTOM,
            config = ChessConfig(gestureStyle = GestureStyle.TAP_TAP, jitterMs = 0, pixelJitter = 0),
        )
        assertEquals(MoveDispatchStatus.LANDED_OR_CLICKED, resC.status)
        assertEquals(3, dispatchedC.size)
        assertEquals(150f, dispatchedC.last().startX, 1f)
        assertEquals(350f, dispatchedC.last().startY, 1f)
    }

    @Test
    fun horizontalLandscapeModalScanFindsUnderpromotionCenterSlot() = runTest {
        val preFen = "8/4K3/8/1B6/6b1/4k3/6p1/8 b - - 3 36"
        val base = FenValidator.parseFenPlacement(preFen)!!
        // Center horizontal modal on screenRow=3, screenCols=2..5 (in BLACK_BOTTOM, rank=4, files f,e,d,c)
        val modalPieces = base.toMutableList().apply {
            this[FenValidator.squareToIndex(region.gridCoordsToSquare(3, 2, BoardOrientation.BLACK_BOTTOM))] = 'q'
            this[FenValidator.squareToIndex(region.gridCoordsToSquare(3, 3, BoardOrientation.BLACK_BOTTOM))] = 'r'
            this[FenValidator.squareToIndex(region.gridCoordsToSquare(3, 4, BoardOrientation.BLACK_BOTTOM))] = 'b'
            this[FenValidator.squareToIndex(region.gridCoordsToSquare(3, 5, BoardOrientation.BLACK_BOTTOM))] = 'n'
        }
        val dispatched = mutableListOf<GestureStrokeSpec>()
        val exec = GestureExecutor(
            dispatcher = GestureDispatcher { p1, _ -> dispatched.add(p1); true },
            random = Random(3),
        ).apply { setArmed(true) }
        val coord = PromotionCoordinator(
            gestureExecutor = exec,
            settleDelayMs = 20L,
            pollTimeoutMs = 200L,
            pollIntervalMs = 20L,
            displayGeometryProvider = { DisplayGeometry(1920, 1080, 2.5f) }, // landscape
            clockMs = { testScheduler.currentTime },
        )
        val modalFrame = solidRgbaFrame(
            130,
            mapOf((3 to 2) to 230, (3 to 3) to 230, (3 to 4) to 230, (3 to 5) to 230),
        )
        val res = coord.executeMove(
            fromSq = "g2",
            toSq = "g1",
            promotion = 'b',
            frameSource = ScriptedFrameSource(listOf(solidRgbaFrame(130), modalFrame)),
            reader = FenifyBoardReader(ScriptedPromoBackend(listOf(ScriptedPromoBackend.fromFenOrPieces(modalPieces)))),
            preBoardFen = preFen,
            region = region,
            orientation = BoardOrientation.BLACK_BOTTOM,
            config = ChessConfig(gestureStyle = GestureStyle.TAP_TAP, jitterMs = 0, pixelJitter = 0),
            profileOverride = PromotionProfile.CHESSCOM,
        )
        assertEquals(MoveDispatchStatus.LANDED_OR_CLICKED, res.status)
        assertEquals(3, dispatched.size)
        // screenRow=3, screenCol=4 -> center=(450, 350)
        assertEquals(450f, dispatched.last().startX, 1f)
        assertEquals(350f, dispatched.last().startY, 1f)
    }

    @Test
    fun scrimFallbackTapsProfileSlotOnceWhileUnresolvedTimeoutDoesNotTapAndSlotOnlyRetryNeverTouchesFromSq() = runTest {
        val preFen = "8/4K3/8/1B6/6b1/4k3/6p1/8 b - - 3 36"

        // 1. Heavy dark scrim (low neural score < 0.45f, luma drop >= 20% + changed slots) -> 1 guarded fallback tap
        val dispatchedScrim = mutableListOf<GestureStrokeSpec>()
        val (_, coordScrim) = newCoordinator(dispatchedScrim)
        val darkScrimFrame = solidRgbaFrame(
            fillLuma = 60, // >50% luma drop from 140
            changedSquares = mapOf((0 to 1) to 210, (1 to 1) to 210, (2 to 1) to 210, (3 to 1) to 210),
        )
        val scrimRes = coordScrim.executeMove(
            fromSq = "g2",
            toSq = "g1",
            promotion = 'r',
            frameSource = ScriptedFrameSource(listOf(solidRgbaFrame(140), darkScrimFrame)),
            reader = FenifyBoardReader(ScriptedPromoBackend(listOf(ScriptedPromoBackend.uniformLowConfidence()))),
            preBoardFen = preFen,
            region = region,
            orientation = BoardOrientation.BLACK_BOTTOM,
            config = ChessConfig(
                gestureStyle = GestureStyle.TAP_TAP,
                jitterMs = 0,
                pixelJitter = 0,
                promotionProfile = PromotionProfile.CHESSCOM, // Chess.com 'r' is slot 1 (g2 = 150, 150)
                autoQueen = true, // Even with autoQueen=true, heavy scrim + >=2 changed slots unlocks guarded fallback
            ),
        )
        assertEquals(MoveDispatchStatus.LANDED_OR_CLICKED, scrimRes.status)
        assertEquals(3, dispatchedScrim.size)
        assertEquals(150f, dispatchedScrim.last().startX, 1f)
        assertEquals(150f, dispatchedScrim.last().startY, 1f)

        // 2. Picker never appears (unchanged static frame) -> PROMOTION_UNRESOLVED, NO blind slot tap
        val dispatchedTimeout = mutableListOf<GestureStrokeSpec>()
        val (_, coordTimeout) = newCoordinator(dispatchedTimeout, timeoutMs = 150L)
        val staticFrame = solidRgbaFrame(140)
        val staticPieces = FenValidator.parseFenPlacement(preFen)!!
        val unresolvedRes = coordTimeout.executeMove(
            fromSq = "g2",
            toSq = "g1",
            promotion = 'n',
            frameSource = ScriptedFrameSource(listOf(staticFrame, staticFrame)),
            reader = FenifyBoardReader(ScriptedPromoBackend(listOf(ScriptedPromoBackend.fromFenOrPieces(staticPieces)))),
            preBoardFen = preFen,
            region = region,
            orientation = BoardOrientation.BLACK_BOTTOM,
            config = ChessConfig(gestureStyle = GestureStyle.TAP_TAP, jitterMs = 0, pixelJitter = 0),
        )
        assertEquals(MoveDispatchStatus.PROMOTION_UNRESOLVED, unresolvedRes.status)
        assertTrue(unresolvedRes.didClickMove)
        assertEquals(2, dispatchedTimeout.size) // ONLY fromSq + toSq taps; ZERO blind promotion tap

        // 3. clickPromotionSlot retries ONLY the slot (never touches fromSq!)
        val dispatchedSlotOnly = mutableListOf<GestureStrokeSpec>()
        val (_, coordRetry) = newCoordinator(dispatchedSlotOnly)
        val lichessPieces = staticPieces.toMutableList().apply {
            this[FenValidator.squareToIndex("g1")] = 'q'
            this[FenValidator.squareToIndex("g2")] = 'n'
            this[FenValidator.squareToIndex("g3")] = 'r'
            this[FenValidator.squareToIndex("g4")] = 'b'
        }
        val retried = coordRetry.clickPromotionSlot(
            toSq = "g1",
            promotion = 'r', // Lichess slot 2 = g3 = (150, 250)
            frameSource = ScriptedFrameSource(listOf(darkScrimFrame)),
            reader = FenifyBoardReader(ScriptedPromoBackend(listOf(ScriptedPromoBackend.fromFenOrPieces(lichessPieces)))),
            preBoardFen = preFen,
            region = region,
            orientation = BoardOrientation.BLACK_BOTTOM,
            config = ChessConfig(jitterMs = 0, pixelJitter = 0),
        )
        assertTrue(retried)
        assertEquals(1, dispatchedSlotOnly.size)
        assertEquals(150f, dispatchedSlotOnly.single().startX, 1f)
        assertEquals(250f, dispatchedSlotOnly.single().startY, 1f)
    }

    @Test
    fun emergencyAbortDuringPromotionSettleStopsPollingImmediately() = runTest {
        val dispatched = mutableListOf<GestureStrokeSpec>()
        val (exec, coord) = newCoordinator(dispatched, timeoutMs = 1000L)
        val frame = solidRgbaFrame(140)
        var resultStatus: MoveDispatchStatus? = null
        val job = launch {
            val res = coord.executeMove(
                fromSq = "g2",
                toSq = "g1",
                promotion = 'q',
                frameSource = ScriptedFrameSource(listOf(frame)),
                reader = null,
                preBoardFen = null,
                region = region,
                orientation = BoardOrientation.BLACK_BOTTOM,
                config = ChessConfig(gestureStyle = GestureStyle.DRAG, jitterMs = 0, pixelJitter = 0),
            )
            resultStatus = res.status
        }
        runCurrent()
        exec.emergencyAbort()
        advanceTimeBy(100)
        job.join()
        assertEquals(MoveDispatchStatus.ABORTED_OR_DISARMED, resultStatus)
        assertEquals(1, dispatched.size)
    }

    @Test
    fun lichessMobileWebC7C8qClicksVerticalSlot0EvenWhenNeuralConfidenceIsLow() = runTest {
        val dispatched = mutableListOf<GestureStrokeSpec>()
        val (_, coord) = newCoordinator(dispatched)
        val preFen = "8/2P1k3/8/8/8/8/8/4K3 w - - 0 1"
        val preFrame = solidRgbaFrame(100)
        // Bright circular picker disks on c8/c7/c6/c5 (vertical slots) over dimmed board
        val pickerFrame = solidRgbaFrame(
            fillLuma = 65,
            changedSquares = mapOf(
                (0 to 2) to 230, // c8
                (1 to 2) to 230, // c7
                (2 to 2) to 230, // c6
                (3 to 2) to 230, // c5
            ),
        )
        // Landed frame after queen tap so confirmation poll finishes cleanly
        val landedPieces = FenValidator.parseFenPlacement("2Q5/4k3/8/8/8/8/8/4K3 b - - 0 1")!!
        val landedFrame = solidRgbaFrame(100)

        val res = coord.executeMove(
            fromSq = "c7",
            toSq = "c8",
            promotion = 'q',
            frameSource = ScriptedFrameSource(listOf(preFrame, pickerFrame, landedFrame)),
            reader = FenifyBoardReader(
                ScriptedPromoBackend(
                    listOf(
                        ScriptedPromoBackend.uniformLowConfidence(),
                        ScriptedPromoBackend.fromFenOrPieces(landedPieces),
                    ),
                ),
            ),
            preBoardFen = preFen,
            region = region,
            orientation = BoardOrientation.WHITE_BOTTOM,
            config = ChessConfig(
                gestureStyle = GestureStyle.TAP_TAP,
                jitterMs = 0,
                pixelJitter = 0,
                promotionProfile = PromotionProfile.AUTO,
            ),
            profileOverride = PromotionProfile.AUTO,
        )

        assertEquals(MoveDispatchStatus.LANDED_OR_CLICKED, res.status)
        assertEquals(3, dispatched.size)
        // 3rd tap must land dead-center on c8 (col 2 = 250, row 0 = 50), NOT center-board c5/c4
        assertEquals(250f, dispatched[2].startX, 1f)
        assertEquals(50f, dispatched[2].startY, 1f)
        assertEquals(GestureExecutor.PROMO_TAP_DURATION_MS, dispatched[2].durationMs)
    }

    @Test
    fun ultraBulletTimingSpeedsNormalMovesWhilePromotionKeepsStandardPacingAnd360msSettle() = runTest {
        val ultraTiming = ScrambleTimingProfile(
            movetimeMs = 40L,
            maxDepth = 8,
            verifyInitialSettleMs = 100L,
            tapDurationMs = 28L,
            interTapDelayMs = 22L,
            stabilityFramesRequired = 1,
            allowImmediateOccupancyFallback = true,
        )

        // 1. Non-promotion move under ULTRA_BULLET uses 28ms tap, 22ms pause, skips jitter
        val normalDispatched = mutableListOf<Pair<Long, GestureStrokeSpec>>()
        val normalExec = GestureExecutor(
            dispatcher = GestureDispatcher { p1, _ ->
                normalDispatched.add(testScheduler.currentTime to p1)
                true
            },
            random = Random(3),
        ).apply { setArmed(true) }
        val normalCoord = PromotionCoordinator(
            gestureExecutor = normalExec,
            clockMs = { testScheduler.currentTime },
        )
        val tNormalStart = testScheduler.currentTime
        val normalRes = normalCoord.executeMove(
            fromSq = "e2",
            toSq = "e4",
            promotion = null,
            frameSource = null,
            reader = null,
            preBoardFen = null,
            region = region,
            orientation = BoardOrientation.WHITE_BOTTOM,
            config = ChessConfig(gestureStyle = GestureStyle.TAP_TAP, jitterMs = 300, pixelJitter = 0),
            timingProfile = ultraTiming,
        )
        assertEquals(MoveDispatchStatus.LANDED_OR_CLICKED, normalRes.status)
        assertEquals(2, normalDispatched.size)
        assertEquals(tNormalStart, normalDispatched[0].first)
        assertEquals(28L, normalDispatched[0].second.durationMs)
        assertEquals(28L, normalDispatched[1].second.durationMs)
        assertEquals(22L, normalDispatched[1].first - normalDispatched[0].first)

        // 2. Promotion move under ULTRA_BULLET MUST ignore timingProfile for primary move,
        // preserve DEFAULT_SETTLE_DELAY_MS (360ms), and keep PROMO_TAP_DURATION_MS (85ms)
        val promoDispatched = mutableListOf<Pair<Long, GestureStrokeSpec>>()
        val promoExec = GestureExecutor(
            dispatcher = GestureDispatcher { p1, _ ->
                promoDispatched.add(testScheduler.currentTime to p1)
                true
            },
            random = Random(3),
        ).apply { setArmed(true) }
        val promoCoord = PromotionCoordinator(
            gestureExecutor = promoExec,
            displayGeometryProvider = { DisplayGeometry(800, 1600, 2.5f) },
            clockMs = { testScheduler.currentTime },
        )
        val preFen = "8/4K3/8/1B6/6b1/4k3/6p1/8 b - - 3 36"
        val base = FenValidator.parseFenPlacement(preFen)!!
        val lichessPieces = base.toMutableList().apply {
            this[FenValidator.squareToIndex("g1")] = 'q'
            this[FenValidator.squareToIndex("g2")] = 'n'
            this[FenValidator.squareToIndex("g3")] = 'r'
            this[FenValidator.squareToIndex("g4")] = 'b'
        }
        val pickerFrame = solidRgbaFrame(130, mapOf((0 to 1) to 220, (1 to 1) to 220, (2 to 1) to 220, (3 to 1) to 220))
        val promoRes = promoCoord.executeMove(
            fromSq = "g2",
            toSq = "g1",
            promotion = 'n',
            frameSource = ScriptedFrameSource(listOf(solidRgbaFrame(130), pickerFrame)),
            reader = FenifyBoardReader(ScriptedPromoBackend(listOf(ScriptedPromoBackend.fromFenOrPieces(lichessPieces)))),
            preBoardFen = preFen,
            region = region,
            orientation = BoardOrientation.BLACK_BOTTOM,
            config = ChessConfig(gestureStyle = GestureStyle.TAP_TAP, jitterMs = 0, pixelJitter = 0),
            timingProfile = ultraTiming,
        )
        assertEquals(MoveDispatchStatus.LANDED_OR_CLICKED, promoRes.status)
        assertEquals(3, promoDispatched.size)
        assertEquals(GestureExecutor.TAP_DURATION_MS, promoDispatched[0].second.durationMs)
        assertEquals(GestureExecutor.TAP_DURATION_MS, promoDispatched[1].second.durationMs)
        assertTrue(
            "Promotion primary move pause must stay 75..115ms, got ${promoDispatched[1].first - promoDispatched[0].first}",
            (promoDispatched[1].first - promoDispatched[0].first) in 75L..115L,
        )
        assertEquals(
            PromotionCoordinator.DEFAULT_SETTLE_DELAY_MS,
            promoDispatched[2].first - promoDispatched[1].first,
        )
        assertEquals(GestureExecutor.PROMO_TAP_DURATION_MS, promoDispatched[2].second.durationMs)
    }
}
