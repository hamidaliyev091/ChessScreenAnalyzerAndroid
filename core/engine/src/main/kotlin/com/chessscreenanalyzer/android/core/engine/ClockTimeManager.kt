package com.chessscreenanalyzer.android.core.engine

import com.chessscreenanalyzer.android.core.model.ChessConfig

data class AdaptiveSearchBudget(
    val movetimeMs: Long,
    val depth: Int,
    val isTimeScramble: Boolean,
)

/**
 * Scales engine search time/depth dynamically based on the player's remaining clock.
 */
object ClockTimeManager {
    fun computeBudget(
        config: ChessConfig,
        myTimeMs: Long?,
    ): AdaptiveSearchBudget {
        if (!config.adaptiveClockEnabled || myTimeMs == null || myTimeMs > 180_000L) {
            return AdaptiveSearchBudget(
                movetimeMs = config.analysisTimeMs,
                depth = config.analysisDepth,
                isTimeScramble = false,
            )
        }
        return when {
            myTimeMs >= 60_000L -> AdaptiveSearchBudget(
                movetimeMs = minOf(config.analysisTimeMs, 450L),
                depth = if (config.analysisDepth > 0) minOf(config.analysisDepth, 14) else 0,
                isTimeScramble = false,
            )
            myTimeMs >= 20_000L -> AdaptiveSearchBudget(
                movetimeMs = minOf(config.analysisTimeMs, 200L),
                depth = if (config.analysisDepth > 0) minOf(config.analysisDepth, 12) else 0,
                isTimeScramble = false,
            )
            else -> AdaptiveSearchBudget(
                movetimeMs = minOf(config.analysisTimeMs, 75L),
                depth = if (config.analysisDepth > 0) minOf(config.analysisDepth, 10) else 0,
                isTimeScramble = true,
            )
        }
    }
}
