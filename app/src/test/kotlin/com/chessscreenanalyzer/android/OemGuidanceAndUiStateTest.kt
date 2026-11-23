package com.chessscreenanalyzer.android

import android.os.Looper
import android.provider.Settings
import com.chessscreenanalyzer.android.core.engine.ThermalGovernor
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.MachineState
import com.chessscreenanalyzer.android.core.model.OemFamily
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.model.TelemetrySnapshot
import com.chessscreenanalyzer.android.di.AppContainer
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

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

        val samsung = OemGuidanceProvider.guidanceFor(OemFamily.SAMSUNG)
        assertTrue(samsung.restrictedSettingsTip.contains("Auto Blocker"))
        assertTrue(samsung.restrictedSettingsTip.contains("Allow restricted settings"))
        assertTrue(samsung.restrictedSettingsTip.contains("adb install"))
        assertTrue(samsung.batteryOptimizationTip.contains("Unrestricted"))
        assertTrue(samsung.overlayAndGestureTip.contains("Entire screen"))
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

    @Test
    fun `AppContainer hides HUD pill in own app foreground, requires capture to show HUD, and shutdownAll cleans up`() {
        val ctx = RuntimeEnvironment.getApplication()
        ShadowSettings.setCanDrawOverlays(true)
        val container = AppContainer(ctx)

        // With overlay permission granted BEFORE capture starts -> HUD stays hidden!
        container.setAppInForeground(false)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse("HUD must stay hidden when captureActive=false", container.overlayCoordinator.hudVisible.value)

        // Start capture while app is in foreground -> HUD still hidden so it doesn't cover Copy FEN
        container.setAppInForeground(true)
        container.capturePipeline.startWithHandlesForTest(ScreenRect(0, 0, 1080, 2400))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse("HUD must stay hidden while MainActivity is in foreground", container.overlayCoordinator.hudVisible.value)

        // Switch away to chess app -> HUD attaches automatically
        container.setAppInForeground(false)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("HUD should appear when switched away and capture active", container.overlayCoordinator.hudVisible.value)

        // Full Stop & Exit teardown
        container.shutdownAll()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(container.overlayCoordinator.hudVisible.value)
        assertFalse(container.capturePipeline.captureActive.value)
        assertFalse(container.stateMachine.telemetry.value.autoclickArmed)
        assertEquals(MachineState.IDLE, container.stateMachine.state.value)
    }
}
