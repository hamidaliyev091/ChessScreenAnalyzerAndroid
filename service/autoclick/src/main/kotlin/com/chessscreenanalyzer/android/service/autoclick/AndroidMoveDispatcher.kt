package com.chessscreenanalyzer.android.service.autoclick

import com.chessscreenanalyzer.android.core.controller.MoveDispatchResult
import com.chessscreenanalyzer.android.core.controller.MoveDispatcher
import com.chessscreenanalyzer.android.core.controller.ScreenFrameSource
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.PromotionProfile
import com.chessscreenanalyzer.android.core.model.ScrambleTimingProfile
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.FenifyBoardReader
import kotlinx.coroutines.flow.StateFlow

/**
 * Production implementation of `:core:controller`'s [MoveDispatcher].
 * Connects [GestureExecutor], [PromotionCoordinator], and [AccessibilityBridge]
 * with automatic app-switch disarming.
 */
class AndroidMoveDispatcher(
    private val gestureExecutor: GestureExecutor = GestureExecutor(),
    private val promotionCoordinator: PromotionCoordinator = PromotionCoordinator(gestureExecutor),
    private val accessibilityBridge: AccessibilityBridge = AccessibilityBridge,
    autoDisarmOnAppSwitch: Boolean = true,
    onLeaveChessApp: ((String?) -> Unit)? = null,
) : MoveDispatcher, AutoCloseable {

    private var appSwitchHandle: AutoCloseable? = null

    init {
        if (autoDisarmOnAppSwitch) {
            appSwitchHandle = accessibilityBridge.notifyAppSwitch { pkg ->
                setArmed(false)
                onLeaveChessApp?.invoke(pkg)
            }
        }
    }

    override val armed: StateFlow<Boolean>
        get() = gestureExecutor.armed

    override val inferredAppProfile: StateFlow<PromotionProfile?>
        get() = accessibilityBridge.inferredAppProfile

    override fun setArmed(armed: Boolean) {
        gestureExecutor.setArmed(armed)
    }

    override fun emergencyAbort() {
        gestureExecutor.emergencyAbort()
    }

    override suspend fun executeMove(
        fromSq: String,
        toSq: String,
        promotion: Char?,
        frameSource: ScreenFrameSource?,
        reader: FenifyBoardReader?,
        preBoardFen: String?,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        profileOverride: PromotionProfile?,
        timingProfile: ScrambleTimingProfile?,
    ): MoveDispatchResult = promotionCoordinator.executeMove(
        fromSq = fromSq,
        toSq = toSq,
        promotion = promotion,
        frameSource = frameSource,
        reader = reader,
        preBoardFen = preBoardFen,
        region = region,
        orientation = orientation,
        config = config,
        profileOverride = profileOverride,
        inferredProfile = inferredAppProfile.value,
        timingProfile = timingProfile,
    )

    override suspend fun clickPromotionSlot(
        toSq: String,
        promotion: Char,
        frameSource: ScreenFrameSource?,
        reader: FenifyBoardReader?,
        preBoardFen: String?,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        profileOverride: PromotionProfile?,
    ): Boolean = promotionCoordinator.clickPromotionSlot(
        toSq = toSq,
        promotion = promotion,
        frameSource = frameSource,
        reader = reader,
        preBoardFen = preBoardFen,
        region = region,
        orientation = orientation,
        config = config,
        profileOverride = profileOverride,
        inferredProfile = inferredAppProfile.value,
    )

    /**
     * One-shot curved drag retry for cases where Tap-Tap left the pre-board untouched.
     */
    suspend fun executeDragRetry(
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
    ): Boolean = gestureExecutor.executeDragRetry(fromSq, toSq, region, orientation, config)

    /**
     * Single clamped tap fallback on [toSq] (e.g., confirmation tap or post-drag tap completion).
     */
    suspend fun confirmTapFallback(
        toSq: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
    ): Boolean = gestureExecutor.confirmTapFallback(toSq, region, orientation, config)

    override fun close() {
        appSwitchHandle?.close()
        appSwitchHandle = null
    }
}
