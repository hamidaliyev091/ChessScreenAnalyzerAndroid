package com.chessscreenanalyzer.android.core.chess

/**
 * Zero-allocation bitboard + mailbox chess board supporting fast in-place push/pop,
 * legal move generation, FEN serialization, and game-outcome queries.
 */
class ChessBoard {
    val byType = LongArray(7)
    val byColor = LongArray(2)
    val mailbox = IntArray(64)

    var occupied: Long = 0L
        private set

    var sideToMove: Int = Piece.WHITE
    var castlingRights: Int = 0
    var epSquare: Int = SquareIndex.NO_SQUARE
    var halfmoveClock: Int = 0
    var fullmoveNumber: Int = 1

    private var undoCapacity = 256
    private var undoMove = IntArray(undoCapacity)
    private var undoCaptured = IntArray(undoCapacity)
    private var undoCastling = IntArray(undoCapacity)
    private var undoEp = IntArray(undoCapacity)
    private var undoHalfmove = IntArray(undoCapacity)
    var ply: Int = 0
        private set

    fun clear() {
        byType.fill(0L)
        byColor.fill(0L)
        mailbox.fill(Piece.NONE)
        occupied = 0L
        sideToMove = Piece.WHITE
        castlingRights = 0
        epSquare = SquareIndex.NO_SQUARE
        halfmoveClock = 0
        fullmoveNumber = 1
        ply = 0
    }

    fun copy(): ChessBoard {
        val b = ChessBoard()
        System.arraycopy(byType, 0, b.byType, 0, 7)
        System.arraycopy(byColor, 0, b.byColor, 0, 2)
        System.arraycopy(mailbox, 0, b.mailbox, 0, 64)
        b.occupied = occupied
        b.sideToMove = sideToMove
        b.castlingRights = castlingRights
        b.epSquare = epSquare
        b.halfmoveClock = halfmoveClock
        b.fullmoveNumber = fullmoveNumber
        return b
    }

    fun pieceAt(sq: Int): Int = mailbox[sq]

    fun pieces(color: Int, type: Int): Long = byColor[color] and byType[type]

    /** Return king square (0..63) or [SquareIndex.NO_SQUARE] (-1). Safe when king is on a1 (0). */
    fun kingSquare(color: Int): Int {
        val bb = byType[Piece.KING] and byColor[color]
        return if (bb == 0L) SquareIndex.NO_SQUARE else java.lang.Long.numberOfTrailingZeros(bb)
    }

    private fun putPiece(sq: Int, piece: Int) {
        val bit = SquareIndex.bit(sq)
        val type = Piece.typeOf(piece)
        val color = Piece.colorOf(piece)
        byType[type] = byType[type] or bit
        byColor[color] = byColor[color] or bit
        occupied = occupied or bit
        mailbox[sq] = piece
    }

    private fun removePiece(sq: Int, piece: Int) {
        val invBit = SquareIndex.bit(sq).inv()
        val type = Piece.typeOf(piece)
        val color = Piece.colorOf(piece)
        byType[type] = byType[type] and invBit
        byColor[color] = byColor[color] and invBit
        occupied = occupied and invBit
        mailbox[sq] = Piece.NONE
    }

    fun isAttacked(sq: Int, byCol: Int, occ: Long = occupied): Boolean {
        val theirOcc = byColor[byCol]
        if ((BitboardAttacks.pawnAttacks(Piece.oppositeColor(byCol), sq) and byType[Piece.PAWN] and theirOcc) != 0L) {
            return true
        }
        if ((BitboardAttacks.knightAttacks(sq) and byType[Piece.KNIGHT] and theirOcc) != 0L) {
            return true
        }
        if ((BitboardAttacks.kingAttacks(sq) and byType[Piece.KING] and theirOcc) != 0L) {
            return true
        }
        val bq = (byType[Piece.BISHOP] or byType[Piece.QUEEN]) and theirOcc
        if (bq != 0L && (BitboardAttacks.bishopAttacks(sq, occ) and bq) != 0L) {
            return true
        }
        val rq = (byType[Piece.ROOK] or byType[Piece.QUEEN]) and theirOcc
        if (rq != 0L && (BitboardAttacks.rookAttacks(sq, occ) and rq) != 0L) {
            return true
        }
        return false
    }

    fun attackersMask(sq: Int, byCol: Int, occ: Long = occupied): Long {
        val theirOcc = byColor[byCol]
        var mask = BitboardAttacks.pawnAttacks(Piece.oppositeColor(byCol), sq) and byType[Piece.PAWN] and theirOcc
        mask = mask or (BitboardAttacks.knightAttacks(sq) and byType[Piece.KNIGHT] and theirOcc)
        mask = mask or (BitboardAttacks.kingAttacks(sq) and byType[Piece.KING] and theirOcc)
        val bq = (byType[Piece.BISHOP] or byType[Piece.QUEEN]) and theirOcc
        if (bq != 0L) {
            mask = mask or (BitboardAttacks.bishopAttacks(sq, occ) and bq)
        }
        val rq = (byType[Piece.ROOK] or byType[Piece.QUEEN]) and theirOcc
        if (rq != 0L) {
            mask = mask or (BitboardAttacks.rookAttacks(sq, occ) and rq)
        }
        return mask
    }

    fun checkersMask(color: Int = sideToMove): Long {
        val kSq = kingSquare(color)
        if (kSq == SquareIndex.NO_SQUARE) return 0L
        return attackersMask(kSq, Piece.oppositeColor(color), occupied)
    }

    fun isInCheck(color: Int = sideToMove): Boolean {
        val kSq = kingSquare(color)
        if (kSq == SquareIndex.NO_SQUARE) return false
        return isAttacked(kSq, Piece.oppositeColor(color), occupied)
    }

    fun cleanCastlingRights(): Int {
        var clean = castlingRights
        if (mailbox[SquareIndex.E1] != Piece.W_KING) {
            clean = clean and (CASTLE_WK or CASTLE_WQ).inv()
        } else {
            if (mailbox[SquareIndex.H1] != Piece.W_ROOK) clean = clean and CASTLE_WK.inv()
            if (mailbox[SquareIndex.A1] != Piece.W_ROOK) clean = clean and CASTLE_WQ.inv()
        }
        if (mailbox[SquareIndex.E8] != Piece.B_KING) {
            clean = clean and (CASTLE_BK or CASTLE_BQ).inv()
        } else {
            if (mailbox[SquareIndex.H8] != Piece.B_ROOK) clean = clean and CASTLE_BK.inv()
            if (mailbox[SquareIndex.A8] != Piece.B_ROOK) clean = clean and CASTLE_BQ.inv()
        }
        return clean
    }

    fun validEpSquare(): Int {
        val ep = epSquare
        if (ep == SquareIndex.NO_SQUARE) return SquareIndex.NO_SQUARE
        val expectedRank = if (sideToMove == Piece.WHITE) 5 else 2
        if (SquareIndex.rankOf(ep) != expectedRank) return SquareIndex.NO_SQUARE
        val pushedTo = ep xor 8
        val pushedFrom = if (sideToMove == Piece.WHITE) ep + 8 else ep - 8
        val enemyPawn = Piece.make(Piece.oppositeColor(sideToMove), Piece.PAWN)
        if (mailbox[pushedTo] != enemyPawn) return SquareIndex.NO_SQUARE
        if (mailbox[ep] != Piece.NONE) return SquareIndex.NO_SQUARE
        if (mailbox[pushedFrom] != Piece.NONE) return SquareIndex.NO_SQUARE
        return ep
    }

    fun hasLegalEnPassant(): Boolean {
        val ep = epSquare
        if (ep == SquareIndex.NO_SQUARE) return false
        val attackers = BitboardAttacks.pawnAttacks(Piece.oppositeColor(sideToMove), ep) and
            byType[Piece.PAWN] and byColor[sideToMove]
        if (attackers == 0L) return false
        val list = MoveList(64)
        MoveGenerator.generateLegalMoves(this, list)
        for (i in 0 until list.size) {
            if (list[i].isEnPassant) return true
        }
        return false
    }

    fun push(move: Move) {
        if (ply == undoCapacity) {
            val newCap = undoCapacity * 2
            undoMove = undoMove.copyOf(newCap)
            undoCaptured = undoCaptured.copyOf(newCap)
            undoCastling = undoCastling.copyOf(newCap)
            undoEp = undoEp.copyOf(newCap)
            undoHalfmove = undoHalfmove.copyOf(newCap)
            undoCapacity = newCap
        }

        val us = sideToMove
        val them = Piece.oppositeColor(us)
        val from = move.from
        val to = move.to
        val moving = mailbox[from]
        val cap = if (move.isEnPassant) Piece.make(them, Piece.PAWN) else mailbox[to]

        undoMove[ply] = move.packed
        undoCaptured[ply] = cap
        undoCastling[ply] = castlingRights
        undoEp[ply] = epSquare
        undoHalfmove[ply] = halfmoveClock
        ply++

        val isPawn = Piece.typeOf(moving) == Piece.PAWN
        halfmoveClock = if (isPawn || cap != Piece.NONE) 0 else halfmoveClock + 1
        if (us == Piece.BLACK) fullmoveNumber++

        epSquare = if (move.isDoublePush) (from + to) ushr 1 else SquareIndex.NO_SQUARE
        castlingRights = castlingRights and CASTLING_MASK[from] and CASTLING_MASK[to]

        if (move.isEnPassant) {
            removePiece(to xor 8, cap)
        } else if (cap != Piece.NONE) {
            removePiece(to, cap)
        }

        removePiece(from, moving)
        val placed = if (move.isPromotion) Piece.make(us, move.promo) else moving
        putPiece(to, placed)

        if (move.isKingsideCastle) {
            val rookFrom = from + 3
            val rookTo = from + 1
            val rook = Piece.make(us, Piece.ROOK)
            removePiece(rookFrom, rook)
            putPiece(rookTo, rook)
        } else if (move.isQueensideCastle) {
            val rookFrom = from - 4
            val rookTo = from - 1
            val rook = Piece.make(us, Piece.ROOK)
            removePiece(rookFrom, rook)
            putPiece(rookTo, rook)
        }

        sideToMove = them
    }

    fun pop() {
        require(ply > 0) { "Cannot pop from empty undo stack" }
        ply--
        val move = Move(undoMove[ply])
        val cap = undoCaptured[ply]
        castlingRights = undoCastling[ply]
        epSquare = undoEp[ply]
        halfmoveClock = undoHalfmove[ply]

        val us = Piece.oppositeColor(sideToMove)
        sideToMove = us
        if (us == Piece.BLACK) fullmoveNumber--

        val from = move.from
        val to = move.to
        val placed = mailbox[to]
        val restored = if (move.isPromotion) Piece.make(us, Piece.PAWN) else placed

        if (move.isKingsideCastle) {
            val rook = Piece.make(us, Piece.ROOK)
            removePiece(from + 1, rook)
            putPiece(from + 3, rook)
        } else if (move.isQueensideCastle) {
            val rook = Piece.make(us, Piece.ROOK)
            removePiece(from - 1, rook)
            putPiece(from - 4, rook)
        }

        removePiece(to, placed)
        putPiece(from, restored)

        if (move.isEnPassant) {
            putPiece(to xor 8, cap)
        } else if (cap != Piece.NONE) {
            putPiece(to, cap)
        }
    }

    /** Push a UCI move string if legal; returns the resolved [Move] or null if illegal. */
    fun pushUci(uci: String): Move? {
        val parsed = Move.fromUci(uci) ?: return null
        val moves = MoveList(128)
        MoveGenerator.generateLegalMoves(this, moves)
        for (i in 0 until moves.size) {
            val m = moves[i]
            if (m.from == parsed.from && m.to == parsed.to && m.promo == parsed.promo) {
                push(m)
                return m
            }
        }
        return null
    }

    fun legalMoves(): List<Move> {
        val list = MoveList(128)
        MoveGenerator.generateLegalMoves(this, list)
        return list.toList()
    }

    fun hasAnyLegalMove(): Boolean = MoveGenerator.hasAnyLegalMove(this)

    fun isCapture(move: Move): Boolean =
        mailbox[move.to] != Piece.NONE || move.isEnPassant

    fun isCastling(move: Move): Boolean {
        if (move.isCastling) return true
        val p = mailbox[move.from]
        return Piece.typeOf(p) == Piece.KING && kotlin.math.abs(SquareIndex.fileOf(move.to) - SquareIndex.fileOf(move.from)) > 1
    }

    fun isCheckmate(): Boolean = isInCheck() && !hasAnyLegalMove()

    fun isStalemate(): Boolean = !isInCheck() && !hasAnyLegalMove()

    fun hasInsufficientMaterial(color: Int): Boolean {
        val ours = byColor[color]
        if ((ours and (byType[Piece.PAWN] or byType[Piece.ROOK] or byType[Piece.QUEEN])) != 0L) {
            return false
        }
        val opp = byColor[Piece.oppositeColor(color)]
        if ((ours and byType[Piece.KNIGHT]) != 0L) {
            return java.lang.Long.bitCount(ours) <= 2 &&
                (opp and (byType[Piece.KING] or byType[Piece.QUEEN]).inv()) == 0L
        }
        if ((ours and byType[Piece.BISHOP]) != 0L) {
            val bishops = byType[Piece.BISHOP]
            val sameColor = (bishops and SquareIndex.DARK_SQUARES) == 0L ||
                (bishops and SquareIndex.LIGHT_SQUARES) == 0L
            return sameColor && byType[Piece.PAWN] == 0L && byType[Piece.KNIGHT] == 0L
        }
        return true
    }

    fun isInsufficientMaterial(): Boolean =
        hasInsufficientMaterial(Piece.WHITE) && hasInsufficientMaterial(Piece.BLACK)

    fun isFiftyMoves(): Boolean = halfmoveClock >= 100 && hasAnyLegalMove()

    fun isSeventyFiveMoves(): Boolean = halfmoveClock >= 150 && hasAnyLegalMove()

    fun isGameOver(claimDraw: Boolean = false): Boolean {
        if (!hasAnyLegalMove()) return true
        if (isInsufficientMaterial()) return true
        if (halfmoveClock >= 150) return true
        if (claimDraw && halfmoveClock >= 100) return true
        return false
    }

    fun result(claimDraw: Boolean = false): String {
        if (!hasAnyLegalMove()) {
            return if (isInCheck()) {
                if (sideToMove == Piece.WHITE) "0-1" else "1-0"
            } else {
                "1/2-1/2"
            }
        }
        if (isInsufficientMaterial()) return "1/2-1/2"
        if (halfmoveClock >= 150) return "1/2-1/2"
        if (claimDraw && halfmoveClock >= 100) return "1/2-1/2"
        return "*"
    }

    fun san(move: Move): String = SanFormatter.format(this, move)

    fun pieceChars(): List<Char?> = List(64) { fenIdx ->
        Piece.toChar(mailbox[SquareIndex.fromFenIndex(fenIdx)])
    }

    fun boardFen(): String {
        val sb = StringBuilder(64)
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0..7) {
                val p = mailbox[(rank shl 3) or file]
                if (p == Piece.NONE) {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(Piece.toChar(p))
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        return sb.toString()
    }

    fun castlingString(): String {
        if (castlingRights == 0) return "-"
        val sb = StringBuilder(4)
        if ((castlingRights and CASTLE_WK) != 0) sb.append('K')
        if ((castlingRights and CASTLE_WQ) != 0) sb.append('Q')
        if ((castlingRights and CASTLE_BK) != 0) sb.append('k')
        if ((castlingRights and CASTLE_BQ) != 0) sb.append('q')
        return if (sb.isEmpty()) "-" else sb.toString()
    }

    fun fen(enPassantLegalOnly: Boolean = true): String {
        val epText = if (epSquare == SquareIndex.NO_SQUARE) {
            "-"
        } else if (!enPassantLegalOnly || hasLegalEnPassant()) {
            SquareIndex.name(epSquare)
        } else {
            "-"
        }
        val turnChar = if (sideToMove == Piece.WHITE) 'w' else 'b'
        return "${boardFen()} $turnChar ${castlingString()} $epText $halfmoveClock $fullmoveNumber"
    }

    fun matchesBitboards(
        targetByType: LongArray,
        targetWhite: Long,
        targetBlack: Long,
    ): Boolean =
        byColor[Piece.WHITE] == targetWhite &&
            byColor[Piece.BLACK] == targetBlack &&
            byType[Piece.PAWN] == targetByType[Piece.PAWN] &&
            byType[Piece.KNIGHT] == targetByType[Piece.KNIGHT] &&
            byType[Piece.BISHOP] == targetByType[Piece.BISHOP] &&
            byType[Piece.ROOK] == targetByType[Piece.ROOK] &&
            byType[Piece.QUEEN] == targetByType[Piece.QUEEN] &&
            byType[Piece.KING] == targetByType[Piece.KING]

    companion object {
        const val STARTING_BOARD_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"
        const val STARTING_FEN = "$STARTING_BOARD_FEN w KQkq - 0 1"

        const val CASTLE_WK = 1
        const val CASTLE_WQ = 2
        const val CASTLE_BK = 4
        const val CASTLE_BQ = 8

        private val CASTLING_MASK = IntArray(64) { 0b1111 }.apply {
            this[SquareIndex.E1] = (CASTLE_WK or CASTLE_WQ).inv() and 0b1111
            this[SquareIndex.A1] = CASTLE_WQ.inv() and 0b1111
            this[SquareIndex.H1] = CASTLE_WK.inv() and 0b1111
            this[SquareIndex.E8] = (CASTLE_BK or CASTLE_BQ).inv() and 0b1111
            this[SquareIndex.A8] = CASTLE_BQ.inv() and 0b1111
            this[SquareIndex.H8] = CASTLE_BK.inv() and 0b1111
        }

        fun startingPosition(): ChessBoard = fromFen(STARTING_FEN)

        fun fromFen(fen: String): ChessBoard {
            val board = ChessBoard()
            board.setFen(fen)
            return board
        }

        fun fromFenOrNull(fen: String): ChessBoard? = try {
            fromFen(fen)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun setFen(fen: String) {
        val parts = fen.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        require(parts.isNotEmpty() && parts.size <= 6) { "Invalid FEN field count: '$fen'" }

        clear()

        // 1. Placement
        val ranks = parts[0].split('/')
        require(ranks.size == 8) { "Invalid FEN ranks in '$fen'" }
        for (r in 0..7) {
            val rankStr = ranks[r]
            require(rankStr.isNotEmpty()) { "Empty FEN rank in '$fen'" }
            var file = 0
            for (ch in rankStr) {
                if (ch in '1'..'8') {
                    val skip = ch - '0'
                    file += skip
                } else {
                    val piece = Piece.fromChar(ch)
                    require(piece > 0) { "Invalid FEN piece '$ch' in '$fen'" }
                    require(file < 8) { "FEN rank overflow in '$fen'" }
                    val sq = SquareIndex.square(file, 7 - r)
                    putPiece(sq, piece)
                    file++
                }
            }
            require(file == 8) { "FEN rank length != 8 in '$fen'" }
        }

        // 2. Side to move
        sideToMove = if (parts.size >= 2) {
            when (parts[1]) {
                "w" -> Piece.WHITE
                "b" -> Piece.BLACK
                else -> throw IllegalArgumentException("Invalid FEN turn '${parts[1]}'")
            }
        } else {
            Piece.WHITE
        }

        // 3. Castling rights
        castlingRights = if (parts.size >= 3) {
            parseCastlingField(parts[2])
        } else {
            0
        }

        // 4. En passant
        epSquare = if (parts.size >= 4 && parts[3] != "-") {
            SquareIndex.parseOrThrow(parts[3])
        } else {
            SquareIndex.NO_SQUARE
        }

        // 5. Halfmove clock
        halfmoveClock = if (parts.size >= 5) {
            val hm = parts[4].toIntOrNull()
                ?: throw IllegalArgumentException("Invalid halfmove '${parts[4]}'")
            require(hm >= 0) { "Negative halfmove clock: $hm" }
            hm
        } else {
            0
        }

        // 6. Fullmove number
        fullmoveNumber = if (parts.size >= 6) {
            val fm = parts[5].toIntOrNull()
                ?: throw IllegalArgumentException("Invalid fullmove '${parts[5]}'")
            require(fm >= 0) { "Negative fullmove number: $fm" }
            maxOf(1, fm)
        } else {
            1
        }
    }

    private fun parseCastlingField(field: String): Int {
        if (field == "-") return 0
        var mask = 0
        var prevOrder = -1
        for (ch in field) {
            val bit: Int
            val order: Int
            when (ch) {
                'K' -> { bit = CASTLE_WK; order = 0 }
                'Q' -> { bit = CASTLE_WQ; order = 1 }
                'k' -> { bit = CASTLE_BK; order = 2 }
                'q' -> { bit = CASTLE_BQ; order = 3 }
                else -> throw IllegalArgumentException("Invalid castling char '$ch'")
            }
            require((mask and bit) == 0 && order > prevOrder) {
                "Invalid castling field '$field'"
            }
            mask = mask or bit
            prevOrder = order
        }
        return mask
    }
}
