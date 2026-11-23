package com.chessscreenanalyzer.android.core.model

import kotlinx.serialization.Serializable

@Serializable
data class ChessConfig(
    // Engine
    val threads: Int = 2,
    val hashMb: Int = 64,
    val multipv: Int = 3,
    val skillLevel: Int = 20,
    val showWdl: Boolean = true,
    val analysisDepth: Int = 16,
    val analysisTimeMs: Long = 800L,
    // Vision
    val fps: Float = 2.0f,
    val stabilityFrames: Int = 2,
    val confidenceThreshold: Float = 0.55f,
    val debugSnapshots: Boolean = false,
    // Overlay
    val overlayEnabled: Boolean = true,
    val showArrow: Boolean = true,
    val showHighlight: Boolean = true,
    val showEval: Boolean = true,
    val showEvalBar: Boolean = true,
    val showThreat: Boolean = false,
    val showTopMoves: Int = 3,
    val arrowOpacity: Int = 190,
    val arrowThicknessPx: Float = 6f,
    val dismissSeconds: Float = 3.0f,
    // Behavior
    val mode: AppMode = AppMode.OVERLAY,
    val delaySeconds: Float = 1.0f,
    val orientation: BoardOrientation = BoardOrientation.AUTO,
    // Autoclick
    val requireArm: Boolean = true,
    val gestureStyle: GestureStyle = GestureStyle.TAP_TAP,
    val jitterMs: Int = 40,
    val pixelJitter: Int = 4,
    val promotionProfile: PromotionProfile = PromotionProfile.AUTO,
    val autoQueen: Boolean = false,
    val confirmOpenBoardTap: Boolean = false,
    val adaptiveClockEnabled: Boolean = true,
    val speedProfile: SpeedProfile = SpeedProfile.AUTO_CLOCK,
    // Appearance
    val themeMode: AppThemeMode = AppThemeMode.LIGHT,
) {
    fun sanitized(): ChessConfig = copy(
        threads = threads.coerceIn(1, 16),
        hashMb = hashMb.coerceIn(16, 1024),
        multipv = multipv.coerceIn(1, 3),
        skillLevel = skillLevel.coerceIn(0, 20),
        analysisDepth = analysisDepth.coerceIn(0, 40),
        analysisTimeMs = analysisTimeMs.coerceIn(100L, 60_000L),
        fps = if (fps.isFinite()) fps.coerceIn(0.5f, 15.0f) else 2.0f,
        stabilityFrames = stabilityFrames.coerceIn(1, 6),
        confidenceThreshold = if (confidenceThreshold.isFinite()) confidenceThreshold.coerceIn(0f, 1f) else 0.55f,
        showTopMoves = showTopMoves.coerceIn(1, 3),
        arrowOpacity = arrowOpacity.coerceIn(0, 255),
        arrowThicknessPx = if (arrowThicknessPx.isFinite()) arrowThicknessPx.coerceIn(2f, 16f) else 6f,
        dismissSeconds = if (dismissSeconds.isFinite()) dismissSeconds.coerceIn(0.5f, 60f) else 3.0f,
        delaySeconds = if (delaySeconds.isFinite()) delaySeconds.coerceIn(0f, 30f) else 1.0f,
        jitterMs = jitterMs.coerceIn(0, 1000),
        pixelJitter = pixelJitter.coerceIn(0, 20),
    )
}
