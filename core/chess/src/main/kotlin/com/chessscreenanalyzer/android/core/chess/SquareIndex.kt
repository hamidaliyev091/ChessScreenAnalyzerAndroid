package com.chessscreenanalyzer.android.core.chess

/** Little-Endian Rank-File (LERF) square indices: a1 = 0 .. h8 = 63. */
object SquareIndex {
    const val NO_SQUARE: Int = -1

    const val A1 = 0; const val B1 = 1; const val C1 = 2; const val D1 = 3
    const val E1 = 4; const val F1 = 5; const val G1 = 6; const val H1 = 7
    const val A2 = 8; const val B2 = 9; const val C2 = 10; const val D2 = 11
    const val E2 = 12; const val F2 = 13; const val G2 = 14; const val H2 = 15
    const val A3 = 16; const val B3 = 17; const val C3 = 18; const val D3 = 19
    const val E3 = 20; const val F3 = 21; const val G3 = 22; const val H3 = 23
    const val A4 = 24; const val B4 = 25; const val C4 = 26; const val D4 = 27
    const val E4 = 28; const val F4 = 29; const val G4 = 30; const val H4 = 31
    const val A5 = 32; const val B5 = 33; const val C5 = 34; const val D5 = 35
    const val E5 = 36; const val F5 = 37; const val G5 = 38; const val H5 = 39
    const val A6 = 40; const val B6 = 41; const val C6 = 42; const val D6 = 43
    const val E6 = 44; const val F6 = 45; const val G6 = 46; const val H6 = 47
    const val A7 = 48; const val B7 = 49; const val C7 = 50; const val D7 = 51
    const val E7 = 52; const val F7 = 53; const val G7 = 54; const val H7 = 55
    const val A8 = 56; const val B8 = 57; const val C8 = 58; const val D8 = 59
    const val E8 = 60; const val F8 = 61; const val G8 = 62; const val H8 = 63

    const val FILE_A = 0x0101010101010101L
    const val FILE_B = FILE_A shl 1
    const val FILE_C = FILE_A shl 2
    const val FILE_D = FILE_A shl 3
    const val FILE_E = FILE_A shl 4
    const val FILE_F = FILE_A shl 5
    const val FILE_G = FILE_A shl 6
    const val FILE_H = FILE_A shl 7

    const val RANK_1 = 0xFFL
    const val RANK_2 = RANK_1 shl 8
    const val RANK_3 = RANK_1 shl 16
    const val RANK_4 = RANK_1 shl 24
    const val RANK_5 = RANK_1 shl 32
    const val RANK_6 = RANK_1 shl 40
    const val RANK_7 = RANK_1 shl 48
    const val RANK_8 = RANK_1 shl 56
    const val BACK_RANKS = RANK_1 or RANK_8

    val DARK_SQUARES: Long = -0x55aa55aa55aa55abL // 0xAA55AA55AA55AA55uL
    val LIGHT_SQUARES: Long = 0x55AA55AA55AA55AAL

    val FILE_MASKS = longArrayOf(FILE_A, FILE_B, FILE_C, FILE_D, FILE_E, FILE_F, FILE_G, FILE_H)
    val RANK_MASKS = longArrayOf(RANK_1, RANK_2, RANK_3, RANK_4, RANK_5, RANK_6, RANK_7, RANK_8)

    val NAMES: Array<String> = Array(64) { sq ->
        "${'a' + (sq and 7)}${'1' + (sq ushr 3)}"
    }

    fun fileOf(sq: Int): Int = sq and 7

    fun rankOf(sq: Int): Int = sq ushr 3

    fun square(file: Int, rank: Int): Int = (rank shl 3) or file

    /** Convert FEN array index (a8=0 .. h1=63) to LERF square index (a1=0 .. h8=63). */
    fun fromFenIndex(fenIdx: Int): Int = fenIdx xor 56

    /** Convert LERF square index (a1=0 .. h8=63) to FEN array index (a8=0 .. h1=63). */
    fun toFenIndex(sq: Int): Int = sq xor 56

    fun bit(sq: Int): Long = 1L shl sq

    fun parse(name: String): Int {
        if (name.length != 2) return NO_SQUARE
        val f = name[0].lowercaseChar() - 'a'
        val r = name[1] - '1'
        if (f !in 0..7 || r !in 0..7) return NO_SQUARE
        return (r shl 3) or f
    }

    fun parseOrThrow(name: String): Int {
        val sq = parse(name)
        require(sq != NO_SQUARE) { "Invalid square name: '$name'" }
        return sq
    }

    fun name(sq: Int): String {
        require(sq in 0..63) { "Square out of range: $sq" }
        return NAMES[sq]
    }
}
