package com.chessscreenanalyzer.android.service.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fullscreen Matte-Obsidian scrim + live rubber-band board selector with 8x8 alignment grid,
 * corner handles, optional square snap, physical `W × H px` badge, and Lock / Cancel controls.
 */
@SuppressLint("ViewConstructor")
class RegionSelectorOverlayView(
    context: Context,
    private val displayBounds: ScreenRect,
    initialSelection: ScreenRect? = null,
    private val isDarkTheme: Boolean = false,
    private val onResult: (ScreenRect?) -> Unit,
) : FrameLayout(context) {

    var snapSquareEnabled: Boolean = true
        private set

    private var dragStartX: Float = 0f
    private var dragStartY: Float = 0f
    private var selectionLocal: RectF? = null
    private var activeDragMode: DragMode = DragMode.NONE
    private var finished = false

    private val drawCanvasView: SelectorCanvasView
    private val topCancelBtn: TextView
    private val dockContainer: LinearLayout
    private val snapBtn: TextView
    private val cancelBtn: TextView
    private val lockBtn: TextView

    private enum class DragMode {
        NONE,
        DRAW_NEW,
        RESIZE_TL,
        RESIZE_TR,
        RESIZE_BL,
        RESIZE_BR,
        MOVE,
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setWillNotDraw(true)

        drawCanvasView = SelectorCanvasView(context)
        addView(drawCanvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val dockBg = if (isDarkTheme) Color.argb(242, 50, 48, 47) else Color.argb(242, 249, 245, 215)
        val dockBorder = if (isDarkTheme) Color.rgb(90, 82, 76) else Color.rgb(201, 189, 153)
        val chipBg = if (isDarkTheme) Color.rgb(60, 56, 54) else Color.rgb(239, 231, 199)
        val accentPositive = if (isDarkTheme) Color.rgb(169, 182, 101) else Color.rgb(91, 122, 44)
        val accentPrimary = if (isDarkTheme) Color.rgb(231, 138, 78) else Color.rgb(195, 94, 10)
        val onPrimary = if (isDarkTheme) Color.rgb(40, 40, 40) else Color.rgb(255, 253, 242)
        val stopBg = if (isDarkTheme) Color.rgb(62, 41, 40) else Color.rgb(245, 221, 214)
        val stopFg = if (isDarkTheme) Color.rgb(234, 105, 98) else Color.rgb(184, 59, 42)

        dockContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16f).toFloat()
                setColor(dockBg)
                setStroke(dp(1f), dockBorder)
            }
            elevation = dp(6f).toFloat()
        }

        snapBtn = makeDockButton("Square: ON", chipBg, accentPositive, dockBorder) {
            toggleSquareSnap()
        }
        cancelBtn = makeDockButton("Cancel", stopBg, stopFg, stopFg) {
            finishWith(null)
        }
        lockBtn = makeDockButton("Lock Board", accentPrimary, onPrimary, accentPrimary) {
            confirmLock()
        }

        dockContainer.addView(snapBtn)
        dockContainer.addView(cancelBtn)
        dockContainer.addView(lockBtn)

        val dockLp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(36f)
        }
        addView(dockContainer, dockLp)

        topCancelBtn = makeDockButton("Cancel (✕)", stopBg, stopFg, stopFg) {
            finishWith(null)
        }.apply {
            elevation = dp(6f).toFloat()
        }
        val topCancelLp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(48f)
            marginEnd = dp(16f)
        }
        addView(topCancelBtn, topCancelLp)

        initialSelection?.let { initRect ->
            val (ox, oy) = OverlayWindowManager.computeLocationOffset(this)
            selectionLocal = RectF(
                (initRect.left - ox).toFloat(),
                (initRect.top - oy).toFloat(),
                (initRect.right - ox).toFloat(),
                (initRect.bottom - oy).toFloat(),
            )
        }
        updateButtonsState()
    }

    fun toggleSquareSnap() {
        snapSquareEnabled = !snapSquareEnabled
        snapBtn.text = if (snapSquareEnabled) "Square: ON" else "Square: Free"
        val onColor = if (isDarkTheme) Color.rgb(169, 182, 101) else Color.rgb(91, 122, 44)
        val offColor = if (isDarkTheme) Color.rgb(168, 153, 132) else Color.rgb(111, 93, 75)
        snapBtn.setTextColor(
            if (snapSquareEnabled) onColor else offColor,
        )
        if (snapSquareEnabled) {
            selectionLocal = selectionLocal?.let { snapRectToSquare(it) }
            drawCanvasView.invalidate()
        }
    }

    fun confirmLock() {
        val rect = currentPhysicalSelection()
        if (rect != null && rect.width >= MIN_SELECTION_PX && rect.height >= MIN_SELECTION_PX) {
            finishWith(rect)
        }
    }

    fun cancelSelection() {
        finishWith(null)
    }

    fun performTopCancelClick() {
        topCancelBtn.performClick()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
    }

    fun setSelectionForTest(physicalRect: ScreenRect) {
        val (ox, oy) = OverlayWindowManager.computeLocationOffset(this)
        selectionLocal = RectF(
            (physicalRect.left - ox).toFloat(),
            (physicalRect.top - oy).toFloat(),
            (physicalRect.right - ox).toFloat(),
            (physicalRect.bottom - oy).toFloat(),
        )
        updateButtonsState()
        drawCanvasView.invalidate()
    }

    fun currentPhysicalSelection(): ScreenRect? {
        val sel = selectionLocal ?: return null
        val (ox, oy) = OverlayWindowManager.computeLocationOffset(this)
        return toPhysicalRect(sel, ox, oy, displayBounds)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            finishWith(null)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeDragMode = hitTestDragMode(x, y)
                dragStartX = x
                dragStartY = y
                if (activeDragMode == DragMode.DRAW_NEW) {
                    selectionLocal = RectF(x, y, x, y)
                }
                drawCanvasView.invalidate()
                updateButtonsState()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                updateSelectionForDrag(x, y)
                drawCanvasView.invalidate()
                updateButtonsState()
                return true
            }
            MotionEvent.ACTION_UP -> {
                updateSelectionForDrag(x, y)
                val sel = selectionLocal
                if (sel != null && (sel.width() < MIN_SELECTION_PX || sel.height() < MIN_SELECTION_PX)) {
                    selectionLocal = null
                }
                activeDragMode = DragMode.NONE
                drawCanvasView.invalidate()
                updateButtonsState()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                activeDragMode = DragMode.NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitTestDragMode(x: Float, y: Float): DragMode {
        val sel = selectionLocal ?: return DragMode.DRAW_NEW
        val hit = dp(24f).toFloat()
        if (abs(x - sel.left) <= hit && abs(y - sel.top) <= hit) return DragMode.RESIZE_TL
        if (abs(x - sel.right) <= hit && abs(y - sel.top) <= hit) return DragMode.RESIZE_TR
        if (abs(x - sel.left) <= hit && abs(y - sel.bottom) <= hit) return DragMode.RESIZE_BL
        if (abs(x - sel.right) <= hit && abs(y - sel.bottom) <= hit) return DragMode.RESIZE_BR
        if (sel.contains(x, y)) return DragMode.MOVE
        return DragMode.DRAW_NEW
    }

    private fun updateSelectionForDrag(x: Float, y: Float) {
        val w = width.toFloat().coerceAtLeast(displayBounds.width.toFloat())
        val h = height.toFloat().coerceAtLeast(displayBounds.height.toFloat())
        val cx = x.coerceIn(0f, w)
        val cy = y.coerceIn(0f, h)

        val current = selectionLocal ?: RectF(dragStartX, dragStartY, cx, cy)
        val next = when (activeDragMode) {
            DragMode.DRAW_NEW -> buildNormalizedDragRect(dragStartX, dragStartY, cx, cy, snapSquareEnabled)
            DragMode.RESIZE_TL -> buildNormalizedDragRect(current.right, current.bottom, cx, cy, snapSquareEnabled)
            DragMode.RESIZE_TR -> buildNormalizedDragRect(current.left, current.bottom, cx, cy, snapSquareEnabled)
            DragMode.RESIZE_BL -> buildNormalizedDragRect(current.right, current.top, cx, cy, snapSquareEnabled)
            DragMode.RESIZE_BR -> buildNormalizedDragRect(current.left, current.top, cx, cy, snapSquareEnabled)
            DragMode.MOVE -> {
                val dx = cx - dragStartX
                val dy = cy - dragStartY
                dragStartX = cx
                dragStartY = cy
                val rw = current.width()
                val rh = current.height()
                val nl = (current.left + dx).coerceIn(0f, max(0f, w - rw))
                val nt = (current.top + dy).coerceIn(0f, max(0f, h - rh))
                RectF(nl, nt, nl + rw, nt + rh)
            }
            DragMode.NONE -> current
        }
        selectionLocal = next
    }

    private fun buildNormalizedDragRect(
        anchorX: Float,
        anchorY: Float,
        movingX: Float,
        movingY: Float,
        squareSnap: Boolean,
    ): RectF {
        if (!squareSnap) {
            return RectF(min(anchorX, movingX), min(anchorY, movingY), max(anchorX, movingX), max(anchorY, movingY))
        }
        val dx = movingX - anchorX
        val dy = movingY - anchorY
        val side = max(abs(dx), abs(dy))
        val endX = anchorX + (if (dx >= 0f) side else -side)
        val endY = anchorY + (if (dy >= 0f) side else -side)
        return RectF(min(anchorX, endX), min(anchorY, endY), max(anchorX, endX), max(anchorY, endY))
    }

    private fun snapRectToSquare(rect: RectF): RectF {
        val side = ((rect.width() + rect.height()) * 0.5f).coerceAtLeast(1f)
        val cx = rect.centerX()
        val cy = rect.centerY()
        val half = side * 0.5f
        return RectF(cx - half, cy - half, cx + half, cy + half)
    }

    private fun updateButtonsState() {
        val phys = currentPhysicalSelection()
        val valid = phys != null && phys.width >= MIN_SELECTION_PX && phys.height >= MIN_SELECTION_PX
        lockBtn.isEnabled = valid
        lockBtn.alpha = if (valid) 1.0f else 0.45f
    }

    private fun finishWith(rect: ScreenRect?) {
        if (finished) return
        finished = true
        onResult(rect)
    }

    private fun makeDockButton(
        label: String,
        bgColor: Int,
        fgColor: Int,
        borderColor: Int,
        onClick: () -> Unit,
    ): TextView {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10f).toFloat()
            setColor(bgColor)
            setStroke(dp(1f), borderColor)
        }
        return TextView(context).apply {
            text = label
            setTextColor(fgColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setSingleLine(true)
            background = bg
            setPadding(dp(13f), dp(8f), dp(13f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(4f)
                marginEnd = dp(4f)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(dp: Float): Int = OverlayWindowManager.dpToPx(context, dp)

    private inner class SelectorCanvasView(context: Context) : View(context) {
        private val scrimPaint = Paint().apply {
            style = Paint.Style.FILL
            color = Color.argb(145, 24, 20, 16)
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.2f).toFloat()
            color = if (isDarkTheme) Color.rgb(231, 138, 78) else Color.rgb(195, 94, 10)
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = if (isDarkTheme) Color.argb(130, 169, 182, 101) else Color.argb(130, 91, 122, 44)
            pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDarkTheme) Color.rgb(231, 138, 78) else Color.rgb(195, 94, 10)
        }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDarkTheme) Color.argb(242, 50, 48, 47) else Color.argb(242, 249, 245, 215)
        }
        private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f
            color = if (isDarkTheme) Color.rgb(231, 138, 78) else Color.rgb(195, 94, 10)
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDarkTheme) Color.rgb(235, 219, 178) else Color.rgb(79, 56, 41)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = dp(12f).toFloat()
        }
        private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(249, 245, 215)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = dp(14f).toFloat()
            textAlign = Paint.Align.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val sel = selectionLocal
            if (sel == null || sel.width() < 4f || sel.height() < 4f) {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
                canvas.drawText(
                    "Drag across the chessboard to lock region",
                    width * 0.5f,
                    height * 0.35f,
                    hintTextPaint,
                )
                return
            }

            canvas.save()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                canvas.clipOutRect(sel)
            } else {
                @Suppress("DEPRECATION")
                canvas.clipRect(sel, Region.Op.DIFFERENCE)
            }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
            canvas.restore()

            // Subtle 8x8 chess alignment grid inside selection
            val sw = sel.width() / 8f
            val sh = sel.height() / 8f
            for (i in 1..7) {
                val gx = sel.left + i * sw
                val gy = sel.top + i * sh
                canvas.drawLine(gx, sel.top, gx, sel.bottom, gridPaint)
                canvas.drawLine(sel.left, gy, sel.right, gy, gridPaint)
            }

            canvas.drawRect(sel, borderPaint)

            val hr = dp(7f).toFloat()
            canvas.drawCircle(sel.left, sel.top, hr, handlePaint)
            canvas.drawCircle(sel.right, sel.top, hr, handlePaint)
            canvas.drawCircle(sel.left, sel.bottom, hr, handlePaint)
            canvas.drawCircle(sel.right, sel.bottom, hr, handlePaint)

            val phys = currentPhysicalSelection()
            if (phys != null) {
                val sqTag = if (abs(phys.width - phys.height) <= 12) "Square" else "Rect"
                val label = "${phys.width} × ${phys.height} px · $sqTag"
                val tw = badgeTextPaint.measureText(label)
                val padX = dp(10f).toFloat()
                val padY = dp(6f).toFloat()
                val fm = badgeTextPaint.fontMetrics
                val bh = (fm.descent - fm.ascent) + 2f * padY
                val bw = tw + 2f * padX
                val bx = sel.left.coerceIn(dp(8f).toFloat(), max(dp(8f).toFloat(), width - bw - dp(8f)))
                val by = if (sel.top >= bh + dp(12f)) sel.top - bh - dp(8f) else sel.top + dp(8f)
                val pill = RectF(bx, by, bx + bw, by + bh)
                canvas.drawRoundRect(pill, dp(8f).toFloat(), dp(8f).toFloat(), badgeBgPaint)
                canvas.drawRoundRect(pill, dp(8f).toFloat(), dp(8f).toFloat(), badgeBorderPaint)
                canvas.drawText(label, bx + padX, by + padY - fm.ascent, badgeTextPaint)
            }
        }
    }

    companion object {
        const val MIN_SELECTION_PX = 64

        fun toPhysicalRect(
            localRect: RectF,
            originDx: Int,
            originDy: Int,
            displayBounds: ScreenRect,
        ): ScreenRect? {
            val l = (localRect.left + originDx).roundToInt()
                .coerceIn(displayBounds.left, displayBounds.right - 1)
            val t = (localRect.top + originDy).roundToInt()
                .coerceIn(displayBounds.top, displayBounds.bottom - 1)
            val r = (localRect.right + originDx).roundToInt()
                .coerceIn(l + 1, displayBounds.right)
            val b = (localRect.bottom + originDy).roundToInt()
                .coerceIn(t + 1, displayBounds.bottom)
            val w = r - l
            val h = b - t
            if (w <= 0 || h <= 0) return null
            return ScreenRect(l, t, w, h)
        }
    }
}
