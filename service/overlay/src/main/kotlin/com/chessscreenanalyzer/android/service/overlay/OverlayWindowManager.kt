package com.chessscreenanalyzer.android.service.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.SurfaceControl
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.util.concurrent.Executor
import kotlin.math.roundToInt

/**
 * Resolves universal physical display bounds across API 29-36 (zero hardcoded device sizes)
 * and builds OEM-resilient `TYPE_APPLICATION_OVERLAY` window parameters.
 */
object OverlayWindowManager {

    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun physicalDisplayBounds(context: Context): ScreenRect {
        val wm = context.getSystemService(WindowManager::class.java)
            ?: return fallbackMetricsBounds(context)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                ScreenRect(
                    left = bounds.left,
                    top = bounds.top,
                    width = bounds.width(),
                    height = bounds.height(),
                )
            } else {
                fallbackMetricsBounds(context)
            }
        } else {
            @Suppress("DEPRECATION")
            val display = wm.defaultDisplay
            if (display != null) {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(dm)
                ScreenRect(0, 0, dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
            } else {
                fallbackMetricsBounds(context)
            }
        }
    }

    private fun fallbackMetricsBounds(context: Context): ScreenRect {
        val dm = context.resources.displayMetrics
        return ScreenRect(0, 0, dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
    }

    fun computeBoardOverlayWindowBounds(
        displayBounds: ScreenRect,
        region: ScreenRect?,
        flashRect: ScreenRect? = null,
    ): ScreenRect {
        val r = region?.takeIf { it.isValid && it.width > 0 && it.height > 0 }
        val f = flashRect?.takeIf { it.isValid && it.width > 0 && it.height > 0 }
        val target = when {
            r != null && f != null -> {
                val uLeft = minOf(r.left, f.left)
                val uTop = minOf(r.top, f.top)
                val uRight = maxOf(r.right, f.right)
                val uBottom = maxOf(r.bottom, f.bottom)
                ScreenRect(uLeft, uTop, (uRight - uLeft).coerceAtLeast(1), (uBottom - uTop).coerceAtLeast(1))
            }
            r != null -> r
            f != null -> f
            else -> return displayBounds
        }
        val minLeft = displayBounds.left
        val minTop = displayBounds.top
        val maxRight = displayBounds.left + displayBounds.width.coerceAtLeast(1)
        val maxBottom = displayBounds.top + displayBounds.height.coerceAtLeast(1)
        val outLeft = (target.left - 64).coerceIn(minLeft, maxRight - 1)
        val outTop = (target.top - 104).coerceIn(minTop, maxBottom - 1)
        val outRight = (target.left + target.width + 64).coerceIn(outLeft + 1, maxRight)
        val outBottom = (target.top + target.height + 32).coerceIn(outTop + 1, maxBottom)
        return ScreenRect(
            left = outLeft,
            top = outTop,
            width = (outRight - outLeft).coerceAtLeast(1),
            height = (outBottom - outTop).coerceAtLeast(1),
        )
    }

    @Suppress("DEPRECATION")
    fun createBoardOverlayParams(
        bounds: ScreenRect,
        flagSecure: Boolean,
        context: android.content.Context? = null,
        trustedAccessibilityOverlay: Boolean = false,
    ): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (flagSecure) {
            flags = flags or WindowManager.LayoutParams.FLAG_SECURE
        }
        val windowType = if (trustedAccessibilityOverlay) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        return WindowManager.LayoutParams(
            bounds.width.coerceAtLeast(1),
            bounds.height.coerceAtLeast(1),
            bounds.left,
            bounds.top,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "ChessBoardOverlay"
            alpha = if (trustedAccessibilityOverlay) {
                1.0f
            } else if (context != null) {
                OverlayTouchSafety.safePassthroughAlpha(context)
            } else {
                OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA
            }
            applyCutoutAndZeroInsets(this)
        }
    }

    @Suppress("DEPRECATION")
    fun createHudPillParams(
        x: Int,
        y: Int,
        flagSecure: Boolean,
    ): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (flagSecure) {
            flags = flags or WindowManager.LayoutParams.FLAG_SECURE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            x,
            y,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "ChessHudPill"
            applyCutoutAndZeroInsets(this)
        }
    }

    @Suppress("DEPRECATION")
    fun createRegionSelectorParams(bounds: ScreenRect): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        return WindowManager.LayoutParams(
            bounds.width.coerceAtLeast(1),
            bounds.height.coerceAtLeast(1),
            bounds.left,
            bounds.top,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "ChessRegionSelector"
            applyCutoutAndZeroInsets(this)
        }
    }

    @Suppress("DEPRECATION")
    fun createProbeParams(
        rect: ScreenRect,
        flagSecure: Boolean,
        touchable: Boolean = false,
        context: android.content.Context? = null,
    ): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (!touchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (flagSecure) {
            flags = flags or WindowManager.LayoutParams.FLAG_SECURE
        }
        return WindowManager.LayoutParams(
            rect.width.coerceAtLeast(1),
            rect.height.coerceAtLeast(1),
            rect.left,
            rect.top,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = if (flagSecure) "ChessSecureProbe" else "ChessBackdropProbe"
            if (!touchable) {
                alpha = if (context != null) {
                    OverlayTouchSafety.safePassthroughAlpha(context)
                } else {
                    OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA
                }
            }
            applyCutoutAndZeroInsets(this)
        }
    }

    fun applyCutoutAndZeroInsets(params: WindowManager.LayoutParams) {
        params.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            params.fitInsetsTypes = 0
        }
    }

    fun updateFlagSecure(
        windowManager: WindowManager,
        view: View,
        params: WindowManager.LayoutParams,
        secure: Boolean,
        context: android.content.Context? = null,
        isAddedToWindowManager: Boolean = view.isAttachedToWindow,
    ) {
        val currentSecure = (params.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        val alphaChanged = if (params.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
            false
        } else if (context != null) {
            OverlayTouchSafety.enforceIfPassthrough(context, params)
        } else if ((params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0 &&
            params.alpha > OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA
        ) {
            params.alpha = OverlayTouchSafety.DEFAULT_PASSTHROUGH_ALPHA
            true
        } else {
            false
        }
        if (currentSecure == secure && !alphaChanged) return
        params.flags = if (secure) {
            params.flags or WindowManager.LayoutParams.FLAG_SECURE
        } else {
            params.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
        }
        if (isAddedToWindowManager || view.isAttachedToWindow) {
            runCatching { windowManager.updateViewLayout(view, params) }
                .onFailure { t ->
                    runCatching {
                        android.util.Log.w(
                            "ChessScreenAnalyzer",
                            "updateFlagSecure updateViewLayout failed (${t.javaClass.simpleName}: ${t.message})",
                        )
                    }
                }
        }
    }

    /**
     * Measure runtime OEM offset `(dx, dy)` between physical display `(0, 0)` and [view] origin
     * so cutouts or persistent navigation bars never shift arrows or selectors.
     */
    fun computeLocationOffset(view: View): Pair<Int, Int> {
        if (!view.isAttachedToWindow) return 0 to 0
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return loc[0] to loc[1]
    }

    /**
     * Atomically toggle overlay layer visibility for zero-strobing capture hiding.
     * Uses `SurfaceControl.Transaction.setVisibility` + `addTransactionCommittedListener` on API 31+,
     * falling back cleanly to `View.INVISIBLE` / `View.VISIBLE` on API 29-30.
     */
    fun setOverlaySurfaceVisibility(
        hostView: View,
        surfaceView: SurfaceView?,
        visible: Boolean,
        mainExecutor: Executor,
        onCommitted: () -> Unit,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && surfaceView != null) {
            val sc = runCatching { surfaceView.surfaceControl }.getOrNull()
            if (sc != null && sc.isValid) {
                try {
                    val tx = SurfaceControl.Transaction()
                    tx.setVisibility(sc, visible)
                    tx.addTransactionCommittedListener(mainExecutor) {
                        onCommitted()
                    }
                    tx.apply()
                    return
                } catch (_: Throwable) {
                    // Fall through to View visibility toggle
                }
            }
        }
        hostView.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hostView.post { onCommitted() }
        } else {
            Handler(Looper.getMainLooper()).post { onCommitted() }
        }
    }

    fun dpToPx(context: Context, dp: Float): Int =
        (dp * context.resources.displayMetrics.density).roundToInt()

    fun clampGestureExclusionRect(viewWidth: Int, viewHeight: Int, maxEdgePx: Int): List<Rect> {
        if (viewWidth <= 0 || viewHeight <= 0 || maxEdgePx <= 0) return emptyList()
        val clampedW = minOf(viewWidth, maxEdgePx)
        val clampedH = minOf(viewHeight, maxEdgePx)
        return listOf(Rect(0, 0, clampedW, clampedH))
    }
}
