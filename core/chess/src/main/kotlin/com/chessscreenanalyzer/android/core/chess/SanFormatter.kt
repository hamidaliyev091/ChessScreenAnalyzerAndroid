package com.chessscreenanalyzer.android.core.chess

/** Standard Algebraic Notation (SAN) formatter matching python-chess semantics. */
object SanFormatter {
    fun format(board: ChessBoard, move: Move): String {
        if (move.isNull) return "--"

        val from = move.from
        val to = move.to
        val piece = board.pieceAt(from)
        val pieceType = Piece.typeOf(piece)
        require(pieceType != Piece.NONE) { "No piece on ${SquareIndex.name(from)} for move ${move.toUci()}" }

        val resolvedMove = resolveFlags(board, move, pieceType)
        val sb = StringBuilder(8)

        if (resolvedMove.isKingsideCastle) {
            sb.append("O-O")
        } else if (resolvedMove.isQueensideCastle) {
            sb.append("O-O-O")
        } else {
            val capture = resolvedMove.isCapture
            if (pieceType == Piece.PAWN) {
                if (capture) {
                    sb.append('a' + SquareIndex.fileOf(from))
                    sb.append('x')
                }
                sb.append(SquareIndex.name(to))
                if (resolvedMove.isPromotion) {
                    sb.append('=').append(Piece.typeToUpperChar(resolvedMove.promo))
                }
            } else {
                sb.append(Piece.typeToUpperChar(pieceType))

                // Disambiguation across other legal moves of the same piece type to `to`
                val legal = MoveList(128)
                MoveGenerator.generateLegalMoves(board, legal)
                var others = 0L
                for (i in 0 until legal.size) {
                    val cand = legal[i]
                    if (cand.to == to &&
                        cand.from != from &&
                        Piece.typeOf(board.pieceAt(cand.from)) == pieceType
                    ) {
                        others = others or SquareIndex.bit(cand.from)
                    }
                }
                if (others != 0L) {
                    val sameRank = (others and SquareIndex.RANK_MASKS[SquareIndex.rankOf(from)]) != 0L
                    val sameFile = (others and SquareIndex.FILE_MASKS[SquareIndex.fileOf(from)]) != 0L
                    val needFile = sameRank || !sameFile
                    val needRank = sameFile
                    if (needFile) sb.append('a' + SquareIndex.fileOf(from))
                    if (needRank) sb.append('1' + SquareIndex.rankOf(from))
                }

                if (capture) sb.append('x')
                sb.append(SquareIndex.name(to))
            }
        }

        board.push(resolvedMove)
        try {
            if (board.isInCheck()) {
                sb.append(if (board.hasAnyLegalMove()) '+' else '#')
            }
        } finally {
            board.pop()
        }

        return sb.toString()
    }

    fun formatUci(board: ChessBoard, uci: String): String? {
        val parsed = Move.fromUci(uci) ?: return null
        val legal = MoveList(128)
        MoveGenerator.generateLegalMoves(board, legal)
        for (i in 0 until legal.size) {
            val m = legal[i]
            if (m.from == parsed.from && m.to == parsed.to && m.promo == parsed.promo) {
                return format(board, m)
            }
        }
        return null
    }

    private fun resolveFlags(board: ChessBoard, move: Move, pieceType: Int): Move {
        if (move.flags != 0) return move
        val from = move.from
        val to = move.to
        var flags = Move.FLAG_NONE
        if (pieceType == Piece.KING) {
            val df = SquareIndex.fileOf(to) - SquareIndex.fileOf(from)
            if (df == 2) return Move.create(from, to, move.promo, Move.FLAG_CASTLE_K)
            if (df == -2) return Move.create(from, to, move.promo, Move.FLAG_CASTLE_Q)
        }
        if (board.pieceAt(to) != Piece.NONE) {
            flags = flags or Move.FLAG_CAPTURE
        } else if (pieceType == Piece.PAWN) {
            val df = SquareIndex.fileOf(to) - SquareIndex.fileOf(from)
            val dr = SquareIndex.rankOf(to) - SquareIndex.rankOf(from)
            if (df != 0 && to == board.epSquare) {
                flags = flags or Move.FLAG_CAPTURE or Move.FLAG_EN_PASSANT
            } else if (kotlin.math.abs(dr) == 2) {
                flags = flags or Move.FLAG_DOUBLE_PUSH
            }
        }
        return Move.create(from, to, move.promo, flags)
    }
}
