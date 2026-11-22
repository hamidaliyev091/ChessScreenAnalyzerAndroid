package com.chessscreenanalyzer.android.core.chess

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChessCoreUnitTest {
    @Test
    fun `king on a1 bit-index 0 is handled safely`() {
        val validA1 = "4k3/8/8/8/8/8/8/K7 w - - 0 1"
        val b = ChessBoard.fromFen(validA1)
        assertEquals(SquareIndex.A1, b.kingSquare(Piece.WHITE))
        assertEquals(0, b.kingSquare(Piece.WHITE))
        assertTrue(FenValidator.validate(validA1).isValid)

        val blackA1 = "8/8/8/8/8/8/8/k3K3 w - - 0 1"
        val b2 = ChessBoard.fromFen(blackA1)
        assertEquals(SquareIndex.A1, b2.kingSquare(Piece.BLACK))
        assertTrue(FenValidator.validate(blackA1).isValid)
    }

    @Test
    fun `en passant horizontal pin and check evasion work accurately`() {
        // Horizontal pin: Ka5, Pe5, pd5, rh5 with EP d6 would expose Ka5 to rh5
        val epPinned = ChessBoard.fromFen("8/8/8/K2pP2r/8/8/8/4k3 w - d6 0 1")
        assertTrue(FenValidator.validate("8/8/8/K2pP2r/8/8/8/4k3 w - d6 0 1").isValid)
        val ucis = epPinned.legalMoves().map { it.toUci() }
        assertFalse("e5d6" in ucis, "Horizontally pinned EP capture must be illegal")
        assertTrue("e5e6" in ucis)

        // EP captures the checking pawn: Ke4 checked by Black pawn f5 after f7-f5; e5xf6 e.p. is legal!
        val epCheckEvasion = ChessBoard.fromFen("4k3/8/8/4Pp2/4K3/8/8/8 w - f6 0 1")
        val evasionMoves = epCheckEvasion.legalMoves().map { it.toUci() }
        assertTrue("e5f6" in evasionMoves, "EP capture removing checking pawn must be legal")
    }

    @Test
    fun `castling rights are stripped when rook is captured or king or rook moves`() {
        val board = ChessBoard.fromFen("r3k2r/8/8/8/8/8/1B6/R3K2R w KQkq - 0 1")
        // White Bishop on b2 captures Black Rook on h8 -> must strip Black kingside castling ('k')
        val capRook = board.pushUci("b2h8")
        assertNotNull(capRook)
        assertEquals("KQq", board.castlingString())
        board.pop()
        assertEquals("KQkq", board.castlingString())

        // White King moves -> strips both K and Q
        assertNotNull(board.pushUci("e1d1"))
        assertEquals("kq", board.castlingString())
        board.pop()
        assertEquals("KQkq", board.castlingString())
    }

    @Test
    fun `game over covers checkmate, stalemate, insufficient material, 50-move, and 75-move`() {
        val mate = ChessBoard.fromFen("7k/6Q1/6K1/8/8/8/8/8 b - - 0 1")
        assertTrue(mate.isCheckmate())
        assertTrue(mate.isGameOver())
        assertEquals("1-0", mate.result())

        val blackMatesWhite = ChessBoard.fromFen("8/8/8/8/8/6k1/6q1/7K w - - 0 1")
        assertTrue(blackMatesWhite.isCheckmate())
        assertEquals("0-1", blackMatesWhite.result())

        val stale = ChessBoard.fromFen("7k/5Q2/6K1/8/8/8/8/8 b - - 0 1")
        assertTrue(stale.isStalemate())
        assertTrue(stale.isGameOver())
        assertEquals("1/2-1/2", stale.result())

        // Insufficient material variants
        assertTrue(ChessBoard.fromFen("4k3/8/8/8/8/8/8/4K3 w - - 0 1").isGameOver())
        assertTrue(ChessBoard.fromFen("4k3/8/8/8/8/8/4N3/4K3 w - - 0 1").isGameOver())
        assertTrue(ChessBoard.fromFen("4k3/8/8/8/8/8/4B3/4K3 w - - 0 1").isGameOver())
        // Same-color bishops on c6 and e6
        assertTrue(ChessBoard.fromFen("8/8/2BKb3/8/8/4k3/8/8 b - - 0 41").isGameOver())
        // Opposite-color bishops are NOT automatic insufficient material in FIDE / python-chess
        assertFalse(ChessBoard.fromFen("8/8/2BK4/4b3/8/4k3/8/8 b - - 0 41").isGameOver())

        // 50-move (claimable) vs 75-move (automatic)
        val fifty = ChessBoard.fromFen("4k3/8/8/8/8/8/4R3/4K3 w - - 100 60")
        assertTrue(fifty.isFiftyMoves())
        assertFalse(fifty.isGameOver(claimDraw = false))
        assertTrue(fifty.isGameOver(claimDraw = true))
        assertEquals("1/2-1/2", fifty.result(claimDraw = true))

        val seventyFive = ChessBoard.fromFen("4k3/8/8/8/8/8/4R3/4K3 w - - 150 90")
        assertTrue(seventyFive.isSeventyFiveMoves())
        assertTrue(seventyFive.isGameOver())
        assertEquals("1/2-1/2", seventyFive.result())
    }

    @Test
    fun `fen validator helpers build, parse, and validate placements`() {
        val startChars = FenValidator.parseFenPlacement(ChessBoard.STARTING_FEN)
        assertNotNull(startChars)
        assertEquals(64, startChars!!.size)
        assertEquals('r', startChars[0])
        assertEquals('R', startChars[63])
        assertEquals(ChessBoard.STARTING_FEN, FenValidator.buildFen(startChars))
        assertEquals("KQkq", BoardDiffMatcher.inferCastlingRights(startChars))
        assertTrue(FenValidator.validatePlacement(startChars).isValid)

        assertEquals("a8", FenValidator.indexToSquare(0))
        assertEquals("h1", FenValidator.indexToSquare(63))
        assertEquals(0, FenValidator.squareToIndex("a8"))
        assertEquals(63, FenValidator.squareToIndex("h1"))

        assertTrue(FenValidator.isLegalMove(ChessBoard.STARTING_FEN, "e2e4"))
        assertFalse(FenValidator.isLegalMove(ChessBoard.STARTING_FEN, "e2e5"))

        // Bad placement cases
        val pawnBackRank = startChars.toMutableList().apply { this[0] = 'P' }
        assertFalse(FenValidator.validatePlacement(pawnBackRank).isValid)

        // Bad castling rights in FEN
        assertFalse(FenValidator.validate("4k3/8/8/8/8/8/8/4K3 w K - 0 1").isValid)
        // Opponent in check
        assertFalse(FenValidator.validate("4k3/8/8/8/8/8/4Q3/4K3 w - - 0 1").isValid)
        // Impossible double check along same file (opposite sides of Ke4)
        assertTrue(FenValidator.validate("4r3/4r3/8/8/8/8/8/4K2k w - - 0 1").isValid)
        assertFalse(FenValidator.validate("4r3/8/8/8/4K3/8/8/4r2k w - - 0 1").isValid)
        // Impossible EP check (already in check before double push)
        assertFalse(FenValidator.validate("7r/8/8/3pP3/8/8/8/6kK w - d6 0 1").isValid)
    }

    @Test
    fun `san disambiguation and ep fen output match python-chess`() {
        // Three queens on a1, a5, e1 all able to reach e5 -> Qa1e5+ / Q5e5+ / Qee5+
        val qBoard = ChessBoard.fromFen("4k3/8/8/Q7/8/8/8/Q3Q2K w - - 0 1")
        assertEquals("Qa1e5+", SanFormatter.formatUci(qBoard, "a1e5"))
        assertEquals("Q5e5+", SanFormatter.formatUci(qBoard, "a5e5"))
        assertEquals("Qee5+", SanFormatter.formatUci(qBoard, "e1e5"))

        // Double push with no legal EP capture outputs '-' in fen() by default
        val b = ChessBoard.startingPosition()
        assertNotNull(b.pushUci("e2e4"))
        assertEquals(SquareIndex.E3, b.epSquare)
        assertEquals("rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1", b.fen())
        assertEquals("rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1", b.fen(enPassantLegalOnly = false))
    }

    @Test
    fun `board diff matcher handles promotions, underpromotions, and fen inference`() {
        val prePromo = "8/4K3/8/1B6/6b1/4k3/6p1/8 b - - 3 36"
        val underPromo = "8/4K3/8/1B6/6b1/4k3/8/6n1 w - - 0 37"
        val mv = BoardDiffMatcher.inferMoveBetweenFens(prePromo, underPromo)
        assertNotNull(mv)
        assertEquals("g2g1n", mv!!.toUci())

        val b = ChessBoard.fromFen(prePromo)
        val matched = BoardDiffMatcher.matchPromotionMove(
            b,
            "g2",
            "g1",
            "8/4K3/8/1B6/6b1/4k3/8/6n1",
        )
        assertNotNull(matched)
        assertEquals(Piece.WHITE, matched!!.sideToMove)

        assertNull(BoardDiffMatcher.matchPromotionMove(b, "g2", "g1", "8/4K3/8/1B6/6b1/4k3/6p1/8"))
    }
}
