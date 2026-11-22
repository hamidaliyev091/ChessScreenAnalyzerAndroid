package com.chessscreenanalyzer.android.service.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.chessscreenanalyzer.android.core.model.ScreenRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class DisplayBoundsHelperTest {

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `api 29 uses Display getRealMetrics physical bounds`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dm = ctx.getSystemService(DisplayManager::class.java)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        shadowOf(display).setRealWidth(1440)
        shadowOf(display).setRealHeight(3168)
        shadowOf(display).setRotation(Surface.ROTATION_0)

        val provider = AndroidDisplayMetricsProvider(ctx)
        val bounds = provider.getPhysicalDisplayBounds()
        assertEquals(ScreenRect(0, 0, 1440, 3168), bounds)
        assertEquals(Surface.ROTATION_0, provider.getRotation())
    }

    @Test
    @Config(sdk = [34], qualifiers = "w1080dp-h2400dp-mdpi")
    fun `api 34 plus reads WindowMetrics bounds cleanly without hardcoding`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dm = ctx.getSystemService(DisplayManager::class.java)
        val displayCtx = ctx.createDisplayContext(dm.getDisplay(Display.DEFAULT_DISPLAY))
        val wm = displayCtx.getSystemService(WindowManager::class.java)
        val maxBounds = wm.maximumWindowMetrics.bounds
        val provider = AndroidDisplayMetricsProvider(ctx)
        val bounds = provider.getPhysicalDisplayBounds()

        assertTrue(bounds.isValid)
        assertEquals(1080, bounds.width)
        assertEquals(2400, bounds.height)
        if (maxBounds.width() > 0 && maxBounds.height() > 0) {
            assertEquals(maxBounds.width(), bounds.width)
            assertEquals(maxBounds.height(), bounds.height)
        }
    }
}
