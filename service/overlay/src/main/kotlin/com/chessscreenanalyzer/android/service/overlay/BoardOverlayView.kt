package com.chessscreenanalyzer.android.service.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.util.concurrent.Executor

/**
 * Hardware-accelerated non-touchable full-screen board overlay backed by a translucent
 * `SurfaceView` so API 31+ `SurfaceControl.Transaction.setVisibility(..., false)` +
 * `addTransactionCommittedListener` achieves atomic zero-strobing capture hiding.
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

    var isSurfaceReady: Boolean = false
        private set

    var lastOriginOffset: Pair<Int, Int> = 0 to 0
        private set

    private var currentSecure: Boolean = initialSecure
    private var surfaceView: SurfaceView? = null
    private val softwareFallbackView: View

    init {
        setWillNotDraw(true)
        clipChildren = false
        clipToPadding = false

        softwareFallbackView = object : View(context) {
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                if (!isSurfaceReady) {
                    val (dx, dy) = computeEffectiveOffset()
                    OverlayCanvasRenderer.draw(canvas, renderState, displayBounds, dx, dy)
                }
            }
        }.apply {
            setWillNotDraw(false)
        }
        addView(
            softwareFallbackView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        installSurfaceView(initialSecure)
    }

    fun getActiveSurfaceView(): SurfaceView? = surfaceView

    fun updateDisplayBounds(bounds: ScreenRect) {
        displayBounds = bounds
        renderNow()
    }

    fun updateState(newState: OverlayRenderState) {
        renderState = newState
        renderNow()
    }

    fun updateSecureFlag(secure: Boolean) {
        if (currentSecure == secure) return
        currentSecure = secure
        // Re-create SurfaceView so SurfaceControl adopts the updated secure attribute reliably.
        installSurfaceView(secure)
    }

    fun setSurfaceHidden(hidden: Boolean, onCommitted: () -> Unit) {
        val exec: Executor = context.mainExecutor
        OverlayWindowManager.setOverlaySurfaceVisibility(
            hostView = this,
            surfaceView = surfaceView,
            visible = !hidden,
            mainExecutor = exec,
            onCommitted = onCommitted,
        )
    }

    fun renderNow() {
        val sv = surfaceView
        if (sv != null && isSurfaceReady) {
            val holder = sv.holder
            var canvas: Canvas? = null
            try {
                canvas = holder.lockHardwareCanvas()
                if (canvas != null) {
                    canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                    val (dx, dy) = computeEffectiveOffset()
                    OverlayCanvasRenderer.draw(canvas, renderState, displayBounds, dx, dy)
                }
            } catch (_: Throwable) {
                // Surface might be tearing down during rotation/detach
            } finally {
                if (canvas != null) {
                    runCatching { holder.unlockCanvasAndPost(canvas) }
                }
            }
        } else {
            softwareFallbackView.invalidate()
        }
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

    private fun installSurfaceView(secure: Boolean) {
        surfaceView?.let { old ->
            isSurfaceReady = false
            removeView(old)
        }
        val sv = SurfaceView(context).apply {
            setZOrderOnTop(true)
            holder.setFormat(PixelFormat.TRANSLUCENT)
            setSecure(secure)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    isSurfaceReady = true
                    renderNow()
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    isSurfaceReady = true
                    renderNow()
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    isSurfaceReady = false
                }
            })
        }
        surfaceView = sv
        addView(sv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
}
