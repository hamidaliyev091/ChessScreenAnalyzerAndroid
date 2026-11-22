package com.chessscreenanalyzer.android

import com.chessscreenanalyzer.android.core.engine.ThermalGovernor
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.OemFamily
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.model.TelemetrySnapshot
import com.chessscreenanalyzer.android.platform.OemGuidanceProvider
import com.chessscreenanalyzer.android.platform.OverlayControllerBridge
import com.chessscreenanalyzer.android.service.overlay.OverlayCoordinator
import com.chessscreenanalyzer.android.ui.state.MainUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OemGuidanceAndUiStateTest {

    @Test
    fun `OemGuidanceProvider maps manufacturers and brands cleanly with AOSP default`() {
        assertEquals(OemFamily.AOSP, OemGuidanceProvider.detectOemFamily("Google", "google"))
        assertEquals(OemFamily.AOSP, OemGuidanceProvider.detectOemFamily("", ""))
        assertEquals(OemFamily.SAMSUNG, OemGuidanceProvider.detectOemFamily("samsung", "samsung"))
        assertEquals(OemFamily.XIAOMI, OemGuidanceProvider.detectOemFamily("Xiaomi", "Redmi"))
        assertEquals(OemFamily.XIAOMI, OemGuidanceProvider.detectOemFamily("Xiaomi", "POCO"))
        assertEquals(OemFamily.COLOR_OS, OemGuidanceProvider.detectOemFamily("OPPO", "OPPO"))
        assertEquals(OemFamily.COLOR_OS, OemGuidanceProvider.detectOemFamily("OnePlus", "OnePlus"))
        assertEquals(OemFamily.COLOR_OS, OemGuidanceProvider.detectOemFamily("realme", "realme"))

        val colorOs = OemGuidanceProvider.guidanceFor(OemFamily.COLOR_OS)
        assertTrue(colorOs.restrictedSettingsTip.contains("Overlay Mode works 100% without Accessibility"))
        assertTrue(colorOs.overlayAndGestureTip.contains("Entire screen"))
    }

    @Test
    fun `MainUiState resolves effectivePreviewOrientation across Auto, White, Black, and Flip`() {
        val autoWhite = MainUiState(
            config = ChessConfig(orientation = BoardOrientation.AUTO),
            telemetry = TelemetrySnapshot(resolvedOrientation = BoardOrientation.WHITE_BOTTOM),
        )
        assertEquals(BoardOrientation.WHITE_BOTTOM, autoWhite.effectivePreviewOrientation)

        val autoBlack = MainUiState(
            config = ChessConfig(orientation = BoardOrientation.AUTO),
            telemetry = TelemetrySnapshot(resolvedOrientation = BoardOrientation.BLACK_BOTTOM),
        )
        assertEquals(BoardOrientation.BLACK_BOTTOM, autoBlack.effectivePreviewOrientation)

        val flippedOverride = autoBlack.copy(displayOrientationOverride = BoardOrientation.WHITE_BOTTOM)
        assertEquals(BoardOrientation.WHITE_BOTTOM, flippedOverride.effectivePreviewOrientation)
    }

    @Test
    fun `ThermalGovernor dynamic core bounds stay universal`() {
        val gov = ThermalGovernor(context = null, availableCores = 8)
        assertEquals(2, gov.defaultThreads)
        assertEquals(4, gov.maxThreadsCap)
        assertTrue(gov.defaultConfig().threads in 1..gov.maxThreadsCap)
    }

    @Test
    fun `OverlayControllerBridge forwards OverlayController state to OverlayCoordinator`() {
        val ctx = RuntimeEnvironment.getApplication()
        val coordinator = OverlayCoordinator(ctx, canDrawOverlaysProvider = { false })
        val bridge = OverlayControllerBridge(coordinator)

        assertEquals(FlagSecureMode.UNKNOWN, bridge.flagSecureMode.value)
        val region = ScreenRect(50, 200, 720, 720)
        bridge.showBestMove("e2", "e4", region, null, BoardOrientation.WHITE_BOTTOM)
        assertEquals("e2", coordinator.getCurrentRenderState().fromSq)
        assertEquals("e4", coordinator.getCurrentRenderState().toSq)
        assertFalse(coordinator.currentOcclusionStrokes(region).isEmpty())
        bridge.clearOverlay()
        coordinator.destroy()
    }
}
