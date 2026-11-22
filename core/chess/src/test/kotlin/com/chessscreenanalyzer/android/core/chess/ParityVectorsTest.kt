package com.chessscreenanalyzer.android.core.chess

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class ParityVectorsTest {
    @Serializable
    private data class PerftEntry(
        val name: String,
        val fen: String,
        val depths: Map<String, Long>,
    )

    @Serializable
    private data class PositionEntry(
        val fen: String,
        val valid: Boolean,
        val legal_moves: List<String>,
        val san_sample: Map<String, String>,
        val in_check: Boolean,
        val game_over: Boolean,
    )

    @Serializable
    private data class DiffEntry(
        val base_fen: String,
        val moves: List<String>,
        val target_board_fen: String,
        val target_turn: String,
    )

    @Serializable
    private data class ParityRoot(
        val version: Int,
        val perft: List<PerftEntry>,
        val positions: List<PositionEntry>,
        val diffs: List<DiffEntry>,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun loadParityVectors(): ParityRoot {
        val candidates = listOf(
            File("contracts/parity_vectors.json"),
            File("../contracts/parity_vectors.json"),
            File("../../contracts/parity_vectors.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate contracts/parity_vectors.json from ${File(".").absolutePath}")
        return json.decodeFromString(file.readText())
    }

    @Test
    fun `perft passes across all 6 canonical positions`() {
        val root = loadParityVectors()
        assertEquals(6, root.perft.size)

        for (entry in root.perft) {
            val board = ChessBoard.fromFen(entry.fen)
            for ((depthStr, expectedNodes) in entry.depths) {
                val depth = depthStr.toInt()
                val actual = MoveGenerator.perft(board, depth)
                assertEquals(
                    expectedNodes,
                    actual,
                    "Perft mismatch on ${entry.name} depth $depth (${entry.fen})"
                )
            }
        }
    }

    @Test
    fun `10000 positions match python-chess validity, legal moves, check, game_over, and SAN`() {
        val root = loadParityVectors()
        assertEquals(10_000, root.positions.size)

        val moveList = MoveList(256)
        for ((index, pos) in root.positions.withIndex()) {
            val validation = FenValidator.validate(pos.fen)
            assertEquals(
                pos.valid,
                validation.isValid,
                "Position #$index validity mismatch (${validation.error}): ${pos.fen}"
            )
            if (!pos.valid) continue

            val board = ChessBoard.fromFen(pos.fen)
            assertEquals(
                pos.in_check,
                board.isInCheck(),
                "Position #$index in_check mismatch: ${pos.fen}"
            )
            assertEquals(
                pos.game_over,
                board.isGameOver(),
                "Position #$index game_over mismatch: ${pos.fen}"
            )

            MoveGenerator.generateLegalMoves(board, moveList)
            val actualUcis = ArrayList<String>(moveList.size)
            val byUci = HashMap<String, Move>(moveList.size * 2)
            for (i in 0 until moveList.size) {
                val m = moveList[i]
                val uci = m.toUci()
                actualUcis.add(uci)
                byUci[uci] = m
            }
            val expectedSorted = pos.legal_moves.sorted()
            val actualSorted = actualUcis.sorted()
            assertEquals(
                expectedSorted,
                actualSorted,
                "Position #$index legal_moves mismatch: ${pos.fen}"
            )

            for ((uci, expectedSan) in pos.san_sample) {
                val move = byUci[uci]
                assertNotNull(move, "Position #$index missing move $uci for SAN check")
                val actualSan = SanFormatter.format(board, move!!)
                assertEquals(
                    expectedSan,
                    actualSan,
                    "Position #$index SAN mismatch for $uci in ${pos.fen}"
                )
            }
        }
    }

    @Test
    fun `board diff matcher resolves all 1-ply, 2-ply, and promotion parity diffs`() {
        val root = loadParityVectors()
        assertFalse(root.diffs.isEmpty())

        for ((index, diff) in root.diffs.withIndex()) {
            val board = ChessBoard.fromFen(diff.base_fen)
            val expectedTurn = if (diff.target_turn == "w") Piece.WHITE else Piece.BLACK

            if (diff.moves.size == 1) {
                val matched = BoardDiffMatcher.matchOnePly(board, diff.target_board_fen)
                assertNotNull(matched, "Diff #$index 1-ply match failed: ${diff.moves}")
                assertEquals(expectedTurn, matched!!.sideToMove)
                assertEquals(diff.target_board_fen, matched.boardFen())

                val inferred = BoardDiffMatcher.inferMoveBetweenFens(diff.base_fen, matched.fen())
                assertNotNull(inferred)
                assertEquals(diff.moves[0], inferred!!.toUci())
            } else if (diff.moves.size == 2) {
                assertNull(BoardDiffMatcher.matchOnePly(board, diff.target_board_fen))
                val matched = BoardDiffMatcher.matchTwoPly(board, diff.target_board_fen)
                assertNotNull(matched, "Diff #$index 2-ply match failed: ${diff.moves}")
                assertEquals(expectedTurn, matched!!.sideToMove)
                assertEquals(diff.target_board_fen, matched.boardFen())
            }

            if (diff.moves[0].length == 5) {
                val fromSq = diff.moves[0].substring(0, 2)
                val toSq = diff.moves[0].substring(2, 4)
                val promoMatched = BoardDiffMatcher.matchPromotionMove(
                    board,
                    fromSq,
                    toSq,
                    diff.target_board_fen,
                )
                assertNotNull(promoMatched, "Diff #$index promotion match failed")
                assertTrue(promoMatched!!.boardFen() == diff.target_board_fen)
            }
        }
    }
}
