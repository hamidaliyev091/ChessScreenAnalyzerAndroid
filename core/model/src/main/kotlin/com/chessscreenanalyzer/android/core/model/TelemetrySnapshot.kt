package com.chessscreenanalyzer.android.core.model

import kotlinx.serialization.Serializable

@Serializable
data class TelemetrySnapshot(
    val state: MachineState = MachineState.INIT,
    val statusMessage: String = "",
    val currentFen: String? = null,
    val lastBestMoveUci: String? = null,
    val evalText: String = "?",
    val evalWhiteCp: Int? = null,
    val mateWhite: Int? = null,
    val multipvLines: List<AnalysisLine> = emptyList(),
    val threatMove: String? = null,
    val wdl: WdlStats? = null,
    val visionBackend: String = "",
    val visionProvider: String = "",
    val visionLatencyMs: Float = 0f,
    val confidence: Float = 0f,
    val fps: Float = 0f,
    val resolvedOrientation: BoardOrientation = BoardOrientation.WHITE_BOTTOM,
    val autoclickArmed: Boolean = false,
    val overlayEnabled: Boolean = true,
    val paused: Boolean = false,
    val engineRunning: Boolean = false,
    val thermalStatus: String = "NONE",
    val myClockMs: Long? = null,
    val opponentClockMs: Long? = null,
    val clockTurnState: ClockTurnState = ClockTurnState.UNKNOWN,
    val clockLabel: String = "Clock: —",
    val gameOverReason: GameOverReason = GameOverReason.NONE,
)
