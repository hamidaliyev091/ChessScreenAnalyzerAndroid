package com.chessscreenanalyzer.android.core.chess

data class FenValidation(
    val isValid: Boolean,
    val error: String? = null,
)

/**
 * Strict FEN parser, structural validator, and builder matching desktop `fen_builder.py`
 * and `python-chess` `Board.is_valid()` contracts.
 */
object FenValidator {
    fun validate(fen: String): FenValidation {
        val board = try {
            ChessBoard.fromFen(fen)
        } catch (exc: IllegalArgumentException) {
            return FenValidation(false, exc.message ?: "Invalid FEN syntax")
        }
        return validateBoard(board)
    }

    fun validateBoard(board: ChessBoard): FenValidation {
        if (board.occupied == 0L) {
            return FenValidation(false, "Empty board")
        }

        val wKingSq = board.kingSquare(Piece.WHITE)
        val bKingSq = board.kingSquare(Piece.BLACK)
        if (wKingSq == SquareIndex.NO_SQUARE || bKingSq == SquareIndex.NO_SQUARE) {
            return FenValidation(false, "Missing king")
        }

        val wKings = java.lang.Long.bitCount(board.pieces(Piece.WHITE, Piece.KING))
        val bKings = java.lang.Long.bitCount(board.pieces(Piece.BLACK, Piece.KING))
        if (wKings != 1 || bKings != 1) {
            return FenValidation(false, "Invalid king count (W=$wKings, B=$bKings)")
        }

        val whiteCount = java.lang.Long.bitCount(board.byColor[Piece.WHITE])
        val blackCount = java.lang.Long.bitCount(board.byColor[Piece.BLACK])
        if (whiteCount > 16 || blackCount > 16) {
            return FenValidation(false, "Too many pieces for one side (W=$whiteCount, B=$blackCount)")
        }
        if (whiteCount + blackCount > 32) {
            return FenValidation(false, "Too many pieces: ${whiteCount + blackCount}")
        }

        val whitePawns = java.lang.Long.bitCount(board.pieces(Piece.WHITE, Piece.PAWN))
        val blackPawns = java.lang.Long.bitCount(board.pieces(Piece.BLACK, Piece.PAWN))
        if (whitePawns > 8 || blackPawns > 8) {
            return FenValidation(false, "Too many pawns (W=$whitePawns, B=$blackPawns)")
        }

        if ((board.byType[Piece.PAWN] and SquareIndex.BACK_RANKS) != 0L) {
            return FenValidation(false, "Pawn on back rank")
        }

        if (board.castlingRights != board.cleanCastlingRights()) {
            return FenValidation(false, "Bad castling rights")
        }

        val validEp = board.validEpSquare()
        if (board.epSquare != validEp) {
            return FenValidation(false, "Invalid en passant square")
        }

        val oppColor = Piece.oppositeColor(board.sideToMove)
        if (board.isInCheck(oppColor)) {
            return FenValidation(false, "Opponent king is in check")
        }

        val checkers = board.checkersMask(board.sideToMove)
        val checkerCount = java.lang.Long.bitCount(checkers)
        if (checkerCount > 2) {
            return FenValidation(false, "Too many checkers ($checkerCount)")
        }

        if (checkers != 0L) {
            val ourKingSq = board.kingSquare(board.sideToMove)
            val ourKingBit = SquareIndex.bit(ourKingSq)
            if (validEp != SquareIndex.NO_SQUARE) {
                val pushedTo = validEp xor 8
                val pushedFrom = if (board.sideToMove == Piece.WHITE) validEp + 8 else validEp - 8
                val occBefore = (board.occupied and SquareIndex.bit(pushedTo).inv()) or SquareIndex.bit(pushedFrom)
                val checkerSq = 63 - java.lang.Long.numberOfLeadingZeros(checkers)
                if (checkerCount > 1 || (checkerSq != pushedTo && board.isAttacked(ourKingSq, oppColor, occBefore))) {
                    return FenValidation(false, "Impossible check with en passant square")
                }
            } else if (checkerCount == 2) {
                val c1 = java.lang.Long.numberOfTrailingZeros(checkers)
                val c2 = 63 - java.lang.Long.numberOfLeadingZeros(checkers)
                if ((BitboardAttacks.line(c1, c2) and ourKingBit) != 0L) {
                    return FenValidation(false, "Impossible aligned double check")
                }
            }
        }

        return FenValidation(true, null)
    }

    /** Validate 64-element FEN-order piece placement (a8=0 .. h1=63) matching `validate_neural_placement`. */
    fun validatePlacement(pieceChars: List<Char?>): FenValidation {
        if (pieceChars.size != 64) {
            return FenValidation(false, "Expected 64 squares, got ${pieceChars.size}")
        }
        var wk = 0
        var bk = 0
        var wc = 0
        var bc = 0
        var wp = 0
        var bp = 0

        for (i in 0 until 64) {
            val ch = pieceChars[i] ?: continue
            val p = Piece.fromChar(ch)
            if (p <= 0) {
                return FenValidation(false, "Invalid piece char '$ch' at index $i")
            }
            if (Piece.isWhite(p)) wc++ else bc++
            when (ch) {
                'K' -> wk++
                'k' -> bk++
                'P' -> {
                    wp++
                    if (i < 8 || i >= 56) return FenValidation(false, "Pawn on back rank")
                }
                'p' -> {
                    bp++
                    if (i < 8 || i >= 56) return FenValidation(false, "Pawn on back rank")
                }
            }
        }

        if (wk != 1 || bk != 1) {
            return FenValidation(false, "Invalid king count (W=$wk, B=$bk)")
        }
        if (wc > 16 || bc > 16) {
            return FenValidation(false, "Too many pieces (W=$wc, B=$bc)")
        }
        if (wp > 8 || bp > 8) {
            return FenValidation(false, "Too many pawns (W=$wp, B=$bp)")
        }
        return FenValidation(true, null)
    }

    /** Build a 6-field FEN string from 64 piece characters in FEN order (a8=0 .. h1=63). */
    fun buildFen(
        pieceChars: List<Char?>,
        sideToMove: String = "w",
        castling: String = "KQkq",
        ep: String = "-",
        halfmove: Int = 0,
        fullmove: Int = 1,
    ): String {
        require(pieceChars.size == 64) { "pieceChars must have length 64, got ${pieceChars.size}" }
        val sb = StringBuilder(80)
        for (row in 0 until 8) {
            var emptyCount = 0
            for (col in 0 until 8) {
                val p = pieceChars[row * 8 + col]
                if (p == null) {
                    emptyCount++
                } else {
                    if (emptyCount > 0) {
                        sb.append(emptyCount)
                        emptyCount = 0
                    }
                    sb.append(p)
                }
            }
            if (emptyCount > 0) sb.append(emptyCount)
            if (row < 7) sb.append('/')
        }
        val stm = if (sideToMove == "w" || sideToMove == "b") sideToMove else "w"
        val cast = castling.ifEmpty { "-" }
        val epVal = ep.ifEmpty { "-" }
        val hm = maxOf(0, halfmove)
        val fm = maxOf(1, fullmove)
        sb.append(' ').append(stm)
            .append(' ').append(cast)
            .append(' ').append(epVal)
            .append(' ').append(hm)
            .append(' ').append(fm)
        return sb.toString()
    }

    /** Parse the piece-placement field of [fen] into 64 elements in FEN order (a8=0 .. h1=63). */
    fun parseFenPlacement(fen: String): List<Char?>? {
        if (fen.isBlank()) return null
        val placement = fen.trim().split(Regex("\\s+")).firstOrNull() ?: return null
        val ranks = placement.split('/')
        if (ranks.size != 8) return null
        val out = ArrayList<Char?>(64)
        for (rankStr in ranks) {
            var rowLen = 0
            for (ch in rankStr) {
                if (ch in '1'..'8') {
                    val n = ch - '0'
                    repeat(n) { out.add(null) }
                    rowLen += n
                } else if (Piece.fromChar(ch) > 0) {
                    out.add(ch)
                    rowLen++
                } else {
                    return null
                }
            }
            if (rowLen != 8) return null
        }
        return if (out.size == 64) out else null
    }

    /** Convert FEN board index (a8=0 .. h1=63) to algebraic square name. */
    fun indexToSquare(idx: Int): String {
        require(idx in 0 until 64) { "Board index out of range: $idx" }
        return SquareIndex.name(SquareIndex.fromFenIndex(idx))
    }

    /** Convert algebraic square name (e.g. "e4") to FEN board index (a8=0 .. h1=63). */
    fun squareToIndex(name: String): Int =
        SquareIndex.toFenIndex(SquareIndex.parseOrThrow(name))

    fun isLegalMove(fen: String, uciMove: String): Boolean {
        val validation = validate(fen)
        if (!validation.isValid) return false
        val parsed = Move.fromUci(uciMove) ?: return false
        val board = ChessBoard.fromFenOrNull(fen) ?: return false
        val moves = MoveList(128)
        MoveGenerator.generateLegalMoves(board, moves)
        for (i in 0 until moves.size) {
            val m = moves[i]
            if (m.from == parsed.from && m.to == parsed.to && m.promo == parsed.promo) {
                return true
            }
        }
        return false
    }
}
