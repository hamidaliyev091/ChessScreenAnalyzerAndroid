package com.chessscreenanalyzer.android.core.chess

/** Zero-allocation integer piece and color codes. */
object Piece {
    const val WHITE = 0
    const val BLACK = 1

    const val NONE = 0
    const val PAWN = 1
    const val KNIGHT = 2
    const val BISHOP = 3
    const val ROOK = 4
    const val QUEEN = 5
    const val KING = 6

    const val W_PAWN = 1
    const val W_KNIGHT = 2
    const val W_BISHOP = 3
    const val W_ROOK = 4
    const val W_QUEEN = 5
    const val W_KING = 6

    const val B_PAWN = 9
    const val B_KNIGHT = 10
    const val B_BISHOP = 11
    const val B_ROOK = 12
    const val B_QUEEN = 13
    const val B_KING = 14

    fun make(color: Int, type: Int): Int = (color shl 3) or type

    fun typeOf(piece: Int): Int = piece and 7

    fun colorOf(piece: Int): Int = piece ushr 3

    fun oppositeColor(color: Int): Int = color xor 1

    fun isWhite(piece: Int): Boolean = piece in W_PAWN..W_KING

    fun isBlack(piece: Int): Boolean = piece in B_PAWN..B_KING

    fun fromChar(ch: Char): Int = when (ch) {
        'P' -> W_PAWN
        'N' -> W_KNIGHT
        'B' -> W_BISHOP
        'R' -> W_ROOK
        'Q' -> W_QUEEN
        'K' -> W_KING
        'p' -> B_PAWN
        'n' -> B_KNIGHT
        'b' -> B_BISHOP
        'r' -> B_ROOK
        'q' -> B_QUEEN
        'k' -> B_KING
        else -> -1
    }

    fun toChar(piece: Int): Char? = when (piece) {
        W_PAWN -> 'P'
        W_KNIGHT -> 'N'
        W_BISHOP -> 'B'
        W_ROOK -> 'R'
        W_QUEEN -> 'Q'
        W_KING -> 'K'
        B_PAWN -> 'p'
        B_KNIGHT -> 'n'
        B_BISHOP -> 'b'
        B_ROOK -> 'r'
        B_QUEEN -> 'q'
        B_KING -> 'k'
        else -> null
    }

    fun typeToUpperChar(type: Int): Char = when (type) {
        PAWN -> 'P'
        KNIGHT -> 'N'
        BISHOP -> 'B'
        ROOK -> 'R'
        QUEEN -> 'Q'
        KING -> 'K'
        else -> '?'
    }

    fun promoFromChar(ch: Char): Int = when (ch.lowercaseChar()) {
        'q' -> QUEEN
        'r' -> ROOK
        'b' -> BISHOP
        'n' -> KNIGHT
        else -> NONE
    }

    fun promoToChar(promoType: Int): Char = when (promoType) {
        QUEEN -> 'q'
        ROOK -> 'r'
        BISHOP -> 'b'
        KNIGHT -> 'n'
        else -> '\u0000'
    }
}
