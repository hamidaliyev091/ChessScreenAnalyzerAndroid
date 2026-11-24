package com.chessscreenanalyzer.android.service.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.SurfaceView
import android.widget.FrameLayout
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.util.concurrent.Executor

/**
 * Single-layer hardware-accelerated non-touchable board overlay that draws directly in [onDraw]
 * inside `FLAG_HARDWARE_ACCELERATED` windows (eliminating secondary `SurfaceView` BLAST layers so
 * Android `InputDispatcher` never double-counts pass-through window opacity).
 */
@SuppressLint("ViewConstructor")
class BoardOverlayView(
    context: Context,
    initialBounds: ScreenRect,
    initialSecure: Boolean = false,
) : FrameLayout(context) {

    var displayBounds: ScreenRect = initialBounds
        private set

    var renderState: OverlayRenderState = OverlayRenderState()
        private set

    var lastOriginOffset: Pair<Int, Int> = 0 to 0
        private set

    var invalidateCountForTest: Int = 0
        private set

    private var currentSecure: Boolean = initialSecure

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
    }

    fun getActiveSurfaceView(): SurfaceView? = null

    fun updateDisplayBounds(bounds: ScreenRect) {
        displayBounds = bounds
        renderNow()
    }

    fun updateState(newState: OverlayRenderState) {
        renderState = newState
        if (newState.hasActiveGraphics && visibility == GONE) {
            visibility = VISIBLE
        }
        renderNow()
    }

    fun updateSecureFlag(secure: Boolean) {
        currentSecure = secure
    }

    fun setSurfaceHidden(hidden: Boolean, onCommitted: () -> Unit) {
        val exec: Executor = context.mainExecutor
        OverlayWindowManager.setOverlaySurfaceVisibility(
            hostView = this,
            surfaceView = null,
            visible = !hidden,
            mainExecutor = exec,
            onCommitted = onCommitted,
        )
    }

    fun renderNow() {
        invalidateCountForTest++
        if (Looper.myLooper() == Looper.getMainLooper()) {
            invalidate()
        } else {
            postInvalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val (dx, dy) = computeEffectiveOffset()
        OverlayCanvasRenderer.draw(canvas, renderState, displayBounds, dx, dy)
    }

    /** Software rasterization helper for deterministic unit-test rendering verification. */
    fun renderToBitmap(originDx: Int = 0, originDy: Int = 0): Bitmap {
        val w = displayBounds.width.coerceAtLeast(1)
        val h = displayBounds.height.coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        OverlayCanvasRenderer.draw(canvas, renderState, displayBounds, originDx, originDy)
        return bmp
    }

    private fun computeEffectiveOffset(): Pair<Int, Int> {
        val offset = OverlayWindowManager.computeLocationOffset(this)
        lastOriginOffset = offset
        return offset
    }
}
