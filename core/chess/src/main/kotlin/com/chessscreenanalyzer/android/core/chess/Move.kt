package com.chessscreenanalyzer.android.core.chess

/**
 * Packed 32-bit integer move representation (zero heap allocation).
 * Bits: [0..5] from (6), [6..11] to (6), [12..14] promo piece type (3), [15..19] flags (5).
 */
@JvmInline
value class Move(val packed: Int) {
    val from: Int
        get() = packed and 0x3F

    val to: Int
        get() = (packed ushr 6) and 0x3F

    val promo: Int
        get() = (packed ushr 12) and 0x7

    val flags: Int
        get() = (packed ushr 15) and 0x1F

    val isNull: Boolean
        get() = packed == 0

    val isCapture: Boolean
        get() = (flags and FLAG_CAPTURE) != 0

    val isDoublePush: Boolean
        get() = (flags and FLAG_DOUBLE_PUSH) != 0

    val isEnPassant: Boolean
        get() = (flags and FLAG_EN_PASSANT) != 0

    val isKingsideCastle: Boolean
        get() = (flags and FLAG_CASTLE_K) != 0

    val isQueensideCastle: Boolean
        get() = (flags and FLAG_CASTLE_Q) != 0

    val isCastling: Boolean
        get() = (flags and (FLAG_CASTLE_K or FLAG_CASTLE_Q)) != 0

    val isPromotion: Boolean
        get() = promo != 0

    fun toUci(): String {
        if (packed == 0) return "0000"
        val base = SquareIndex.name(from) + SquareIndex.name(to)
        return if (promo != 0) base + Piece.promoToChar(promo) else base
    }

    override fun toString(): String = toUci()

    companion object {
        const val FLAG_NONE = 0
        const val FLAG_CAPTURE = 1
        const val FLAG_DOUBLE_PUSH = 2
        const val FLAG_EN_PASSANT = 4
        const val FLAG_CASTLE_K = 8
        const val FLAG_CASTLE_Q = 16

        val NONE = Move(0)

        fun create(from: Int, to: Int, promo: Int = 0, flags: Int = 0): Move =
            Move((from and 0x3F) or ((to and 0x3F) shl 6) or ((promo and 0x7) shl 12) or ((flags and 0x1F) shl 15))

        fun fromUci(uci: String): Move? {
            if (uci.length != 4 && uci.length != 5) return null
            val f = SquareIndex.parse(uci.substring(0, 2))
            val t = SquareIndex.parse(uci.substring(2, 4))
            if (f == SquareIndex.NO_SQUARE || t == SquareIndex.NO_SQUARE) return null
            val p = if (uci.length == 5) {
                Piece.promoFromChar(uci[4]).also { if (it == Piece.NONE) return null }
            } else {
                Piece.NONE
            }
            return create(f, t, p)
        }
    }
}

/** Pre-allocated growable primitive move buffer to avoid GC during search/perft. */
class MoveList(capacity: Int = 256) {
    var data: IntArray = IntArray(capacity)
        private set
    var size: Int = 0
        private set

    fun clear() {
        size = 0
    }

    fun add(move: Move) {
        if (size == data.size) {
            data = data.copyOf(data.size * 2)
        }
        data[size++] = move.packed
    }

    operator fun get(index: Int): Move = Move(data[index])

    fun toList(): List<Move> = List(size) { Move(data[it]) }
}
