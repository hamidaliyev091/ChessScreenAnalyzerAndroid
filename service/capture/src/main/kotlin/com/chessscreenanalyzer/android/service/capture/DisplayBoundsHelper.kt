package com.chessscreenanalyzer.android.service.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.chessscreenanalyzer.android.core.model.ScreenRect

interface DisplayMetricsProvider {
    fun getPhysicalDisplayBounds(): ScreenRect
    fun getDensityDpi(): Int
    fun getRotation(): Int
}

/**
 * Universal physical display metrics helper (`minSdk = 29` -> `targetSdk = 36`).
 * Uses `WindowManager.maximumWindowMetrics.bounds` on API 30+ and `Display.getRealMetrics()` on API 29.
 * Safe to call from `Service` or `Application` contexts without UI context assertions.
 */
class AndroidDisplayMetricsProvider(
    private val context: Context,
) : DisplayMetricsProvider {

    override fun getPhysicalDisplayBounds(): ScreenRect {
        val display = defaultDisplay()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val displayCtx = display?.let { runCatching { context.createDisplayContext(it) }.getOrNull() } ?: context
            val wm = displayCtx.getSystemService(WindowManager::class.java)
                ?: context.getSystemService(WindowManager::class.java)
            if (wm != null) {
                val bounds = runCatching { wm.maximumWindowMetrics.bounds }.getOrNull()
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return ScreenRect(bounds.left, bounds.top, bounds.width(), bounds.height())
                }
            }
        }

        if (display != null) {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                return ScreenRect(0, 0, dm.widthPixels, dm.heightPixels)
            }
        }

        val fallback = context.resources.displayMetrics
        return ScreenRect(
            left = 0,
            top = 0,
            width = fallback.widthPixels.coerceAtLeast(1),
            height = fallback.heightPixels.coerceAtLeast(1),
        )
    }

    override fun getDensityDpi(): Int {
        val display = defaultDisplay()
        if (display != null) {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
            if (dm.densityDpi > 0) {
                return dm.densityDpi
            }
        }
        val cfgDpi = context.resources.configuration.densityDpi
        return if (cfgDpi > 0) cfgDpi else DisplayMetrics.DENSITY_DEFAULT
    }

    override fun getRotation(): Int {
        val display = defaultDisplay()
        return display?.rotation ?: Surface.ROTATION_0
    }

    private fun defaultDisplay(): Display? {
        val dm = context.getSystemService(DisplayManager::class.java)
        dm?.getDisplay(Display.DEFAULT_DISPLAY)?.let { return it }
        val wm = context.getSystemService(WindowManager::class.java)
        @Suppress("DEPRECATION")
        return wm?.defaultDisplay
    }
}
