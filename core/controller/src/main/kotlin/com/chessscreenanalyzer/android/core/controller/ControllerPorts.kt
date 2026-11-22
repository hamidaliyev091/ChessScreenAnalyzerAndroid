package com.chessscreenanalyzer.android.core.controller

import com.chessscreenanalyzer.android.core.chess.ChessBoard
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.ClockTurnState
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.PromotionProfile
import com.chessscreenanalyzer.android.core.model.ScrambleTimingProfile
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.engine.StockfishUciClient
import com.chessscreenanalyzer.android.core.vision.FenifyBoardReader
import com.chessscreenanalyzer.android.core.vision.NeuralBoardRead
import com.chessscreenanalyzer.android.core.vision.NeuralBoardTracker
import com.chessscreenanalyzer.android.core.vision.OcclusionStroke
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer

data class CapturedFrame(
    val buffer: ByteBuffer,
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val pixelStride: Int,
    val timestampNs: Long,
    val isBgr: Boolean = false,
    private val releaseAction: (() -> Unit)? = null,
) : AutoCloseable {
    override fun close() {
        releaseAction?.invoke()
    }
}

interface ScreenFrameSource {
    suspend fun acquireLatestFrame(): CapturedFrame?
    suspend fun acquireNextNonNullFrame(timeoutMs: Long = 1000L): CapturedFrame?
    fun invalidateCachedFrame() {}
    val captureBounds: StateFlow<ScreenRect?>
    val singleAppDetected: StateFlow<Boolean>
    val captureActive: StateFlow<Boolean>
}

interface OverlayController {
    fun showBestMove(
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        result: AnalysisResult?,
        orientation: BoardOrientation,
    )

    fun setOrientation(orientation: BoardOrientation)
    fun setWarning(message: String?, region: ScreenRect?)
    fun notifyAutoDisarmAlert(reason: String) {}
    fun flashBoardLocked(region: ScreenRect, durationMs: Long = 1400L)
    fun clearOverlay()
    fun setOverlayVisible(visible: Boolean)
    suspend fun setOverlayTemporarilyHidden(hidden: Boolean, waitSentinelCheck: Boolean = true)
    fun currentOcclusionStrokes(region: ScreenRect): List<OcclusionStroke>
    fun updateDisplayConfig(config: ChessConfig)
    val flagSecureMode: StateFlow<FlagSecureMode>
}

enum class MoveDispatchStatus {
    LANDED_OR_CLICKED,
    PROMOTION_UNRESOLVED,
    ABORTED_OR_DISARMED,
    FAILED,
}

data class MoveDispatchResult(
    val status: MoveDispatchStatus,
    val didClickMove: Boolean,
)

interface MoveDispatcher {
    suspend fun executeMove(
        fromSq: String,
        toSq: String,
        promotion: Char?,
        frameSource: ScreenFrameSource?,
        reader: FenifyBoardReader?,
        preBoardFen: String?,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        profileOverride: PromotionProfile? = null,
        timingProfile: ScrambleTimingProfile? = null,
    ): MoveDispatchResult

    suspend fun clickPromotionSlot(
        toSq: String,
        promotion: Char,
        frameSource: ScreenFrameSource?,
        reader: FenifyBoardReader?,
        preBoardFen: String?,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        profileOverride: PromotionProfile? = null,
    ): Boolean

    val armed: StateFlow<Boolean>
    fun setArmed(armed: Boolean)
    fun emergencyAbort()
    val inferredAppProfile: StateFlow<PromotionProfile?>
}

interface RegionSelectorPort {
    suspend fun selectRegion(): ScreenRect?
}

/**
 * Port abstracting the UCI engine so [AnalysisStateMachine] works directly with
 * [StockfishUciClient] in production and deterministic fakes in JVM unit tests.
 */
interface AnalysisEnginePort {
    val isRunning: Boolean
    val isCrashed: Boolean
    val engineName: String
    suspend fun start()
    suspend fun stop()
    suspend fun restart(): Boolean
    suspend fun applyOptions(config: ChessConfig)
    suspend fun analysePosition(
        fen: String,
        depth: Int? = null,
        timeLimitMs: Long? = null,
        multipv: Int? = null,
        skillLevel: Int? = null,
    ): AnalysisResult?

    fun cancelActiveAnalysis()
}

class StockfishEnginePort(
    private val client: StockfishUciClient,
) : AnalysisEnginePort {
    override val isRunning: Boolean
        get() = client.isRunning

    override val isCrashed: Boolean
        get() = client.isCrashed

    override val engineName: String
        get() = client.engineName

    override suspend fun start() {
        client.start()
    }

    override suspend fun stop() {
        client.stop()
    }

    override suspend fun restart(): Boolean = client.restart()

    override suspend fun applyOptions(config: ChessConfig) {
        client.applyOptions(config)
    }

    override suspend fun analysePosition(
        fen: String,
        depth: Int?,
        timeLimitMs: Long?,
        multipv: Int?,
        skillLevel: Int?,
    ): AnalysisResult? = client.analysePosition(
        fen = fen,
        depth = depth,
        timeLimitMs = timeLimitMs,
        multipv = multipv,
        skillLevel = skillLevel,
    )

    override fun cancelActiveAnalysis() {
        client.cancelActiveAnalysis()
    }
}

/**
 * Port abstracting [NeuralBoardTracker] for [AnalysisStateMachine] unit testing.
 */
interface BoardTrackerPort {
    val calibrated: Boolean
    val lastFen: String?
    val lastConfidence: Float
    val lastSquareConfidences: List<Float>
    val lastLatencyMs: Float
    val resolvedOrientation: BoardOrientation
    val providerShort: String
    val backendLabel: String

    fun setOrientation(orientation: BoardOrientation)
    fun setPreferredTurn(turn: String)
    fun setExpectedPromotion(piece: Char?)
    fun setClockTurnHint(state: ClockTurnState) {}
    fun resetCalibration()
    fun forceSyncFen(fen: String): Boolean = false
    fun currentBoard(): ChessBoard?
    fun inferOrientation(frame: CapturedFrame, region: ScreenRect): BoardOrientation?
    fun detect(frame: CapturedFrame, region: ScreenRect): String?
    fun detectFromRead(read: NeuralBoardRead): String? = null
    fun isMovePlayed(frame: CapturedFrame, region: ScreenRect, fromSq: String, toSq: String): Boolean
    fun isMovePlayedFromLastRead(fromSq: String, toSq: String): Boolean = false
}

class NeuralBoardTrackerPort(
    private val tracker: NeuralBoardTracker,
) : BoardTrackerPort {
    override val calibrated: Boolean
        get() = tracker.calibrated

    override val lastFen: String?
        get() = tracker.lastFen

    override val lastConfidence: Float
        get() = tracker.lastConfidence

    override val lastSquareConfidences: List<Float>
        get() = tracker.lastSquareConfidences

    override val lastLatencyMs: Float
        get() = tracker.lastLatencyMs

    override val resolvedOrientation: BoardOrientation
        get() = tracker.resolvedOrientation

    override val providerShort: String
        get() = tracker.providerShort

    override val backendLabel: String
        get() = tracker.getBackendLabel()

    override fun setOrientation(orientation: BoardOrientation) {
        tracker.setOrientation(orientation)
    }

    override fun setPreferredTurn(turn: String) {
        tracker.setPreferredTurn(turn)
    }

    override fun setExpectedPromotion(piece: Char?) {
        tracker.setExpectedPromotion(piece)
    }

    override fun setClockTurnHint(state: ClockTurnState) {
        tracker.setClockTurnHint(state)
    }

    override fun resetCalibration() {
        tracker.resetCalibration()
    }

    override fun forceSyncFen(fen: String): Boolean = tracker.forceSyncFen(fen)

    override fun currentBoard(): ChessBoard? = tracker.currentBoard()

    override fun inferOrientation(frame: CapturedFrame, region: ScreenRect): BoardOrientation? =
        tracker.inferOrientation(
            rgba = frame.buffer,
            imgWidth = frame.width,
            imgHeight = frame.height,
            rowStride = frame.rowStride,
            pixelStride = frame.pixelStride,
            cropRect = region,
            sourceIsBgr = frame.isBgr,
        )

    override fun detect(frame: CapturedFrame, region: ScreenRect): String? =
        tracker.detect(
            rgba = frame.buffer,
            imgWidth = frame.width,
            imgHeight = frame.height,
            rowStride = frame.rowStride,
            pixelStride = frame.pixelStride,
            cropRect = region,
            sourceIsBgr = frame.isBgr,
        )

    override fun detectFromRead(read: NeuralBoardRead): String? =
        tracker.detectFromRead(read)

    override fun isMovePlayed(
        frame: CapturedFrame,
        region: ScreenRect,
        fromSq: String,
        toSq: String,
    ): Boolean = tracker.isMovePlayed(
        rgba = frame.buffer,
        imgWidth = frame.width,
        imgHeight = frame.height,
        rowStride = frame.rowStride,
        pixelStride = frame.pixelStride,
        cropRect = region,
        fromSq = fromSq,
        toSq = toSq,
        sourceIsBgr = frame.isBgr,
    )

    override fun isMovePlayedFromLastRead(fromSq: String, toSq: String): Boolean =
        tracker.isMovePlayedFromLastRead(fromSq, toSq)
}
