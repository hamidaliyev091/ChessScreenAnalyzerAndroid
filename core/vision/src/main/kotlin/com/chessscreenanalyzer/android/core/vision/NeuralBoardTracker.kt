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
    var lastRawRead: NeuralBoardRead? = null
        private set
    private var expectedPromotion: Char? = null
    private var pendingJumpKey: String? = null
    private var pendingJumpCount: Int = 0
    private var clockTurnHint: ClockTurnState = ClockTurnState.UNKNOWN
    private var turnConfirmedByMove: Boolean = false
    private var pendingFlippedPlacement: String? = null
    private var pendingFlippedCount: Int = 0
    private var pendingStartPosCount: Int = 0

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
        lastRawRead = null
        expectedPromotion = null
        pendingJumpKey = null
        pendingJumpCount = 0
        turnConfirmedByMove = false
        pendingFlippedPlacement = null
        pendingFlippedCount = 0
        pendingStartPosCount = 0
        resolvedOrientation = if (configuredOrientation != BoardOrientation.AUTO) {
            configuredOrientation
        } else {
            BoardOrientation.WHITE_BOTTOM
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

        lastRawRead = read
        lastConfidence = read.meanConfidence
        lastSquareConfidences = read.squareConfidences
        lastLatencyMs = read.latencyMs

        if (FenifyBoardReader.isUpsideDownBoardPlacement(read.pieceChars)) {
            return null
        }

        if (!FenValidator.validatePlacement(read.pieceChars).isValid) {
            val currentForInvalid = board
            if (currentForInvalid != null) {
                val prefColor = if (preferredTurn == "b") Piece.BLACK else Piece.WHITE
                val clockBlocksFlip = clockTurnHint == ClockTurnState.OPPONENT_CLOCK_ACTIVE &&
                    currentForInvalid.sideToMove != prefColor
                tryDisambiguateSingleSquareColorByLegalMove(currentForInvalid, read, clockBlocksFlip)?.let {
                    return it
                }
                tryDisambiguateSingleSquareStationaryNoise(currentForInvalid, read, clockBlocksFlip)?.let {
                    return it
                }
            }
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
            resolvedOrientation = read.resolvedOrientation
            board = initBoard
            calibrated = true
            lastPieceChars = read.pieceChars
            lastFen = initBoard.fen()
            pendingJumpKey = null
            pendingJumpCount = 0
            pendingFlippedPlacement = null
            pendingFlippedCount = 0
            pendingStartPosCount = 0
            turnConfirmedByMove = false
            return lastFen
        }

        // Auto-reset cleanly when a fresh game starting position is observed across 2 frames
        if (placement == ChessBoard.STARTING_BOARD_FEN &&
            currentBoard.boardFen() != ChessBoard.STARTING_BOARD_FEN &&
            read.meanConfidence >= 0.80f
        ) {
            pendingStartPosCount++
            if (pendingStartPosCount >= 2) {
                pendingStartPosCount = 0
                turnConfirmedByMove = false
                resolvedOrientation = read.resolvedOrientation
                return commitBoard(ChessBoard.startingPosition(), read.pieceChars)
            }
            return null
        }
        pendingStartPosCount = 0

        // Same placement as tracked board: never flip sideToMove on identical placement
        if (BoardDiffMatcher.placementMatchesBoard(read.pieceChars, currentBoard)) {
            resolvedOrientation = read.resolvedOrientation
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
            resolvedOrientation = read.resolvedOrientation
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
                        resolvedOrientation = read.resolvedOrientation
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
                        resolvedOrientation = read.resolvedOrientation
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
            resolvedOrientation = read.resolvedOrientation
            turnConfirmedByMove = true
            return commitBoard(twoPly, read.pieceChars)
        }

        // Legal-move-first single-square color disambiguation before falling back to a position jump
        tryDisambiguateSingleSquareColorByLegalMove(currentBoard, read, clockBlocksFlip)?.let {
            resolvedOrientation = read.resolvedOrientation
            return it
        }

        // 1-square stationary flicker guard: after ruling out a color-misread capture above,
        // no legal chess move alters only 1 square (prevents dropped stationary pieces like f1 Rook from jumping).
        val diffCount = java.lang.Long.bitCount(BoardDiffMatcher.diffSquareBitboard(currentBoard, read.pieceChars))
        if (diffCount == 1) {
            pendingJumpKey = null
            pendingJumpCount = 0
            pendingFlippedPlacement = null
            pendingFlippedCount = 0
            return lastFen
        }

        // Single-square stationary vision dropout/misclassification tolerance alongside a unique 1-ply move
        tryDisambiguateSingleSquareStationaryNoise(currentBoard, read, clockBlocksFlip)?.let {
            resolvedOrientation = read.resolvedOrientation
            return it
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
            ClockTurnState.UNKNOWN -> inferTurnFromJumpDiff(currentBoard, read.pieceChars)
        }
        val jumpedBoard = buildInitialBoard(
            pieceChars = read.pieceChars,
            turnOverride = jumpTurn,
            fullmoveHint = currentBoard.fullmoveNumber.coerceAtLeast(1),
        ) ?: return null
        resolvedOrientation = read.resolvedOrientation
        turnConfirmedByMove = false
        return commitBoard(jumpedBoard, read.pieceChars)
    }

    fun forceSyncFen(fen: String): Boolean {
        val syncedBoard = ChessBoard.fromFenOrNull(fen) ?: return false
        val pieces = FenValidator.parseFenPlacement(fen) ?: return false
        board = syncedBoard
        calibrated = true
        lastFen = syncedBoard.fen()
        lastPieceChars = pieces
        turnConfirmedByMove = true
        expectedPromotion = null
        pendingJumpKey = null
        pendingJumpCount = 0
        pendingFlippedPlacement = null
        pendingFlippedCount = 0
        pendingStartPosCount = 0
        return true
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
        if (read != null) {
            lastRawRead = read
        }
        return isMovePlayed(read, fromSq, toSq)
    }

    fun isMovePlayedFromLastRead(fromSq: String, toSq: String): Boolean =
        isMovePlayed(lastRawRead, fromSq, toSq)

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

    private fun buildInitialBoard(
        pieceChars: List<Char?>,
        turnOverride: String? = null,
        fullmoveHint: Int = 1,
    ): ChessBoard? {
        val fullmove = fullmoveHint.coerceAtLeast(1)
        val placement = FenValidator.buildFen(pieceChars).substringBefore(' ')
        if (placement == ChessBoard.STARTING_BOARD_FEN &&
            fullmove == 1 &&
            (turnOverride == null || turnOverride == "w")
        ) {
            return ChessBoard.startingPosition()
        }
        val castling = BoardDiffMatcher.inferCastlingRights(pieceChars)
        val firstTurn = if (turnOverride == "w" || turnOverride == "b") turnOverride else preferredTurn
        val altTurn = if (firstTurn == "w") "b" else "w"
        for (turn in listOf(firstTurn, altTurn)) {
            val cand = FenValidator.buildFen(pieceChars, turn, castling, "-", 0, fullmove)
            if (!FenValidator.validate(cand).isValid) continue
            val b = ChessBoard.fromFenOrNull(cand)
            if (b != null) return b
        }
        return null
    }

    private fun tryDisambiguateSingleSquareColorByLegalMove(
        currentBoard: ChessBoard,
        read: NeuralBoardRead,
        clockBlocksFlip: Boolean,
    ): String? {
        val raw = read.pieceChars
        if (raw.size != 64) return null

        val wkCount = raw.count { it == 'K' }
        val bkCount = raw.count { it == 'k' }
        val candidates = LinkedHashSet<Int>()

        fun isEligible(fenIdx: Int): Boolean {
            val ch = raw[fenIdx] ?: return false
            if (ch == 'K' && wkCount <= 1) return false
            if (ch == 'k' && bkCount <= 1) return false
            return true
        }

        fun differsFromCurrent(fenIdx: Int): Boolean {
            val curChar = Piece.toChar(currentBoard.pieceAt(SquareIndex.fromFenIndex(fenIdx)))
            return curChar != raw[fenIdx]
        }

        // 1. Ambiguous squares that differ from currentBoard or hold a Queen
        for (sqIdx in read.ambiguousColorSquares) {
            if (sqIdx in 0 until 64 && isEligible(sqIdx)) {
                val ch = raw[sqIdx]
                if (differsFromCurrent(sqIdx) || ch == 'Q' || ch == 'q') {
                    candidates.add(sqIdx)
                }
            }
        }
        // 2. Any other occupied square that differs from currentBoard
        for (sqIdx in 0 until 64) {
            if (isEligible(sqIdx) && differsFromCurrent(sqIdx)) {
                candidates.add(sqIdx)
            }
        }
        // 3. Any square holding a Queen
        for (sqIdx in 0 until 64) {
            val ch = raw[sqIdx]
            if (isEligible(sqIdx) && (ch == 'Q' || ch == 'q')) {
                candidates.add(sqIdx)
            }
        }

        if (candidates.isEmpty()) return null

        // Pass 1: 1-ply legal move
        for (sqIdx in candidates) {
            val mutated = raw.toMutableList()
            mutated[sqIdx] = PieceColorVerifier.flipCase(mutated[sqIdx]!!)
            if (!FenValidator.validatePlacement(mutated).isValid) continue
            val mutatedPlacement = FenValidator.buildFen(mutated).substringBefore(' ')
            val onePly = BoardDiffMatcher.matchOnePly(currentBoard, mutatedPlacement)
            if (onePly != null) {
                turnConfirmedByMove = true
                return commitBoard(onePly, mutated)
            }
        }

        // Pass 2: Flipped-turn 1-ply (only when turn wasn't yet confirmed and clock allows)
        if (!clockBlocksFlip && !turnConfirmedByMove) {
            val flippedTurnBoard = currentBoard.copy().apply {
                sideToMove = Piece.oppositeColor(sideToMove)
                epSquare = SquareIndex.NO_SQUARE
            }
            if (FenValidator.validateBoard(flippedTurnBoard).isValid) {
                for (sqIdx in candidates) {
                    val mutated = raw.toMutableList()
                    mutated[sqIdx] = PieceColorVerifier.flipCase(mutated[sqIdx]!!)
                    if (!FenValidator.validatePlacement(mutated).isValid) continue
                    val mutatedPlacement = FenValidator.buildFen(mutated).substringBefore(' ')
                    val altNext = BoardDiffMatcher.matchOnePly(flippedTurnBoard, mutatedPlacement)
                    if (altNext != null) {
                        turnConfirmedByMove = true
                        return commitBoard(altNext, mutated)
                    }
                }
            }
        }

        // Pass 3: 2-ply legal move sequence
        for (sqIdx in candidates) {
            val mutated = raw.toMutableList()
            mutated[sqIdx] = PieceColorVerifier.flipCase(mutated[sqIdx]!!)
            if (!FenValidator.validatePlacement(mutated).isValid) continue
            val mutatedPlacement = FenValidator.buildFen(mutated).substringBefore(' ')
            val twoPly = BoardDiffMatcher.matchTwoPly(currentBoard, mutatedPlacement)
            if (twoPly != null) {
                turnConfirmedByMove = true
                return commitBoard(twoPly, mutated)
            }
        }

        return null
    }

    private fun tryDisambiguateSingleSquareStationaryNoise(
        currentBoard: ChessBoard,
        read: NeuralBoardRead,
        clockBlocksFlip: Boolean,
    ): String? {
        val raw = read.pieceChars
        if (raw.size != 64 || read.meanConfidence < 0.70f) return null

        fun findUniqueOnePlyWithSingleStationaryMismatch(base: ChessBoard): ChessBoard? {
            val cand = base.copy()
            val moves = cand.legalMoves()
            var matchedBoard: ChessBoard? = null
            var matchCount = 0

            for (mv in moves) {
                cand.push(mv)
                var mismatchCount = 0
                var mismatchSq = -1
                for (fenIdx in 0 until 64) {
                    val sq = SquareIndex.fromFenIndex(fenIdx)
                    val expectedChar = Piece.toChar(cand.pieceAt(sq))
                    if (expectedChar != raw[fenIdx]) {
                        mismatchCount++
                        mismatchSq = sq
                        if (mismatchCount > 1) break
                    }
                }
                if (mismatchCount == 1 && mismatchSq >= 0) {
                    val beforePiece = base.pieceAt(mismatchSq)
                    val afterPiece = cand.pieceAt(mismatchSq)
                    if (beforePiece != Piece.NONE &&
                        beforePiece == afterPiece &&
                        mismatchSq != mv.from &&
                        mismatchSq != mv.to
                    ) {
                        matchCount++
                        if (matchCount > 1) {
                            cand.pop()
                            return null
                        }
                        matchedBoard = cand.copy()
                    }
                }
                cand.pop()
            }
            return if (matchCount == 1) matchedBoard else null
        }

        val onePlyMatched = findUniqueOnePlyWithSingleStationaryMismatch(currentBoard)
        if (onePlyMatched != null) {
            turnConfirmedByMove = true
            return commitBoard(onePlyMatched, onePlyMatched.pieceChars())
        }

        if (!clockBlocksFlip && !turnConfirmedByMove) {
            val flippedTurnBoard = currentBoard.copy().apply {
                sideToMove = Piece.oppositeColor(sideToMove)
                epSquare = SquareIndex.NO_SQUARE
            }
            if (FenValidator.validateBoard(flippedTurnBoard).isValid) {
                val altNext = findUniqueOnePlyWithSingleStationaryMismatch(flippedTurnBoard)
                if (altNext != null) {
                    turnConfirmedByMove = true
                    return commitBoard(altNext, altNext.pieceChars())
                }
            }
        }

        return null
    }

    private fun inferTurnFromJumpDiff(
        prevBoard: ChessBoard,
        newPieces: List<Char?>,
    ): String? {
        if (newPieces.size != 64) return null
        var whiteLeft = 0
        var whiteArrived = 0
        var blackLeft = 0
        var blackArrived = 0
        for (fenIdx in 0 until 64) {
            val prevCh = Piece.toChar(prevBoard.pieceAt(SquareIndex.fromFenIndex(fenIdx)))
            val newCh = newPieces[fenIdx]
            if (prevCh == newCh) continue
            if (prevCh != null) {
                if (prevCh.isUpperCase()) whiteLeft++ else blackLeft++
            }
            if (newCh != null) {
                if (newCh.isUpperCase()) whiteArrived++ else blackArrived++
            }
        }
        return when {
            blackArrived >= 1 && whiteArrived == 0 && (blackLeft >= 1 || whiteLeft >= 1) -> "w"
            whiteArrived >= 1 && blackArrived == 0 && (whiteLeft >= 1 || blackLeft >= 1) -> "b"
            whiteArrived > 0 && blackArrived > 0 -> preferredTurn
            else -> null
        }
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
