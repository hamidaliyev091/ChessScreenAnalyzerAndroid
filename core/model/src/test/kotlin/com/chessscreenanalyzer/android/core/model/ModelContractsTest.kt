package com.chessscreenanalyzer.android.core.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ModelContractsTest {
    private val json = Json { encodeDefaults = true }

    @Test
    fun `enum values and ids match desktop contracts`() {
        assertEquals("white_bottom", BoardOrientation.WHITE_BOTTOM.id)
        assertEquals("black_bottom", BoardOrientation.BLACK_BOTTOM.id)
        assertEquals("auto", BoardOrientation.AUTO.id)
        assertEquals(BoardOrientation.BLACK_BOTTOM, BoardOrientation.fromId("black_bottom"))
        assertEquals(BoardOrientation.AUTO, BoardOrientation.fromId("unknown"))

        assertEquals("overlay", AppMode.OVERLAY.id)
        assertEquals("autoclick", AppMode.AUTOCLICK.id)
        assertEquals(AppMode.AUTOCLICK, AppMode.fromId("AUTOCLICK"))

        assertEquals(listOf('q', 'n', 'r', 'b'), PromotionProfile.AUTO.order)
        assertEquals(listOf('q', 'n', 'r', 'b'), PromotionProfile.LICHESS.order)
        assertEquals(listOf('q', 'r', 'b', 'n'), PromotionProfile.CHESSCOM.order)
        assertEquals(1, PromotionProfile.LICHESS.slotIndexFor('N'))
        assertEquals(3, PromotionProfile.CHESSCOM.slotIndexFor('n'))

        assertEquals(11, MachineState.entries.size)
        assertEquals(2, GestureStyle.entries.size)
        assertEquals(4, OemFamily.entries.size)
        assertEquals(4, FlagSecureMode.entries.size)
        assertEquals(6, GameOverReason.entries.size)
        assertEquals(3, SpeedProfile.entries.size)
        assertEquals(SpeedProfile.NORMAL, SpeedProfile.fromId("normal"))
        assertEquals(SpeedProfile.FAST, SpeedProfile.fromId("FAST"))
        assertEquals(SpeedProfile.AUTO_CLOCK, SpeedProfile.fromId("unknown"))
    }

    @Test
    fun `analysis result helpers normalize mate and cp scores`() {
        val cpResult = AnalysisResult(
            fen = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1",
            lines = listOf(
                AnalysisLine(
                    multipv = 1,
                    move = "e7e5",
                    pv = listOf("e7e5", "g1f3", "b8c6"),
                    scoreCp = -24,
                    scoreWhiteCp = 24,
                    depth = 16,
                    seldepth = 22,
                    nodes = 123456L,
                    nps = 650000L,
                    wdl = WdlStats(310, 480, 210),
                )
            ),
            elapsedMs = 420L,
        )
        assertEquals("e7e5", cpResult.bestMove)
        assertEquals(-24, cpResult.scoreCp)
        assertEquals(24, cpResult.scoreWhiteCp)
        assertNull(cpResult.mate)
        assertEquals("g1f3", cpResult.effectiveThreatMove)
        assertEquals("+0.24", AnalysisResult.formatScoreWhite(cpResult.scoreWhiteCp, cpResult.mateWhite))

        val mateResult = AnalysisResult(
            fen = "7k/6Q1/6K1/8/8/8/8/8 b - - 0 1",
            lines = listOf(
                AnalysisLine(multipv = 1, move = "h8g8", pv = listOf("h8g8"), mate = -2, mateWhite = 2)
            ),
        )
        assertEquals(-99998, mateResult.scoreCp)
        assertEquals(2, mateResult.mateWhite)
        assertEquals("+M2", AnalysisResult.formatScoreWhite(mateResult.scoreWhiteCp, mateResult.mateWhite))
        assertEquals("-M3", AnalysisResult.formatScoreWhite(null, -3))
        assertEquals("?", AnalysisResult.formatScoreWhite(null, null))
    }

    @Test
    fun `screen rect geometry handles white_bottom, black_bottom, clamping, and promotion slots`() {
        val rect = ScreenRect(left = 100, top = 200, width = 800, height = 800)
        assertEquals(900, rect.right)
        assertEquals(1000, rect.bottom)
        assertEquals(500, rect.centerX)
        assertEquals(600, rect.centerY)

        // Clamping with margin
        assertEquals(102 to 202, rect.clampPoint(50, 50, margin = 2))
        assertEquals(897 to 997, rect.clampPoint(950, 1050, margin = 2))

        // White bottom: a8 top-left, h1 bottom-right
        assertEquals(150 to 250, rect.squareToScreen("a8", BoardOrientation.WHITE_BOTTOM))
        assertEquals(850 to 950, rect.squareToScreen("h1", BoardOrientation.WHITE_BOTTOM))

        // Black bottom (180-degree mirror): h1 top-left, a8 bottom-right, g1 is (row=0, col=1)
        assertEquals(150 to 250, rect.squareToScreen("h1", BoardOrientation.BLACK_BOTTOM))
        assertEquals(850 to 950, rect.squareToScreen("a8", BoardOrientation.BLACK_BOTTOM))
        assertEquals(250 to 250, rect.squareToScreen("g1", BoardOrientation.BLACK_BOTTOM))

        // Inset edge margin pushes outer column centers inward when larger than half square
        val (ax, _) = rect.squareToScreen("a4", BoardOrientation.WHITE_BOTTOM, insetEdgeMarginPx = 80)
        assertEquals(180, ax)
        val (hx, _) = rect.squareToScreen("h4", BoardOrientation.WHITE_BOTTOM, insetEdgeMarginPx = 80)
        assertEquals(819, hx)

        // Promotion slots extend inward along the file
        assertEquals(
            listOf("e8", "e7", "e6", "e5"),
            rect.promotionSlotSquares("e8", BoardOrientation.WHITE_BOTTOM),
        )
        assertEquals(
            listOf("g1", "g2", "g3", "g4"),
            rect.promotionSlotSquares("g1", BoardOrientation.BLACK_BOTTOM),
        )
        assertEquals(
            listOf("g1", "g2", "g3", "g4"),
            rect.promotionSlotSquares("g1", BoardOrientation.WHITE_BOTTOM),
        )
        assertEquals(
            listOf("a8", "a7", "a6", "a5"),
            rect.promotionSlotSquares("a8", BoardOrientation.BLACK_BOTTOM),
        )

        val centers = rect.promotionSlotCenters("g1", BoardOrientation.BLACK_BOTTOM)
        assertEquals(listOf(250 to 250, 250 to 350, 250 to 450, 250 to 550), centers)

        assertThrows<IllegalArgumentException> {
            rect.squareToScreen("z9", BoardOrientation.WHITE_BOTTOM)
        }
    }

    @Test
    fun `config defaults, sanitization, and telemetry serialization work cleanly`() {
        val cfg = ChessConfig()
        assertEquals(2, cfg.threads)
        assertEquals(64, cfg.hashMb)
        assertEquals(3, cfg.multipv)
        assertEquals(800L, cfg.analysisTimeMs)
        assertEquals(2.0f, cfg.fps)
        assertEquals(2, cfg.stabilityFrames)
        assertEquals(0.55f, cfg.confidenceThreshold)
        assertEquals(AppMode.OVERLAY, cfg.mode)
        assertEquals(BoardOrientation.AUTO, cfg.orientation)
        assertTrue(cfg.requireArm)
        assertEquals(GestureStyle.TAP_TAP, cfg.gestureStyle)
        assertEquals(PromotionProfile.AUTO, cfg.promotionProfile)
        assertFalse(cfg.autoQueen)
        assertEquals(SpeedProfile.AUTO_CLOCK, cfg.speedProfile)

        val normalTiming = ScrambleTimingProfile(
            movetimeMs = 800L,
            maxDepth = 16,
            verifyInitialSettleMs = 320L,
            tapDurationMs = 50L,
            interTapDelayMs = 95L,
            stabilityFramesRequired = 2,
            allowImmediateOccupancyFallback = false,
        )
        assertFalse(normalTiming.isTimeScramble)
        val fastTiming = normalTiming.copy(verifyInitialSettleMs = 150L)
        assertTrue(fastTiming.isTimeScramble)
        val bulletTiming = normalTiming.copy(verifyInitialSettleMs = 100L, allowImmediateOccupancyFallback = true)
        assertTrue(bulletTiming.isTimeScramble)

        val dirty = ChessConfig(threads = 99, multipv = 0, arrowOpacity = 500, fps = Float.NaN)
        val clean = dirty.sanitized()
        assertEquals(16, clean.threads)
        assertEquals(1, clean.multipv)
        assertEquals(255, clean.arrowOpacity)
        assertEquals(2.0f, clean.fps)

        val snap = TelemetrySnapshot(
            state = MachineState.SHOWING_OVERLAY,
            statusMessage = "Best: e2e4",
            currentFen = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
            lastBestMoveUci = "e2e4",
            evalText = "+0.30",
            evalWhiteCp = 30,
            wdl = WdlStats(250, 520, 230),
            visionBackend = "ONNX",
            visionProvider = "XNNPACK",
            engineRunning = true,
            gameOverReason = GameOverReason.FLAGGED_SELF,
        )
        val encoded = json.encodeToString(snap)
        val decoded = json.decodeFromString<TelemetrySnapshot>(encoded)
        assertEquals(snap, decoded)
    }
}
