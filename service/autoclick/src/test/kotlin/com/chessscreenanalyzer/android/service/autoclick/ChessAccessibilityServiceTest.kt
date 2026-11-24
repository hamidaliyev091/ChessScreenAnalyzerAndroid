package com.chessscreenanalyzer.android.service.autoclick

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import androidx.test.core.app.ApplicationProvider
import com.chessscreenanalyzer.android.core.model.PromotionProfile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChessAccessibilityServiceTest {

    @Before
    fun setUp() {
        AccessibilityBridge.resetForTests()
    }

    @After
    fun tearDown() {
        AccessibilityBridge.resetForTests()
    }

    @Test
    fun manifestAndConfigEnforceZeroUiTreeScrapingMinimalPermissions() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val pm = context.packageManager
        val component = ComponentName(context, ChessAccessibilityService::class.java)
        val info = pm.getServiceInfo(component, PackageManager.GET_META_DATA)
        assertEquals(android.Manifest.permission.BIND_ACCESSIBILITY_SERVICE, info.permission)
        assertTrue(info.exported)

        val xmlRes = info.metaData.getInt("android.accessibilityservice")
        assertTrue(xmlRes != 0)
        val parser = context.resources.getXml(xmlRes)
        var eventType = parser.eventType
        val attrs = mutableMapOf<String, String>()
        var eventTypesInt = 0
        var feedbackInt = 0
        while (eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "accessibility-service") {
                for (i in 0 until parser.attributeCount) {
                    val name = parser.getAttributeName(i)
                    attrs[name] = parser.getAttributeValue(i)
                    when (name) {
                        "accessibilityEventTypes" -> eventTypesInt = parser.getAttributeIntValue(i, 0)
                        "accessibilityFeedbackType" -> feedbackInt = parser.getAttributeIntValue(i, 0)
                    }
                }
            }
            eventType = parser.next()
        }
        assertEquals("true", attrs["canPerformGestures"])
        assertEquals("false", attrs["canRetrieveWindowContent"])
        assertEquals(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, eventTypesInt)
        assertEquals(AccessibilityServiceInfo.FEEDBACK_GENERIC, feedbackInt)
    }

    @Test
    fun dispatchGestureSuspendAwaitsOnCompletedAndOnCancelledCallbacks() = runTest {
        val controller = Robolectric.buildService(ChessAccessibilityService::class.java).create()
        val service = controller.get()
        AccessibilityBridge.attach(service)
        assertTrue(AccessibilityBridge.isConnected.value)

        var capturedCallback: AccessibilityService.GestureResultCallback? = null
        var capturedGesture: android.accessibilityservice.GestureDescription? = null
        var returnDispatch = true
        service.gestureDispatchOverride = { gesture, callback, _ ->
            capturedGesture = gesture
            capturedCallback = callback
            returnDispatch
        }

        // 1. onCompleted -> true
        var result1: Boolean? = null
        val j1 = launch {
            result1 = service.dispatchGestureSuspend(
                GestureStrokeSpec(startX = 120f, startY = 240f, durationMs = 50L),
                GestureStrokeSpec(
                    startX = 120f,
                    startY = 240f,
                    endX = 360f,
                    endY = 240f,
                    controlX = 240f,
                    controlY = 245f,
                    startTimeMs = 60L,
                    durationMs = 180L,
                ),
            )
        }
        runCurrent()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull(result1) // MUST suspend until callback fires!
        assertEquals(2, capturedGesture?.strokeCount)
        capturedCallback!!.onCompleted(capturedGesture)
        j1.join()
        assertEquals(true, result1)

        // 2. onCancelled -> false
        var result2: Boolean? = null
        val j2 = launch {
            result2 = service.dispatchGestureSuspend(GestureStrokeSpec(100f, 100f, durationMs = 50L))
        }
        runCurrent()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull(result2)
        capturedCallback!!.onCancelled(capturedGesture)
        j2.join()
        assertEquals(false, result2)

        // 3. dispatchGesture returns false -> resolves false immediately
        returnDispatch = false
        val result3 = service.dispatchGestureSuspend(GestureStrokeSpec(100f, 100f, durationMs = 50L))
        assertFalse(result3)

        controller.destroy()
        assertFalse(AccessibilityBridge.isConnected.value)
    }

    @Test
    fun appSwitchInfersProfileAndAutoDisarmsOnLeavingChessApp() {
        val controller = Robolectric.buildService(ChessAccessibilityService::class.java).create()
        val service = controller.get()
        val dispatcher = AndroidMoveDispatcher(autoDisarmOnAppSwitch = true)
        dispatcher.setArmed(true)
        assertTrue(dispatcher.armed.value)

        // Entering Lichess keeps armed and infers LICHESS
        service.onAccessibilityEvent(windowChangedEvent("org.lichess.mobileapp"))
        assertEquals("org.lichess.mobileapp", AccessibilityBridge.foregroundPackage.value)
        assertEquals(PromotionProfile.LICHESS, dispatcher.inferredAppProfile.value)
        assertTrue(dispatcher.armed.value)

        // Leaving Lichess to WhatsApp disarms autoclick
        service.onAccessibilityEvent(windowChangedEvent("com.whatsapp"))
        assertEquals("com.whatsapp", AccessibilityBridge.foregroundPackage.value)
        assertNull(dispatcher.inferredAppProfile.value)
        assertFalse(dispatcher.armed.value)

        // Re-arm and enter Chess.com -> infers CHESSCOM and stays armed
        dispatcher.setArmed(true)
        service.onAccessibilityEvent(windowChangedEvent("com.chess"))
        assertEquals(PromotionProfile.CHESSCOM, dispatcher.inferredAppProfile.value)
        assertTrue(dispatcher.armed.value)

        // Switching from Chess.com directly to Lichess disarms safely
        service.onAccessibilityEvent(windowChangedEvent("org.lichess.mobileapp.beta"))
        assertEquals(PromotionProfile.LICHESS, dispatcher.inferredAppProfile.value)
        assertFalse(dispatcher.armed.value)

        // Screenshot system packages are transient and must NEVER disarm armed autoclick
        service.onAccessibilityEvent(windowChangedEvent("org.lichess.mobileapp"))
        dispatcher.setArmed(true)
        assertTrue(dispatcher.armed.value)
        assertTrue(AccessibilityBridge.isTransientSystemPackage("com.oplus.screenshot"))
        service.onAccessibilityEvent(windowChangedEvent("com.oplus.screenshot"))
        assertTrue(dispatcher.armed.value)
        assertEquals("org.lichess.mobileapp", AccessibilityBridge.foregroundPackage.value)

        dispatcher.close()
        controller.destroy()
    }

    @Test
    fun accessibilityStatusHelperMatchesBothShortAndFullComponentNames() {
        val pkg = "com.chessscreenanalyzer.android"
        val cls = ChessAccessibilityService::class.java.name
        assertTrue(
            AccessibilityStatusHelper.isComponentEnabledInSetting(
                "io.github.sds100.keymapper/.MyService:$pkg/.service.autoclick.ChessAccessibilityService",
                pkg,
                cls,
            ),
        )
        assertTrue(
            AccessibilityStatusHelper.isComponentEnabledInSetting(
                "$pkg/$cls:com.anydesk.adcontrol/.AccService",
                pkg,
                cls,
            ),
        )
        assertFalse(
            AccessibilityStatusHelper.isComponentEnabledInSetting(
                "com.other/.Service",
                pkg,
                cls,
            ),
        )
    }

    @Test
    fun activeOverlayWindowManagerTracksServiceLifecycle() {
        assertNull(AccessibilityBridge.activeOverlayWindowManager())
        val controller = Robolectric.buildService(ChessAccessibilityService::class.java).create()
        val service = controller.get()
        AccessibilityBridge.attach(service)
        assertTrue(AccessibilityBridge.activeOverlayWindowManager() != null)
        controller.destroy()
        assertNull(AccessibilityBridge.activeOverlayWindowManager())
    }

    @Test
    fun beforeDetachListenerFiresSynchronouslyWhileServiceWindowManagerIsStillLive() {
        val controller = Robolectric.buildService(ChessAccessibilityService::class.java).create()
        val service = controller.get()
        AccessibilityBridge.attach(service)

        var invoked = false
        var wmAvailableDuringCallback = false
        val handle = AccessibilityBridge.addBeforeDetachListener {
            invoked = true
            wmAvailableDuringCallback = AccessibilityBridge.activeOverlayWindowManager() != null
        }

        controller.destroy()
        assertTrue(invoked)
        assertTrue(wmAvailableDuringCallback)
        assertNull(AccessibilityBridge.activeOverlayWindowManager())
        handle.close()
    }

    private fun windowChangedEvent(packageName: String): AccessibilityEvent =
        AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            this.packageName = packageName
        }
}
