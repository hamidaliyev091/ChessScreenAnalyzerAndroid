package com.chessscreenanalyzer.android.core.engine

import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.SpeedProfile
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

        // 60-180s -> 380ms, depth 14
        val mid = ClockTimeManager.computeBudget(cfg, 120_000L)
        assertEquals(380L, mid.movetimeMs)
        assertEquals(14, mid.depth)
        assertFalse(mid.isTimeScramble)

        // 20-60s -> 180ms, depth 12
        val low = ClockTimeManager.computeBudget(cfg, 35_000L)
        assertEquals(180L, low.movetimeMs)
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

    @Test
    fun computesTimingProfilesAcrossAutoClockNormalAndFastSpeedProfiles() {
        val base = ChessConfig(
            analysisTimeMs = 800L,
            analysisDepth = 16,
            stabilityFrames = 3,
            adaptiveClockEnabled = true,
            speedProfile = SpeedProfile.AUTO_CLOCK,
        )

        // AUTO_CLOCK NORMAL tiers (null, >180s, 60..180s, 20..59.999s)
        val unknown = ClockTimeManager.computeTimingProfile(base, null)
        assertEquals(800L, unknown.movetimeMs)
        assertEquals(16, unknown.maxDepth)
        assertEquals(320L, unknown.verifyInitialSettleMs)
        assertEquals(50L, unknown.tapDurationMs)
        assertEquals(95L, unknown.interTapDelayMs)
        assertEquals(3, unknown.stabilityFramesRequired)
        assertFalse(unknown.allowImmediateOccupancyFallback)
        assertFalse(unknown.isTimeScramble)

        val mid = ClockTimeManager.computeTimingProfile(base, 60_000L)
        assertEquals(380L, mid.movetimeMs)
        assertEquals(14, mid.maxDepth)
        assertEquals(320L, mid.verifyInitialSettleMs)
        assertFalse(mid.isTimeScramble)

        val lowNormal = ClockTimeManager.computeTimingProfile(base, 20_000L)
        assertEquals(180L, lowNormal.movetimeMs)
        assertEquals(12, lowNormal.maxDepth)
        assertEquals(220L, lowNormal.verifyInitialSettleMs)
        assertEquals(3, lowNormal.stabilityFramesRequired)
        assertFalse(lowNormal.isTimeScramble)

        // AUTO_CLOCK SCRAMBLE (10_000..19_999)
        for (ms in listOf(19_999L, 10_000L)) {
            val scramble = ClockTimeManager.computeTimingProfile(base, ms)
            assertEquals(75L, scramble.movetimeMs)
            assertEquals(10, scramble.maxDepth)
            assertEquals(150L, scramble.verifyInitialSettleMs)
            assertEquals(35L, scramble.tapDurationMs)
            assertEquals(30L, scramble.interTapDelayMs)
            assertEquals(1, scramble.stabilityFramesRequired)
            assertFalse(scramble.allowImmediateOccupancyFallback)
            assertTrue(scramble.isTimeScramble)
        }

        // AUTO_CLOCK ULTRA_BULLET (< 10_000)
        for (ms in listOf(9_999L, 0L)) {
            val ultra = ClockTimeManager.computeTimingProfile(base, ms)
            assertEquals(40L, ultra.movetimeMs)
            assertEquals(8, ultra.maxDepth)
            assertEquals(100L, ultra.verifyInitialSettleMs)
            assertEquals(28L, ultra.tapDurationMs)
            assertEquals(22L, ultra.interTapDelayMs)
            assertEquals(1, ultra.stabilityFramesRequired)
            assertTrue(ultra.allowImmediateOccupancyFallback)
            assertTrue(ultra.isTimeScramble)
        }

        // SpeedProfile.NORMAL preserves full configured settings even under <10s clock
        val forcedNormal = ClockTimeManager.computeTimingProfile(
            base.copy(speedProfile = SpeedProfile.NORMAL),
            4_500L,
        )
        assertEquals(800L, forcedNormal.movetimeMs)
        assertEquals(16, forcedNormal.maxDepth)
        assertEquals(320L, forcedNormal.verifyInitialSettleMs)
        assertEquals(50L, forcedNormal.tapDurationMs)
        assertEquals(95L, forcedNormal.interTapDelayMs)
        assertEquals(3, forcedNormal.stabilityFramesRequired)
        assertFalse(forcedNormal.allowImmediateOccupancyFallback)
        assertFalse(forcedNormal.isTimeScramble)

        // SpeedProfile.FAST uses SCRAMBLE when clock is null or >= 10s, and ULTRA_BULLET under 10s
        val fastNull = ClockTimeManager.computeTimingProfile(
            base.copy(speedProfile = SpeedProfile.FAST, adaptiveClockEnabled = false),
            null,
        )
        assertEquals(75L, fastNull.movetimeMs)
        assertEquals(10, fastNull.maxDepth)
        assertEquals(150L, fastNull.verifyInitialSettleMs)
        assertFalse(fastNull.allowImmediateOccupancyFallback)
        assertTrue(fastNull.isTimeScramble)

        val fastPlenty = ClockTimeManager.computeTimingProfile(
            base.copy(speedProfile = SpeedProfile.FAST, adaptiveClockEnabled = false),
            300_000L,
        )
        assertEquals(75L, fastPlenty.movetimeMs)
        assertEquals(150L, fastPlenty.verifyInitialSettleMs)
        assertFalse(fastPlenty.allowImmediateOccupancyFallback)

        val fastUltra = ClockTimeManager.computeTimingProfile(
            base.copy(speedProfile = SpeedProfile.FAST, adaptiveClockEnabled = false),
            9_500L,
        )
        assertEquals(40L, fastUltra.movetimeMs)
        assertEquals(8, fastUltra.maxDepth)
        assertEquals(100L, fastUltra.verifyInitialSettleMs)
        assertEquals(28L, fastUltra.tapDurationMs)
        assertEquals(22L, fastUltra.interTapDelayMs)
        assertTrue(fastUltra.allowImmediateOccupancyFallback)

        // Respects lower configured movetime / depth=0
        val capped = ClockTimeManager.computeTimingProfile(
            base.copy(analysisTimeMs = 25L, analysisDepth = 0),
            5_000L,
        )
        assertEquals(25L, capped.movetimeMs)
        assertEquals(0, capped.maxDepth)
    }
}
