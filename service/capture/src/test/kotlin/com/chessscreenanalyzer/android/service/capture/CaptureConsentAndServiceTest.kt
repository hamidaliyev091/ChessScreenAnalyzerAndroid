package com.chessscreenanalyzer.android.service.capture

import android.app.Activity
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.chessscreenanalyzer.android.core.controller.AnalysisStateMachine
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.MachineState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class CaptureConsentAndServiceTest {

    @After
    fun tearDown() {
        CaptureServiceRegistry.pipeline = null
        CaptureServiceRegistry.stateMachine = null
        CaptureServiceRegistry.overlayController = null
        CaptureServiceRegistry.onShutdownAll = null
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `consent helper builds intent on API 29`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = CaptureConsentHelper.createScreenCaptureIntent(ctx)
        assertNotNull(intent)
    }

    @Test
    @Config(sdk = [34])
    fun `consent helper builds intent with default display config on API 34+`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = CaptureConsentHelper.createScreenCaptureIntent(ctx)
        assertNotNull(intent)
    }

    @Test
    @Config(sdk = [34])
    fun `service calls startForeground unconditionally before getMediaProjection and returns START_NOT_STICKY`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val controller = Robolectric.buildService(CaptureForegroundService::class.java)
        val service = controller.create().get()

        // Even with canceled/invalid data, startForeground MUST be invoked immediately and return START_NOT_STICKY
        val invalidStart = Intent(ctx, CaptureForegroundService::class.java).apply {
            action = CaptureForegroundService.ACTION_START_CAPTURE
            putExtra(CaptureForegroundService.EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        }
        val ret = service.onStartCommand(invalidStart, 0, 1)
        assertEquals(Service.START_NOT_STICKY, ret)

        val shadowService = shadowOf(service)
        assertEquals(CaptureForegroundService.NOTIFICATION_ID, shadowService.lastForegroundNotificationId)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            service.foregroundServiceType,
        )
        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.isStoppedBySelf)

        val builtNotif: Notification = service.buildNotification(isPaused = false)
        assertNotNull(builtNotif)
        assertTrue(builtNotif.actions.size >= 2)
        assertEquals("Pause", builtNotif.actions[0].title.toString())
        assertEquals("Stop & Exit", builtNotif.actions[1].title.toString())
    }

    @Test
    @Config(sdk = [34])
    fun `notification actions toggle pause, trigger emergency abort, and shutdownAll safely`() = kotlinx.coroutines.test.runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sm = AnalysisStateMachine(initialConfig = ChessConfig(requireArm = false))
        CaptureServiceRegistry.stateMachine = sm

        val service = Robolectric.buildService(CaptureForegroundService::class.java).create().get()
        // Toggle pause action when not yet started as FGS must not crash
        service.onStartCommand(CaptureForegroundService.createTogglePauseIntent(ctx), 0, 1)
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.paused)
        assertEquals(MachineState.PAUSED, sm.state.value)

        val builtAfterPause = service.buildNotification(isPaused = true)
        assertEquals("Resume", builtAfterPause.actions[0].title.toString())
        assertEquals("Stop & Exit", builtAfterPause.actions[1].title.toString())

        var shutdownInvoked = false
        CaptureServiceRegistry.onShutdownAll = { shutdownInvoked = true }
        service.onStartCommand(CaptureForegroundService.createShutdownAllIntent(ctx), 0, 2)
        assertTrue(shutdownInvoked)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }
}
