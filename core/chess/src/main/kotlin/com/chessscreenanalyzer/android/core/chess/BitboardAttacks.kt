package com.chessscreenanalyzer.android.core.chess

/** Precomputed leaper attacks, directional slider rays, line masks, and between masks. */
object BitboardAttacks {
    private const val DIR_N = 0
    private const val DIR_NE = 1
    private const val DIR_E = 2
    private const val DIR_SE = 3
    private const val DIR_S = 4
    private const val DIR_SW = 5
    private const val DIR_W = 6
    private const val DIR_NW = 7

    val KNIGHT_ATTACKS = LongArray(64)
    val KING_ATTACKS = LongArray(64)
    val PAWN_ATTACKS = Array(2) { LongArray(64) }

    private val RAYS = Array(8) { LongArray(64) }
    val BETWEEN_MASK = Array(64) { LongArray(64) }
    val LINE_MASK = Array(64) { LongArray(64) }

    init {
        val dirDf = intArrayOf(0, 1, 1, 1, 0, -1, -1, -1)
        val dirDr = intArrayOf(1, 1, 0, -1, -1, -1, 0, 1)

        val knightDf = intArrayOf(-2, -2, -1, -1, 1, 1, 2, 2)
        val knightDr = intArrayOf(-1, 1, -2, 2, -2, 2, -1, 1)

        val kingDf = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
        val kingDr = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)

        for (sq in 0 until 64) {
            val f = SquareIndex.fileOf(sq)
            val r = SquareIndex.rankOf(sq)

            var nMask = 0L
            for (i in 0 until 8) {
                val nf = f + knightDf[i]
                val nr = r + knightDr[i]
                if (nf in 0..7 && nr in 0..7) {
                    nMask = nMask or SquareIndex.bit(SquareIndex.square(nf, nr))
                }
            }
            KNIGHT_ATTACKS[sq] = nMask

            var kMask = 0L
            for (i in 0 until 8) {
                val kf = f + kingDf[i]
                val kr = r + kingDr[i]
                if (kf in 0..7 && kr in 0..7) {
                    kMask = kMask or SquareIndex.bit(SquareIndex.square(kf, kr))
                }
            }
            KING_ATTACKS[sq] = kMask

            var wpMask = 0L
            if (r + 1 <= 7) {
                if (f - 1 >= 0) wpMask = wpMask or SquareIndex.bit(SquareIndex.square(f - 1, r + 1))
                if (f + 1 <= 7) wpMask = wpMask or SquareIndex.bit(SquareIndex.square(f + 1, r + 1))
            }
            PAWN_ATTACKS[Piece.WHITE][sq] = wpMask

            var bpMask = 0L
            if (r - 1 >= 0) {
                if (f - 1 >= 0) bpMask = bpMask or SquareIndex.bit(SquareIndex.square(f - 1, r - 1))
                if (f + 1 <= 7) bpMask = bpMask or SquareIndex.bit(SquareIndex.square(f + 1, r - 1))
            }
            PAWN_ATTACKS[Piece.BLACK][sq] = bpMask

            for (d in 0 until 8) {
                var ray = 0L
                var cf = f + dirDf[d]
                var cr = r + dirDr[d]
                while (cf in 0..7 && cr in 0..7) {
                    ray = ray or SquareIndex.bit(SquareIndex.square(cf, cr))
                    cf += dirDf[d]
                    cr += dirDr[d]
                }
                RAYS[d][sq] = ray
            }
        }

        for (a in 0 until 64) {
            val af = SquareIndex.fileOf(a)
            val ar = SquareIndex.rankOf(a)
            for (b in 0 until 64) {
                if (a == b) continue
                val bf = SquareIndex.fileOf(b)
                val br = SquareIndex.rankOf(b)
                val df = bf - af
                val dr = br - ar
                val sameRank = dr == 0
                val sameFile = df == 0
                val sameDiag = kotlin.math.abs(df) == kotlin.math.abs(dr)
                if (!sameRank && !sameFile && !sameDiag) continue

                val stepF = df.coerceIn(-1, 1)
                val stepR = dr.coerceIn(-1, 1)
                var between = 0L
                var cf = af + stepF
                var cr = ar + stepR
                while (cf != bf || cr != br) {
                    between = between or SquareIndex.bit(SquareIndex.square(cf, cr))
                    cf += stepF
                    cr += stepR
                }
                BETWEEN_MASK[a][b] = between

                val posDir = directionIndex(stepF, stepR)
                val negDir = directionIndex(-stepF, -stepR)
                LINE_MASK[a][b] = SquareIndex.bit(a) or RAYS[posDir][a] or RAYS[negDir][a]
            }
        }
    }

    private fun directionIndex(stepF: Int, stepR: Int): Int = when {
        stepF == 0 && stepR == 1 -> DIR_N
        stepF == 1 && stepR == 1 -> DIR_NE
        stepF == 1 && stepR == 0 -> DIR_E
        stepF == 1 && stepR == -1 -> DIR_SE
        stepF == 0 && stepR == -1 -> DIR_S
        stepF == -1 && stepR == -1 -> DIR_SW
        stepF == -1 && stepR == 0 -> DIR_W
        else -> DIR_NW
    }

    fun knightAttacks(sq: Int): Long = KNIGHT_ATTACKS[sq]

    fun kingAttacks(sq: Int): Long = KING_ATTACKS[sq]

    fun pawnAttacks(color: Int, sq: Int): Long = PAWN_ATTACKS[color][sq]

    fun between(a: Int, b: Int): Long = BETWEEN_MASK[a][b]

    fun line(a: Int, b: Int): Long = LINE_MASK[a][b]

    private fun posRayAttack(dir: Int, sq: Int, occ: Long): Long {
        var attacks = RAYS[dir][sq]
        val blockers = attacks and occ
        if (blockers != 0L) {
            val blocker = java.lang.Long.numberOfTrailingZeros(blockers)
            attacks = attacks xor RAYS[dir][blocker]
        }
        return attacks
    }

    private fun negRayAttack(dir: Int, sq: Int, occ: Long): Long {
        var attacks = RAYS[dir][sq]
        val blockers = attacks and occ
        if (blockers != 0L) {
            val blocker = 63 - java.lang.Long.numberOfLeadingZeros(blockers)
            attacks = attacks xor RAYS[dir][blocker]
        }
        return attacks
    }

    fun rookAttacks(sq: Int, occupied: Long): Long =
        posRayAttack(DIR_N, sq, occupied) or
            posRayAttack(DIR_E, sq, occupied) or
            negRayAttack(DIR_S, sq, occupied) or
            negRayAttack(DIR_W, sq, occupied)

    fun bishopAttacks(sq: Int, occupied: Long): Long =
        posRayAttack(DIR_NE, sq, occupied) or
            posRayAttack(DIR_NW, sq, occupied) or
            negRayAttack(DIR_SE, sq, occupied) or
            negRayAttack(DIR_SW, sq, occupied)

    fun queenAttacks(sq: Int, occupied: Long): Long =
        rookAttacks(sq, occupied) or bishopAttacks(sq, occupied)
}
