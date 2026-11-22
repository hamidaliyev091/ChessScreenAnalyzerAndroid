package com.chessscreenanalyzer.android.core.engine

import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.ScrambleTimingProfile
import com.chessscreenanalyzer.android.core.model.SpeedProfile

data class AdaptiveSearchBudget(
    val movetimeMs: Long,
    val depth: Int,
    val isTimeScramble: Boolean,
)

/**
 * Scales engine search time/depth and touch/verification pacing dynamically
 * based on [ChessConfig.speedProfile] and the player's remaining clock.
 */
object ClockTimeManager {
    fun computeTimingProfile(
        config: ChessConfig,
        myTimeMs: Long?,
    ): ScrambleTimingProfile {
        if (myTimeMs != null &&
            myTimeMs < 10_000L &&
            config.speedProfile != SpeedProfile.NORMAL &&
            (config.adaptiveClockEnabled || config.speedProfile == SpeedProfile.FAST)
        ) {
            return ScrambleTimingProfile(
                movetimeMs = minOf(config.analysisTimeMs, 40L),
                maxDepth = minDepth(config.analysisDepth, 8),
                verifyInitialSettleMs = 100L,
                tapDurationMs = 28L,
                interTapDelayMs = 22L,
                stabilityFramesRequired = 1,
                allowImmediateOccupancyFallback = true,
            )
        }

        if (config.speedProfile == SpeedProfile.FAST ||
            (config.speedProfile == SpeedProfile.AUTO_CLOCK &&
                config.adaptiveClockEnabled &&
                myTimeMs != null &&
                myTimeMs in 10_000L..19_999L)
        ) {
            return ScrambleTimingProfile(
                movetimeMs = minOf(config.analysisTimeMs, 75L),
                maxDepth = minDepth(config.analysisDepth, 10),
                verifyInitialSettleMs = 150L,
                tapDurationMs = 35L,
                interTapDelayMs = 30L,
                stabilityFramesRequired = 1,
                allowImmediateOccupancyFallback = false,
            )
        }

        val (movetimeMs, maxDepth, settleMs) = when {
            config.speedProfile == SpeedProfile.NORMAL ||
                !config.adaptiveClockEnabled ||
                myTimeMs == null ||
                myTimeMs > 180_000L -> Triple(config.analysisTimeMs, config.analysisDepth, 320L)
            myTimeMs >= 60_000L -> Triple(minOf(config.analysisTimeMs, 380L), minDepth(config.analysisDepth, 14), 320L)
            else -> Triple(minOf(config.analysisTimeMs, 180L), minDepth(config.analysisDepth, 12), 220L)
        }

        return ScrambleTimingProfile(
            movetimeMs = movetimeMs,
            maxDepth = maxDepth,
            verifyInitialSettleMs = settleMs,
            tapDurationMs = 50L,
            interTapDelayMs = 95L,
            stabilityFramesRequired = config.stabilityFrames,
            allowImmediateOccupancyFallback = false,
        )
    }

    fun computeBudget(
        config: ChessConfig,
        myTimeMs: Long?,
    ): AdaptiveSearchBudget {
        val profile = computeTimingProfile(config, myTimeMs)
        return AdaptiveSearchBudget(
            movetimeMs = profile.movetimeMs,
            depth = profile.maxDepth,
            isTimeScramble = profile.isTimeScramble,
        )
    }

    private fun minDepth(configuredDepth: Int, cap: Int): Int =
        if (configuredDepth > 0) minOf(configuredDepth, cap) else 0
}
