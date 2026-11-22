package com.chessscreenanalyzer.android.core.engine

import com.chessscreenanalyzer.android.core.model.ChessConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockTimeManagerTest {

    @Test
    fun scalesBudgetAcrossAllClockTiersAndFallsBackWhenNullOrDisabled() {
        val cfg = ChessConfig(
            analysisTimeMs = 800L,
            analysisDepth = 16,
            adaptiveClockEnabled = true,
        )

        // > 180s -> user configured budget
        val plenty = ClockTimeManager.computeBudget(cfg, 240_000L)
        assertEquals(800L, plenty.movetimeMs)
        assertEquals(16, plenty.depth)
        assertFalse(plenty.isTimeScramble)

        // 60-180s -> 450ms, depth 14
        val mid = ClockTimeManager.computeBudget(cfg, 120_000L)
        assertEquals(450L, mid.movetimeMs)
        assertEquals(14, mid.depth)
        assertFalse(mid.isTimeScramble)

        // 20-60s -> 200ms, depth 12
        val low = ClockTimeManager.computeBudget(cfg, 35_000L)
        assertEquals(200L, low.movetimeMs)
        assertEquals(12, low.depth)
        assertFalse(low.isTimeScramble)

        // < 20s -> 75ms, depth 10, time scramble = true
        val scramble = ClockTimeManager.computeBudget(cfg, 12_500L)
        assertEquals(75L, scramble.movetimeMs)
        assertEquals(10, scramble.depth)
        assertTrue(scramble.isTimeScramble)

        // Null clock fallback -> user configured budget
        val unknown = ClockTimeManager.computeBudget(cfg, null)
        assertEquals(800L, unknown.movetimeMs)
        assertEquals(16, unknown.depth)
        assertFalse(unknown.isTimeScramble)

        // Disabled -> user configured budget even under 10s
        val disabled = ClockTimeManager.computeBudget(cfg.copy(adaptiveClockEnabled = false), 5_000L)
        assertEquals(800L, disabled.movetimeMs)
        assertEquals(16, disabled.depth)
        assertFalse(disabled.isTimeScramble)
    }
}
