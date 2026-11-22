package com.chessscreenanalyzer.android.core.chess

/**
 * Matches observed board placements against legal 1-ply, 2-ply, and promotion transitions.
 * Port of desktop `NeuralBoardDetector` diff helpers and `Click` promotion pre-checks.
 */
object BoardDiffMatcher {
    /** Infer castling rights string from FEN-order piece characters (a8=0 .. h1=63). */
    fun inferCastlingRights(pieceChars: List<Char?>): String {
        if (pieceChars.size != 64) return "-"
        val sb = StringBuilder(4)
        if (pieceChars[60] == 'K') {
            if (pieceChars[63] == 'R') sb.append('K')
            if (pieceChars[56] == 'R') sb.append('Q')
        }
        if (pieceChars[4] == 'k') {
            if (pieceChars[7] == 'r') sb.append('k')
            if (pieceChars[0] == 'r') sb.append('q')
        }
        return if (sb.isEmpty()) "-" else sb.toString()
    }

    fun placementMatchesBoard(pieceChars: List<Char?>, board: ChessBoard): Boolean {
        if (pieceChars.size != 64) return false
        for (fenIdx in 0 until 64) {
            val ch = pieceChars[fenIdx]
            val p = board.pieceAt(SquareIndex.fromFenIndex(fenIdx))
            val cur = Piece.toChar(p)
            if (cur != ch) return false
        }
        return true
    }

    /** Bitmask (LERF square bits) of squares that differ between [board] and [targetBoardFen]. */
    fun diffSquareBitboard(board: ChessBoard, targetBoardFen: String): Long {
        val targetMailbox = IntArray(64)
        if (!parsePlacementToMailbox(targetBoardFen, targetMailbox)) return 0L
        var diff = 0L
        for (sq in 0 until 64) {
            if (board.mailbox[sq] != targetMailbox[sq]) {
                diff = diff or SquareIndex.bit(sq)
            }
        }
        return diff
    }

    fun diffSquareBitboard(board: ChessBoard, pieceChars: List<Char?>): Long {
        if (pieceChars.size != 64) return 0L
        var diff = 0L
        for (fenIdx in 0 until 64) {
            val sq = SquareIndex.fromFenIndex(fenIdx)
            val targetP = pieceChars[fenIdx]?.let { Piece.fromChar(it) } ?: Piece.NONE
            if (targetP < 0) return 0L
            if (board.mailbox[sq] != targetP) {
                diff = diff or SquareIndex.bit(sq)
            }
        }
        return diff
    }

    fun matchOnePly(board: ChessBoard, targetBoardFen: String): ChessBoard? =
        matchOnePlyWithMove(board, targetBoardFen)?.first

    fun matchOnePlyWithMove(board: ChessBoard, targetBoardFen: String): Pair<ChessBoard, Move>? {
        val target = parseTargetPlacement(targetBoardFen) ?: return null
        val cand = board.copy()
        val moves = MoveList(128)
        MoveGenerator.generateLegalMoves(cand, moves)
        for (i in 0 until moves.size) {
            val mv = moves[i]
            cand.push(mv)
            if (cand.matchesBitboards(target.byType, target.whiteOcc, target.blackOcc)) {
                return cand to mv
            }
            cand.pop()
        }
        return null
    }

    /**
     * Find a legal 2-ply move sequence from [board] producing [targetBoardFen].
     * Allows up to 8 changed squares (covering double castling `e1c1 + e8g8`).
     */
    fun matchTwoPly(
        board: ChessBoard,
        targetBoardFen: String,
        changedCount: Int = -1,
    ): ChessBoard? = matchTwoPlyWithMoves(board, targetBoardFen, changedCount)?.first

    fun matchTwoPlyWithMoves(
        board: ChessBoard,
        targetBoardFen: String,
        changedCount: Int = -1,
    ): Pair<ChessBoard, List<Move>>? {
        if (changedCount >= 0 && (changedCount == 0 || changedCount > 8)) return null
        val target = parseTargetPlacement(targetBoardFen) ?: return null

        var changedMask = 0L
        for (sq in 0 until 64) {
            if (board.mailbox[sq] != target.mailbox[sq]) {
                changedMask = changedMask or SquareIndex.bit(sq)
            }
        }
        val actualChanged = java.lang.Long.bitCount(changedMask)
        if (actualChanged == 0 || actualChanged > 8) return null

        val root = board.copy()
        val moves1 = MoveList(128)
        val moves2 = MoveList(128)
        MoveGenerator.generateLegalMoves(root, moves1)

        for (i in 0 until moves1.size) {
            val mv1 = moves1[i]
            val from1Bit = SquareIndex.bit(mv1.from)
            val to1Bit = SquareIndex.bit(mv1.to)
            if ((changedMask and (from1Bit or to1Bit)) == 0L && !mv1.isCastling) {
                continue
            }
            root.push(mv1)
            MoveGenerator.generateLegalMoves(root, moves2)
            for (j in 0 until moves2.size) {
                val mv2 = moves2[j]
                val from2Bit = SquareIndex.bit(mv2.from)
                val to2Bit = SquareIndex.bit(mv2.to)
                if ((changedMask and (from2Bit or to2Bit)) == 0L &&
                    (changedMask and from1Bit) == 0L &&
                    !mv2.isCastling
                ) {
                    continue
                }
                root.push(mv2)
                if (root.matchesBitboards(target.byType, target.whiteOcc, target.blackOcc)) {
                    return root to listOf(mv1, mv2)
                }
                root.pop()
            }
            root.pop()
        }
        return null
    }

    /**
     * Check if [targetBoardFen] matches a completed 1-ply promotion from [fromSq] -> [toSq]
     * (including Auto-Queen forcing 'q') or a 2-ply promotion + immediate opponent reply.
     */
    fun matchPromotionMove(
        board: ChessBoard,
        fromSq: String,
        toSq: String,
        targetBoardFen: String,
    ): ChessBoard? {
        val src = SquareIndex.parse(fromSq)
        val dst = SquareIndex.parse(toSq)
        if (src == SquareIndex.NO_SQUARE || dst == SquareIndex.NO_SQUARE) return null
        return matchPromotionMove(board, src, dst, targetBoardFen)
    }

    fun matchPromotionMove(
        board: ChessBoard,
        fromSq: Int,
        toSq: Int,
        targetBoardFen: String,
    ): ChessBoard? {
        val target = parseTargetPlacement(targetBoardFen) ?: return null
        val cand = board.copy()
        val moves1 = MoveList(128)
        MoveGenerator.generateLegalMoves(cand, moves1)

        val promoMoves = ArrayList<Move>(4)
        for (i in 0 until moves1.size) {
            val mv = moves1[i]
            if (mv.from == fromSq && mv.to == toSq && mv.isPromotion) {
                promoMoves.add(mv)
            }
        }
        if (promoMoves.isEmpty()) return null

        // 1-ply promotion completion
        for (mv in promoMoves) {
            cand.push(mv)
            if (cand.matchesBitboards(target.byType, target.whiteOcc, target.blackOcc)) {
                return cand
            }
            cand.pop()
        }

        // 2-ply promotion + fast opponent reply
        val moves2 = MoveList(128)
        for (mv1 in promoMoves) {
            cand.push(mv1)
            MoveGenerator.generateLegalMoves(cand, moves2)
            for (j in 0 until moves2.size) {
                val mv2 = moves2[j]
                cand.push(mv2)
                if (cand.matchesBitboards(target.byType, target.whiteOcc, target.blackOcc)) {
                    return cand
                }
                cand.pop()
            }
            cand.pop()
        }
        return null
    }

    /** Find the unique legal move from [prevFen] whose placement matches [currFen] (preferring Queen promo). */
    fun inferMoveBetweenFens(prevFen: String, currFen: String): Move? {
        val board = ChessBoard.fromFenOrNull(prevFen) ?: return null
        val currPlacement = currFen.trim().split(Regex("\\s+")).firstOrNull() ?: return null
        val target = parseTargetPlacement(currPlacement) ?: return null

        val cand = board.copy()
        val moves = MoveList(128)
        MoveGenerator.generateLegalMoves(cand, moves)

        var firstMatch: Move? = null
        var matchCount = 0
        for (i in 0 until moves.size) {
            val mv = moves[i]
            cand.push(mv)
            val matched = cand.matchesBitboards(target.byType, target.whiteOcc, target.blackOcc)
            cand.pop()
            if (matched) {
                if (matchCount == 0) firstMatch = mv
                matchCount++
                if (mv.promo == Piece.QUEEN) return mv
            }
        }
        return if (matchCount >= 1) firstMatch else null
    }

    private class ParsedPlacement(
        val mailbox: IntArray,
        val byType: LongArray,
        val whiteOcc: Long,
        val blackOcc: Long,
    )

    private fun parsePlacementToMailbox(boardFen: String, outMailbox: IntArray): Boolean {
        val placement = boardFen.trim().split(Regex("\\s+")).firstOrNull() ?: return false
        val ranks = placement.split('/')
        if (ranks.size != 8) return false
        for (r in 0..7) {
            val rankStr = ranks[r]
            var file = 0
            for (ch in rankStr) {
                if (ch in '1'..'8') {
                    val n = ch - '0'
                    for (k in 0 until n) {
                        if (file >= 8) return false
                        outMailbox[SquareIndex.square(file, 7 - r)] = Piece.NONE
                        file++
                    }
                } else {
                    val p = Piece.fromChar(ch)
                    if (p <= 0 || file >= 8) return false
                    outMailbox[SquareIndex.square(file, 7 - r)] = p
                    file++
                }
            }
            if (file != 8) return false
        }
        return true
    }

    private fun parseTargetPlacement(boardFen: String): ParsedPlacement? {
        val mailbox = IntArray(64)
        if (!parsePlacementToMailbox(boardFen, mailbox)) return null
        val byType = LongArray(7)
        var whiteOcc = 0L
        var blackOcc = 0L
        for (sq in 0 until 64) {
            val p = mailbox[sq]
            if (p != Piece.NONE) {
                val bit = SquareIndex.bit(sq)
                byType[Piece.typeOf(p)] = byType[Piece.typeOf(p)] or bit
                if (Piece.isWhite(p)) {
                    whiteOcc = whiteOcc or bit
                } else {
                    blackOcc = blackOcc or bit
                }
            }
        }
        return ParsedPlacement(mailbox, byType, whiteOcc, blackOcc)
    }
}
