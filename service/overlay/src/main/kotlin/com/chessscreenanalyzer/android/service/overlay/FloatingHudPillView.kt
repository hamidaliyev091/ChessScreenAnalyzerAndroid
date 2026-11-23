package com.chessscreenanalyzer.android.service.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.GameOverReason
import com.chessscreenanalyzer.android.core.model.MachineState
import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlin.math.abs
import kotlin.math.roundToInt

data class HudActionCallbacks(
    val onTogglePause: () -> Unit = {},
    val onAutoDetect: () -> Unit = {},
    val onSelectRegion: () -> Unit = {},
    val onToggleArm: () -> Unit = {},
    val onCycleOrientation: () -> Unit = {},
    val onStopCapture: () -> Unit = {},
    val onCloseAll: () -> Unit = {},
    val onEmergencyStop: () -> Unit = {},
)

data class HudProbeTarget(
    val sampleX: Int,
    val sampleY: Int,
    val expectedBgRed: Int = 249,
    val expectedBgGreen: Int = 245,
    val expectedBgBlue: Int = 215,
)

/**
 * Touchable Gruvbox-Material `TYPE_APPLICATION_OVERLAY` floating HUD pill
 * (warm parchment `#F9F5D7` Light default / `#32302F` Dark companion).
 * Collapses to `+1.4` + state dot, expands to `[Start/Pause] [Detect] [Region] [Arm] [Side] [STOP] [✕]`,
 * enforces `systemGestureExclusionRects < 200 dp`, and auto-repositions outside `boardRegion`.
 */
@SuppressLint("ViewConstructor")
class FloatingHudPillView(
    context: Context,
    private val windowManager: WindowManager,
    private var displayBounds: ScreenRect,
    private var layoutParams: WindowManager.LayoutParams,
    private var callbacks: HudActionCallbacks = HudActionCallbacks(),
    initialDarkTheme: Boolean = false,
) : LinearLayout(context) {

    var isExpanded: Boolean = false
        private set

    private var isDarkTheme: Boolean = initialDarkTheme
    private var lockedBoardRegion: ScreenRect? = null
    private var currentState: MachineState = MachineState.IDLE
    private var currentPaused: Boolean = false
    private var currentArmed: Boolean = false
    private var currentOrientation: BoardOrientation = BoardOrientation.AUTO
    private var currentEvalText: String = "0.0"
    private var currentDotColor: Int = if (initialDarkTheme) DARK_PALETTE.positive else LIGHT_PALETTE.positive
    private var currentGameOverReason: GameOverReason = GameOverReason.NONE
    private var disarmAlertActive: Boolean = false
    private var disarmAlertText: String? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val maxGestureExclPx = OverlayWindowManager.dpToPx(context, MAX_GESTURE_EXCLUSION_DP)

    private val pillBg: GradientDrawable
    private val statusDot: View
    private val statusDotDrawable: GradientDrawable
    private val evalLabel: TextView
    private val chevronLabel: TextView
    private val expandedRow: LinearLayout

    private val startPauseBtn: TextView
    private val autoDetectBtn: TextView
    private val regionBtn: TextView
    private val armBtn: TextView
    private val sideBtn: TextView
    private val stopBtn: TextView
    private val closeBtn: TextView

    private var downRawX = 0f
    private var downRawY = 0f
    private var startParamX = 0
    private var startParamY = 0
    private var dragging = false

    init {
        val initPalette = activePalette()
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val padH = dp(10f)
        val padV = dp(7f)
        setPadding(padH, padV, padH, padV)

        pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(20f).toFloat()
            setColor(initPalette.pillBg)
            setStroke(dp(1.5f), initPalette.border)
        }
        background = pillBg
        elevation = dp(4f).toFloat()

        statusDotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(initPalette.positive)
        }
        val dotSize = dp(9f)
        statusDot = View(context).apply {
            background = statusDotDrawable
            layoutParams = LayoutParams(dotSize, dotSize).apply {
                marginEnd = dp(7f)
            }
        }
        addView(statusDot)

        evalLabel = TextView(context).apply {
            text = currentEvalText
            setTextColor(initPalette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setSingleLine(true)
        }
        addView(evalLabel)

        chevronLabel = TextView(context).apply {
            text = "  ▾"
            setTextColor(initPalette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setSingleLine(true)
        }
        addView(chevronLabel)

        expandedRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8f)
            }
        }

        startPauseBtn = makeActionChip("Pause", initPalette.chipBg, initPalette.textPrimary, initPalette.chipBorder) {
            if (disarmAlertActive) {
                disarmAlertActive = false
                disarmAlertText = null
                refreshVisuals()
            }
            callbacks.onTogglePause()
        }
        autoDetectBtn = makeActionChip("Detect", initPalette.chipBg, initPalette.accent, initPalette.chipBorder) {
            callbacks.onAutoDetect()
        }.apply {
            setOnLongClickListener {
                setExpanded(false)
                callbacks.onSelectRegion()
                true
            }
        }
        regionBtn = makeActionChip("Region", initPalette.chipBg, initPalette.textPrimary, initPalette.chipBorder) {
            setExpanded(false)
            callbacks.onSelectRegion()
        }
        armBtn = makeActionChip("Arm", initPalette.chipBg, initPalette.textSecondary, initPalette.chipBorder) {
            if (disarmAlertActive) {
                disarmAlertActive = false
                disarmAlertText = null
                refreshVisuals()
            }
            callbacks.onToggleArm()
        }
        sideBtn = makeActionChip("Auto", initPalette.chipBg, initPalette.textPrimary, initPalette.chipBorder) {
            callbacks.onCycleOrientation()
        }
        stopBtn = makeActionChip("STOP", initPalette.stopBg, initPalette.stopText, initPalette.crimson) {
            callbacks.onStopCapture()
            callbacks.onEmergencyStop()
        }
        closeBtn = makeActionChip("✕", initPalette.stopBg, initPalette.stopText, initPalette.crimson) {
            callbacks.onCloseAll()
        }

        expandedRow.addView(startPauseBtn)
        expandedRow.addView(autoDetectBtn)
        expandedRow.addView(regionBtn)
        expandedRow.addView(armBtn)
        expandedRow.addView(sideBtn)
        expandedRow.addView(stopBtn)
        expandedRow.addView(closeBtn)
        addView(expandedRow)

        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyGestureExclusionRects()
            repositionOutsideBoardIfNeeded()
        }
        refreshVisuals()
    }

    fun setDarkTheme(dark: Boolean) {
        if (isDarkTheme == dark) return
        isDarkTheme = dark
        refreshVisuals()
    }

    fun setCallbacks(callbacks: HudActionCallbacks) {
        this.callbacks = callbacks
    }

    fun getLayoutParamsRef(): WindowManager.LayoutParams = layoutParams

    fun updateDisplayBounds(bounds: ScreenRect) {
        displayBounds = bounds
        clampAndUpdateWindowPosition(layoutParams.x, layoutParams.y)
    }

    fun updateHudState(
        state: MachineState,
        evalText: String,
        paused: Boolean,
        armed: Boolean,
        orientation: BoardOrientation,
        boardRegion: ScreenRect?,
        gameOverReason: GameOverReason = GameOverReason.NONE,
    ) {
        val wasPaused = currentPaused
        currentState = state
        currentEvalText = formatCompactEval(evalText, paused, state)
        currentPaused = paused
        currentArmed = armed
        currentGameOverReason = gameOverReason
        if (armed || (wasPaused && !paused)) {
            disarmAlertActive = false
            disarmAlertText = null
        }
        currentOrientation = orientation
        val regionChanged = boardRegion != lockedBoardRegion
        lockedBoardRegion = boardRegion
        refreshVisuals()
        if (regionChanged) {
            repositionOutsideBoardIfNeeded()
        }
    }

    fun showDisarmAlert(reason: String) {
        disarmAlertActive = true
        disarmAlertText = when {
            reason.contains("promo", ignoreCase = true) -> "⚠ Promo failed"
            reason.contains("verif", ignoreCase = true) -> "⚠ Verify failed"
            else -> "⚠ PAUSED"
        }
        refreshVisuals()
    }

    fun setExpanded(expanded: Boolean) {
        if (isExpanded == expanded) return
        isExpanded = expanded
        expandedRow.visibility = if (expanded) VISIBLE else GONE
        chevronLabel.visibility = if (expanded) GONE else VISIBLE
        refreshVisuals()
        post { repositionOutsideBoardIfNeeded() }
    }

    /** Returns an on-screen probe coordinate inside the HUD pill background for Single-App detection. */
    fun getHudVisibilityProbeTarget(): HudProbeTarget? {
        if (!isAttachedToWindow || visibility != VISIBLE || width < 16 || height < 16) return null
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val p = activePalette()
        val sx = (loc[0] + width / 2).coerceIn(displayBounds.left, displayBounds.right - 1)
        val sy = (loc[1] + dp(3f)).coerceIn(displayBounds.top, displayBounds.bottom - 1)
        return HudProbeTarget(
            sampleX = sx,
            sampleY = sy,
            expectedBgRed = Color.red(p.pillBg),
            expectedBgGreen = Color.green(p.pillBg),
            expectedBgBlue = Color.blue(p.pillBg),
        )
    }

    /** Returns the on-screen bounds and solid color of the HUD status dot for Single-App capture probing. */
    fun getHudStatusDotProbeRegion(): Pair<ScreenRect, Int>? {
        if (!isAttachedToWindow || visibility != VISIBLE || statusDot.width < 4 || statusDot.height < 4) return null
        val loc = IntArray(2)
        statusDot.getLocationOnScreen(loc)
        val rect = ScreenRect(
            left = loc[0].coerceIn(displayBounds.left, displayBounds.right - 1),
            top = loc[1].coerceIn(displayBounds.top, displayBounds.bottom - 1),
            width = statusDot.width,
            height = statusDot.height,
        )
        return if (rect.isValid) rect to currentDotColor else null
    }

    /** Public button accessors for UI interactions and Robolectric tests. */
    fun performStartPauseClick() = startPauseBtn.performClick()
    fun performAutoDetectClick() = callbacks.onAutoDetect()
    fun performRegionClick() = callbacks.onSelectRegion()
    fun performArmClick() = armBtn.performClick()
    fun performSideClick() = callbacks.onCycleOrientation()
    fun performStopClick() {
        callbacks.onStopCapture()
        callbacks.onEmergencyStop()
    }
    fun performCloseAllClick() = callbacks.onCloseAll()
    fun getStartPauseButtonTextForTest(): String = startPauseBtn.text.toString()
    fun getArmButtonTextForTest(): String = armBtn.text.toString()
    fun getEvalLabelTextForTest(): String = evalLabel.text.toString()
    fun getCurrentDotColorForTest(): Int = currentDotColor
    fun getEvalLabelTextColorForTest(): Int = evalLabel.currentTextColor
    fun isDisarmAlertActiveForTest(): Boolean = disarmAlertActive

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                startParamX = layoutParams.x
                startParamY = layoutParams.y
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - downRawX).roundToInt()
                val dy = (event.rawY - downRawY).roundToInt()
                if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    dragging = true
                }
                if (dragging) {
                    clampAndUpdateWindowPosition(startParamX + dx, startParamY + dy)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging) {
                    setExpanded(!isExpanded)
                }
                dragging = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                startParamX = layoutParams.x
                startParamY = layoutParams.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(ev.rawX - downRawX)
                val dy = abs(ev.rawY - downRawY)
                if (dx > touchSlop || dy > touchSlop) {
                    dragging = true
                    return true
                }
            }
        }
        return false
    }

    private fun activePalette(): HudPalette = if (isDarkTheme) DARK_PALETTE else LIGHT_PALETTE

    private fun refreshVisuals() {
        val p = activePalette()
        val isPausedOrAlert = currentPaused || currentState == MachineState.PAUSED || disarmAlertActive
        val isGameOver = currentGameOverReason != GameOverReason.NONE && !disarmAlertActive
        val effectivelyArmed = currentArmed && !isPausedOrAlert && !isGameOver

        evalLabel.text = when {
            disarmAlertActive -> disarmAlertText ?: "⚠ PAUSED"
            isGameOver -> "Game Over"
            else -> currentEvalText
        }
        evalLabel.setTextColor(
            when {
                disarmAlertActive -> p.amber
                isGameOver -> p.gameOverText
                else -> p.textPrimary
            },
        )
        chevronLabel.setTextColor(p.textSecondary)

        val dotColor = when {
            disarmAlertActive -> p.amber
            isGameOver -> p.gameOverDot
            effectivelyArmed -> p.crimson
            currentPaused || currentState == MachineState.PAUSED -> p.muted
            currentState == MachineState.CALIBRATE || currentState == MachineState.REGION_SELECT -> p.amber
            currentState == MachineState.ANALYZING || currentState == MachineState.DETECTED_MOVE -> p.accent
            else -> p.positive
        }
        currentDotColor = dotColor
        statusDotDrawable.setColor(dotColor)

        pillBg.setColor(p.pillBg)
        pillBg.setStroke(
            dp(1.5f),
            when {
                disarmAlertActive -> p.amber
                isGameOver -> p.muted
                effectivelyArmed -> p.crimson
                else -> p.border
            },
        )

        startPauseBtn.text = if (isPausedOrAlert) "Resume" else "Pause"
        startPauseBtn.setTextColor(if (isPausedOrAlert) p.positive else p.textPrimary)
        styleChip(startPauseBtn, p.chipBg, p.chipBorder)

        autoDetectBtn.setTextColor(p.accent)
        styleChip(autoDetectBtn, p.chipBg, p.chipBorder)

        regionBtn.setTextColor(p.textPrimary)
        styleChip(regionBtn, p.chipBg, p.chipBorder)

        sideBtn.text = when (currentOrientation) {
            BoardOrientation.AUTO -> "Auto"
            BoardOrientation.WHITE_BOTTOM -> "White"
            BoardOrientation.BLACK_BOTTOM -> "Black"
        }
        sideBtn.setTextColor(p.textPrimary)
        styleChip(sideBtn, p.chipBg, p.chipBorder)

        armBtn.text = if (effectivelyArmed) "ARMED" else "Arm"
        armBtn.setTextColor(if (effectivelyArmed) p.armedText else p.textSecondary)
        styleChip(
            armBtn,
            if (effectivelyArmed) p.crimsonFill else p.chipBg,
            if (effectivelyArmed) p.crimsonFill else p.chipBorder,
        )

        stopBtn.setTextColor(p.stopText)
        styleChip(stopBtn, p.stopBg, p.crimson)
        closeBtn.setTextColor(p.stopText)
        styleChip(closeBtn, p.stopBg, p.crimson)
    }

    private fun styleChip(view: TextView, bgColor: Int, borderColor: Int) {
        val bg = view.background as? GradientDrawable ?: return
        bg.setColor(bgColor)
        bg.setStroke(dp(1f), borderColor)
    }

    private fun applyGestureExclusionRects() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val w = width
            val h = height
            if (w > 0 && h > 0) {
                systemGestureExclusionRects = OverlayWindowManager.clampGestureExclusionRect(
                    viewWidth = w,
                    viewHeight = h,
                    maxEdgePx = maxGestureExclPx,
                )
            }
        }
    }

    private fun repositionOutsideBoardIfNeeded() {
        val board = lockedBoardRegion ?: return
        val pillW = if (width > 0) width else measuredWidth.coerceAtLeast(dp(108f))
        val pillH = if (height > 0) height else measuredHeight.coerceAtLeast(dp(42f))
        val margin = dp(10f)
        val best = computeNonOverlappingPosition(
            currentX = layoutParams.x,
            currentY = layoutParams.y,
            pillWidth = pillW,
            pillHeight = pillH,
            boardRegion = board,
            displayBounds = displayBounds,
            marginPx = margin,
        )
        if (best.first != layoutParams.x || best.second != layoutParams.y) {
            clampAndUpdateWindowPosition(best.first, best.second)
        }
    }

    private fun clampAndUpdateWindowPosition(rawX: Int, rawY: Int) {
        val pillW = if (width > 0) width else dp(110f)
        val pillH = if (height > 0) height else dp(44f)
        val pad = dp(6f)
        val minX = displayBounds.left + pad
        val minY = displayBounds.top + pad
        val maxX = maxOf(minX, displayBounds.right - pillW - pad)
        val maxY = maxOf(minY, displayBounds.bottom - pillH - pad)
        val nx = rawX.coerceIn(minX, maxX)
        val ny = rawY.coerceIn(minY, maxY)
        if (nx == layoutParams.x && ny == layoutParams.y) return
        layoutParams.x = nx
        layoutParams.y = ny
        if (isAttachedToWindow) {
            runCatching { windowManager.updateViewLayout(this, layoutParams) }
        }
    }

    private fun makeActionChip(
        label: String,
        bgColor: Int,
        fgColor: Int,
        borderColor: Int,
        onClick: () -> Unit,
    ): TextView {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8f).toFloat()
            setColor(bgColor)
            setStroke(dp(1f), borderColor)
        }
        return TextView(context).apply {
            text = label
            setTextColor(fgColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setSingleLine(true)
            background = bg
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(5f)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(dp: Float): Int = OverlayWindowManager.dpToPx(context, dp)

    private data class HudPalette(
        val pillBg: Int,
        val chipBg: Int,
        val chipBorder: Int,
        val border: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val gameOverText: Int,
        val gameOverDot: Int,
        val positive: Int,
        val accent: Int,
        val amber: Int,
        val muted: Int,
        val crimson: Int,
        val crimsonFill: Int,
        val armedText: Int,
        val stopBg: Int,
        val stopText: Int,
    )

    companion object {
        const val MAX_GESTURE_EXCLUSION_DP = 180f

        private val LIGHT_PALETTE = HudPalette(
            pillBg = Color.argb(242, 249, 245, 215),
            chipBg = Color.rgb(239, 231, 199),
            chipBorder = Color.rgb(220, 211, 178),
            border = Color.rgb(201, 189, 153),
            textPrimary = Color.rgb(79, 56, 41),
            textSecondary = Color.rgb(111, 93, 75),
            gameOverText = Color.rgb(124, 111, 100),
            gameOverDot = Color.rgb(146, 131, 116),
            positive = Color.rgb(91, 122, 44),
            accent = Color.rgb(195, 94, 10),
            amber = Color.rgb(180, 113, 9),
            muted = Color.rgb(138, 122, 104),
            crimson = Color.rgb(184, 59, 42),
            crimsonFill = Color.rgb(184, 59, 42),
            armedText = Color.rgb(255, 253, 242),
            stopBg = Color.rgb(245, 221, 214),
            stopText = Color.rgb(184, 59, 42),
        )

        private val DARK_PALETTE = HudPalette(
            pillBg = Color.argb(242, 50, 48, 47),
            chipBg = Color.rgb(60, 56, 54),
            chipBorder = Color.rgb(69, 64, 61),
            border = Color.rgb(90, 82, 76),
            textPrimary = Color.rgb(235, 219, 178),
            textSecondary = Color.rgb(168, 153, 132),
            gameOverText = Color.rgb(168, 153, 132),
            gameOverDot = Color.rgb(146, 131, 116),
            positive = Color.rgb(169, 182, 101),
            accent = Color.rgb(231, 138, 78),
            amber = Color.rgb(216, 166, 87),
            muted = Color.rgb(146, 131, 116),
            crimson = Color.rgb(234, 105, 98),
            crimsonFill = Color.rgb(234, 105, 98),
            armedText = Color.rgb(40, 40, 40),
            stopBg = Color.rgb(62, 41, 40),
            stopText = Color.rgb(234, 105, 98),
        )

        val LIGHT_TEXT_PRIMARY: Int get() = LIGHT_PALETTE.textPrimary
        val LIGHT_POSITIVE: Int get() = LIGHT_PALETTE.positive
        val LIGHT_AMBER: Int get() = LIGHT_PALETTE.amber
        val LIGHT_CRIMSON: Int get() = LIGHT_PALETTE.crimson
        val LIGHT_GAME_OVER_TEXT: Int get() = LIGHT_PALETTE.gameOverText
        val LIGHT_GAME_OVER_DOT: Int get() = LIGHT_PALETTE.gameOverDot
        val DARK_TEXT_PRIMARY: Int get() = DARK_PALETTE.textPrimary
        val DARK_POSITIVE: Int get() = DARK_PALETTE.positive

        fun formatCompactEval(rawEval: String, paused: Boolean, state: MachineState): String {
            if (paused || state == MachineState.PAUSED) return "PAUSE"
            if (rawEval.isBlank() || rawEval == "?") return "0.0"
            return rawEval
        }

        /**
         * Pure geometry helper: keeps `(currentX, currentY)` if HUD does not overlap [boardRegion],
         * otherwise places it in the clearest margin above, below, left, or right of [boardRegion].
         */
        fun computeNonOverlappingPosition(
            currentX: Int,
            currentY: Int,
            pillWidth: Int,
            pillHeight: Int,
            boardRegion: ScreenRect,
            displayBounds: ScreenRect,
            marginPx: Int,
        ): Pair<Int, Int> {
            val minX = displayBounds.left + marginPx
            val minY = displayBounds.top + marginPx
            val maxX = maxOf(minX, displayBounds.right - pillWidth - marginPx)
            val maxY = maxOf(minY, displayBounds.bottom - pillHeight - marginPx)
            val cx = currentX.coerceIn(minX, maxX)
            val cy = currentY.coerceIn(minY, maxY)

            val pillRect = Rect(cx, cy, cx + pillWidth, cy + pillHeight)
            val expandedBoard = Rect(
                boardRegion.left - marginPx,
                boardRegion.top - marginPx,
                boardRegion.right + marginPx,
                boardRegion.bottom + marginPx,
            )
            if (!Rect.intersects(pillRect, expandedBoard)) {
                return cx to cy
            }

            val candidates = listOf(
                cx to (boardRegion.top - pillHeight - marginPx),
                cx to (boardRegion.bottom + marginPx),
                (boardRegion.left - pillWidth - marginPx) to cy,
                (boardRegion.right + marginPx) to cy,
            )
            for ((candX, candY) in candidates) {
                val clampedX = candX.coerceIn(minX, maxX)
                val clampedY = candY.coerceIn(minY, maxY)
                val r = Rect(clampedX, clampedY, clampedX + pillWidth, clampedY + pillHeight)
                if (!Rect.intersects(r, expandedBoard)) {
                    return clampedX to clampedY
                }
            }

            val topY = minY
            if (topY + pillHeight <= boardRegion.top) {
                return cx to topY
            }
            return cx to maxY
        }
    }
}
