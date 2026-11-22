package com.chessscreenanalyzer.android.core.chess

/** Fast, zero-allocation legal move generator using bitboard pin/check masks. */
object MoveGenerator {
    private val PROMO_TYPES = intArrayOf(Piece.QUEEN, Piece.ROOK, Piece.BISHOP, Piece.KNIGHT)

    fun hasAnyLegalMove(board: ChessBoard): Boolean {
        val list = MoveList(128)
        generateLegalMoves(board, list, stopOnFirst = true)
        return list.size > 0
    }

    fun generateLegalMoves(
        board: ChessBoard,
        out: MoveList,
        stopOnFirst: Boolean = false,
    ) {
        out.clear()
        val us = board.sideToMove
        val them = Piece.oppositeColor(us)
        val kingSq = board.kingSquare(us)
        if (kingSq == SquareIndex.NO_SQUARE) return

        val ourOcc = board.byColor[us]
        val theirOcc = board.byColor[them]
        val occ = board.occupied

        val checkers = board.attackersMask(kingSq, them, occ)
        val numCheckers = java.lang.Long.bitCount(checkers)

        // 1. King moves (always legal if destination is not attacked without king)
        val occWithoutKing = occ xor SquareIndex.bit(kingSq)
        var kingTargets = BitboardAttacks.kingAttacks(kingSq) and ourOcc.inv()
        while (kingTargets != 0L) {
            val to = java.lang.Long.numberOfTrailingZeros(kingTargets)
            kingTargets = kingTargets and (kingTargets - 1L)
            if (!board.isAttacked(to, them, occWithoutKing)) {
                val flags = if (board.mailbox[to] != Piece.NONE) Move.FLAG_CAPTURE else Move.FLAG_NONE
                out.add(Move.create(kingSq, to, flags = flags))
                if (stopOnFirst) return
            }
        }

        // Double check: only king moves are legal
        if (numCheckers >= 2) return

        // 2. Target mask for non-king pieces + single-check checker info
        var checkerSq = SquareIndex.NO_SQUARE
        val targetMask: Long
        if (numCheckers == 1) {
            checkerSq = java.lang.Long.numberOfTrailingZeros(checkers)
            targetMask = checkers or BitboardAttacks.between(kingSq, checkerSq)
        } else {
            targetMask = ourOcc.inv()
        }

        // 3. Pinned pieces & pin rays
        val theirRQ = (board.byType[Piece.ROOK] or board.byType[Piece.QUEEN]) and theirOcc
        val theirBQ = (board.byType[Piece.BISHOP] or board.byType[Piece.QUEEN]) and theirOcc
        var pinnedMask = 0L
        val pinRays = LongArray(64)

        var potentialPinners = (BitboardAttacks.rookAttacks(kingSq, theirOcc) and theirRQ) or
            (BitboardAttacks.bishopAttacks(kingSq, theirOcc) and theirBQ)
        while (potentialPinners != 0L) {
            val pinnerSq = java.lang.Long.numberOfTrailingZeros(potentialPinners)
            potentialPinners = potentialPinners and (potentialPinners - 1L)
            val between = BitboardAttacks.between(kingSq, pinnerSq) and occ
            if (java.lang.Long.bitCount(between) == 1 && (between and ourOcc) != 0L) {
                val pinnedSq = java.lang.Long.numberOfTrailingZeros(between)
                pinnedMask = pinnedMask or between
                pinRays[pinnedSq] = BitboardAttacks.line(kingSq, pinnerSq)
            }
        }

        // 4. Castling (only when not in check)
        if (numCheckers == 0) {
            if (us == Piece.WHITE) {
                if ((board.castlingRights and ChessBoard.CASTLE_WK) != 0 &&
                    board.mailbox[SquareIndex.E1] == Piece.W_KING &&
                    board.mailbox[SquareIndex.H1] == Piece.W_ROOK &&
                    (occ and 0x60L) == 0L &&
                    !board.isAttacked(SquareIndex.F1, them, occ) &&
                    !board.isAttacked(SquareIndex.G1, them, occ)
                ) {
                    out.add(Move.create(SquareIndex.E1, SquareIndex.G1, flags = Move.FLAG_CASTLE_K))
                    if (stopOnFirst) return
                }
                if ((board.castlingRights and ChessBoard.CASTLE_WQ) != 0 &&
                    board.mailbox[SquareIndex.E1] == Piece.W_KING &&
                    board.mailbox[SquareIndex.A1] == Piece.W_ROOK &&
                    (occ and 0x0EL) == 0L &&
                    !board.isAttacked(SquareIndex.D1, them, occ) &&
                    !board.isAttacked(SquareIndex.C1, them, occ)
                ) {
                    out.add(Move.create(SquareIndex.E1, SquareIndex.C1, flags = Move.FLAG_CASTLE_Q))
                    if (stopOnFirst) return
                }
            } else {
                if ((board.castlingRights and ChessBoard.CASTLE_BK) != 0 &&
                    board.mailbox[SquareIndex.E8] == Piece.B_KING &&
                    board.mailbox[SquareIndex.H8] == Piece.B_ROOK &&
                    (occ and (0x60L shl 56)) == 0L &&
                    !board.isAttacked(SquareIndex.F8, them, occ) &&
                    !board.isAttacked(SquareIndex.G8, them, occ)
                ) {
                    out.add(Move.create(SquareIndex.E8, SquareIndex.G8, flags = Move.FLAG_CASTLE_K))
                    if (stopOnFirst) return
                }
                if ((board.castlingRights and ChessBoard.CASTLE_BQ) != 0 &&
                    board.mailbox[SquareIndex.E8] == Piece.B_KING &&
                    board.mailbox[SquareIndex.A8] == Piece.B_ROOK &&
                    (occ and (0x0EL shl 56)) == 0L &&
                    !board.isAttacked(SquareIndex.D8, them, occ) &&
                    !board.isAttacked(SquareIndex.C8, them, occ)
                ) {
                    out.add(Move.create(SquareIndex.E8, SquareIndex.C8, flags = Move.FLAG_CASTLE_Q))
                    if (stopOnFirst) return
                }
            }
        }

        // 5. Pawns
        val ourPawns = board.byType[Piece.PAWN] and ourOcc
        val pushStep = if (us == Piece.WHITE) 8 else -8
        val startRank = if (us == Piece.WHITE) 1 else 6
        val promoRank = if (us == Piece.WHITE) 6 else 1

        var pawns = ourPawns
        while (pawns != 0L) {
            val from = java.lang.Long.numberOfTrailingZeros(pawns)
            pawns = pawns and (pawns - 1L)
            val fromBit = SquareIndex.bit(from)
            val isPinned = (pinnedMask and fromBit) != 0L
            val rayMask = if (isPinned) pinRays[from] else -1L
            val rank = SquareIndex.rankOf(from)
            val isPromoRank = rank == promoRank

            // Single & double pushes
            val oneStep = from + pushStep
            val oneBit = SquareIndex.bit(oneStep)
            if ((occ and oneBit) == 0L) {
                if ((oneBit and targetMask and rayMask) != 0L) {
                    if (isPromoRank) {
                        for (pt in PROMO_TYPES) {
                            out.add(Move.create(from, oneStep, promo = pt))
                            if (stopOnFirst) return
                        }
                    } else {
                        out.add(Move.create(from, oneStep))
                        if (stopOnFirst) return
                    }
                }
                if (rank == startRank) {
                    val twoStep = from + (pushStep shl 1)
                    val twoBit = SquareIndex.bit(twoStep)
                    if ((occ and twoBit) == 0L && (twoBit and targetMask and rayMask) != 0L) {
                        out.add(Move.create(from, twoStep, flags = Move.FLAG_DOUBLE_PUSH))
                        if (stopOnFirst) return
                    }
                }
            }

            // Captures
            var caps = BitboardAttacks.pawnAttacks(us, from) and theirOcc and targetMask and rayMask
            while (caps != 0L) {
                val to = java.lang.Long.numberOfTrailingZeros(caps)
                caps = caps and (caps - 1L)
                if (isPromoRank) {
                    for (pt in PROMO_TYPES) {
                        out.add(Move.create(from, to, promo = pt, flags = Move.FLAG_CAPTURE))
                        if (stopOnFirst) return
                    }
                } else {
                    out.add(Move.create(from, to, flags = Move.FLAG_CAPTURE))
                    if (stopOnFirst) return
                }
            }
        }

        // En passant
        val ep = board.epSquare
        if (ep != SquareIndex.NO_SQUARE && board.mailbox[ep] == Piece.NONE) {
            val epCapSq = ep xor 8
            val enemyPawn = Piece.make(them, Piece.PAWN)
            if (board.mailbox[epCapSq] == enemyPawn) {
                val epAllowedInCheck = numCheckers == 0 ||
                    epCapSq == checkerSq ||
                    (BitboardAttacks.between(kingSq, checkerSq) and SquareIndex.bit(ep)) != 0L
                if (epAllowedInCheck) {
                    var epAttackers = BitboardAttacks.pawnAttacks(them, ep) and ourPawns
                    while (epAttackers != 0L) {
                        val from = java.lang.Long.numberOfTrailingZeros(epAttackers)
                        epAttackers = epAttackers and (epAttackers - 1L)
                        if ((pinnedMask and SquareIndex.bit(from)) != 0L &&
                            (pinRays[from] and SquareIndex.bit(ep)) == 0L
                        ) {
                            continue
                        }
                        val occAfterEp = (occ xor SquareIndex.bit(from) xor SquareIndex.bit(epCapSq)) or
                            SquareIndex.bit(ep)
                        val exposed = (theirRQ != 0L && (BitboardAttacks.rookAttacks(kingSq, occAfterEp) and theirRQ) != 0L) ||
                            (theirBQ != 0L && (BitboardAttacks.bishopAttacks(kingSq, occAfterEp) and theirBQ) != 0L)
                        if (!exposed) {
                            out.add(Move.create(from, ep, flags = Move.FLAG_CAPTURE or Move.FLAG_EN_PASSANT))
                            if (stopOnFirst) return
                        }
                    }
                }
            }
        }

        // 6. Knights (pinned knights can never move)
        var knights = board.byType[Piece.KNIGHT] and ourOcc and pinnedMask.inv()
        while (knights != 0L) {
            val from = java.lang.Long.numberOfTrailingZeros(knights)
            knights = knights and (knights - 1L)
            var targets = BitboardAttacks.knightAttacks(from) and targetMask
            while (targets != 0L) {
                val to = java.lang.Long.numberOfTrailingZeros(targets)
                targets = targets and (targets - 1L)
                val flags = if (board.mailbox[to] != Piece.NONE) Move.FLAG_CAPTURE else Move.FLAG_NONE
                out.add(Move.create(from, to, flags = flags))
                if (stopOnFirst) return
            }
        }

        // 7. Bishops
        var bishops = board.byType[Piece.BISHOP] and ourOcc
        while (bishops != 0L) {
            val from = java.lang.Long.numberOfTrailingZeros(bishops)
            bishops = bishops and (bishops - 1L)
            var targets = BitboardAttacks.bishopAttacks(from, occ) and targetMask
            if ((pinnedMask and SquareIndex.bit(from)) != 0L) {
                targets = targets and pinRays[from]
            }
            while (targets != 0L) {
                val to = java.lang.Long.numberOfTrailingZeros(targets)
                targets = targets and (targets - 1L)
                val flags = if (board.mailbox[to] != Piece.NONE) Move.FLAG_CAPTURE else Move.FLAG_NONE
                out.add(Move.create(from, to, flags = flags))
                if (stopOnFirst) return
            }
        }

        // 8. Rooks
        var rooks = board.byType[Piece.ROOK] and ourOcc
        while (rooks != 0L) {
            val from = java.lang.Long.numberOfTrailingZeros(rooks)
            rooks = rooks and (rooks - 1L)
            var targets = BitboardAttacks.rookAttacks(from, occ) and targetMask
            if ((pinnedMask and SquareIndex.bit(from)) != 0L) {
                targets = targets and pinRays[from]
            }
            while (targets != 0L) {
                val to = java.lang.Long.numberOfTrailingZeros(targets)
                targets = targets and (targets - 1L)
                val flags = if (board.mailbox[to] != Piece.NONE) Move.FLAG_CAPTURE else Move.FLAG_NONE
                out.add(Move.create(from, to, flags = flags))
                if (stopOnFirst) return
            }
        }

        // 9. Queens
        var queens = board.byType[Piece.QUEEN] and ourOcc
        while (queens != 0L) {
            val from = java.lang.Long.numberOfTrailingZeros(queens)
            queens = queens and (queens - 1L)
            var targets = BitboardAttacks.queenAttacks(from, occ) and targetMask
            if ((pinnedMask and SquareIndex.bit(from)) != 0L) {
                targets = targets and pinRays[from]
            }
            while (targets != 0L) {
                val to = java.lang.Long.numberOfTrailingZeros(targets)
                targets = targets and (targets - 1L)
                val flags = if (board.mailbox[to] != Piece.NONE) Move.FLAG_CAPTURE else Move.FLAG_NONE
                out.add(Move.create(from, to, flags = flags))
                if (stopOnFirst) return
            }
        }
    }

    fun perft(board: ChessBoard, depth: Int): Long {
        if (depth <= 0) return 1L
        val moves = MoveList(128)
        generateLegalMoves(board, moves)
        if (depth == 1) return moves.size.toLong()
        var nodes = 0L
        for (i in 0 until moves.size) {
            board.push(moves[i])
            nodes += perft(board, depth - 1)
            board.pop()
        }
        return nodes
    }
}
