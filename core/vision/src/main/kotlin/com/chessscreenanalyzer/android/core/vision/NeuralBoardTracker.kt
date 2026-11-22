package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.chess.BoardDiffMatcher
import com.chessscreenanalyzer.android.core.chess.ChessBoard
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.chess.Piece
import com.chessscreenanalyzer.android.core.chess.SquareIndex
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ClockTurnState
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer

/**
 * 1:1 port of desktop `NeuralBoardDetector`:
 * - Frame-1 mid-game direct attach via `BoardDiffMatcher.inferCastlingRights`
 * - 1-ply legal move match
 * - Flipped-turn 1-ply auto-correction (`ep = null`), guarded against false same-board flips
 * - Pruned 2-ply legal move match
 * - High-confidence (`mean >= 0.85 && min >= 0.50`) >= 3-frame debounced jump adoption
 */
class NeuralBoardTracker(
    orientation: BoardOrientation = BoardOrientation.AUTO,
    preferredTurn: String = "w",
    private val reader: FenifyBoardReader? = null,
    private val jumpStabilityFrames: Int = 3,
    private val jumpMinMeanConfidence: Float = 0.85f,
) {
    private var configuredOrientation: BoardOrientation = orientation
    var resolvedOrientation: BoardOrientation =
        if (orientation != BoardOrientation.AUTO) orientation else BoardOrientation.WHITE_BOTTOM
        private set

    private var preferredTurn: String = if (preferredTurn == "b") "b" else "w"
    private var board: ChessBoard? = null

    var calibrated: Boolean = false
        private set
    var lastFen: String? = null
        private set
    var lastPieceChars: List<Char?>? = null
        private set
    var lastConfidence: Float = 0f
        private set
    var lastSquareConfidences: List<Float> = List(64) { 0f }
        private set
    var lastLatencyMs: Float = 0f
        private set
    private var expectedPromotion: Char? = null
    private var pendingJumpKey: String? = null
    private var pendingJumpCount: Int = 0
    private var clockTurnHint: ClockTurnState = ClockTurnState.UNKNOWN
    private var turnConfirmedByMove: Boolean = false
    private var pendingFlippedPlacement: String? = null
    private var pendingFlippedCount: Int = 0

    fun setClockTurnHint(state: ClockTurnState) {
        clockTurnHint = state
    }

    val providerShort: String
        get() = reader?.provider.orEmpty()

    fun getBackendLabel(): String {
        val ep = providerShort
        return if (ep.isNotEmpty()) "ONNX · $ep" else "ONNX"
    }

    fun setOrientation(orientation: BoardOrientation) {
        configuredOrientation = orientation
        if (orientation != BoardOrientation.AUTO) {
            resolvedOrientation = orientation
        }
    }

    fun setPreferredTurn(turn: String) {
        if (turn == "w" || turn == "b") {
            preferredTurn = turn
        }
    }

    fun setExpectedPromotion(piece: Char?) {
        expectedPromotion = piece
    }

    fun resetCalibration() {
        board = null
        calibrated = false
        lastFen = null
        lastPieceChars = null
        lastConfidence = 0f
        lastSquareConfidences = List(64) { 0f }
        expectedPromotion = null
        pendingJumpKey = null
        pendingJumpCount = 0
        turnConfirmedByMove = false
        pendingFlippedPlacement = null
        pendingFlippedCount = 0
        if (configuredOrientation != BoardOrientation.AUTO) {
            resolvedOrientation = configuredOrientation
        }
    }

    fun currentBoard(): ChessBoard? = board?.copy()

    fun inferOrientation(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropRect: ScreenRect,
        sourceIsBgr: Boolean = false,
    ): BoardOrientation? {
        val r = reader ?: return null
        val read = r.readBoard(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cropRect = cropRect,
            orientation = BoardOrientation.AUTO,
            fallbackOrientation = resolvedOrientation,
            sourceIsBgr = sourceIsBgr,
        ) ?: return null
        return read.resolvedOrientation
    }

    fun detect(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropRect: ScreenRect,
        sourceIsBgr: Boolean = false,
    ): String? {
        val r = reader ?: return null
        val read = r.readBoard(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cropRect = cropRect,
            orientation = configuredOrientation,
            fallbackOrientation = resolvedOrientation,
            sourceIsBgr = sourceIsBgr,
        )
        return detectFromRead(read)
    }

    fun detectFromRead(read: NeuralBoardRead?): String? {
        if (read == null) return null

        resolvedOrientation = read.resolvedOrientation
        lastConfidence = read.meanConfidence
        lastSquareConfidences = read.squareConfidences
        lastLatencyMs = read.latencyMs

        if (!FenValidator.validatePlacement(read.pieceChars).isValid) {
            return null
        }

        val placement = FenValidator.buildFen(read.pieceChars).substringBefore(' ')

        // Frame 1 direct attach (no move 0-2 restriction)
        val currentBoard = board
        if (currentBoard == null) {
            val initTurn = when (clockTurnHint) {
                ClockTurnState.MY_CLOCK_ACTIVE -> preferredTurn
                ClockTurnState.OPPONENT_CLOCK_ACTIVE -> if (preferredTurn == "w") "b" else "w"
                ClockTurnState.UNKNOWN -> null
            }
            val initBoard = buildInitialBoard(read.pieceChars, initTurn) ?: return null
            board = initBoard
            calibrated = true
            lastPieceChars = read.pieceChars
            lastFen = initBoard.fen()
            pendingJumpKey = null
            pendingJumpCount = 0
            pendingFlippedPlacement = null
            pendingFlippedCount = 0
            turnConfirmedByMove = false
            return lastFen
        }

        // Same placement as tracked board: never flip sideToMove on identical placement
        if (BoardDiffMatcher.placementMatchesBoard(read.pieceChars, currentBoard)) {
            pendingJumpKey = null
            pendingJumpCount = 0
            pendingFlippedPlacement = null
            pendingFlippedCount = 0
            lastPieceChars = read.pieceChars
            return lastFen
        }

        // 1-ply legal move
        val onePly = BoardDiffMatcher.matchOnePly(currentBoard, placement)
        if (onePly != null) {
            turnConfirmedByMove = true
            return commitBoard(onePly, read.pieceChars)
        }

        // Guarded flipped-turn 1-ply auto-correction
        val prefColor = if (preferredTurn == "b") Piece.BLACK else Piece.WHITE
        val clockBlocksFlip = clockTurnHint == ClockTurnState.OPPONENT_CLOCK_ACTIVE &&
            currentBoard.sideToMove != prefColor
        if (!clockBlocksFlip) {
            val flippedTurnBoard = currentBoard.copy().apply {
                sideToMove = Piece.oppositeColor(sideToMove)
                epSquare = SquareIndex.NO_SQUARE
            }
            if (FenValidator.validateBoard(flippedTurnBoard).isValid) {
                val altNext = BoardDiffMatcher.matchOnePly(flippedTurnBoard, placement)
                if (altNext != null) {
                    if (!turnConfirmedByMove) {
                        turnConfirmedByMove = true
                        return commitBoard(altNext, read.pieceChars)
                    }
                    if (placement == pendingFlippedPlacement) {
                        pendingFlippedCount++
                    } else {
                        pendingFlippedPlacement = placement
                        pendingFlippedCount = 1
                    }
                    if (pendingFlippedCount >= 2) {
                        turnConfirmedByMove = true
                        return commitBoard(altNext, read.pieceChars)
                    }
                    return null
                }
            }
        }
        pendingFlippedPlacement = null
        pendingFlippedCount = 0

        // Pruned 2-ply legal move sequence
        val twoPly = BoardDiffMatcher.matchTwoPly(currentBoard, placement)
        if (twoPly != null) {
            turnConfirmedByMove = true
            return commitBoard(twoPly, read.pieceChars)
        }

        // Debounced position jump adoption (>= jumpStabilityFrames consecutive high-confidence frames)
        val highConfJump = read.meanConfidence >= jumpMinMeanConfidence && read.minConfidence >= 0.50f
        if (!highConfJump) {
            pendingJumpKey = null
            pendingJumpCount = 0
            return null
        }

        if (placement == pendingJumpKey) {
            pendingJumpCount++
        } else {
            pendingJumpKey = placement
            pendingJumpCount = 1
        }
        if (pendingJumpCount < jumpStabilityFrames.coerceAtLeast(1)) {
            return null
        }

        val jumpTurn = when (clockTurnHint) {
            ClockTurnState.MY_CLOCK_ACTIVE -> preferredTurn
            ClockTurnState.OPPONENT_CLOCK_ACTIVE -> if (preferredTurn == "w") "b" else "w"
            ClockTurnState.UNKNOWN -> null
        }
        val jumpedBoard = buildInitialBoard(read.pieceChars, jumpTurn) ?: return null
        turnConfirmedByMove = false
        return commitBoard(jumpedBoard, read.pieceChars)
    }

    fun isMovePlayed(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropRect: ScreenRect,
        fromSq: String,
        toSq: String,
        sourceIsBgr: Boolean = false,
    ): Boolean {
        val r = reader ?: return false
        val read = r.readBoard(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cropRect = cropRect,
            orientation = configuredOrientation,
            fallbackOrientation = resolvedOrientation,
            sourceIsBgr = sourceIsBgr,
        )
        return isMovePlayed(read, fromSq, toSq)
    }

    fun isMovePlayed(read: NeuralBoardRead?, fromSq: String, toSq: String): Boolean {
        if (read == null) return false
        val src = try {
            FenValidator.squareToIndex(fromSq)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val dst = try {
            FenValidator.squareToIndex(toSq)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return src in 0 until 64 &&
            dst in 0 until 64 &&
            read.pieceChars[src] == null &&
            read.pieceChars[dst] != null
    }

    fun selfCheck(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropRect: ScreenRect,
        sourceIsBgr: Boolean = false,
    ): Pair<Boolean, String> {
        val r = reader ?: return false to "neural reader unavailable"
        val read = r.readBoard(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cropRect = cropRect,
            orientation = configuredOrientation,
            fallbackOrientation = resolvedOrientation,
            sourceIsBgr = sourceIsBgr,
        )
        return selfCheck(read)
    }

    fun selfCheck(read: NeuralBoardRead?): Pair<Boolean, String> {
        if (read == null) return false to "neural read unavailable"
        val validation = FenValidator.validatePlacement(read.pieceChars)
        return if (validation.isValid) {
            true to ""
        } else {
            false to (validation.error ?: "invalid placement")
        }
    }

    private fun buildInitialBoard(pieceChars: List<Char?>, turnOverride: String? = null): ChessBoard? {
        val placement = FenValidator.buildFen(pieceChars).substringBefore(' ')
        if (placement == ChessBoard.STARTING_BOARD_FEN && (turnOverride == null || turnOverride == "w")) {
            return ChessBoard.startingPosition()
        }
        val castling = BoardDiffMatcher.inferCastlingRights(pieceChars)
        val firstTurn = if (turnOverride == "w" || turnOverride == "b") turnOverride else preferredTurn
        val altTurn = if (firstTurn == "w") "b" else "w"
        for (turn in listOf(firstTurn, altTurn)) {
            val cand = FenValidator.buildFen(pieceChars, turn, castling, "-", 0, 1)
            if (!FenValidator.validate(cand).isValid) continue
            val b = ChessBoard.fromFenOrNull(cand)
            if (b != null) return b
        }
        return null
    }

    private fun commitBoard(next: ChessBoard, pieceChars: List<Char?>): String {
        board = next
        lastPieceChars = pieceChars
        val fen = next.fen()
        lastFen = fen
        expectedPromotion = null
        pendingJumpKey = null
        pendingJumpCount = 0
        pendingFlippedPlacement = null
        pendingFlippedCount = 0
        return fen
    }
}
