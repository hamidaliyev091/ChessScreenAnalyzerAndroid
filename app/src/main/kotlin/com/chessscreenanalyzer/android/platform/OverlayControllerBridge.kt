package com.chessscreenanalyzer.android.platform

import com.chessscreenanalyzer.android.core.controller.OverlayController
import com.chessscreenanalyzer.android.core.controller.RegionSelectorPort
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.OcclusionStroke
import com.chessscreenanalyzer.android.service.overlay.OverlayCoordinator
import kotlinx.coroutines.flow.StateFlow

/**
 * Adapter bridging `:service:overlay`'s standalone [OverlayCoordinator] to `:core:controller`'s
 * [OverlayController] and [RegionSelectorPort] without creating cyclic module dependencies.
 */
class OverlayControllerBridge(
    private val coordinator: OverlayCoordinator,
    private val initialSelectionProvider: () -> ScreenRect? = { null },
) : OverlayController, RegionSelectorPort {

    override val flagSecureMode: StateFlow<FlagSecureMode>
        get() = coordinator.flagSecureMode

    override fun showBestMove(
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        result: AnalysisResult?,
        orientation: BoardOrientation,
    ) {
        coordinator.showBestMove(fromSq, toSq, region, result, orientation)
    }

    override fun setOrientation(orientation: BoardOrientation) {
        coordinator.setOrientation(orientation)
    }

    override fun setWarning(message: String?, region: ScreenRect?) {
        coordinator.setWarning(message, region)
    }

    override fun notifyAutoDisarmAlert(reason: String) {
        coordinator.notifyAutoDisarmAlert(reason)
    }

    override fun flashBoardLocked(region: ScreenRect, durationMs: Long) {
        coordinator.flashBoardLocked(region, durationMs)
    }

    override fun clearOverlay() {
        coordinator.clearOverlay()
    }

    override fun setOverlayVisible(visible: Boolean) {
        coordinator.setOverlayVisible(visible)
    }

    override suspend fun setOverlayTemporarilyHidden(hidden: Boolean, waitSentinelCheck: Boolean) {
        coordinator.setOverlayTemporarilyHidden(hidden, waitSentinelCheck)
    }

    override fun currentOcclusionStrokes(region: ScreenRect): List<OcclusionStroke> =
        coordinator.currentOcclusionStrokes(region)

    override fun updateDisplayConfig(config: ChessConfig) {
        coordinator.updateDisplayConfig(config)
    }

    override suspend fun selectRegion(): ScreenRect? =
        coordinator.selectRegion(initialSelection = initialSelectionProvider())
}
