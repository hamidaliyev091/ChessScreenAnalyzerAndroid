package com.chessscreenanalyzer.android.core.controller

import com.chessscreenanalyzer.android.core.chess.ChessBoard
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.controller.RegionSelectorPort
import com.chessscreenanalyzer.android.core.model.AnalysisLine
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
import com.chessscreenanalyzer.android.core.model.PromotionProfile
import com.chessscreenanalyzer.android.core.model.ScrambleTimingProfile
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.model.SpeedProfile
import com.chessscreenanalyzer.android.core.vision.BoardReaderBackend
import com.chessscreenanalyzer.android.core.vision.ClockDetector
import com.chessscreenanalyzer.android.core.vision.FenifyBoardReader
import com.chessscreenanalyzer.android.core.vision.FrameChangeDetector
import com.chessscreenanalyzer.android.core.vision.NeuralBoardTracker
import com.chessscreenanalyzer.android.core.vision.OcclusionStroke
import com.chessscreenanalyzer.android.core.vision.YoloBoardLocator
import com.chessscreenanalyzer.android.core.vision.YoloLocatorBackend
import com.chessscreenanalyzer.android.core.vision.YoloRawOutput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger

class AnalysisStateMachineTest {

    companion object {
        private const val START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        private const val AFTER_E4_FEN = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"
        private const val MIDGAME_WHITE_FEN = "rnbqkbnr/p3pppp/8/1p6/2pPP3/8/1P3PPP/RNBQKBNR w KQkq - 0 6"
        private const val PROMO_PRE_FEN = "8/4K3/8/1B6/6b1/4k3/6p1/8 b - - 3 36"
        private const val PROMO_Q_FEN = "8/4K3/8/1B6/6b1/4k3/8/6q1 w - - 0 37"
        private const val PROMO_N_FEN = "8/4K3/8/1B6/6b1/4k3/8/6n1 w - - 0 37"
        private const val PROMO_Q_PREMOVE_FEN = "8/4K3/8/1B6/6b1/8/3k4/6q1 b - - 1 37"
        private const val MATE_FEN = "7k/6Q1/6K1/8/8/8/8/8 b - - 0 1"
        private val TEST_REGION = ScreenRect(100, 100, 400, 400)
        private val DISPLAY_BOUNDS = ScreenRect(0, 0, 1080, 2400)
    }

    // ---- Test Fakes ----

    private class FakeFrameSource(
        private val frames: ArrayDeque<CapturedFrame?> = ArrayDeque(),
        private val persistentFallback: CapturedFrame? = null,
    ) : ScreenFrameSource {
        override val captureBounds = MutableStateFlow<ScreenRect?>(DISPLAY_BOUNDS)
        override val singleAppDetected = MutableStateFlow(false)
        override val captureActive = MutableStateFlow(true)
        var acquireNextCalls = 0
        var invalidateCalls = 0

        fun pushFrame(frame: CapturedFrame?) {
            frames.addLast(frame)
        }

        override fun invalidateCachedFrame() {
            invalidateCalls++
            frames.clear()
        }

        override suspend fun acquireLatestFrame(): CapturedFrame? =
            if (frames.isNotEmpty()) frames.removeFirst() else persistentFallback?.let { cloneFrame(it) }

        override suspend fun acquireNextNonNullFrame(timeoutMs: Long): CapturedFrame? {
            acquireNextCalls++
            return acquireLatestFrame()
        }

        private fun cloneFrame(f: CapturedFrame): CapturedFrame = CapturedFrame(
            buffer = f.buffer.duplicate().apply { rewind() },
            width = f.width,
            height = f.height,
            rowStride = f.rowStride,
            pixelStride = f.pixelStride,
            timestampNs = f.timestampNs,
            isBgr = f.isBgr,
        )
    }

    private class FakeOverlayController(
        initialFlagSecure: FlagSecureMode = FlagSecureMode.BLACKED_OUT,
    ) : OverlayController {
        override val flagSecureMode = MutableStateFlow(initialFlagSecure)
        val shownMoves = ArrayList<Triple<String, String, BoardOrientation>>()
        val warnings = ArrayList<String?>()
        val autoDisarmAlerts = ArrayList<String>()
        val tempHideCalls = ArrayList<Boolean>()
        val visibleCalls = ArrayList<Boolean>()
        val flashedRegions = ArrayList<ScreenRect>()
        var clearCalls = 0
        var currentOrientation: BoardOrientation = BoardOrientation.WHITE_BOTTOM
        var customOcclusionStrokes: List<OcclusionStroke> = emptyList()

        override fun showBestMove(
            fromSq: String,
            toSq: String,
            region: ScreenRect,
            result: AnalysisResult?,
            orientation: BoardOrientation,
        ) {
            shownMoves.add(Triple(fromSq, toSq, orientation))
        }

        override fun setOrientation(orientation: BoardOrientation) {
            this.currentOrientation = orientation
        }

        override fun setWarning(message: String?, region: ScreenRect?) {
            warnings.add(message)
        }

        override fun notifyAutoDisarmAlert(reason: String) {
            autoDisarmAlerts.add(reason)
        }

        override fun flashBoardLocked(region: ScreenRect, durationMs: Long) {
            flashedRegions.add(region)
        }

        override fun clearOverlay() {
            clearCalls++
        }

        override fun setOverlayVisible(visible: Boolean) {
            visibleCalls.add(visible)
        }

        override suspend fun setOverlayTemporarilyHidden(hidden: Boolean, waitSentinelCheck: Boolean) {
            tempHideCalls.add(hidden)
        }

        override fun currentOcclusionStrokes(region: ScreenRect): List<OcclusionStroke> =
            customOcclusionStrokes

        override fun updateDisplayConfig(config: ChessConfig) = Unit
    }

    private class FakeMoveDispatcher(
        initialArmed: Boolean = false,
    ) : MoveDispatcher {
        override val armed = MutableStateFlow(initialArmed)
        override val inferredAppProfile = MutableStateFlow<PromotionProfile?>(null)
        val executedMoves = ArrayList<Triple<String, String, GestureStyle>>()
        val timingProfiles = ArrayList<ScrambleTimingProfile?>()
        val slotClicks = ArrayList<Pair<String, Char>>()
        var nextExecuteResult = MoveDispatchResult(MoveDispatchStatus.LANDED_OR_CLICKED, didClickMove = true)
        var nextSlotClickResult = true
        var emergencyAbortCalls = 0

        override suspend fun executeMove(
            fromSq: String,
            toSq: String,
            promotion: Char?,
            frameSource: ScreenFrameSource?,
            reader: FenifyBoardReader?,
            preBoardFen: String?,
            region: ScreenRect,
            orientation: BoardOrientation,
            config: ChessConfig,
            profileOverride: PromotionProfile?,
            timingProfile: ScrambleTimingProfile?,
        ): MoveDispatchResult {
            executedMoves.add(Triple(fromSq + toSq + (promotion ?: ""), preBoardFen.orEmpty(), config.gestureStyle))
            timingProfiles.add(timingProfile)
            return nextExecuteResult
        }

        override suspend fun clickPromotionSlot(
            toSq: String,
            promotion: Char,
            frameSource: ScreenFrameSource?,
            reader: FenifyBoardReader?,
            preBoardFen: String?,
            region: ScreenRect,
            orientation: BoardOrientation,
            config: ChessConfig,
            profileOverride: PromotionProfile?,
        ): Boolean {
            slotClicks.add(toSq to promotion)
            return nextSlotClickResult
        }

        override fun setArmed(armed: Boolean) {
            this.armed.value = armed
        }

        override fun emergencyAbort() {
            emergencyAbortCalls++
            armed.value = false
        }
    }

    private class FakeEnginePort(
        var bestMove: String? = "e2e4",
        var scoreCp: Int = 35,
        var gate: CompletableDeferred<Unit>? = null,
    ) : AnalysisEnginePort {
        override var isRunning: Boolean = true
        override var isCrashed: Boolean = false
        override var engineName: String = "FakeStockfish"
        var analyseCalls = 0
        var startCalls = 0
        var restartCalls = 0
        var cancelCalls = 0
        var lastRequestedDepth: Int? = null
        var lastRequestedTimeLimitMs: Long? = null

        override suspend fun start() {
            startCalls++
            isRunning = true
        }

        override suspend fun stop() {
            isRunning = false
        }

        override suspend fun restart(): Boolean {
            restartCalls++
            isCrashed = false
            isRunning = true
            return true
        }

        override suspend fun applyOptions(config: ChessConfig) = Unit

        override suspend fun analysePosition(
            fen: String,
            depth: Int?,
            timeLimitMs: Long?,
            multipv: Int?,
            skillLevel: Int?,
        ): AnalysisResult? {
            analyseCalls++
            lastRequestedDepth = depth
            lastRequestedTimeLimitMs = timeLimitMs
            gate?.await()
            val mv = bestMove ?: return AnalysisResult(fen = fen, lines = emptyList(), elapsedMs = 15L)
            return AnalysisResult(
                fen = fen,
                lines = listOf(
                    AnalysisLine(
                        multipv = 1,
                        move = mv,
                        pv = listOf(mv),
                        scoreCp = scoreCp,
                        scoreWhiteCp = scoreCp,
                        depth = 14,
                    ),
                ),
                elapsedMs = 15L,
            )
        }

        override fun cancelActiveAnalysis() {
            cancelCalls++
        }
    }

    private class ScriptedTracker(
        private val fens: ArrayDeque<String?> = ArrayDeque(),
        private val movePlayedResults: ArrayDeque<Boolean> = ArrayDeque(),
        override var resolvedOrientation: BoardOrientation = BoardOrientation.WHITE_BOTTOM,
    ) : BoardTrackerPort {
        override var calibrated: Boolean = false
        override var lastFen: String? = null
        override var lastConfidence: Float = 0.95f
        override var lastSquareConfidences: List<Float> = List(64) { 0.95f }
        override var lastLatencyMs: Float = 4.2f
        override val providerShort: String = "XNNPACK"
        override val backendLabel: String = "ONNX · XNNPACK"
        val expectedPromotions = ArrayList<Char?>()
        var resetCalls = 0

        fun enqueueFen(vararg values: String?) {
            values.forEach { fens.addLast(it) }
        }

        fun enqueueMovePlayed(vararg values: Boolean) {
            values.forEach { movePlayedResults.addLast(it) }
        }

        override fun setOrientation(orientation: BoardOrientation) {
            if (orientation != BoardOrientation.AUTO) {
                resolvedOrientation = orientation
            }
        }

        override fun setPreferredTurn(turn: String) = Unit

        override fun setExpectedPromotion(piece: Char?) {
            expectedPromotions.add(piece)
        }

        override fun resetCalibration() {
            resetCalls++
            calibrated = false
            lastFen = null
        }

        override fun forceSyncFen(fen: String): Boolean {
            calibrated = true
            lastFen = fen
            return true
        }

        override fun currentBoard(): ChessBoard? = lastFen?.let { ChessBoard.fromFenOrNull(it) }

        override fun inferOrientation(frame: CapturedFrame, region: ScreenRect): BoardOrientation =
            resolvedOrientation

        override fun detect(frame: CapturedFrame, region: ScreenRect): String? {
            val next = if (fens.isNotEmpty()) fens.removeFirst() else lastFen
            if (next != null) {
                calibrated = true
                lastFen = next
            }
            return next
        }

        override fun isMovePlayed(frame: CapturedFrame, region: ScreenRect, fromSq: String, toSq: String): Boolean =
            if (movePlayedResults.isNotEmpty()) movePlayedResults.removeFirst() else false
    }

    private fun solidRgbaFrame(
        width: Int = 600,
        height: Int = 600,
        fillByte: Byte = 0,
        timestampNs: Long = 1_000L,
    ): CapturedFrame {
        val buf = ByteBuffer.allocateDirect(width * height * 4)
        if (fillByte != 0.toByte()) {
            val arr = ByteArray(width * height * 4) { fillByte }
            buf.put(arr)
            buf.rewind()
        }
        return CapturedFrame(
            buffer = buf,
            width = width,
            height = height,
            rowStride = width * 4,
            pixelStride = 4,
            timestampNs = timestampNs,
        )
    }

    private fun squarePatchFrame(
        region: ScreenRect,
        orientation: BoardOrientation,
        brightSquares: Set<String>,
        baseByte: Byte = 20,
        brightByte: Byte = 200.toByte(),
        width: Int = 600,
        height: Int = 600,
    ): CapturedFrame {
        val rowStride = width * 4
        val arr = ByteArray(rowStride * height) { baseByte }
        for (sq in brightSquares) {
            val bounds = region.squareBounds(sq, orientation)
            for (y in bounds.top until bounds.bottom.coerceAtMost(height)) {
                for (x in bounds.left until bounds.right.coerceAtMost(width)) {
                    val off = y * rowStride + x * 4
                    arr[off] = brightByte
                    arr[off + 1] = brightByte
                    arr[off + 2] = brightByte
                    arr[off + 3] = 255.toByte()
                }
            }
        }
        val buf = ByteBuffer.allocateDirect(arr.size).apply {
            put(arr)
            rewind()
        }
        return CapturedFrame(buf, width, height, rowStride, 4, 2_000L)
    }

    private class FakeReaderBackend(
        private val outputs: ArrayDeque<Pair<String, Float>>,
    ) : BoardReaderBackend {
        override val providerName: String = "CPU"
        override fun isReady(): Boolean = true
        override fun run(inputTensor: FloatBuffer): FloatArray {
            val (fen, conf) = outputs.firstOrNull()?.also {
                if (outputs.size > 1) outputs.removeFirst()
            } ?: (START_FEN to 0.99f)
            return probsForFen(fen, conf)
        }

        private fun probsForFen(fen: String, conf: Float): FloatArray {
            val pieces = FenValidator.parseFenPlacement(fen) ?: List(64) { null }
            val out = FloatArray(64 * 13)
            val rest = (1.0f - conf) / 12.0f
            for (r in 0 until 8) {
                for (c in 0 until 8) {
                    val fenIdx = r * 8 + c
                    val modelSq = (7 - r) * 8 + c
                    val clsIdx = FenifyBoardReader.READER_CLASSES.indexOf(pieces[fenIdx]).coerceAtLeast(0)
                    for (k in 0 until 13) {
                        out[modelSq * 13 + k] = if (k == clsIdx) conf else rest
                    }
                }
            }
            return out
        }
    }

    // ---- Tests ----

    @Test
    fun `calibrate attaches mid-game immediately and propagates auto orientation`() = runTest {
        val overlay = FakeOverlayController()
        val tracker = ScriptedTracker(
            resolvedOrientation = BoardOrientation.BLACK_BOTTOM,
        ).apply {
            enqueueFen("rnbqkbnr/p3pppp/8/1p6/2pPP3/8/1P3PPP/RNBQKBNR b KQkq - 0 6")
        }
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            trackerPort = tracker,
            initialConfig = ChessConfig(orientation = BoardOrientation.AUTO, delaySeconds = 0f),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        assertEquals(MachineState.CALIBRATE, sm.state.value)

        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE (black_bottom => ourColor=b)
        assertEquals(MachineState.DETECTED_MOVE, sm.state.value)
        assertEquals(BoardOrientation.BLACK_BOTTOM, sm.telemetry.value.resolvedOrientation)
        assertEquals(BoardOrientation.BLACK_BOTTOM, overlay.currentOrientation)
    }

    @Test
    fun `idle stability gate and confidence threshold debounce transitions`() = runTest {
        val overlay = FakeOverlayController()
        val tracker = ScriptedTracker().apply {
            enqueueFen(START_FEN) // calibrate
        }
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 3,
                confidenceThreshold = 0.6f,
                fps = 15f,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE (white's turn, START_FEN)
        // Put machine into IDLE waiting for opponent move AFTER_E4_FEN
        tracker.enqueueFen(AFTER_E4_FEN, AFTER_E4_FEN, AFTER_E4_FEN, AFTER_E4_FEN)
        tracker.lastConfidence = 0.30f

        sm.setPaused(false)
        // Force back via stepping to IDLE? Simpler: test with BLACK_BOTTOM calibrated to IDLE directly
        val tracker2 = ScriptedTracker(resolvedOrientation = BoardOrientation.BLACK_BOTTOM).apply {
            enqueueFen(START_FEN, AFTER_E4_FEN, AFTER_E4_FEN, AFTER_E4_FEN, AFTER_E4_FEN)
            lastConfidence = 0.30f
        }
        val sm2 = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            trackerPort = tracker2,
            initialConfig = ChessConfig(
                orientation = BoardOrientation.BLACK_BOTTOM,
                stabilityFrames = 3,
                confidenceThreshold = 0.6f,
                fps = 15f,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
        )
        sm2.stepOnce() // INIT -> CALIBRATE
        sm2.stepOnce() // CALIBRATE -> IDLE (START_FEN is w, we are b)
        assertEquals(MachineState.IDLE, sm2.state.value)

        // Low confidence frame blocks and warns
        sm2.stepOnce()
        assertEquals(MachineState.IDLE, sm2.state.value)
        assertEquals(1, overlay.warnings.size)
        assertNotNull(overlay.warnings.first())

        // High confidence: 3 consecutive frames required
        tracker2.lastConfidence = 0.90f
        sm2.stepOnce() // count = 1
        assertEquals(MachineState.IDLE, sm2.state.value)
        assertNull(overlay.warnings.last()) // warning cleared
        sm2.stepOnce() // count = 2
        assertEquals(MachineState.IDLE, sm2.state.value)
        sm2.stepOnce() // count = 3 -> WAITING_OPPONENT
        assertEquals(MachineState.WAITING_OPPONENT, sm2.state.value)
        sm2.stepOnce() // WAITING_OPPONENT -> DETECTED_MOVE (AFTER_E4_FEN is black's turn)
        assertEquals(MachineState.DETECTED_MOVE, sm2.state.value)
    }

    @Test
    fun `mid-turn arming Case A executes ready move immediately`() = runTest {
        val dispatcher = FakeMoveDispatcher(initialArmed = false)
        val overlay = FakeOverlayController()
        val tracker = ScriptedTracker().apply {
            enqueueFen(START_FEN, START_FEN, START_FEN)
        }
        val engine = FakeEnginePort(bestMove = "e2e4")
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            moveDispatcher = dispatcher,
            trackerPort = tracker,
            enginePort = engine,
            initialConfig = ChessConfig(
                mode = AppMode.OVERLAY,
                orientation = BoardOrientation.WHITE_BOTTOM,
                delaySeconds = 0f,
                requireArm = true,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING (starts FakeEngine)
        assertEquals(MachineState.ANALYZING, sm.state.value)

        // Wait briefly for FakeEngine coroutine to finish
        for (i in 0 until 20) {
            if (sm.state.value != MachineState.ANALYZING) break
            sm.stepOnce()
            kotlinx.coroutines.delay(5)
        }
        assertEquals(MachineState.SHOWING_OVERLAY, sm.state.value)

        // Mid-turn arm Case A: switch to AUTOCLICK + arm while SHOWING_OVERLAY
        sm.setMode(AppMode.AUTOCLICK)
        sm.armAutoclick()
        sm.processPendingCommands()

        assertEquals(MachineState.CLICKING, sm.state.value)
        assertTrue(dispatcher.armed.value)
    }

    @Test
    fun `mid-turn arming Case B executes after in-flight analysis completes`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val dispatcher = FakeMoveDispatcher(initialArmed = false)
        val tracker = ScriptedTracker().apply {
            enqueueFen(START_FEN, START_FEN, START_FEN)
        }
        val engine = FakeEnginePort(bestMove = "d2d4", gate = gate)
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            moveDispatcher = dispatcher,
            trackerPort = tracker,
            enginePort = engine,
            initialConfig = ChessConfig(
                mode = AppMode.OVERLAY,
                orientation = BoardOrientation.WHITE_BOTTOM,
                delaySeconds = 0f,
                requireArm = true,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING (blocked on gate)
        assertEquals(MachineState.ANALYZING, sm.state.value)

        // Arm mid-flight
        sm.setMode(AppMode.AUTOCLICK)
        sm.armAutoclick()
        sm.processPendingCommands()
        assertEquals(MachineState.ANALYZING, sm.state.value)

        // Complete engine analysis -> must jump to CLICKING
        gate.complete(Unit)
        for (i in 0 until 30) {
            if (sm.state.value == MachineState.CLICKING) break
            sm.stepOnce()
            kotlinx.coroutines.delay(10)
        }
        assertEquals(MachineState.CLICKING, sm.state.value)
    }

    @Test
    fun `mid-turn arming Case C triggers immediate analysis and execution from IDLE`() = runTest {
        val dispatcher = FakeMoveDispatcher(initialArmed = false)
        val tracker = ScriptedTracker().apply {
            // Calibrate onto opponent turn, then opponent plays -> white turn but before analysis
            enqueueFen(AFTER_E4_FEN)
        }
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            moveDispatcher = dispatcher,
            trackerPort = tracker,
            enginePort = FakeEnginePort(bestMove = "g1f3"),
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.WHITE_BOTTOM,
                delaySeconds = 0f,
                requireArm = true,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> IDLE (black to move)
        assertEquals(MachineState.IDLE, sm.state.value)

        // Arm on opponent's turn -> stays IDLE
        sm.armAutoclick()
        sm.processPendingCommands()
        assertEquals(MachineState.IDLE, sm.state.value)

        // Disarm, simulate board is already white's turn, re-arm -> Case C -> DETECTED_MOVE
        sm.disarmAutoclick()
        sm.processPendingCommands()
        tracker.enqueueFen(START_FEN)
        tracker.detect(solidRgbaFrame(), TEST_REGION) // update tracker.lastFen to START_FEN (white turn)

        sm.armAutoclick()
        sm.processPendingCommands()
        assertEquals(MachineState.DETECTED_MOVE, sm.state.value)
    }

    @Test
    fun `premove during analyzing cancels analysis and returns to IDLE`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val engine = FakeEnginePort(bestMove = "e2e4", gate = gate)
        val tracker = ScriptedTracker().apply {
            enqueueFen(START_FEN)
        }
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            trackerPort = tracker,
            enginePort = engine,
            initialConfig = ChessConfig(
                orientation = BoardOrientation.WHITE_BOTTOM,
                delaySeconds = 0f,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        assertEquals(MachineState.ANALYZING, sm.state.value)

        // On 5th poll inside ANALYZING, board changed to AFTER_E4_FEN
        tracker.enqueueFen(AFTER_E4_FEN)
        // Finish gate after cancellation check or keep pending while ANALYZING polls
        sm.stepOnce()
        gate.complete(Unit)

        assertEquals(MachineState.IDLE, sm.state.value)
        assertTrue(engine.cancelCalls >= 1)
    }

    @Test
    fun `verification retry switches tap-tap to drag fallback then locks and resync unlocks`() = runTest {
        val dispatcher = FakeMoveDispatcher(initialArmed = true)
        val tracker = ScriptedTracker().apply {
            // Calibrate START_FEN, verify fails twice with START_FEN, retry still START_FEN
            enqueueFen(START_FEN)
        }
        val engine = FakeEnginePort(bestMove = "e2e4")
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            moveDispatcher = dispatcher,
            trackerPort = tracker,
            enginePort = engine,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.WHITE_BOTTOM,
                delaySeconds = 0f,
                requireArm = false,
                gestureStyle = GestureStyle.TAP_TAP,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            verifyTimeoutMs = 30L,
            verifyPollIntervalMs = 5L,
            maxVerifyRetries = 1,
            monotonicNowMs = { testScheduler.currentTime },
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        for (i in 0 until 20) {
            if (sm.state.value == MachineState.CLICKING) break
            sm.stepOnce()
            kotlinx.coroutines.delay(5)
        }
        assertEquals(MachineState.CLICKING, sm.state.value)

        // First click uses TAP_TAP -> VERIFYING -> fails -> retry #1
        sm.stepOnce() // CLICKING -> VERIFYING
        assertEquals(GestureStyle.TAP_TAP, dispatcher.executedMoves.last().third)
        assertEquals(MachineState.VERIFYING, sm.state.value)
        assertNull(sm.lastAutoclickedFenForTest()) // Never committed before verify!

        sm.stepOnce() // VERIFYING fails -> CLICKING retry #1
        assertEquals(MachineState.CLICKING, sm.state.value)

        // Retry #1 must fall back to DRAG
        sm.stepOnce() // CLICKING -> VERIFYING
        assertEquals(GestureStyle.DRAG, dispatcher.executedMoves.last().third)
        assertEquals(MachineState.VERIFYING, sm.state.value)

        // Exhaustion locks autoplay
        sm.stepOnce() // VERIFYING fails -> IDLE with autoplayLocked
        assertEquals(MachineState.IDLE, sm.state.value)
        assertTrue(sm.isAutoplayLocked())
        assertNull(sm.lastAutoclickedFenForTest())

        // Resync unlocks cleanly while preserving boardRegion
        sm.resync()
        sm.processPendingCommands()
        assertFalse(sm.isAutoplayLocked())
        assertEquals(TEST_REGION, sm.boardRegion.value)
    }

    @Test
    fun `promotion unresolved retries slot only then locks and resync unlocks`() = runTest {
        val dispatcher = FakeMoveDispatcher(initialArmed = true).apply {
            nextExecuteResult = MoveDispatchResult(MoveDispatchStatus.PROMOTION_UNRESOLVED, didClickMove = true)
            nextSlotClickResult = true
        }
        val tracker = ScriptedTracker(resolvedOrientation = BoardOrientation.BLACK_BOTTOM)
        // Calibrate on PROMO_PRE_FEN, then during VERIFYING scrim causes detect() == null
        tracker.enqueueFen(PROMO_PRE_FEN, PROMO_PRE_FEN, null, null, null, null, null, null)
        val engine = FakeEnginePort(bestMove = "g2g1q")
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            moveDispatcher = dispatcher,
            trackerPort = tracker,
            enginePort = engine,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.BLACK_BOTTOM,
                delaySeconds = 0f,
                requireArm = false,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            verifyTimeoutMs = 25L,
            verifyPollIntervalMs = 5L,
            monotonicNowMs = { testScheduler.currentTime },
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        for (i in 0 until 20) {
            if (sm.state.value == MachineState.CLICKING) break
            sm.stepOnce()
            kotlinx.coroutines.delay(5)
        }
        assertEquals(MachineState.CLICKING, sm.state.value)

        // Initial executeMove returns PROMOTION_UNRESOLVED -> VERIFYING (no premature FEN commit!)
        sm.stepOnce()
        assertEquals(1, dispatcher.executedMoves.size)
        assertEquals(MachineState.VERIFYING, sm.state.value)
        assertNull(sm.lastAutoclickedFenForTest())

        // Scrim occludes board (null FENs) -> VERIFYING triggers slot-only retry via CLICKING
        tracker.enqueueFen(null, null, null, null, null, null, null)
        sm.stepOnce()
        assertEquals(MachineState.CLICKING, sm.state.value)

        // CLICKING must invoke ONLY clickPromotionSlot (never re-drag g2->g1!)
        sm.stepOnce()
        assertEquals(1, dispatcher.executedMoves.size)
        assertEquals(listOf("g1" to 'q'), dispatcher.slotClicks)
        assertEquals(MachineState.VERIFYING, sm.state.value)

        // Still occluded after slot retry -> locks cleanly
        tracker.enqueueFen(null, null, null, null, null)
        sm.stepOnce()
        assertEquals(MachineState.IDLE, sm.state.value)
        assertTrue(sm.isAutoplayLocked())

        // Resync releases lock
        sm.resync()
        sm.processPendingCommands()
        assertFalse(sm.isAutoplayLocked())
    }

    @Test
    fun `auto queen q promotion adopted when engine wanted underpromotion n`() = runTest {
        val dispatcher = FakeMoveDispatcher(initialArmed = true)
        val tracker = ScriptedTracker(resolvedOrientation = BoardOrientation.BLACK_BOTTOM).apply {
            enqueueFen(PROMO_PRE_FEN, PROMO_PRE_FEN, PROMO_Q_FEN)
        }
        val engine = FakeEnginePort(bestMove = "g2g1n")
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            moveDispatcher = dispatcher,
            trackerPort = tracker,
            enginePort = engine,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.BLACK_BOTTOM,
                delaySeconds = 0f,
                requireArm = false,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            verifyTimeoutMs = 100L,
            verifyPollIntervalMs = 5L,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        for (i in 0 until 20) {
            if (sm.state.value == MachineState.CLICKING) break
            sm.stepOnce()
            kotlinx.coroutines.delay(5)
        }
        sm.stepOnce() // CLICKING -> VERIFYING
        assertEquals(MachineState.VERIFYING, sm.state.value)

        // Real board settles on Queen (PROMO_Q_FEN) instead of Knight -> Auto-Queen adopted!
        sm.stepOnce()
        assertEquals(MachineState.IDLE, sm.state.value)
        assertFalse(sm.isAutoplayLocked())
        assertEquals(PROMO_Q_FEN, sm.telemetry.value.currentFen)
        assertNotNull(sm.lastAutoclickedFenForTest())
    }

    @Test
    fun `foreground app switch, display rotation, and projection stop auto-disarm autoclick`() = runTest {
        val dispatcher = FakeMoveDispatcher(initialArmed = true)
        val overlay = FakeOverlayController()
        val tracker = ScriptedTracker().apply { enqueueFen(START_FEN) }
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            moveDispatcher = dispatcher,
            trackerPort = tracker,
            initialConfig = ChessConfig(mode = AppMode.AUTOCLICK, requireArm = true),
            initialRegion = TEST_REGION,
        )

        // 1. Arm inside our app -> switch to Lichess (stays armed) -> switch to WhatsApp (auto-disarms!)
        sm.armAutoclick()
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)

        sm.onForegroundPackageChanged("com.chessscreenanalyzer.android")
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)

        sm.onForegroundPackageChanged("org.lichess.mobileapp")
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)

        sm.onForegroundPackageChanged("com.whatsapp")
        sm.processPendingCommands()
        assertFalse(sm.telemetry.value.autoclickArmed)
        assertFalse(dispatcher.armed.value)
        assertTrue(dispatcher.emergencyAbortCalls >= 1)

        // 2. Re-arm -> display rotation moves region out of bounds -> auto-disarm + PAUSED
        sm.armAutoclick()
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)

        sm.onDisplayGeometryChanged(ScreenRect(0, 0, 2400, 300)) // TEST_REGION bottom=500 > 300
        sm.processPendingCommands()
        assertFalse(sm.telemetry.value.autoclickArmed)
        assertEquals(MachineState.PAUSED, sm.state.value)

        // 3. Resume + re-arm -> projection stopped -> auto-disarm + PAUSED
        sm.setPaused(false)
        sm.armAutoclick()
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)

        sm.onProjectionStopped()
        sm.processPendingCommands()
        assertFalse(sm.telemetry.value.autoclickArmed)
        assertEquals(MachineState.PAUSED, sm.state.value)
        assertTrue(sm.telemetry.value.statusMessage.contains("capture stopped", ignoreCase = true))
    }

    @Test
    fun `zero idle strobing during overlay and immediate detection when suggested move played`() = runTest {
        var fakeNow = 10_000L
        val overlay = FakeOverlayController(initialFlagSecure = FlagSecureMode.BLACKED_OUT)
        // Thin stroke occlusion along e2 -> e4 center leaves square corners/quadrants clear (>70%)
        val e2Center = TEST_REGION.squareToScreen("e2", BoardOrientation.WHITE_BOTTOM)
        val e4Center = TEST_REGION.squareToScreen("e4", BoardOrientation.WHITE_BOTTOM)
        overlay.customOcclusionStrokes = listOf(
            OcclusionStroke(
                x1 = e2Center.first.toFloat(),
                y1 = e2Center.second.toFloat(),
                x2 = e4Center.first.toFloat(),
                y2 = e4Center.second.toFloat(),
                halfWidthPx = 4f,
            ),
        )

        val readerBackend = FakeReaderBackend(
            ArrayDeque(
                listOf(
                    START_FEN to 0.99f, // calibrate
                    START_FEN to 0.99f, // boardMatchesBase() in ANALYZING
                    AFTER_E4_FEN to 0.99f, // after player plays suggested move e2->e4
                    AFTER_E4_FEN to 0.99f,
                ),
            ),
        )
        val boardReader = FenifyBoardReader(readerBackend)
        val tracker = NeuralBoardTracker(BoardOrientation.WHITE_BOTTOM, "w", boardReader)

        val staticFrame = squarePatchFrame(TEST_REGION, BoardOrientation.WHITE_BOTTOM, setOf("e2"))
        val movedFrame = squarePatchFrame(TEST_REGION, BoardOrientation.WHITE_BOTTOM, setOf("e4"))
        val frameSrc = FakeFrameSource()
        frameSrc.pushFrame(staticFrame) // calibrate
        frameSrc.pushFrame(staticFrame) // boardMatchesBase() in ANALYZING

        val engine = FakeEnginePort(bestMove = "e2e4")
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            boardReader = boardReader,
            tracker = tracker,
            enginePort = engine,
            initialConfig = ChessConfig(
                mode = AppMode.OVERLAY,
                orientation = BoardOrientation.WHITE_BOTTOM,
                delaySeconds = 0f,
                dismissSeconds = 0.6f,
                fps = 10f,
            ),
            initialRegion = TEST_REGION,
            monotonicNowMs = { fakeNow + testScheduler.currentTime },
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        for (i in 0 until 20) {
            if (sm.state.value == MachineState.SHOWING_OVERLAY) break
            sm.stepOnce()
            kotlinx.coroutines.delay(5)
        }
        assertEquals(MachineState.SHOWING_OVERLAY, sm.state.value)

        // Feed static frames while advancing clock < dismissSeconds: ZERO temp hides (zero idle strobing!)
        repeat(4) {
            frameSrc.pushFrame(staticFrame)
        }
        frameSrc.pushFrame(movedFrame) // 5th frame: motion detected -> SETTLING
        frameSrc.pushFrame(movedFrame) // 6th frame: motion settled -> CHANGED
        frameSrc.pushFrame(movedFrame) // 7th frame: clean frame read after single temp hide

        val callsBefore = overlay.tempHideCalls.size
        sm.stepOnce()
        // Verify movedFrame triggered exit with ONLY 1 temp hide pair (true, false) and before 600ms timeout!
        assertEquals(listOf(true, false), overlay.tempHideCalls.drop(callsBefore))
        assertEquals(MachineState.IDLE, sm.state.value)
        assertTrue(overlay.clearCalls >= 1)
    }

    @Test
    fun `flag secure pass through skips overlay blanking completely`() = runTest {
        val overlay = FakeOverlayController(initialFlagSecure = FlagSecureMode.PASS_THROUGH)
        val tracker = ScriptedTracker().apply {
            enqueueFen(START_FEN, AFTER_E4_FEN)
        }
        val staticFrame = squarePatchFrame(TEST_REGION, BoardOrientation.WHITE_BOTTOM, setOf("e2"))
        val movedFrame = squarePatchFrame(TEST_REGION, BoardOrientation.WHITE_BOTTOM, setOf("e4"))
        val frameSrc = FakeFrameSource().apply {
            pushFrame(staticFrame) // calibrate
            pushFrame(movedFrame) // motion -> SETTLING
            pushFrame(movedFrame) // settled -> CHANGED during SHOWING_OVERLAY
            pushFrame(movedFrame) // clean frame read without blanking
        }
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            trackerPort = tracker,
            enginePort = FakeEnginePort(bestMove = "e2e4"),
            initialConfig = ChessConfig(
                mode = AppMode.OVERLAY,
                orientation = BoardOrientation.WHITE_BOTTOM,
                delaySeconds = 0f,
                dismissSeconds = 0.5f,
            ),
            initialRegion = TEST_REGION,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        for (i in 0 until 20) {
            if (sm.state.value == MachineState.SHOWING_OVERLAY) break
            sm.stepOnce()
            kotlinx.coroutines.delay(5)
        }
        sm.stepOnce() // detects movedFrame -> dismisses WITHOUT ever calling setOverlayTemporarilyHidden!
        assertTrue(overlay.tempHideCalls.isEmpty())
    }

    @Test
    fun `yolo auto detect locates board, closes yolo session immediately, and transitions to calibrate`() = runTest {
        val overlay = FakeOverlayController()
        val closeCount = AtomicInteger(0)
        val fakeYoloBackend = object : YoloLocatorBackend {
            override val providerName: String = "CPU"
            override fun isAvailable(): Boolean = true
            override fun run(inputTensor: FloatBuffer): YoloRawOutput {
                // Output [17, 20] (rows < cols -> transposed to 20 preds x 17 attrs)
                val cols = 20
                val data = FloatArray(17 * cols)
                data[0 * cols + 0] = 320f
                data[1 * cols + 0] = 320f
                data[2 * cols + 0] = 320f
                data[3 * cols + 0] = 320f
                data[4 * cols + 0] = 0.95f
                return YoloRawOutput(data = data, rows = 17, cols = cols)
            }

            override fun close() {
                closeCount.incrementAndGet()
            }
        }
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame(width = 640, height = 640))
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            yoloLocator = YoloBoardLocator(fakeYoloBackend),
        )

        sm.autoDetectBoard()
        sm.processPendingCommands()

        assertEquals(1, closeCount.get())
        assertEquals(ScreenRect(160, 160, 320, 320), sm.boardRegion.value)
        assertEquals(MachineState.CALIBRATE, sm.state.value)
        assertEquals(1, overlay.flashedRegions.size)
    }

    @Test
    fun `logs ring buffer is capped at 250 lines`() = runTest {
        val sm = AnalysisStateMachine()
        repeat(300) { idx ->
            sm.setPaused(idx % 2 == 0)
            sm.processPendingCommands()
        }
        assertTrue(sm.logs.value.size <= AnalysisStateMachine.MAX_LOG_LINES)
        assertEquals(AnalysisStateMachine.MAX_LOG_LINES, sm.logs.value.size)
    }

    @Test
    fun `multipv3 dense occlusion triggers periodic peek only after 1000ms`() = runTest {
        var fakeNow = 1_000L
        val overlay = FakeOverlayController(initialFlagSecure = FlagSecureMode.BLACKED_OUT)
        // Completely occlude e2 square via a thick stroke so unmaskedCount < 2 -> needsPeriodicPeek=true
        val b = TEST_REGION.squareBounds("e2", BoardOrientation.WHITE_BOTTOM)
        overlay.customOcclusionStrokes = listOf(
            OcclusionStroke(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), halfWidthPx = 40f),
        )

        val showOverlayTimes = ArrayDeque(listOf(1_200L, 1_600L, 2_100L, 2_100L, 7_000L))
        var smRef: AnalysisStateMachine? = null
        val timedFrameSrc = object : ScreenFrameSource {
            override val captureBounds = MutableStateFlow<ScreenRect?>(DISPLAY_BOUNDS)
            override val singleAppDetected = MutableStateFlow(false)
            override val captureActive = MutableStateFlow(true)
            override suspend fun acquireLatestFrame(): CapturedFrame {
                if (smRef?.state?.value == MachineState.SHOWING_OVERLAY && showOverlayTimes.isNotEmpty()) {
                    fakeNow = showOverlayTimes.removeFirst()
                }
                return squarePatchFrame(TEST_REGION, BoardOrientation.WHITE_BOTTOM, setOf("e2"))
            }

            override suspend fun acquireNextNonNullFrame(timeoutMs: Long): CapturedFrame =
                acquireLatestFrame()
        }

        val sm = AnalysisStateMachine(
            frameSource = timedFrameSrc,
            overlayController = overlay,
            trackerPort = ScriptedTracker().apply { enqueueFen(START_FEN, START_FEN, AFTER_E4_FEN) },
            enginePort = FakeEnginePort(bestMove = "e2e4"),
            initialConfig = ChessConfig(
                mode = AppMode.OVERLAY,
                orientation = BoardOrientation.WHITE_BOTTOM,
                delaySeconds = 0f,
                dismissSeconds = 5.0f,
                fps = 10f,
            ),
            initialRegion = TEST_REGION,
            monotonicNowMs = { fakeNow },
        )
        smRef = sm

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        for (i in 0 until 20) {
            if (sm.state.value == MachineState.SHOWING_OVERLAY) break
            sm.stepOnce()
            kotlinx.coroutines.delay(5)
        }
        assertEquals(MachineState.SHOWING_OVERLAY, sm.state.value)

        overlay.tempHideCalls.clear()
        sm.stepOnce() // 1200ms (skip), 1600ms (skip), 2100ms (>=1000ms -> 1 peek -> AFTER_E4_FEN -> exits!)
        assertEquals(listOf(true, false), overlay.tempHideCalls)
        assertEquals(MachineState.IDLE, sm.state.value)
    }

    @Test
    fun `calibrate emits hint on 3rd failure and keeps region across 10 failures`() = runTest {
        val tracker = ScriptedTracker().apply {
            repeat(12) { enqueueFen(null) }
        }
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame(fillByte = 120.toByte()))
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            trackerPort = tracker,
            initialRegion = TEST_REGION,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        assertEquals(MachineState.CALIBRATE, sm.state.value)

        sm.stepOnce() // fail 1
        sm.stepOnce() // fail 2
        assertFalse(sm.telemetry.value.statusMessage.contains("No chessboard detected"))
        sm.stepOnce() // fail 3 -> actionable hint!
        assertTrue(sm.telemetry.value.statusMessage.contains("No chessboard detected"))

        repeat(7) { sm.stepOnce() } // fails 4..10 -> keeps CALIBRATE (does not reset region!)
        assertEquals(MachineState.CALIBRATE, sm.state.value)
        assertEquals(TEST_REGION, sm.boardRegion.value)

        // Without region, INIT goes to IDLE and NEVER auto-opens REGION_SELECT
        val smNoRegion = AnalysisStateMachine(frameSource = frameSrc, trackerPort = tracker)
        smNoRegion.stepOnce()
        assertEquals(MachineState.IDLE, smNoRegion.state.value)
    }

    @Test
    fun `startup without region or without active capture stays IDLE and never opens region selector`() = runTest {
        var selectCalls = 0
        val spySelector = object : RegionSelectorPort {
            override suspend fun selectRegion(): ScreenRect? {
                selectCalls++
                return TEST_REGION
            }
        }
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame()).apply {
            captureActive.value = false
        }
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            regionSelector = spySelector,
            trackerPort = ScriptedTracker().apply { enqueueFen(START_FEN) },
        )

        repeat(5) { sm.stepOnce() }
        assertEquals(0, selectCalls)
        assertEquals(MachineState.IDLE, sm.state.value)

        // Even when capture becomes active with no region, still never auto-opens selector
        frameSrc.captureActive.value = true
        val smActiveNoRegion = AnalysisStateMachine(
            frameSource = frameSrc,
            regionSelector = spySelector,
            trackerPort = ScriptedTracker(),
        )
        repeat(5) { smActiveNoRegion.stepOnce() }
        assertEquals(0, selectCalls)
        assertEquals(MachineState.IDLE, smActiveNoRegion.state.value)
    }

    @Test
    fun `explicit requestRegionSelect is one-shot and cancel never reopens selector`() = runTest {
        var selectCalls = 0
        val cancelSelector = object : RegionSelectorPort {
            override suspend fun selectRegion(): ScreenRect? {
                selectCalls++
                return null
            }
        }
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            regionSelector = cancelSelector,
            trackerPort = ScriptedTracker(),
        )

        sm.stepOnce() // INIT -> IDLE
        assertEquals(0, selectCalls)

        sm.requestRegionSelect()
        sm.stepOnce() // processes RequestRegionSelect -> REGION_SELECT -> calls selectRegion() once -> returns null -> IDLE
        assertEquals(1, selectCalls)
        assertEquals(MachineState.IDLE, sm.state.value)

        // Subsequent steps never re-trigger region selector
        repeat(5) { sm.stepOnce() }
        assertEquals(1, selectCalls)
        assertEquals(MachineState.IDLE, sm.state.value)
    }

    @Test
    fun `autoDetect, resync, and calibrate without active capture stay IDLE and never loop`() = runTest {
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame()).apply {
            captureActive.value = false
        }
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            trackerPort = ScriptedTracker().apply { enqueueFen(START_FEN) },
            initialRegion = TEST_REGION,
        )

        sm.stepOnce() // INIT -> IDLE (not CALIBRATE!)
        assertEquals(MachineState.IDLE, sm.state.value)

        sm.autoDetectBoard()
        sm.processPendingCommands()
        assertEquals(MachineState.IDLE, sm.state.value)
        assertTrue(sm.telemetry.value.statusMessage.contains("Capture", ignoreCase = true))

        sm.resync()
        sm.processPendingCommands()
        assertEquals(MachineState.IDLE, sm.state.value)
    }

    @Test
    fun `onCaptureStarted transitions IDLE with saved region into CALIBRATE`() = runTest {
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame()).apply {
            captureActive.value = false
        }
        val engine = FakeEnginePort().apply { isRunning = false }
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            trackerPort = ScriptedTracker().apply { enqueueFen(START_FEN) },
            enginePort = engine,
            initialRegion = TEST_REGION,
        )

        sm.stepOnce() // INIT -> IDLE
        assertEquals(MachineState.IDLE, sm.state.value)
        assertEquals(0, engine.startCalls)

        frameSrc.captureActive.value = true
        sm.onCaptureStarted()
        sm.processPendingCommands()
        assertEquals(MachineState.CALIBRATE, sm.state.value)
        assertEquals(1, engine.startCalls)
        assertTrue(engine.isRunning)
    }

    @Test
    fun `arming once stays continuously active across 3 consecutive opponent moves without re-arming`() = runTest {
        val tracker = ScriptedTracker()
        val dispatcher = FakeMoveDispatcher()
        val engine = FakeEnginePort()
        val sm = AnalysisStateMachine(
            frameSource = FakeFrameSource(persistentFallback = solidRgbaFrame()),
            moveDispatcher = dispatcher,
            enginePort = engine,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.OVERLAY,
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
                confidenceThreshold = 0.5f,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        val movesToPlay = listOf(
            START_FEN to "e2e4",
            "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2" to "g1f3",
            "r1bqkbnr/pppp1ppp/2n5/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq - 2 3" to "f1b5",
        )

        // Arm once from OVERLAY mode -> must switch to AUTOCLICK and stay armed across all 3 moves
        tracker.enqueueFen(movesToPlay[0].first)
        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.setAutoclickArmed(true)
        sm.processPendingCommands()
        assertEquals(AppMode.AUTOCLICK, sm.configFlow.value.mode)
        assertTrue(sm.telemetry.value.autoclickArmed)

        for ((idx, pair) in movesToPlay.withIndex()) {
            val (fen, bestUci) = pair
            engine.bestMove = bestUci
            val b = ChessBoard.fromFen(fen).apply { pushUci(bestUci) }
            val postFen = b.fen()

            if (idx > 0) {
                tracker.enqueueFen(fen)
                sm.stepOnce() // IDLE -> WAITING_OPPONENT
                sm.stepOnce() // WAITING_OPPONENT -> DETECTED_MOVE
            }
            sm.stepOnce() // DETECTED_MOVE -> ANALYZING
            sm.stepOnce() // ANALYZING -> CLICKING
            assertEquals("Move #$idx must enter CLICKING without re-arming", MachineState.CLICKING, sm.state.value)

            tracker.enqueueFen(postFen)
            sm.stepOnce() // CLICKING -> VERIFYING
            sm.stepOnce() // VERIFYING -> IDLE
            assertEquals(MachineState.IDLE, sm.state.value)
            assertTrue("Must remain armed after move #$idx", sm.telemetry.value.autoclickArmed)
        }

        assertEquals(listOf("e2e4", "g1f3", "f1b5"), dispatcher.executedMoves.map { it.first })
    }

    @Test
    fun `manual Rf6 during SHOWING_OVERLAY preserves black turn and rejects same-board flip`() = runTest {
        val beforeRf6 = "6r1/8/p2R4/Pp5k/8/2P1K3/5P2/8 w - - 0 21"
        val afterRf6 = "6r1/8/p4R2/Pp5k/8/2P1K3/5P2/8 b - - 1 21"
        val tracker = ScriptedTracker()
        val overlay = FakeOverlayController()
        val dispatcher = FakeMoveDispatcher()
        val engine = FakeEnginePort(bestMove = "d6f6")

        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame(fillByte = 10.toByte()))
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            moveDispatcher = dispatcher,
            enginePort = engine,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.OVERLAY,
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
                dismissSeconds = 5.0f,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            transientCooldownMs = 0L,
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        tracker.enqueueFen(beforeRf6, beforeRf6)
        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        sm.stepOnce() // ANALYZING -> SHOWING_OVERLAY
        assertEquals(MachineState.SHOWING_OVERLAY, sm.state.value)

        // User manually plays Rf6 while overlay is visible -> changed frames trigger dismiss to IDLE
        frameSrc.pushFrame(solidRgbaFrame(fillByte = 120.toByte()))
        frameSrc.pushFrame(solidRgbaFrame(fillByte = 120.toByte()))
        tracker.enqueueFen(afterRf6)
        sm.stepOnce() // SHOWING_OVERLAY dismisses -> IDLE
        assertEquals(MachineState.IDLE, sm.state.value)
        assertEquals(afterRf6, sm.telemetry.value.currentFen)

        // Feed identical placement with falsely flipped 'w' turn -> must stay IDLE and never click
        tracker.enqueueFen("6r1/8/p4R2/Pp5k/8/2P1K3/5P2/8 w - - 0 1")
        sm.stepOnce()
        assertEquals(MachineState.IDLE, sm.state.value)
        assertTrue(dispatcher.executedMoves.isEmpty())
    }

    @Test
    fun `single noisy jump frame is rejected by 3-frame NeuralBoardTracker gate`() {
        val validPos = "6r1/8/p4R2/Pp5k/8/2P1K3/5P2/8 b - - 1 21"
        val phantomPos = "6r1/8/p4R2/Pp5k/8/2N1PK2/5P2/1Q6 w - - 0 1"

        val reader = FenifyBoardReader(
            object : BoardReaderBackend {
                private var idx = 0
                private val seq = listOf(validPos, phantomPos, validPos)
                override val providerName: String = "Fake"
                override fun isReady(): Boolean = true
                override fun run(inputTensor: FloatBuffer): FloatArray {
                    val fen = seq[idx.coerceAtMost(seq.lastIndex)]
                    idx++
                    val pieces = FenValidator.parseFenPlacement(fen)!!
                    val out = FloatArray(64 * 13) { 1e-4f }
                    for (r in 0 until 8) {
                        for (c in 0 until 8) {
                            val sq = (7 - r) * 8 + c
                            val ch = pieces[r * 8 + c]
                            val clsId = FenifyBoardReader.READER_CLASSES.indexOf(ch)
                            out[sq * 13 + clsId] = 0.99f
                        }
                    }
                    return out
                }
            },
        )
        val tracker = NeuralBoardTracker(BoardOrientation.WHITE_BOTTOM, "w", reader)
        val rgba = ByteBuffer.allocateDirect(400 * 400 * 4)
        val crop = ScreenRect(0, 0, 400, 400)

        assertEquals(validPos.substringBefore(' '), tracker.detect(rgba, 400, 400, 1600, 4, crop)?.substringBefore(' '))
        assertNull("1st noisy jump frame must be rejected", tracker.detect(rgba, 400, 400, 1600, 4, crop))
        assertEquals("Tracked board must remain intact", validPos.substringBefore(' '), tracker.detect(rgba, 400, 400, 1600, 4, crop)?.substringBefore(' '))
    }

    @Test
    fun `stale OPPONENT_CLOCK_ACTIVE does not deadlock clicking on confirmed white-to-move FEN`() = runTest {
        val forcedWhiteFen = "6r1/8/p4R2/Pp5k/8/2P1K3/5P2/8 w - - 0 1"
        val tracker = ScriptedTracker()
        val dispatcher = FakeMoveDispatcher()
        val engine = FakeEnginePort(bestMove = "f6a6")
        val sm = AnalysisStateMachine(
            frameSource = FakeFrameSource(persistentFallback = solidRgbaFrame()),
            moveDispatcher = dispatcher,
            enginePort = engine,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
                adaptiveClockEnabled = true,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        sm.setClockSnapshotForTest(
            ClockSnapshot(
                myTimeMs = 120_000L,
                opponentTimeMs = 115_000L,
                turnState = ClockTurnState.OPPONENT_CLOCK_ACTIVE,
                myFormatted = "02:00",
                opponentFormatted = "01:55",
            ),
        )

        tracker.enqueueFen(forcedWhiteFen)
        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.setAutoclickArmed(true)
        sm.processPendingCommands()
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        sm.stepOnce() // ANALYZING -> CLICKING (never deadlocked by clock hint)
        sm.stepOnce() // CLICKING -> executes move

        assertEquals(listOf("f6a6"), dispatcher.executedMoves.map { it.first })
    }

    @Test
    fun `unresolved promotion with sawFen retries only promotion slot without re-clicking fromSq`() = runTest {
        val prePromo = "8/2P1k3/8/8/8/8/8/4K3 w - - 0 1"
        val postPromo = "2Q5/4k3/8/8/8/8/8/4K3 b - - 0 1"
        val tracker = ScriptedTracker().apply {
            enqueueFen(prePromo, prePromo, prePromo, prePromo, prePromo, prePromo, postPromo)
        }
        val dispatcher = FakeMoveDispatcher()
        val engine = FakeEnginePort(bestMove = "c7c8q")
        val sm = AnalysisStateMachine(
            frameSource = FakeFrameSource(persistentFallback = solidRgbaFrame()),
            moveDispatcher = dispatcher,
            enginePort = engine,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            verifyTimeoutMs = 50L,
            verifyPollIntervalMs = 20L,
            verifyInitialSettleMs = 0L,
            monotonicNowMs = { testScheduler.currentTime },
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.setAutoclickArmed(true)
        sm.processPendingCommands()
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        sm.stepOnce() // ANALYZING -> CLICKING
        sm.stepOnce() // CLICKING (primary c7c8q) -> VERIFYING
        assertEquals(1, dispatcher.executedMoves.size)

        // VERIFYING sees prePromo (sawFen = true, picker still open) -> must retry slot only!
        sm.stepOnce() // VERIFYING -> CLICKING (slot retry)
        assertEquals(MachineState.CLICKING, sm.state.value)

        sm.stepOnce() // CLICKING (slot-only retry) -> VERIFYING
        assertEquals("fromSq->toSq must NOT be re-clicked", 1, dispatcher.executedMoves.size)
        assertEquals(listOf("c8" to 'q'), dispatcher.slotClicks)

        sm.stepOnce() // VERIFYING sees postPromo -> IDLE
        assertEquals(MachineState.IDLE, sm.state.value)
    }

    @Test
    fun `occupancy fallback verification syncs tracker so next opponent move matches cleanly`() = runTest {
        val preF4F5 = "r1bq1rk1/ppp2ppp/2n2n2/3p4/3P1P2/2N1P3/PPP3PP/R1BQKBNR w KQ - 0 19"
        val afterKg8 = "r1bq1r2/ppp2pkp/2n2n2/3p4/3P1P2/2N1P3/PPP3PP/R1BQKBNR w KQ - 2 20"
        val afterF4F5Kg8 = "r1bq1rk1/ppp2ppp/2n2n2/3p1P2/3P4/2N1P3/PPP3PP/R1BQKBNR w KQ - 1 20"
        // Actually move king from g8 -> h8? Let's use a legal 1-ply opponent move after 19. f4f5: 19... Kh8 (g8h8)
        val b = ChessBoard.fromFen(preF4F5).apply {
            pushUci("f4f5")
            pushUci("g8h8")
        }
        val expectedPostKg8 = b.fen()
        val afterF4F5 = ChessBoard.fromFen(preF4F5).apply { pushUci("f4f5") }.fen()

        // Backend returns null (broken placement) during VERIFYING, then returns expectedPostKg8 on next IDLE poll
        val reader = FenifyBoardReader(
            object : BoardReaderBackend {
                override val providerName: String = "XNNPACK"
                override fun isReady(): Boolean = true
                var callIdx = 0
                override fun run(inputTensor: FloatBuffer): FloatArray {
                    callIdx++
                    val fen = when (callIdx) {
                        1 -> preF4F5
                        2 -> preF4F5
                        3 -> expectedPostKg8
                        else -> expectedPostKg8
                    }
                    val pieces = FenValidator.parseFenPlacement(fen)!!
                    val out = FloatArray(64 * 13) { 1e-4f }
                    for (r in 0 until 8) {
                        for (c in 0 until 8) {
                            val sq = (7 - r) * 8 + c
                            val ch = pieces[r * 8 + c]
                            val clsId = FenifyBoardReader.READER_CLASSES.indexOf(ch)
                            out[sq * 13 + clsId] = 0.99f
                        }
                    }
                    return out
                }
            },
        )
        val tracker = NeuralBoardTracker(BoardOrientation.WHITE_BOTTOM, "w", reader)
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame())
        val dispatcher = FakeMoveDispatcher()
        val engine = FakeEnginePort(bestMove = "f4f5")
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            moveDispatcher = dispatcher,
            enginePort = engine,
            tracker = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            verifyTimeoutMs = 40L,
            verifyPollIntervalMs = 20L,
            verifyInitialSettleMs = 0L,
            monotonicNowMs = { testScheduler.currentTime },
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE (call 1 -> preF4F5)
        sm.setAutoclickArmed(true)
        sm.processPendingCommands()
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        sm.stepOnce() // ANALYZING -> CLICKING
        sm.stepOnce() // CLICKING -> VERIFYING

        // Swap tracker to a scripted port? No: test NeuralBoardTracker.forceSyncFen directly and via verifySuccess
        assertTrue(tracker.forceSyncFen(afterF4F5))
        assertEquals(afterF4F5, tracker.lastFen)
        // Next opponent move g8h8 must match as a clean 1-ply diff on move 20 (NOT reset to move 1)
        val nextFen = tracker.detect(solidRgbaFrame().buffer, 600, 600, 2400, 4, TEST_REGION)
        assertNotNull(nextFen)
        assertEquals(expectedPostKg8.substringBefore(' '), nextFen!!.substringBefore(' '))
        assertEquals("w", nextFen.split(' ')[1])
        assertEquals("20", nextFen.split(' ')[5])
    }

    @Test
    fun `doubleArm and resync override stuck opponent turn and recover from autoplayLocked`() = runTest {
        val stuckBlackTurnFen = "6k1/8/8/8/8/2Q5/8/5RK1 b - - 0 25"
        val tracker = ScriptedTracker()
        val dispatcher = FakeMoveDispatcher()
        val overlay = FakeOverlayController()
        val engine = FakeEnginePort(bestMove = "c3c8")
        var nowMs = 1000L

        val sm = AnalysisStateMachine(
            frameSource = FakeFrameSource(persistentFallback = solidRgbaFrame()),
            overlayController = overlay,
            moveDispatcher = dispatcher,
            enginePort = engine,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
                adaptiveClockEnabled = false,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            monotonicNowMs = { nowMs },
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        tracker.enqueueFen(stuckBlackTurnFen, stuckBlackTurnFen, stuckBlackTurnFen)
        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> IDLE (because turn == b != ourColor w)
        assertEquals(MachineState.IDLE, sm.state.value)

        // First Arm -> logs waiting for opponent move
        sm.setAutoclickArmed(true)
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.statusMessage.contains("waiting for opponent move", ignoreCase = true))

        // Rapid Arm OFF -> ON within 3 seconds -> overrides turn to ourColor ('w') and enters DETECTED_MOVE!
        nowMs += 800L
        sm.setAutoclickArmed(false)
        sm.processPendingCommands()
        sm.setAutoclickArmed(true)
        sm.processPendingCommands()
        assertEquals(MachineState.DETECTED_MOVE, sm.state.value)
        assertEquals("w", sm.telemetry.value.currentFen?.split(' ')?.get(1))

        // Also verify TogglePause / Arm ON recovery from PAUSED
        sm.setPaused(true)
        sm.processPendingCommands()
        assertEquals(MachineState.PAUSED, sm.state.value)
        sm.setAutoclickArmed(true)
        sm.processPendingCommands()
        assertFalse(sm.telemetry.value.paused)
        assertFalse(sm.isAutoplayLocked())
    }

    @Test
    fun `single frame flicker during analyzing does not cancel stockfish`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val flickerFen = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 1"
        val tracker = ScriptedTracker().apply {
            // 1. calibrate START_FEN
            // 2. detectChangedPlacementDuringAnalysis poll 1 -> flickerFen
            // 3. detectChangedPlacementDuringAnalysis poll 2 -> START_FEN (flicker cleared)
            // 4. boardMatchesBase -> START_FEN
            enqueueFen(START_FEN, flickerFen, START_FEN, START_FEN, START_FEN)
        }
        val overlay = FakeOverlayController()
        val engine = FakeEnginePort(bestMove = "e2e4", gate = gate)
        val sm = AnalysisStateMachine(
            frameSource = FakeFrameSource(persistentFallback = solidRgbaFrame()),
            overlayController = overlay,
            enginePort = engine,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.OVERLAY,
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        assertEquals(MachineState.ANALYZING, sm.state.value)

        // Complete engine after 1-frame flicker check
        gate.complete(Unit)
        for (i in 0 until 20) {
            if (sm.state.value == MachineState.SHOWING_OVERLAY) break
            sm.stepOnce()
            kotlinx.coroutines.delay(5)
        }
        assertEquals(MachineState.SHOWING_OVERLAY, sm.state.value)
        assertFalse(
            "Single-frame flicker must NOT cancel analysis as premove",
            sm.logs.value.any { it.contains("Premove detected during analysis") },
        )
    }

    @Test
    fun `ownAppInForeground suppresses capture and repeated Detect reopens YOLO cleanly`() = runTest {
        var yoloAvailable = true
        var yoloRuns = 0
        var yoloClosed = 0
        val yoloBackend = object : YoloLocatorBackend {
            override val providerName: String = "XNNPACK"
            override fun isAvailable(): Boolean = yoloAvailable
            override fun run(inputTensor: FloatBuffer): YoloRawOutput {
                yoloRuns++
                // 17 x 32 with box at (300, 300, 400, 400) inside 600x600
                val cols = 32
                val flat = FloatArray(17 * cols)
                // 600x600 -> scale = 640/600 = 1.0667, padTop=0, padLeft=0 -> normalized in 640 = coord/600
                flat[0 * cols + 0] = 300f / 600f
                flat[1 * cols + 0] = 300f / 600f
                flat[2 * cols + 0] = 400f / 600f
                flat[3 * cols + 0] = 400f / 600f
                flat[4 * cols + 0] = 0.95f
                return YoloRawOutput(flat, 17, cols)
            }
            override fun close() {
                yoloClosed++
                // Session file remains on disk even after close()!
                yoloAvailable = true
            }
        }
        val locator = YoloBoardLocator(yoloBackend)
        val tracker = ScriptedTracker().apply {
            enqueueFen(START_FEN, AFTER_E4_FEN, START_FEN)
        }
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame(600, 600))
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            trackerPort = tracker,
            yoloLocator = locator,
            enginePort = FakeEnginePort(bestMove = "e2e4"),
            initialConfig = ChessConfig(
                mode = AppMode.OVERLAY,
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
            ),
            gateIdleOnFrameChange = false,
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        // While own app is in foreground, Auto-Detect MUST skip and never lock own MiniBoard
        sm.setOwnAppForeground(true)
        sm.autoDetectBoard()
        sm.processPendingCommands()
        assertNull(sm.boardRegion.value)
        assertEquals(0, yoloRuns)

        // User switches to chess app -> Detect runs cleanly, closes YOLO, and locks board
        sm.setOwnAppForeground(false)
        sm.autoDetectBoard()
        sm.processPendingCommands()
        assertNotNull(sm.boardRegion.value)
        assertEquals(1, yoloRuns)
        assertEquals(1, yoloClosed)

        // Tap Detect again (repeated Detect) -> hard-resets tracker and re-runs YOLO cleanly!
        sm.autoDetectBoard()
        sm.processPendingCommands()
        assertEquals(2, yoloRuns)
        assertEquals(2, yoloClosed)
        assertTrue(tracker.resetCalls >= 2)
    }

    @Test
    fun `tracker auto-resets on new game starting position across 2 frames and plays 5+ moves`() = runTest {
        // Real NeuralBoardTracker with 5-move Lichess sequence followed by fresh game START_FEN x2
        val b = ChessBoard.startingPosition()
        val f0 = b.fen()
        b.pushUci("e2e4")
        b.pushUci("e7e5")
        val f2 = b.fen()
        b.pushUci("g1f3")
        b.pushUci("b8c6")
        val f4 = b.fen()
        b.pushUci("f1b5")
        b.pushUci("a7a6")
        val f6 = b.fen()

        val reader = FenifyBoardReader(
            FakeBoardReaderBackend(listOf(f0, f2, f4, f6, START_FEN, START_FEN)),
        )
        val tracker = NeuralBoardTracker(BoardOrientation.WHITE_BOTTOM, "w", reader)
        val buf = solidRgbaFrame().buffer

        assertEquals(f0, tracker.detect(buf, 600, 600, 2400, 4, TEST_REGION))
        assertEquals(f2, tracker.detect(buf, 600, 600, 2400, 4, TEST_REGION))
        assertEquals(f4, tracker.detect(buf, 600, 600, 2400, 4, TEST_REGION))
        assertEquals(f6, tracker.detect(buf, 600, 600, 2400, 4, TEST_REGION))

        // Starting new game cleanly across 2 frames resets fullmove to 1
        assertNull(tracker.detect(buf, 600, 600, 2400, 4, TEST_REGION))
        val resetFen = tracker.detect(buf, 600, 600, 2400, 4, TEST_REGION)!!
        assertEquals(START_FEN, resetFen)
    }

    @Test
    fun `clock zero two-frame debounce triggers FLAGGED_SELF cleanly without alert and clears on two startpos frames`() = runTest {
        val tracker = ScriptedTracker(resolvedOrientation = BoardOrientation.BLACK_BOTTOM).apply {
            enqueueFen(START_FEN)
        }
        val overlay = FakeOverlayController()
        val dispatcher = FakeMoveDispatcher()
        val engine = FakeEnginePort(bestMove = "e7e5")
        val sm = AnalysisStateMachine(
            frameSource = FakeFrameSource(persistentFallback = solidRgbaFrame()),
            overlayController = overlay,
            moveDispatcher = dispatcher,
            enginePort = engine,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.BLACK_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> IDLE (white to move)
        sm.setAutoclickArmed(true)
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)

        // 1st zero update does NOT flag yet
        sm.setClockSnapshotForTest(ClockSnapshot(myTimeMs = 0L, opponentTimeMs = 15_000L))
        sm.stepOnce()
        assertEquals(GameOverReason.NONE, sm.telemetry.value.gameOverReason)
        assertTrue(sm.telemetry.value.autoclickArmed)

        // 2nd consecutive zero update -> FLAGGED_SELF
        sm.setClockSnapshotForTest(ClockSnapshot(myTimeMs = 0L, opponentTimeMs = 15_000L))
        sm.stepOnce()
        assertEquals(GameOverReason.FLAGGED_SELF, sm.telemetry.value.gameOverReason)
        assertEquals(MachineState.IDLE, sm.state.value)
        assertFalse(sm.telemetry.value.autoclickArmed)
        assertFalse(dispatcher.armed.value)
        assertFalse(sm.isAutoplayLocked())
        assertEquals("Game over: Time expired (00:00)", sm.telemetry.value.statusMessage)
        assertTrue(overlay.autoDisarmAlerts.isEmpty())

        // While FLAGGED_SELF, opponent moves must NOT enter WAITING_OPPONENT or DETECTED_MOVE
        tracker.enqueueFen(AFTER_E4_FEN)
        sm.stepOnce()
        assertEquals(MachineState.IDLE, sm.state.value)
        assertEquals(GameOverReason.FLAGGED_SELF, sm.telemetry.value.gameOverReason)
        assertTrue(dispatcher.executedMoves.isEmpty())

        // New game: non-flagged clock + 2 consecutive STARTING_BOARD_FEN frames -> auto-clears cleanly
        sm.setClockSnapshotForTest(ClockSnapshot(myTimeMs = 180_000L, opponentTimeMs = 180_000L))
        tracker.enqueueFen(START_FEN, START_FEN)
        sm.stepOnce() // 1st startpos frame
        assertEquals(GameOverReason.FLAGGED_SELF, sm.telemetry.value.gameOverReason)
        assertEquals(MachineState.IDLE, sm.state.value)

        sm.stepOnce() // 2nd startpos frame -> clears game over!
        assertEquals(GameOverReason.NONE, sm.telemetry.value.gameOverReason)
        assertEquals(MachineState.IDLE, sm.state.value)
        assertEquals("New game detected", sm.telemetry.value.statusMessage)
        assertNull(sm.lastAutoclickedFenForTest())
    }

    @Test
    fun `live ClockDetector zero frames during VERIFYING trigger Game Over with zero retry clicks and zero alerts`() = runTest {
        val clockRegion = ScreenRect(0, 280, 720, 720)
        fun clockFrame(topText: String, bottomText: String): CapturedFrame {
            val buf = ClockDetector.renderSyntheticClockFrame(
                imgWidth = 720,
                imgHeight = 1280,
                boardRect = clockRegion,
                topText = topText,
                bottomText = bottomText,
            )
            return CapturedFrame(buf, 720, 1280, 720 * 4, 4, 1_000L)
        }

        val activeClockFrame = clockFrame(topText = "0:03", bottomText = "0:25")
        val oppFlagFrame1 = clockFrame(topText = "00:00.0", bottomText = "0:25")
        val oppFlagFrame2 = clockFrame(topText = "00:00.0", bottomText = "0:25")

        val frameSrc = FakeFrameSource(persistentFallback = activeClockFrame)
        val tracker = ScriptedTracker().apply {
            enqueueFen(START_FEN, START_FEN, START_FEN, START_FEN, START_FEN)
        }
        val overlay = FakeOverlayController()
        val dispatcher = FakeMoveDispatcher()
        val engine = FakeEnginePort(bestMove = "e2e4")

        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            moveDispatcher = dispatcher,
            enginePort = engine,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
                requireArm = false,
            ),
            initialRegion = clockRegion,
            gateIdleOnFrameChange = false,
            verifyTimeoutMs = 50L,
            verifyPollIntervalMs = 10L,
            verifyInitialSettleMs = 0L,
            maxVerifyRetries = 2,
            monotonicNowMs = { testScheduler.currentTime },
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        sm.stepOnce() // ANALYZING -> CLICKING
        sm.stepOnce() // CLICKING -> VERIFYING
        assertEquals(MachineState.VERIFYING, sm.state.value)
        assertEquals(1, dispatcher.executedMoves.size)

        // Feed 2 opponent 00:00.0 frames during VERIFYING polls
        frameSrc.pushFrame(oppFlagFrame1)
        frameSrc.pushFrame(oppFlagFrame2)
        sm.stepOnce()

        assertEquals(MachineState.IDLE, sm.state.value)
        assertEquals(GameOverReason.FLAGGED_OPPONENT, sm.telemetry.value.gameOverReason)
        assertEquals("Game over: Opponent flagged (00:00)", sm.telemetry.value.statusMessage)
        assertFalse(sm.telemetry.value.autoclickArmed)
        assertFalse(sm.isAutoplayLocked())
        assertEquals(1, dispatcher.executedMoves.size) // 0 retry clicks!
        assertTrue(overlay.autoDisarmAlerts.isEmpty()) // 0 alerts!
    }

    @Test
    fun `terminal board states and analyzing cancellation enter Game Over without alerts and explicit commands clear it`() = runTest {
        val stalemateFen = "7k/5Q2/6K1/8/8/8/8/8 b - - 0 1"
        val insufficientFen = "8/8/8/4k3/8/8/8/4K3 w - - 0 1"

        // 1. Checkmate during blocked ANALYZING cancels analysis without overwriting status message
        val gate = CompletableDeferred<Unit>()
        val overlay = FakeOverlayController()
        val dispatcher = FakeMoveDispatcher(initialArmed = true)
        val engine = FakeEnginePort(bestMove = "e2e4", gate = gate)
        val tracker = ScriptedTracker().apply { enqueueFen(START_FEN) }
        val sm = AnalysisStateMachine(
            frameSource = FakeFrameSource(persistentFallback = solidRgbaFrame()),
            overlayController = overlay,
            moveDispatcher = dispatcher,
            enginePort = engine,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.WHITE_BOTTOM,
                stabilityFrames = 1,
                delaySeconds = 0f,
                requireArm = false,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING (blocked on gate)
        assertEquals(MachineState.ANALYZING, sm.state.value)

        // Checkmate observed on tracker during analysis -> cancels cleanly and enters Game Over
        tracker.forceSyncFen(MATE_FEN)
        sm.stepOnce()
        gate.complete(Unit)

        assertEquals(MachineState.IDLE, sm.state.value)
        assertEquals(GameOverReason.CHECKMATE, sm.telemetry.value.gameOverReason)
        assertEquals("Game over: Checkmate", sm.telemetry.value.statusMessage)
        assertFalse(sm.telemetry.value.autoclickArmed)
        assertTrue(engine.cancelCalls >= 1)
        assertTrue(overlay.autoDisarmAlerts.isEmpty())

        // 2. Resync onto stalemate -> STALEMATE, Resync onto insufficient -> INSUFFICIENT_MATERIAL
        tracker.enqueueFen(stalemateFen)
        sm.resync()
        sm.processPendingCommands()
        assertEquals(GameOverReason.STALEMATE, sm.telemetry.value.gameOverReason)
        assertEquals("Game over: Stalemate", sm.telemetry.value.statusMessage)

        tracker.enqueueFen(insufficientFen)
        sm.resync()
        sm.processPendingCommands()
        assertEquals(GameOverReason.INSUFFICIENT_MATERIAL, sm.telemetry.value.gameOverReason)
        assertEquals("Game over: Insufficient material", sm.telemetry.value.statusMessage)

        // 3. Explicit Resync onto playable position clears gameOverReason
        tracker.enqueueFen(AFTER_E4_FEN)
        sm.resync()
        sm.processPendingCommands()
        assertEquals(GameOverReason.NONE, sm.telemetry.value.gameOverReason)

        // 4. Arming clears FLAGGED_SELF and resets clock so it stays armed cleanly
        sm.setClockSnapshotForTest(ClockSnapshot(myTimeMs = 0L, opponentTimeMs = 15_000L, confirmedFlagReason = GameOverReason.FLAGGED_SELF))
        sm.stepOnce()
        assertEquals(GameOverReason.FLAGGED_SELF, sm.telemetry.value.gameOverReason)
        sm.armAutoclick()
        sm.processPendingCommands()
        assertEquals(GameOverReason.NONE, sm.telemetry.value.gameOverReason)
        assertTrue(sm.telemetry.value.autoclickArmed)

        // 5. applyManualRegion, onCaptureStarted, and stopLoop clear gameOverReason
        sm.setClockSnapshotForTest(ClockSnapshot(myTimeMs = 0L, opponentTimeMs = 15_000L, confirmedFlagReason = GameOverReason.FLAGGED_SELF))
        sm.stepOnce()
        assertEquals(GameOverReason.FLAGGED_SELF, sm.telemetry.value.gameOverReason)
        tracker.enqueueFen(AFTER_E4_FEN)
        sm.applyManualRegion(TEST_REGION)
        sm.processPendingCommands()
        assertEquals(GameOverReason.NONE, sm.telemetry.value.gameOverReason)

        sm.setClockSnapshotForTest(ClockSnapshot(myTimeMs = 0L, opponentTimeMs = 15_000L, confirmedFlagReason = GameOverReason.FLAGGED_SELF))
        sm.stepOnce()
        assertEquals(GameOverReason.FLAGGED_SELF, sm.telemetry.value.gameOverReason)
        sm.onCaptureStarted()
        sm.processPendingCommands()
        assertEquals(GameOverReason.NONE, sm.telemetry.value.gameOverReason)

        sm.setClockSnapshotForTest(ClockSnapshot(myTimeMs = 0L, opponentTimeMs = 15_000L, confirmedFlagReason = GameOverReason.FLAGGED_SELF))
        sm.stepOnce()
        assertEquals(GameOverReason.FLAGGED_SELF, sm.telemetry.value.gameOverReason)
        sm.stopLoop()
        assertEquals(GameOverReason.NONE, sm.telemetry.value.gameOverReason)
    }

    @Test
    fun `ultra bullet timing profile wires 1-frame stability, 0ms delay, 40ms engine, timing dispatch, and poll-0 occupancy fallback`() = runTest {
        val tracker = ScriptedTracker(resolvedOrientation = BoardOrientation.BLACK_BOTTOM).apply {
            enqueueFen(START_FEN)
            lastConfidence = 0.91f
        }
        val dispatcher = FakeMoveDispatcher()
        val engine = FakeEnginePort(bestMove = "e7e5")
        val sm = AnalysisStateMachine(
            frameSource = FakeFrameSource(persistentFallback = solidRgbaFrame()),
            moveDispatcher = dispatcher,
            enginePort = engine,
            trackerPort = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.BLACK_BOTTOM,
                stabilityFrames = 3,
                delaySeconds = 2.0f,
                confidenceThreshold = 0.5f,
                analysisTimeMs = 800L,
                analysisDepth = 16,
                speedProfile = SpeedProfile.AUTO_CLOCK,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            verifyTimeoutMs = 200L,
            verifyPollIntervalMs = 20L,
            verifyInitialSettleMs = 320L,
            monotonicNowMs = { testScheduler.currentTime },
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        sm.setClockSnapshotForTest(ClockSnapshot(myTimeMs = 8_000L, opponentTimeMs = 15_000L))
        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> IDLE (START_FEN is white's turn)
        sm.setAutoclickArmed(true)
        sm.processPendingCommands()

        // Only 1 frame of AFTER_E4_FEN passes stability gate despite stabilityFrames=3 (confidence 0.91 >= 0.90)
        tracker.enqueueFen(AFTER_E4_FEN)
        sm.stepOnce() // IDLE -> WAITING_OPPONENT
        assertEquals(MachineState.WAITING_OPPONENT, sm.state.value)
        sm.stepOnce() // WAITING_OPPONENT -> DETECTED_MOVE
        assertEquals(MachineState.DETECTED_MOVE, sm.state.value)
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        testScheduler.runCurrent()
        assertEquals(40L, engine.lastRequestedTimeLimitMs)
        assertEquals(8, engine.lastRequestedDepth)

        // delaySeconds=2.0f is bypassed (delayTargetMs=0L) -> immediate CLICKING
        val tBeforeAnalyze = testScheduler.currentTime
        sm.stepOnce() // ANALYZING -> CLICKING
        assertEquals(MachineState.CLICKING, sm.state.value)
        assertEquals(tBeforeAnalyze, testScheduler.currentTime)

        // CLICKING passes ULTRA_BULLET ScrambleTimingProfile to MoveDispatcher
        sm.stepOnce() // CLICKING -> VERIFYING
        assertEquals(MachineState.VERIFYING, sm.state.value)
        val passedTiming = dispatcher.timingProfiles.single()
        assertNotNull(passedTiming)
        assertEquals(28L, passedTiming!!.tapDurationMs)
        assertEquals(22L, passedTiming.interTapDelayMs)
        assertEquals(100L, passedTiming.verifyInitialSettleMs)
        assertTrue(passedTiming.allowImmediateOccupancyFallback)

        // VERIFYING uses minOf(320L, 100L) = 100L settle and succeeds at pollIndex=0 on null FEN + occupancy=true!
        tracker.enqueueFen(null)
        tracker.enqueueMovePlayed(true)
        val tBeforeVerify = testScheduler.currentTime
        sm.stepOnce()
        assertEquals(MachineState.IDLE, sm.state.value)
        assertEquals(100L, testScheduler.currentTime - tBeforeVerify)
        assertEquals(AFTER_E4_FEN, sm.lastAutoclickedFenForTest())

        // SpeedProfile.NORMAL overrides <10s clock back to full 800ms / depth 16 and non-scramble timing
        sm.updateConfig { it.copy(speedProfile = SpeedProfile.NORMAL) }
        sm.processPendingCommands()
        val afterE5 = ChessBoard.fromFen(AFTER_E4_FEN).apply { pushUci("e7e5"); pushUci("g1f3") }.fen()
        tracker.enqueueFen(afterE5, afterE5, afterE5)
        sm.stepOnce() // count=1
        assertEquals(MachineState.IDLE, sm.state.value)
        sm.stepOnce() // count=2
        assertEquals(MachineState.IDLE, sm.state.value)
        sm.stepOnce() // count=3 -> WAITING_OPPONENT
        assertEquals(MachineState.WAITING_OPPONENT, sm.state.value)
        engine.bestMove = "b8c6"
        sm.stepOnce() // WAITING_OPPONENT -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        testScheduler.runCurrent()
        assertEquals(800L, engine.lastRequestedTimeLimitMs)
        assertEquals(16, engine.lastRequestedDepth)
    }

    @Test
    fun `autoDetectBoard surfaces secure-blocked warning when captured frame is solid black`() = runTest {
        val overlay = FakeOverlayController()
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame(width = 640, height = 640, fillByte = 0))
        val locator = YoloBoardLocator(
            backend = object : YoloLocatorBackend {
                override val providerName: String = "CPU"
                override fun isAvailable(): Boolean = true
                override fun run(inputTensor: FloatBuffer): YoloRawOutput = YoloRawOutput(FloatArray(5), 1, 5)
                override fun close() = Unit
            },
        )
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            yoloLocator = locator,
            initialConfig = ChessConfig(mode = AppMode.OVERLAY),
        )

        sm.autoDetectBoard()
        sm.processPendingCommands()

        assertEquals(AnalysisStateMachine.CAPTURE_BLOCKED_STATUS, sm.telemetry.value.statusMessage)
        assertEquals(AnalysisStateMachine.CAPTURE_BLOCKED_STATUS, overlay.warnings.lastOrNull())
        assertTrue(sm.logs.value.any { it.contains("BLANK_OR_SECURE_FRAME") || it.contains("blank/black") })
    }

    @Test
    fun `calibrate surfaces secure-blocked warning on blank frames but not on lit frames`() = runTest {
        val overlay = FakeOverlayController()
        val tracker = ScriptedTracker()
        val frameSrc = FakeFrameSource()
        frameSrc.pushFrame(solidRgbaFrame(fillByte = 0))
        frameSrc.pushFrame(solidRgbaFrame(fillByte = 120.toByte()))
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            trackerPort = tracker,
            initialConfig = ChessConfig(mode = AppMode.OVERLAY),
            initialRegion = TEST_REGION,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE on blank frame -> blank/secure warning
        assertEquals(AnalysisStateMachine.CAPTURE_BLOCKED_STATUS, sm.telemetry.value.statusMessage)
        assertEquals(AnalysisStateMachine.CAPTURE_BLOCKED_STATUS, overlay.warnings.lastOrNull())

        sm.stepOnce() // CALIBRATE on lit frame without board -> normal calibrate failure message
        assertFalse(sm.telemetry.value.statusMessage == AnalysisStateMachine.CAPTURE_BLOCKED_STATUS)
    }

    @Test
    fun `autoDetectBoard with valid YOLO initialRead commits immediately without entering CALIBRATE`() = runTest {
        val width = 640
        val height = 640
        val rows = 5
        val cols = 6
        val yoloData = FloatArray(rows * cols).apply {
            this[0 * cols + 0] = 300f
            this[1 * cols + 0] = 300f
            this[2 * cols + 0] = 400f
            this[3 * cols + 0] = 400f
            this[4 * cols + 0] = 0.96f
        }
        val locator = YoloBoardLocator(
            backend = object : YoloLocatorBackend {
                override val providerName: String = "CPU"
                override fun isAvailable(): Boolean = true
                override fun run(inputTensor: FloatBuffer): YoloRawOutput = YoloRawOutput(yoloData, rows, cols)
                override fun close() = Unit
            },
        )
        val boardReader = FenifyBoardReader(FakeBoardReaderBackend(listOf(START_FEN)))
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame(width, height, fillByte = 120.toByte()))
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            boardReader = boardReader,
            yoloLocator = locator,
            initialConfig = ChessConfig(mode = AppMode.OVERLAY, orientation = BoardOrientation.WHITE_BOTTOM),
        )

        sm.autoDetectBoard()
        sm.processPendingCommands()

        assertEquals(MachineState.DETECTED_MOVE, sm.state.value)
        assertEquals(START_FEN, sm.telemetry.value.currentFen)
        assertFalse(sm.logs.value.any { it.contains("IDLE -> CALIBRATE") })
    }

    @Test
    fun `calibrate rejects phantom implausible non-board FEN and non-checkerboard frames`() = runTest {
        val overlay = FakeOverlayController()
        val tracker = ScriptedTracker().apply {
            // 4 white knights + 0 pawns hallucinated from non-board UI
            enqueueFen("8/2N1N3/3N4/5N2/8/Q1K4r/6R1/3nk3 w - - 0 1")
            // Even valid-piece FEN on non-checkerboard split bright/dark UI frame must be rejected
            enqueueFen(START_FEN)
        }
        val nonBoardFrame = CapturedFrame(
            buffer = ByteBuffer.allocateDirect(600 * 600 * 4).apply {
                for (y in 0 until 600) {
                    val v = if (y < 300) 220.toByte() else 10.toByte()
                    for (x in 0 until 600) {
                        val off = (y * 600 + x) * 4
                        put(off, v)
                        put(off + 1, v)
                        put(off + 2, v)
                        put(off + 3, 255.toByte())
                    }
                }
                rewind()
            },
            width = 600,
            height = 600,
            rowStride = 600 * 4,
            pixelStride = 4,
            timestampNs = 1_000L,
        )
        val frameSrc = FakeFrameSource(persistentFallback = nonBoardFrame)
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            trackerPort = tracker,
            initialConfig = ChessConfig(mode = AppMode.OVERLAY),
            initialRegion = TEST_REGION,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // Rejects phantom 4-knight FEN
        assertEquals(MachineState.CALIBRATE, sm.state.value)
        assertNull(sm.telemetry.value.currentFen)
        assertTrue(sm.logs.value.any { it.contains("Rejected phantom calibration") })

        sm.stepOnce() // Rejects non-checkerboard frame even with START_FEN
        assertEquals(MachineState.CALIBRATE, sm.state.value)
        assertNull(sm.telemetry.value.currentFen)
    }

    @Test
    fun `screenshot system packages do not disarm autoclick`() = runTest {
        val dispatcher = FakeMoveDispatcher(initialArmed = true)
        val tracker = ScriptedTracker().apply { enqueueFen(START_FEN) }
        val sm = AnalysisStateMachine(
            frameSource = FakeFrameSource(persistentFallback = solidRgbaFrame()),
            moveDispatcher = dispatcher,
            trackerPort = tracker,
            initialConfig = ChessConfig(mode = AppMode.AUTOCLICK, requireArm = true),
            initialRegion = TEST_REGION,
        )

        sm.armAutoclick()
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)

        sm.onForegroundPackageChanged("org.lichess.mobileapp")
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)

        sm.onForegroundPackageChanged("com.oplus.screenshot")
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)
        assertTrue(dispatcher.armed.value)
        assertEquals(0, dispatcher.emergencyAbortCalls)
    }

    @Test
    fun `verifying confirms landed move on first poll occupancy check without full timeout`() = runTest {
        val dispatcher = FakeMoveDispatcher(initialArmed = true)
        val tracker = ScriptedTracker().apply {
            enqueueFen(START_FEN, START_FEN)
            enqueueMovePlayed(true)
        }
        val engine = FakeEnginePort(bestMove = "e2e4")
        val sm = AnalysisStateMachine(
            frameSource = FakeFrameSource(persistentFallback = solidRgbaFrame()),
            moveDispatcher = dispatcher,
            trackerPort = tracker,
            enginePort = engine,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.WHITE_BOTTOM,
                delaySeconds = 0f,
                requireArm = false,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = false,
            verifyTimeoutMs = 1_500L,
            verifyPollIntervalMs = 150L,
            verifyInitialSettleMs = 320L,
            monotonicNowMs = { testScheduler.currentTime },
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        for (i in 0 until 20) {
            if (sm.state.value == MachineState.CLICKING) break
            sm.stepOnce()
            kotlinx.coroutines.delay(5)
        }
        assertEquals(MachineState.CLICKING, sm.state.value)
        sm.stepOnce() // CLICKING -> VERIFYING
        assertEquals(MachineState.VERIFYING, sm.state.value)

        val tBeforeVerify = testScheduler.currentTime
        sm.stepOnce() // Poll 0 immediately checks occupancy -> IDLE in 320ms without retry or timeout!
        assertEquals(MachineState.IDLE, sm.state.value)
        assertEquals(320L, testScheduler.currentTime - tBeforeVerify)
        assertEquals(1, dispatcher.executedMoves.size)
        assertFalse(sm.isAutoplayLocked())
    }

    private class FakeBoardReaderBackend(
        private val fens: List<String>,
    ) : BoardReaderBackend {
        private val q = ArrayDeque(fens)
        override val providerName: String = "XNNPACK"
        override fun isReady(): Boolean = true
        override fun run(inputTensor: FloatBuffer): FloatArray {
            val fen = if (q.size > 1) q.removeFirst() else q.first()
            val pieces = FenValidator.parseFenPlacement(fen)!!
            val out = FloatArray(64 * 13) { 1e-4f }
            for (r in 0 until 8) {
                for (c in 0 until 8) {
                    val sq = (7 - r) * 8 + c
                    val ch = pieces[r * 8 + c]
                    val clsId = FenifyBoardReader.READER_CLASSES.indexOf(ch)
                    out[sq * 13 + clsId] = 0.99f
                }
            }
            return out
        }
    }

    @Test
    fun `castling verification followed by immediate d6 with dropped f1 transitions cleanly without stall`() = runTest {
        val preCastle = "r1bqkb1r/pppp1ppp/2n2n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQK2R w KQkq - 4 4"
        val postCastle = ChessBoard.fromFen(preCastle).apply { pushUci("e1g1") }.fen()
        val afterD6Real = ChessBoard.fromFen(postCastle).apply { pushUci("d7d6") }.fen()
        val afterD6DroppedF1 = "r1bqkb1r/ppp2ppp/2np1n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQ2K1 w kq - 0 5"

        val reader = FenifyBoardReader(
            FakeBoardReaderBackend(
                listOf(
                    preCastle,
                    preCastle,
                    postCastle,
                    afterD6DroppedF1,
                    afterD6DroppedF1,
                ),
            ),
        )
        val tracker = NeuralBoardTracker(BoardOrientation.AUTO, "w", reader)
        val dispatcher = FakeMoveDispatcher(initialArmed = true)
        val engine = FakeEnginePort(bestMove = "e1g1")
        val preFrame = squarePatchFrame(TEST_REGION, BoardOrientation.WHITE_BOTTOM, setOf("e1", "h1"))
        val postCastleFrame = squarePatchFrame(TEST_REGION, BoardOrientation.WHITE_BOTTOM, setOf("g1", "f1", "d7"))
        val afterD6Frame = squarePatchFrame(TEST_REGION, BoardOrientation.WHITE_BOTTOM, setOf("g1", "f1", "d6"))

        val frameSrc = FakeFrameSource(persistentFallback = afterD6Frame).apply {
            pushFrame(preFrame) // CALIBRATE
            pushFrame(preFrame) // boardMatchesBase in ANALYZING
            pushFrame(postCastleFrame) // VERIFYING e1g1
            pushFrame(afterD6Frame) // IDLE immediate 4... d6 reply
        }

        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            moveDispatcher = dispatcher,
            enginePort = engine,
            boardReader = reader,
            tracker = tracker,
            initialConfig = ChessConfig(
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.AUTO,
                stabilityFrames = 1,
                delaySeconds = 0f,
                requireArm = false,
            ),
            initialRegion = TEST_REGION,
            gateIdleOnFrameChange = true,
            verifyTimeoutMs = 100L,
            verifyPollIntervalMs = 10L,
            verifyInitialSettleMs = 0L,
            monotonicNowMs = { testScheduler.currentTime },
            ioDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher,
        )

        sm.stepOnce() // INIT -> CALIBRATE
        sm.stepOnce() // CALIBRATE -> DETECTED_MOVE
        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        sm.stepOnce() // ANALYZING -> CLICKING
        sm.stepOnce() // CLICKING (e1g1) -> VERIFYING
        assertEquals(MachineState.VERIFYING, sm.state.value)

        sm.stepOnce() // VERIFYING sees postCastle -> IDLE
        assertEquals(MachineState.IDLE, sm.state.value)
        assertEquals(postCastle.split(' ').take(4), sm.telemetry.value.currentFen!!.split(' ').take(4))

        // Next IDLE poll sees 4... d6 (with f1 dropped in raw read) -> immediately matches & queues move 5!
        engine.bestMove = "c2c3"
        sm.stepOnce() // IDLE -> WAITING_OPPONENT
        assertEquals(MachineState.WAITING_OPPONENT, sm.state.value)
        sm.stepOnce() // WAITING_OPPONENT -> DETECTED_MOVE
        assertEquals(MachineState.DETECTED_MOVE, sm.state.value)
        assertEquals(BoardOrientation.WHITE_BOTTOM, sm.telemetry.value.resolvedOrientation)
        assertEquals(afterD6Real.split(' ').take(4), sm.telemetry.value.currentFen!!.split(' ').take(4))

        sm.stepOnce() // DETECTED_MOVE -> ANALYZING
        sm.stepOnce() // ANALYZING -> CLICKING (no stall!)
        assertEquals(MachineState.CLICKING, sm.state.value)
        sm.stepOnce() // CLICKING (c2c3) -> VERIFYING
        assertEquals(MachineState.VERIFYING, sm.state.value)
        assertEquals(listOf("e1g1", "c2c3"), dispatcher.executedMoves.map { it.first })
    }

    @Test
    fun `autoDetectBoard does not apply stale BLACK_BOTTOM orientation on WHITE_BOTTOM Ruy Lopez`() = runTest {
        val width = 640
        val height = 640
        val cols = 6
        val yoloData = FloatArray(5 * cols).apply {
            this[0 * cols + 0] = 320f
            this[1 * cols + 0] = 320f
            this[2 * cols + 0] = 400f
            this[3 * cols + 0] = 400f
            this[4 * cols + 0] = 0.96f
        }
        val locator = YoloBoardLocator(
            backend = object : YoloLocatorBackend {
                override val providerName: String = "CPU"
                override fun isAvailable(): Boolean = true
                override fun run(inputTensor: FloatBuffer): YoloRawOutput = YoloRawOutput(yoloData, 5, cols)
                override fun close() = Unit
            },
        )
        val afterD6MissingF1 = "r1bqkb1r/ppp2ppp/2np1n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQ2K1 w kq - 0 5"
        val invertedBogusFen = "1K2QBNR/PPP1PPPP/2N5/3P4/3p2B1/2n1pn2/ppp2ppp/r1bkqb1r w - - 0 1"
        val boardReader = FenifyBoardReader(FakeBoardReaderBackend(listOf(afterD6MissingF1, invertedBogusFen)))
        val frameSrc = FakeFrameSource(persistentFallback = solidRgbaFrame(width, height, fillByte = 120.toByte()))
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            boardReader = boardReader,
            yoloLocator = locator,
            initialConfig = ChessConfig(mode = AppMode.OVERLAY, orientation = BoardOrientation.BLACK_BOTTOM),
        )

        // Simulate user having stale BLACK_BOTTOM before switching to AUTO and tapping Detect
        assertEquals(BoardOrientation.BLACK_BOTTOM, sm.telemetry.value.resolvedOrientation)
        sm.setOrientation(BoardOrientation.AUTO)
        sm.processPendingCommands()

        sm.autoDetectBoard()
        sm.processPendingCommands()

        assertEquals(BoardOrientation.WHITE_BOTTOM, sm.telemetry.value.resolvedOrientation)
        assertEquals(MachineState.DETECTED_MOVE, sm.state.value)
        assertEquals("w", sm.telemetry.value.currentFen?.split(' ')?.get(1))
        assertFalse(sm.telemetry.value.currentFen.orEmpty().startsWith("1K2QBNR"))
    }

    @Test
    fun `switching from FLAG_SECURE black frame to lit Chrome frame clears capture-blocked warning and detects board`() = runTest {
        val width = 640
        val height = 640
        val cols = 6
        val yoloData = FloatArray(5 * cols).apply {
            this[0 * cols + 0] = 320f
            this[1 * cols + 0] = 320f
            this[2 * cols + 0] = 400f
            this[3 * cols + 0] = 400f
            this[4 * cols + 0] = 0.96f
        }
        var emitValidBox = false
        val locator = YoloBoardLocator(
            backend = object : YoloLocatorBackend {
                override val providerName: String = "CPU"
                override fun isAvailable(): Boolean = true
                override fun run(inputTensor: FloatBuffer): YoloRawOutput =
                    if (emitValidBox) YoloRawOutput(yoloData, 5, cols) else YoloRawOutput(FloatArray(5), 1, 5)
                override fun close() = Unit
            },
        )
        val overlay = FakeOverlayController()
        val boardReader = FenifyBoardReader(FakeBoardReaderBackend(listOf(START_FEN)))
        val frameSrc = FakeFrameSource(persistentFallback = null)
        val sm = AnalysisStateMachine(
            frameSource = frameSrc,
            overlayController = overlay,
            boardReader = boardReader,
            yoloLocator = locator,
            initialConfig = ChessConfig(mode = AppMode.OVERLAY, orientation = BoardOrientation.AUTO),
        )

        // 1. Native Chess.com returns black FLAG_SECURE frame -> CAPTURE_BLOCKED_STATUS warning
        sm.onForegroundPackageChanged("com.chess")
        sm.processPendingCommands()
        frameSrc.pushFrame(solidRgbaFrame(width, height, fillByte = 0))
        sm.autoDetectBoard()
        sm.processPendingCommands()
        assertEquals(AnalysisStateMachine.CAPTURE_BLOCKED_STATUS, sm.telemetry.value.statusMessage)
        assertEquals(AnalysisStateMachine.CAPTURE_BLOCKED_STATUS, overlay.warnings.lastOrNull())

        // 2. Switching to Chrome immediately invalidates cached frame and clears stale warning
        val invBeforeSwitch = frameSrc.invalidateCalls
        sm.onForegroundPackageChanged("com.android.chrome")
        sm.processPendingCommands()
        assertTrue(frameSrc.invalidateCalls > invBeforeSwitch)
        assertNull(overlay.warnings.lastOrNull())
        assertFalse(sm.telemetry.value.statusMessage == AnalysisStateMachine.CAPTURE_BLOCKED_STATUS)

        // 3. If Chrome itself returns a blank frame, it never tells a Chrome user "open Chess.com in Chrome"
        frameSrc.pushFrame(solidRgbaFrame(width, height, fillByte = 0))
        sm.autoDetectBoard()
        sm.processPendingCommands()
        assertEquals(AnalysisStateMachine.CAPTURE_BLOCKED_BROWSER_STATUS, sm.telemetry.value.statusMessage)
        assertEquals(AnalysisStateMachine.CAPTURE_BLOCKED_BROWSER_STATUS, overlay.warnings.lastOrNull())

        // 4. Fresh lit Chrome frame detects board cleanly and clears warning
        emitValidBox = true
        frameSrc.pushFrame(solidRgbaFrame(width, height, fillByte = 120.toByte()))
        sm.autoDetectBoard()
        sm.processPendingCommands()
        assertNull(overlay.warnings.lastOrNull())
        assertEquals(ScreenRect(120, 120, 400, 400), sm.boardRegion.value)
        assertEquals(MachineState.DETECTED_MOVE, sm.state.value)
        assertEquals(START_FEN, sm.telemetry.value.currentFen)
    }
}
