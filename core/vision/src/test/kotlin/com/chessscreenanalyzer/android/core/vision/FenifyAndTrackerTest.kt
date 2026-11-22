package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.chess.ChessBoard
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.FloatBuffer

private class FakeBoardReaderBackend(
    fenQueue: List<String>,
    private val emitLogits: Boolean = false,
    private val primaryProb: Float = 0.998f,
) : BoardReaderBackend {
    private val queue = ArrayDeque(fenQueue)
    var calls: Int = 0
    var lastInput: FloatArray? = null

    override val providerName: String = "XNNPACK"

    override fun isReady(): Boolean = true

    override fun run(inputTensor: FloatBuffer): FloatArray {
        calls++
        val snap = FloatArray(inputTensor.capacity())
        for (i in snap.indices) snap[i] = inputTensor.get(i)
        lastInput = snap

        val fen = if (queue.size > 1) queue.removeFirst() else queue.first()
        val pieces = FenValidator.parseFenPlacement(fen)!!
        val out = FloatArray(64 * 13) { if (emitLogits) -5.0f else 1e-4f }
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val sq = (7 - r) * 8 + c
                val ch = pieces[r * 8 + c]
                val clsId = FenifyBoardReader.READER_CLASSES.indexOf(ch)
                out[sq * 13 + clsId] = if (emitLogits) 8.0f else primaryProb
            }
        }
        return out
    }
}

class FenifyAndTrackerTest {
    private fun findContractsFile(): File {
        val candidates = listOf(
            File("contracts/parity_vectors.json"),
            File("../contracts/parity_vectors.json"),
            File("../../contracts/parity_vectors.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate contracts/parity_vectors.json")
    }

    private fun mirrorPlacementFen(fen: String): String {
        val pieces = FenValidator.parseFenPlacement(fen)!!
        val mirrored = List(64) { i -> pieces[(7 - i / 8) * 8 + (7 - i % 8)] }
        return FenValidator.buildFen(mirrored)
    }

    @Test
    fun decodeAppliesBottomUpOrderAndSoftmaxGuardOnRawLogits() {
        val fakeLogits = FakeBoardReaderBackend(listOf(ChessBoard.STARTING_FEN), emitLogits = true)
        val reader = FenifyBoardReader(fakeLogits)
        val dummy = ByteArray(400 * 400 * 3)
        val read = reader.readBoardFromBgr(dummy, 400, 400, orientation = BoardOrientation.WHITE_BOTTOM)
        assertNotNull(read)
        read!!
        assertEquals(FenValidator.parseFenPlacement(ChessBoard.STARTING_FEN), read.pieceChars)
        assertTrue("Softmax guard should normalize logits to probabilities near 1.0", read.meanConfidence > 0.99f)
        val row0Sum = read.squareProbs64x13[0].sum()
        assertEquals(1.0f, row0Sum, 1e-4f)
    }

    @Test
    fun autoOrientationInfersWhiteAndBlackBottomWithSecondFlipPass() {
        val cxb5 = "rnbqkbnr/p3pppp/8/1p6/2pPP3/8/1P3PPP/RNBQKBNR w - - 0 1"
        val wbPieces = FenValidator.parseFenPlacement(cxb5)!!
        assertEquals(BoardOrientation.WHITE_BOTTOM, FenifyBoardReader.inferOrientationFromPieces(wbPieces))

        val bbScreen = FenValidator.parseFenPlacement(mirrorPlacementFen(cxb5))!!
        assertEquals(BoardOrientation.BLACK_BOTTOM, FenifyBoardReader.inferOrientationFromPieces(bbScreen))

        val backend = FakeBoardReaderBackend(listOf(mirrorPlacementFen(cxb5), cxb5))
        val reader = FenifyBoardReader(backend)
        val read = reader.readBoardFromBgr(ByteArray(400 * 400 * 3), 400, 400, orientation = BoardOrientation.AUTO)!!
        assertEquals(BoardOrientation.BLACK_BOTTOM, read.resolvedOrientation)
        assertEquals(2, backend.calls)
        assertEquals(wbPieces, read.pieceChars)
    }

    @Test
    fun trackerHandlesMidgameFrame1AttachTurnCorrectionTwoPlyPromotionsAndJumps() {
        val cxb5 = "rnbqkbnr/p3pppp/8/1p6/2pPP3/8/1P3PPP/RNBQKBNR w KQkq - 0 1"
        val afterE5 = "rnbqkbnr/p3pppp/8/1p2P3/2pP4/8/1P3PPP/RNBQKBNR w KQkq - 0 1"
        val b = ChessBoard.fromFen(cxb5).apply {
            pushUci("e4e5")
            pushUci("e7e6")
        }
        val after2Ply = b.fen()

        val reader = FenifyBoardReader(FakeBoardReaderBackend(listOf(cxb5, afterE5, after2Ply)))
        val tracker = NeuralBoardTracker(
            orientation = BoardOrientation.WHITE_BOTTOM,
            preferredTurn = "b",
            reader = reader,
        )
        val rgba = ByteBuffer.allocateDirect(400 * 400 * 4)
        val crop = ScreenRect(0, 0, 400, 400)

        val fen1 = tracker.detect(rgba, 400, 400, 400 * 4, 4, crop)!!
        assertTrue(fen1.startsWith("rnbqkbnr/p3pppp/8/1p6/2pPP3/8/1P3PPP/RNBQKBNR b KQkq"))

        // Auto-corrects turn when White plays e4e5 -> now Black to move
        val fen2 = tracker.detect(rgba, 400, 400, 400 * 4, 4, crop)!!
        assertTrue(fen2.startsWith("rnbqkbnr/p3pppp/8/1p2P3/2pP4/8/1P3PPP/RNBQKBNR b KQkq"))

        // 2-ply match directly from cxb5 -> after2Ply
        val tracker2 = NeuralBoardTracker(
            orientation = BoardOrientation.WHITE_BOTTOM,
            preferredTurn = "w",
            reader = FenifyBoardReader(FakeBoardReaderBackend(listOf(cxb5, after2Ply))),
        )
        assertTrue(tracker2.detect(rgba, 400, 400, 400 * 4, 4, crop)!!.startsWith("rnbqkbnr/p3pppp"))
        assertEquals(after2Ply, tracker2.detect(rgba, 400, 400, 400 * 4, 4, crop))

        // Underpromotion n
        val promoPre = "4k3/2P5/8/8/8/8/8/4K3 w - - 0 1"
        val promoPost = "2N1k3/8/8/8/8/8/8/4K3 b - - 0 1"
        val tracker3 = NeuralBoardTracker(
            orientation = BoardOrientation.WHITE_BOTTOM,
            preferredTurn = "w",
            reader = FenifyBoardReader(FakeBoardReaderBackend(listOf(promoPre, promoPost))),
        )
        assertNotNull(tracker3.detect(rgba, 400, 400, 400 * 4, 4, crop))
        val fenP = tracker3.detect(rgba, 400, 400, 400 * 4, 4, crop)!!
        assertEquals("2N1k3/8/8/8/8/8/8/4K3", fenP.substringBefore(' '))
    }

    @Test
    fun trackerReplaysParityVectorDiffsAndEnforcesJumpConfidenceGate() {
        val root = Json.parseToJsonElement(findContractsFile().readText()).jsonObject
        val diffs = root.getValue("diffs").jsonArray
        assertTrue(diffs.isNotEmpty())

        val rgba = ByteBuffer.allocateDirect(400 * 400 * 4)
        val crop = ScreenRect(0, 0, 400, 400)
        for (item in diffs) {
            val obj = item.jsonObject
            val baseFen = obj.getValue("base_fen").jsonPrimitive.content
            val targetBoardFen = obj.getValue("target_board_fen").jsonPrimitive.content
            val targetTurn = obj.getValue("target_turn").jsonPrimitive.content

            // Direct BoardDiffMatcher contract check against full FEN (including EP square)
            val baseBoard = ChessBoard.fromFen(baseFen)
            val moves = obj.getValue("moves").jsonArray.map { it.jsonPrimitive.content }
            val matched = if (moves.size == 1) {
                com.chessscreenanalyzer.android.core.chess.BoardDiffMatcher.matchOnePly(baseBoard, targetBoardFen)
            } else {
                com.chessscreenanalyzer.android.core.chess.BoardDiffMatcher.matchTwoPly(baseBoard, targetBoardFen)
            }
            assertNotNull("Diff $moves from $baseFen must match", matched)
            assertEquals(targetBoardFen, matched!!.boardFen())
            assertEquals(targetTurn, if (matched.sideToMove == com.chessscreenanalyzer.android.core.chess.Piece.WHITE) "w" else "b")

            // NeuralBoardTracker end-to-end check (when baseFen has an active EP square from prior unseen move,
            // seed the preceding double-push so tracker naturally acquires EP state before the capture)
            val epField = baseFen.split(' ')[3]
            val fensToFeed = if (epField != "-") {
                val preEpBoard = "8/2p1k3/8/3P4/8/8/4K3/8 b - - 0 1"
                listOf(preEpBoard, baseFen, "$targetBoardFen $targetTurn - - 0 1")
            } else {
                listOf(baseFen, "$targetBoardFen $targetTurn - - 0 1")
            }
            val tracker = NeuralBoardTracker(
                orientation = BoardOrientation.WHITE_BOTTOM,
                preferredTurn = fensToFeed.first().split(' ')[1],
                reader = FenifyBoardReader(FakeBoardReaderBackend(fensToFeed)),
            )
            repeat(fensToFeed.size - 1) {
                assertNotNull(tracker.detect(rgba, 400, 400, 400 * 4, 4, crop))
            }
            val outFen = tracker.detect(rgba, 400, 400, 400 * 4, 4, crop)!!
            assertEquals(targetBoardFen, outFen.substringBefore(' '))
            assertEquals(targetTurn, outFen.split(' ')[1])
        }

        // High-confidence jump (>= 0.85) requires >= 3 consecutive matching reads; 1-frame hallucination is rejected
        val mid = "rnbqkbnr/p3pppp/8/1p6/2pPP3/8/1P3PPP/RNBQKBNR w - - 0 1"
        val end = "8/5pk1/6p1/8/3Q4/8/5PPP/6K1 w - - 0 1"
        val jumpTracker = NeuralBoardTracker(
            orientation = BoardOrientation.WHITE_BOTTOM,
            preferredTurn = "w",
            reader = FenifyBoardReader(FakeBoardReaderBackend(listOf(mid, end, end, end), primaryProb = 0.99f)),
        )
        assertNotNull(jumpTracker.detect(rgba, 400, 400, 400 * 4, 4, crop))
        assertNull("1st jump frame must be debounced", jumpTracker.detect(rgba, 400, 400, 400 * 4, 4, crop))
        assertNull("2nd jump frame must still wait for 3rd confirmation", jumpTracker.detect(rgba, 400, 400, 400 * 4, 4, crop))
        val adopted = jumpTracker.detect(rgba, 400, 400, 400 * 4, 4, crop)!!
        assertEquals("8/5pk1/6p1/8/3Q4/8/5PPP/6K1", adopted.substringBefore(' '))

        // Low-confidence jump (< 0.85) is rejected even after 3 frames
        val lowConfTracker = NeuralBoardTracker(
            orientation = BoardOrientation.WHITE_BOTTOM,
            preferredTurn = "w",
            reader = FenifyBoardReader(FakeBoardReaderBackend(listOf(mid, end, end, end), primaryProb = 0.75f)),
        )
        assertNotNull(lowConfTracker.detect(rgba, 400, 400, 400 * 4, 4, crop))
        assertNull(lowConfTracker.detect(rgba, 400, 400, 400 * 4, 4, crop))
        assertNull(lowConfTracker.detect(rgba, 400, 400, 400 * 4, 4, crop))
        assertNull(lowConfTracker.detect(rgba, 400, 400, 400 * 4, 4, crop))
    }

    @Test
    fun isMovePlayedAndSelfCheckBehaveCleanly() {
        val afterMove = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"
        val tracker = NeuralBoardTracker(
            orientation = BoardOrientation.WHITE_BOTTOM,
            reader = FenifyBoardReader(FakeBoardReaderBackend(listOf(afterMove))),
        )
        val rgba = ByteBuffer.allocateDirect(400 * 400 * 4)
        val crop = ScreenRect(0, 0, 400, 400)
        assertTrue(tracker.isMovePlayed(rgba, 400, 400, 400 * 4, 4, crop, "e2", "e4"))
        assertFalse(tracker.isMovePlayed(rgba, 400, 400, 400 * 4, 4, crop, "e4", "e5"))
        assertTrue(tracker.selfCheck(rgba, 400, 400, 400 * 4, 4, crop).first)
    }

    @Test
    fun chessComNeoUnhighlightedD4AndHighlightedC3BlackQueenColorCorrectionAndLegalDisambiguation() {
        // Position before 36... Qxc3: White King g1, White Rook f1, White Queen c3 (to be captured)
        // Black King g8, Black Queen d4 (charcoal Neo black queen that fenify misreads as 'Q').
        val baseFen = "6k1/8/8/8/3q4/2Q5/8/5RK1 b - - 0 36"
        val afterQxc3Fen = "6k1/8/8/8/8/2q5/8/5RK1 w - - 0 37"
        // Mock fenify outputs 'Q' instead of 'q' on d4 (unhighlighted) and then on c3 (highlighted)
        val misreadD4Fen = "6k1/8/8/8/3Q4/2Q5/8/5RK1 b - - 0 36"
        val misreadC3Fen = "6k1/8/8/8/8/2Q5/8/5RK1 w - - 0 37"

        val imgSize = 400
        val cell = imgSize / 8
        fun renderNeoBoard(pieces: List<Char?>, highlightedSquares: Set<Int>): ByteBuffer {
            val buf = ByteBuffer.allocateDirect(imgSize * imgSize * 4)
            for (r in 0 until 8) {
                for (c in 0 until 8) {
                    val idx = r * 8 + c
                    val isLight = (r + c) % 2 == 0
                    val bg = if (idx in highlightedSquares) {
                        Triple(186, 202, 68) // Chess.com yellow-green highlight
                    } else if (isLight) {
                        Triple(238, 238, 210)
                    } else {
                        Triple(118, 150, 86)
                    }
                    val piece = pieces[idx]
                    val x0 = c * cell
                    val y0 = r * cell
                    for (py in y0 until y0 + cell) {
                        val v = (py - y0).toFloat() / cell.toFloat()
                        for (px in x0 until x0 + cell) {
                            val u = (px - x0).toFloat() / cell.toFloat()
                            val inBody = piece != null && u in 0.28f..0.72f && v in 0.25f..0.75f
                            val isCrownTip = piece != null && (piece == 'Q' || piece == 'q') &&
                                u in 0.36f..0.64f && v in 0.26f..0.32f
                            val rgb = when {
                                isCrownTip && piece!!.isLowerCase() -> Triple(220, 220, 220) // bright rim highlight on Neo black queen
                                inBody && piece!!.isUpperCase() -> Triple(242, 240, 235)
                                inBody && piece!!.isLowerCase() -> Triple(68, 66, 64)
                                else -> bg
                            }
                            val off = (py * imgSize + px) * 4
                            buf.put(off, rgb.first.toByte())
                            buf.put(off + 1, rgb.second.toByte())
                            buf.put(off + 2, rgb.third.toByte())
                            buf.put(off + 3, 255.toByte())
                        }
                    }
                }
            }
            buf.rewind()
            return buf
        }

        val frame1 = renderNeoBoard(FenValidator.parseFenPlacement(baseFen)!!, emptySet())
        val frame2 = renderNeoBoard(FenValidator.parseFenPlacement(afterQxc3Fen)!!, setOf(42 /* c3 */))
        val crop = ScreenRect(0, 0, imgSize, imgSize)

        val reader1 = FenifyBoardReader(FakeBoardReaderBackend(listOf(misreadC3Fen)))
        val tracker = NeuralBoardTracker(
            orientation = BoardOrientation.WHITE_BOTTOM,
            preferredTurn = "w",
            reader = reader1,
        )
        // Seed initial state cleanly at move 36 (Black to move)
        assertTrue(tracker.forceSyncFen(baseFen))
        // Next frame: 36... Qxc3 where mock backend misreads c3 as White Queen 'Q'
        val fenAfterCapture = tracker.detect(frame2, imgSize, imgSize, imgSize * 4, 4, crop)
        assertNotNull(fenAfterCapture)
        assertEquals("6k1/8/8/8/8/2q5/8/5RK1", fenAfterCapture!!.substringBefore(' '))
        assertEquals("w", fenAfterCapture.split(' ')[1])
        assertEquals("37", fenAfterCapture.split(' ')[5])

        // Also verify unhighlighted d4 Neo Black Queen is corrected directly by PieceColorVerifier
        val read1 = FenifyBoardReader(FakeBoardReaderBackend(listOf(misreadD4Fen)))
            .readBoard(frame1, imgSize, imgSize, imgSize * 4, 4, crop, BoardOrientation.WHITE_BOTTOM)!!
        assertEquals('q', read1.pieceChars[4 * 8 + 3])

        // And verify legal-move disambiguation rescues even when pixel contrast is flat (e.g. blank buffer)
        val blankFrame = ByteBuffer.allocateDirect(imgSize * imgSize * 4)
        val trackerLegalOnly = NeuralBoardTracker(
            orientation = BoardOrientation.WHITE_BOTTOM,
            preferredTurn = "w",
            reader = FenifyBoardReader(FakeBoardReaderBackend(listOf(misreadC3Fen))),
        )
        assertTrue(trackerLegalOnly.forceSyncFen(baseFen))
        val rescued = trackerLegalOnly.detect(blankFrame, imgSize, imgSize, imgSize * 4, 4, crop)
        assertNotNull(rescued)
        assertEquals("6k1/8/8/8/8/2q5/8/5RK1", rescued!!.substringBefore(' '))
        assertEquals("37", rescued.split(' ')[5])
    }

    @Test
    fun pieceColorVerifierNeverFlipsWhitePiecesOnLightCreamOrYellowHighlightedSquares() {
        val imgSize = 400
        val cell = imgSize / 8
        // Standard White piece on light cream square (e4 = fenIdx 36 -> row 4, col 4 -> light) and on yellow highlight (d4 = fenIdx 35 -> dark)
        val fen = "4k3/8/8/8/3PQ3/8/8/4K3 w - - 0 1"
        val pieces = FenValidator.parseFenPlacement(fen)!!
        val buf = ByteBuffer.allocateDirect(imgSize * imgSize * 4)
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val idx = r * 8 + c
                val isLight = (r + c) % 2 == 0
                val isYellowHighlight = (r == 4 && c == 4) // e4 Queen highlighted in yellow-green
                val bg = when {
                    isYellowHighlight -> Triple(205, 210, 102)
                    isLight -> Triple(238, 238, 210)
                    else -> Triple(118, 150, 86)
                }
                val ch = pieces[idx]
                val x0 = c * cell
                val y0 = r * cell
                for (py in y0 until y0 + cell) {
                    val v = (py - y0).toFloat() / cell.toFloat()
                    for (px in x0 until x0 + cell) {
                        val u = (px - x0).toFloat() / cell.toFloat()
                        val inOuterStroke = ch != null && u in 0.24f..0.76f && v in 0.22f..0.78f &&
                            (u !in 0.34f..0.66f || v !in 0.34f..0.66f)
                        val inInnerFill = ch != null && u in 0.34f..0.66f && v in 0.34f..0.66f
                        val rgb = when {
                            inInnerFill && ch!!.isUpperCase() -> Triple(246, 245, 240)
                            inOuterStroke && ch!!.isUpperCase() -> Triple(42, 40, 38) // dark outline around White Neo piece
                            inInnerFill && ch!!.isLowerCase() -> Triple(68, 66, 64)
                            inOuterStroke && ch!!.isLowerCase() -> Triple(68, 66, 64)
                            else -> bg
                        }
                        val off = (py * imgSize + px) * 4
                        buf.put(off, rgb.first.toByte())
                        buf.put(off + 1, rgb.second.toByte())
                        buf.put(off + 2, rgb.third.toByte())
                        buf.put(off + 3, 255.toByte())
                    }
                }
            }
        }
        buf.rewind()

        val read = FenifyBoardReader(FakeBoardReaderBackend(listOf(fen)))
            .readBoard(buf, imgSize, imgSize, imgSize * 4, 4, ScreenRect(0, 0, imgSize, imgSize), BoardOrientation.WHITE_BOTTOM)!!
        assertEquals('P', read.pieceChars[4 * 8 + 3])
        assertEquals('Q', read.pieceChars[4 * 8 + 4])
        assertEquals('K', read.pieceChars[7 * 8 + 4])
        assertEquals('k', read.pieceChars[0 * 8 + 4])
    }

    @Test
    fun autoOrientationResolvesWhiteBottomOnRuyLopezPostCastlingEvenWithMissingOrInvalidF1() {
        val afterD6MissingF1 = "r1bqkb1r/ppp2ppp/2np1n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQ2K1 w kq - 0 5"
        val invertedBogusFen = "1K2QBNR/PPP1PPPP/2N5/3P4/3p2B1/2n1pn2/ppp2ppp/r1bkqb1r w - - 0 1"

        assertTrue(FenifyBoardReader.isUpsideDownBoardPlacement(FenValidator.parseFenPlacement(invertedBogusFen)!!))
        assertFalse(FenifyBoardReader.isUpsideDownBoardPlacement(FenValidator.parseFenPlacement(afterD6MissingF1)!!))
        val blackBottomRawScreen = FenValidator.parseFenPlacement(mirrorPlacementFen(afterD6MissingF1))!!
        assertTrue(FenifyBoardReader.isUpsideDownBoardPlacement(blackBottomRawScreen))
        assertEquals(BoardOrientation.BLACK_BOTTOM, FenifyBoardReader.inferOrientationFromPieces(blackBottomRawScreen))

        // (a) Missing f1 Rook with stale BLACK_BOTTOM fallback -> strictly WHITE_BOTTOM in 1 pass
        val backendMissingF1 = FakeBoardReaderBackend(listOf(afterD6MissingF1, invertedBogusFen))
        val readA = FenifyBoardReader(backendMissingF1).readBoardFromBgr(
            bgrBytes = ByteArray(400 * 400 * 3),
            width = 400,
            height = 400,
            orientation = BoardOrientation.AUTO,
            fallbackOrientation = BoardOrientation.BLACK_BOTTOM,
        )
        assertNotNull(readA)
        assertEquals(BoardOrientation.WHITE_BOTTOM, readA!!.resolvedOrientation)
        assertEquals(1, backendMissingF1.calls)
        assertFalse(FenifyBoardReader.isUpsideDownBoardPlacement(readA.pieceChars))

        // (b) Pass 1 misclassifies f1 as invalid rank-1 pawn 'P' (with Rook as 2nd-highest prob)
        // while Pass 2 would emit the valid-looking 180-inverted FEN -> repairs f1 and stays WHITE_BOTTOM!
        val afterD6Valid = "r1bqkb1r/ppp2ppp/2np1n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQ1RK1 w kq - 0 5"
        val invalidF1PawnPieces = FenValidator.parseFenPlacement("r1bqkb1r/ppp2ppp/2np1n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQ1PK1")!!
        val backendInvalidPass1 = object : BoardReaderBackend {
            var calls = 0
            override val providerName: String = "XNNPACK"
            override fun isReady(): Boolean = true
            override fun run(inputTensor: FloatBuffer): FloatArray {
                calls++
                val pieces = if (calls == 1) invalidF1PawnPieces else FenValidator.parseFenPlacement(invertedBogusFen)!!
                val out = FloatArray(64 * 13) { 1e-4f }
                for (r in 0 until 8) {
                    for (c in 0 until 8) {
                        val sq = (7 - r) * 8 + c
                        val clsId = FenifyBoardReader.READER_CLASSES.indexOf(pieces[r * 8 + c])
                        out[sq * 13 + clsId] = 0.90f
                        if (calls == 1 && r == 7 && c == 5) {
                            // Rank 1 f1: 'P'=0.52f, 'R'=0.40f
                            out[sq * 13 + clsId] = 0.52f
                            out[sq * 13 + FenifyBoardReader.READER_CLASSES.indexOf('R')] = 0.40f
                        }
                    }
                }
                return out
            }
        }
        val readB = FenifyBoardReader(backendInvalidPass1).readBoardFromBgr(
            bgrBytes = ByteArray(400 * 400 * 3),
            width = 400,
            height = 400,
            orientation = BoardOrientation.AUTO,
            fallbackOrientation = BoardOrientation.BLACK_BOTTOM,
        )!!
        assertEquals(BoardOrientation.WHITE_BOTTOM, readB.resolvedOrientation)
        assertEquals(1, backendInvalidPass1.calls)
        assertEquals(FenValidator.parseFenPlacement(afterD6Valid), readB.pieceChars)
    }

    @Test
    fun castlingFollowedByD6WithDroppedF1RookMatchesCleanlyWithoutDroppingRookOrStalling() {
        val preCastle = "r1bqkb1r/pppp1ppp/2n2n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQK2R w KQkq - 4 4"
        val postCastle = ChessBoard.fromFen(preCastle).apply { pushUci("e1g1") }.fen()
        val afterD6Real = ChessBoard.fromFen(postCastle).apply { pushUci("d7d6") }.fen()
        val stationaryDroppedF1 = "r1bqkb1r/pppp1ppp/2n2n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQ2K1"
        val afterD6DroppedF1 = "r1bqkb1r/ppp2ppp/2np1n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQ2K1"

        val reader = FenifyBoardReader(
            FakeBoardReaderBackend(
                listOf(
                    stationaryDroppedF1,
                    stationaryDroppedF1,
                    stationaryDroppedF1,
                    afterD6DroppedF1,
                ),
            ),
        )
        val tracker = NeuralBoardTracker(BoardOrientation.AUTO, "w", reader)
        assertTrue(tracker.forceSyncFen(postCastle))

        val rgba = ByteBuffer.allocateDirect(400 * 400 * 4)
        val crop = ScreenRect(0, 0, 400, 400)

        // 3 frames of stationary f1 dropout must keep R on f1 and never adopt a jump dropping f1
        repeat(3) {
            val f = tracker.detect(rgba, 400, 400, 1600, 4, crop)
            assertEquals(postCastle, f)
        }

        // Next frame plays 4... d6 with f1 still dropped -> matches 1-ply d7d6 and preserves R on f1!
        val matched = tracker.detect(rgba, 400, 400, 1600, 4, crop)
        assertNotNull(matched)
        assertEquals(afterD6Real.substringBefore(' '), matched!!.substringBefore(' '))
        assertEquals("w", matched.split(' ')[1])
        assertEquals("5", matched.split(' ')[5])
        assertEquals(BoardOrientation.WHITE_BOTTOM, tracker.resolvedOrientation)
    }

    @Test
    fun pieceColorVerifierRescuesNeoWhiteRookOnDarkGreenF1() {
        val imgSize = 400
        val cell = imgSize / 8
        val realFen = "r1bqkb1r/ppp2ppp/2np1n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQ1RK1 w kq - 0 5"
        val misreadFen = "r1bqkb1r/ppp2ppp/2np1n2/1B2p3/4P3/5N2/PPPP1PPP/RNBQ1rK1 w kq - 0 5"
        val pieces = FenValidator.parseFenPlacement(realFen)!!
        val buf = ByteBuffer.allocateDirect(imgSize * imgSize * 4)

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val idx = r * 8 + c
                val isLight = (r + c) % 2 == 0
                val bg = if (isLight) Triple(238, 238, 210) else Triple(118, 150, 86)
                val ch = pieces[idx]
                val x0 = c * cell
                val y0 = r * cell
                for (py in y0 until y0 + cell) {
                    val v = (py - y0).toFloat() / cell.toFloat()
                    for (px in x0 until x0 + cell) {
                        val u = (px - x0).toFloat() / cell.toFloat()
                        // ~24% thin dark border outline + bright white interior fill on White Rook at f1
                        val inOuterStroke = ch != null && u in 0.22f..0.78f && v in 0.22f..0.78f &&
                            (u !in 0.26f..0.74f || v !in 0.26f..0.74f)
                        val inInnerFill = ch != null && u in 0.26f..0.74f && v in 0.26f..0.74f
                        val rgb = when {
                            inInnerFill && ch!!.isUpperCase() -> Triple(246, 245, 240)
                            inOuterStroke && ch!!.isUpperCase() -> Triple(42, 40, 38)
                            (inInnerFill || inOuterStroke) && ch!!.isLowerCase() -> Triple(68, 66, 64)
                            else -> bg
                        }
                        val off = (py * imgSize + px) * 4
                        buf.put(off, rgb.first.toByte())
                        buf.put(off + 1, rgb.second.toByte())
                        buf.put(off + 2, rgb.third.toByte())
                        buf.put(off + 3, 255.toByte())
                    }
                }
            }
        }
        buf.rewind()

        val read = FenifyBoardReader(FakeBoardReaderBackend(listOf(misreadFen))).readBoard(
            rgba = buf,
            imgWidth = imgSize,
            imgHeight = imgSize,
            rowStride = imgSize * 4,
            pixelStride = 4,
            cropRect = ScreenRect(0, 0, imgSize, imgSize),
            orientation = BoardOrientation.WHITE_BOTTOM,
        )!!
        assertEquals('R', read.pieceChars[7 * 8 + 5])
    }
}
