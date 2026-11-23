package com.chessscreenanalyzer.android.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class BoardOrientation(val id: String) {
    WHITE_BOTTOM("white_bottom"),
    BLACK_BOTTOM("black_bottom"),
    AUTO("auto");

    companion object {
        fun fromId(id: String?): BoardOrientation =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
    }
}

@Serializable
enum class AppMode(val id: String) {
    OVERLAY("overlay"),
    AUTOCLICK("autoclick");

    companion object {
        fun fromId(id: String?): AppMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: OVERLAY
    }
}

@Serializable
enum class MachineState {
    INIT,
    REGION_SELECT,
    CALIBRATE,
    IDLE,
    PAUSED,
    WAITING_OPPONENT,
    DETECTED_MOVE,
    ANALYZING,
    SHOWING_OVERLAY,
    CLICKING,
    VERIFYING,
}

@Serializable
enum class PromotionProfile(val id: String, val order: List<Char>) {
    AUTO("auto", listOf('q', 'n', 'r', 'b')),
    LICHESS("lichess", listOf('q', 'n', 'r', 'b')),
    CHESSCOM("chesscom", listOf('q', 'r', 'b', 'n'));

    fun slotIndexFor(promotionPiece: Char): Int {
        val idx = order.indexOf(promotionPiece.lowercaseChar())
        return if (idx >= 0) idx else 0
    }

    companion object {
        fun fromId(id: String?): PromotionProfile =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
    }
}

@Serializable
enum class GestureStyle {
    TAP_TAP,
    DRAG,
}

@Serializable
enum class OemFamily {
    AOSP,
    SAMSUNG,
    XIAOMI,
    COLOR_OS,
}

@Serializable
enum class FlagSecureMode {
    UNKNOWN,
    PASS_THROUGH,
    BLACKED_OUT,
    SELF_CAPTURED,
}

@Serializable
enum class ClockTurnState {
    MY_CLOCK_ACTIVE,
    OPPONENT_CLOCK_ACTIVE,
    UNKNOWN,
}

@Serializable
enum class GameOverReason {
    NONE,
    FLAGGED_SELF,
    FLAGGED_OPPONENT,
    CHECKMATE,
    STALEMATE,
    INSUFFICIENT_MATERIAL,
}

@Serializable
enum class SpeedProfile(val id: String) {
    AUTO_CLOCK("auto_clock"),
    NORMAL("normal"),
    FAST("fast");

    companion object {
        fun fromId(id: String?): SpeedProfile =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO_CLOCK
    }
}

@Serializable
enum class AppThemeMode(val id: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromId(id: String?): AppThemeMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: LIGHT
    }
}
