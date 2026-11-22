package com.chessscreenanalyzer.android.core.model

import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.abs

@Serializable
data class WdlStats(
    val win: Int,
    val draw: Int,
    val loss: Int,
) {
    val total: Int
        get() = win + draw + loss

    val winFraction: Float
        get() = if (total > 0) win.toFloat() / total else 0f

    val drawFraction: Float
        get() = if (total > 0) draw.toFloat() / total else 0f

    val lossFraction: Float
        get() = if (total > 0) loss.toFloat() / total else 0f
}

@Serializable
data class AnalysisLine(
    val multipv: Int,
    val move: String,
    val pv: List<String> = emptyList(),
    val scoreCp: Int? = null,
    val scoreWhiteCp: Int? = null,
    val mate: Int? = null,
    val mateWhite: Int? = null,
    val depth: Int = 0,
    val seldepth: Int = 0,
    val nodes: Long = 0L,
    val nps: Long = 0L,
    val wdl: WdlStats? = null,
)

@Serializable
data class AnalysisResult(
    val fen: String,
    val lines: List<AnalysisLine> = emptyList(),
    val threatMove: String? = null,
    val threatScoreCp: Int? = null,
    val elapsedMs: Long = 0L,
) {
    val bestMove: String?
        get() = lines.firstOrNull()?.move

    /** Side-to-move score in centipawn-or-mate-sentinel convention matching desktop UCI client. */
    val scoreCp: Int?
        get() {
            val top = lines.firstOrNull() ?: return null
            val m = top.mate
            if (m != null) {
                return if (m >= 0) MATE_SENTINEL_BASE - abs(m) else -(MATE_SENTINEL_BASE - abs(m))
            }
            return top.scoreCp
        }

    val scoreWhiteCp: Int?
        get() = lines.firstOrNull()?.scoreWhiteCp

    val mate: Int?
        get() = lines.firstOrNull()?.mate

    val mateWhite: Int?
        get() = lines.firstOrNull()?.mateWhite

    val depth: Int
        get() = lines.firstOrNull()?.depth ?: 0

    val nps: Long
        get() = lines.firstOrNull()?.nps ?: 0L

    val effectiveThreatMove: String?
        get() = threatMove ?: lines.firstOrNull()?.pv?.getOrNull(1)

    companion object {
        const val MATE_SENTINEL_BASE = 100_000

        fun formatScore(score: Int?): String {
            if (score == null) return "?"
            if (abs(score) > 10_000) {
                val mateIn = if (score > 0) MATE_SENTINEL_BASE - abs(score) else abs(score + MATE_SENTINEL_BASE)
                return (if (score > 0) "+M" else "-M") + mateIn
            }
            return String.format(Locale.US, "%+.2f", score / 100.0)
        }

        fun formatScoreWhite(scoreWhiteCp: Int?, mateWhite: Int? = null): String {
            if (mateWhite != null) {
                return if (mateWhite > 0) "+M${abs(mateWhite)}" else "-M${abs(mateWhite)}"
            }
            if (scoreWhiteCp == null) return "?"
            return String.format(Locale.US, "%+.2f", scoreWhiteCp / 100.0)
        }
    }
}

@Serializable
data class ClockSnapshot(
    val myTimeMs: Long? = null,
    val opponentTimeMs: Long? = null,
    val turnState: ClockTurnState = ClockTurnState.UNKNOWN,
    val myFormatted: String? = null,
    val opponentFormatted: String? = null,
    val confirmedFlagReason: GameOverReason = GameOverReason.NONE,
) {
    fun formatDashboardLabel(): String {
        val timePart = myFormatted ?: opponentFormatted?.let { "opp $it" }
        val turnPart = when (turnState) {
            ClockTurnState.MY_CLOCK_ACTIVE -> "YOUR TURN"
            ClockTurnState.OPPONENT_CLOCK_ACTIVE -> "OPPONENT"
            ClockTurnState.UNKNOWN -> null
        }
        return when {
            timePart != null && turnPart != null -> "Clock: $timePart · $turnPart"
            timePart != null -> "Clock: $timePart"
            turnPart != null -> "Clock: $turnPart"
            else -> "Clock: —"
        }
    }
}

@Serializable
data class ScrambleTimingProfile(
    val movetimeMs: Long,
    val maxDepth: Int,
    val verifyInitialSettleMs: Long,
    val tapDurationMs: Long,
    val interTapDelayMs: Long,
    val stabilityFramesRequired: Int,
    val allowImmediateOccupancyFallback: Boolean,
) {
    val isTimeScramble: Boolean
        get() = verifyInitialSettleMs <= 150L || tapDurationMs < 50L || allowImmediateOccupancyFallback
}
