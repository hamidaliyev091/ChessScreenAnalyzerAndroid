package com.chessscreenanalyzer.android.service.overlay

import android.content.Context
import android.graphics.Color
import android.view.View
import android.view.WindowManager
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs

data class FlagSecurePixelSample(
    val red: Int,
    val green: Int,
    val blue: Int,
)

/**
 * Runtime self-capture probe for `WindowManager.LayoutParams.FLAG_SECURE` on `TYPE_APPLICATION_OVERLAY`.
 *
 * Places a temporary 64x64 `FLAG_SECURE` Crimson (`#F43F5E`) overlay directly above either a known
 * `#10B981` Activity swatch or a non-secure `#10B981` backdrop swatch, awaits the first non-null
 * `ScreenFrameSource` frame, and determines whether OEM compositing yields `PASS_THROUGH`,
 * `BLACKED_OUT`, or `SELF_CAPTURED`.
 */
object FlagSecureProbeOverlay {

    const val PROBE_SIZE_PX = 64

    /** Emerald `#10B981` swatch underlying the probe. */
    val SWATCH_COLOR: Int = Color.rgb(16, 185, 129)

    /** Crimson `#F43F5E` probe window drawn with `FLAG_SECURE`. */
    val PROBE_COLOR: Int = Color.rgb(244, 63, 94)

    fun classifySample(sample: FlagSecurePixelSample?): FlagSecureMode {
        if (sample == null) return FlagSecureMode.UNKNOWN
        val r = sample.red
        val g = sample.green
        val b = sample.blue

        // Exposed #10B981 (16, 185, 129) swatch -> FLAG_SECURE omitted cleanly by compositor
        val isEmeraldSwatch = g >= 135 && (g - r) >= 65 && abs(r - 16) <= 60 && abs(b - 129) <= 65
        if (isEmeraldSwatch) {
            return FlagSecureMode.PASS_THROUGH
        }

        // Solid black capture -> strict OEM compositor blacks out capture under FLAG_SECURE
        if (r <= 24 && g <= 24 && b <= 24) {
            return FlagSecureMode.BLACKED_OUT
        }

        // Crimson probe itself or any non-swatch pixel -> FLAG_SECURE captured or occluded
        return FlagSecureMode.SELF_CAPTURED
    }

    suspend fun runProbe(
        context: Context,
        windowManager: WindowManager,
        displayBounds: ScreenRect,
        activitySwatchRect: ScreenRect? = null,
        acquireSample: suspend (probeCenterX: Int, probeCenterY: Int) -> FlagSecurePixelSample?,
    ): FlagSecureMode {
        if (!OverlayWindowManager.canDrawOverlays(context)) {
            return FlagSecureMode.UNKNOWN
        }

        val probeRect = computeProbeRect(displayBounds, activitySwatchRect)
        var backdropView: View? = null
        var probeView: View? = null

        return try {
            withContext(Dispatchers.Main) {
                if (activitySwatchRect == null) {
                    val bg = View(context).apply { setBackgroundColor(SWATCH_COLOR) }
                    val bgParams = OverlayWindowManager.createProbeParams(
                        rect = probeRect,
                        flagSecure = false,
                        context = context,
                    )
                    windowManager.addView(bg, bgParams)
                    backdropView = bg
                }

                val fg = View(context).apply { setBackgroundColor(PROBE_COLOR) }
                val fgParams = OverlayWindowManager.createProbeParams(
                    rect = probeRect,
                    flagSecure = true,
                    context = context,
                )
                windowManager.addView(fg, fgParams)
                probeView = fg
            }

            // Allow one vsync commit before sampling first non-null VirtualDisplay frame
            delay(80L)

            val cx = probeRect.centerX
            val cy = probeRect.centerY
            var sample: FlagSecurePixelSample? = null
            for (attempt in 0 until 4) {
                sample = acquireSample(cx, cy)
                if (sample != null) break
                delay(40L)
            }
            classifySample(sample)
        } catch (_: Throwable) {
            FlagSecureMode.UNKNOWN
        } finally {
            withContext(Dispatchers.Main) {
                probeView?.let { runCatching { windowManager.removeViewImmediate(it) } }
                backdropView?.let { runCatching { windowManager.removeViewImmediate(it) } }
            }
        }
    }

    fun computeProbeRect(
        displayBounds: ScreenRect,
        activitySwatchRect: ScreenRect?,
    ): ScreenRect {
        if (activitySwatchRect != null &&
            activitySwatchRect.width >= PROBE_SIZE_PX &&
            activitySwatchRect.height >= PROBE_SIZE_PX
        ) {
            return ScreenRect(
                left = activitySwatchRect.centerX - PROBE_SIZE_PX / 2,
                top = activitySwatchRect.centerY - PROBE_SIZE_PX / 2,
                width = PROBE_SIZE_PX,
                height = PROBE_SIZE_PX,
            )
        }
        val x = displayBounds.left + maxOf(16, (displayBounds.width - PROBE_SIZE_PX) / 2)
        val y = displayBounds.top + maxOf(120, displayBounds.height / 8)
        return ScreenRect(x, y, PROBE_SIZE_PX, PROBE_SIZE_PX)
    }
}
