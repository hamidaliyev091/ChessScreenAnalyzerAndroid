package com.chessscreenanalyzer.android.service.autoclick

import android.content.res.Resources
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.GestureStyle
import com.chessscreenanalyzer.android.core.model.ScrambleTimingProfile
import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.random.Random

data class DisplayGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
)

/**
 * Executes clamped, jittered, abort-checked touch gestures (Tap-Tap or curved Drag)
 * via an injectable [GestureDispatcher].
 */
class GestureExecutor(
    private val dispatcher: GestureDispatcher = GestureDispatcher { path1, path2 ->
        AccessibilityBridge.dispatchGestureSuspend(path1, path2)
    },
    private val displayGeometryProvider: () -> DisplayGeometry = { defaultDisplayGeometry() },
    private val random: Random = Random.Default,
) {
    private val _armed = MutableStateFlow(false)
    val armed: StateFlow<Boolean> = _armed.asStateFlow()

    val emergencyAbort: AtomicBoolean = AtomicBoolean(false)

    fun setArmed(armed: Boolean) {
        if (armed) {
            emergencyAbort.set(false)
        }
        _armed.value = armed
    }

    fun emergencyAbort() {
        emergencyAbort.set(true)
        _armed.value = false
    }

    fun isSafeToDispatch(): Boolean = _armed.value && !emergencyAbort.get()

    /**
     * Execute the primary board move (`fromSq -> toSq`) using [config.gestureStyle].
     * Defaults to Tap-Tap (50 ms tap -> 75..115 ms pause -> 50 ms tap).
     */
    suspend fun executePrimaryMove(
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        timingProfile: ScrambleTimingProfile? = null,
    ): Boolean {
        if (!isSafeToDispatch() || !region.isValid) return false

        val cleanConfig = config.sanitized()
        val isScramble = timingProfile?.isTimeScramble == true
        if (!isScramble && cleanConfig.jitterMs > 0) {
            val preDelay = random.nextLong(0L, cleanConfig.jitterMs.toLong() + 1L)
            if (!waitInterruptible(preDelay)) return false
        }

        return when (cleanConfig.gestureStyle) {
            GestureStyle.TAP_TAP -> executeTapTap(fromSq, toSq, region, orientation, cleanConfig, timingProfile)
            GestureStyle.DRAG -> executeCurvedDrag(fromSq, toSq, region, orientation, cleanConfig, timingProfile)
        }
    }

    /**
     * One-shot curved drag fallback used when Tap-Tap left the pre-board untouched
     * (prevents piece-selection toggles).
     */
    suspend fun executeDragRetry(
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
    ): Boolean {
        if (!isSafeToDispatch() || !region.isValid) return false
        return executeCurvedDrag(fromSq, toSq, region, orientation, config.sanitized())
    }

    /**
     * Single clamped confirmation tap fallback on [toSq].
     */
    suspend fun confirmTapFallback(
        toSq: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
    ): Boolean = tapSquare(toSq, region, orientation, config)

    suspend fun tapSquare(
        square: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        timingProfile: ScrambleTimingProfile? = null,
    ): Boolean {
        if (!isSafeToDispatch() || !region.isValid) return false
        val (baseX, baseY) = region.squareToScreen(square, orientation)
        return tapPoint(baseX, baseY, region, config, timingProfile)
    }

    suspend fun tapPoint(
        x: Int,
        y: Int,
        region: ScreenRect,
        config: ChessConfig,
        timingProfile: ScrambleTimingProfile? = null,
    ): Boolean {
        if (!isSafeToDispatch() || !region.isValid) return false
        val cleanConfig = config.sanitized()
        val (jx, jy) = applyPixelJitter(x, y, region, cleanConfig.pixelJitter)
        if (!isSafeToDispatch()) return false
        val durationMs = if (timingProfile?.isTimeScramble == true) {
            timingProfile.tapDurationMs.coerceAtLeast(1L)
        } else {
            TAP_DURATION_MS
        }
        val stroke = GestureStrokeSpec(
            startX = jx.toFloat(),
            startY = jy.toFloat(),
            endX = jx.toFloat(),
            endY = jy.toFloat(),
            startTimeMs = 0L,
            durationMs = durationMs,
        )
        return dispatcher.dispatch(stroke, null)
    }

    /**
     * Deliberate dead-center tap stroke (85 ms) for promotion picker buttons so mobile web
     * `#promotion-choice` `pointerdown`/`click` handlers fire reliably.
     */
    suspend fun tapPromotionPoint(
        x: Int,
        y: Int,
        region: ScreenRect,
    ): Boolean {
        if (!isSafeToDispatch() || !region.isValid) return false
        val (cx, cy) = clampPoint(x, y, region)
        val stroke = GestureStrokeSpec(
            startX = cx.toFloat(),
            startY = cy.toFloat(),
            endX = cx.toFloat(),
            endY = cy.toFloat(),
            startTimeMs = 0L,
            durationMs = PROMO_TAP_DURATION_MS,
        )
        return dispatcher.dispatch(stroke, null)
    }

    /** Compute clamped, jittered, and (for drag) back-gesture-safe coordinates for a square. */
    internal fun computeDragEndpoint(
        square: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        pixelJitter: Int,
    ): Pair<Int, Int> {
        val (baseX, baseY) = region.squareToScreen(square, orientation)
        val (jx, jy) = applyPixelJitter(baseX, baseY, region, pixelJitter)
        return biasDragEndpointInward(jx, jy, square, region, orientation)
    }

    /**
     * Bias `file a` / `file h` drag endpoints inward away from the Android `~28 dp`
     * system back-gesture edge zone whenever the board sits near the screen left/right edge.
     */
    internal fun biasDragEndpointInward(
        x: Int,
        y: Int,
        square: String,
        region: ScreenRect,
        orientation: BoardOrientation,
    ): Pair<Int, Int> {
        val geom = displayGeometryProvider()
        val backZonePx = (geom.density.coerceAtLeast(1f) * BACK_GESTURE_EDGE_DP).roundToInt()
        val (_, screenCol) = region.squareToGridCoords(square, orientation)
        val sqBounds = region.squareBounds(square, orientation)
        val margin = region.defaultBoardMargin()

        var outX = x
        if (screenCol == 0 && region.left < backZonePx && outX < backZonePx) {
            val sqRightPad = maxOf(2, (sqBounds.width * 0.15f).toInt())
            val safeMaxX = maxOf(sqBounds.left + margin, sqBounds.right - sqRightPad)
            outX = minOf(safeMaxX, maxOf(outX, backZonePx + 1))
        } else if (screenCol == 7 && geom.widthPx > 0 && region.right > geom.widthPx - backZonePx && outX > geom.widthPx - backZonePx) {
            val sqLeftPad = maxOf(2, (sqBounds.width * 0.15f).toInt())
            val safeMinX = minOf(sqBounds.right - margin, sqBounds.left + sqLeftPad)
            outX = maxOf(safeMinX, minOf(outX, geom.widthPx - backZonePx - 1))
        }
        return clampPoint(outX, y, region)
    }

    internal fun buildCurvedDragStroke(
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        pixelJitter: Int,
        timingProfile: ScrambleTimingProfile? = null,
    ): GestureStrokeSpec {
        val (fromX, fromY) = computeDragEndpoint(fromSq, region, orientation, pixelJitter)
        val (toX, toY) = computeDragEndpoint(toSq, region, orientation, pixelJitter)

        val dx = (toX - fromX).toFloat()
        val dy = (toY - fromY).toFloat()
        val dist = hypot(dx, dy)
        val duration = when {
            timingProfile?.isTimeScramble != true ->
                random.nextLong(MIN_DRAG_DURATION_MS, MAX_DRAG_DURATION_MS + 1L)
            timingProfile.allowImmediateOccupancyFallback ->
                random.nextLong(ULTRA_BULLET_MIN_DRAG_DURATION_MS, ULTRA_BULLET_MAX_DRAG_DURATION_MS + 1L)
            else ->
                random.nextLong(SCRAMBLE_MIN_DRAG_DURATION_MS, SCRAMBLE_MAX_DRAG_DURATION_MS + 1L)
        }

        if (dist < 1f) {
            return GestureStrokeSpec(
                startX = fromX.toFloat(),
                startY = fromY.toFloat(),
                endX = toX.toFloat(),
                endY = toY.toFloat(),
                durationMs = duration,
            )
        }

        val perpX = -dy / dist
        val perpY = dx / dist
        val bowPx = MIN_ARC_BOW_PX + random.nextFloat() * (MAX_ARC_BOW_PX - MIN_ARC_BOW_PX)

        // Pick sign so edge-column vertical drags bow inward away from screen back-gesture edges.
        val (_, fromCol) = region.squareToGridCoords(fromSq, orientation)
        val (_, toCol) = region.squareToGridCoords(toSq, orientation)
        val geom = displayGeometryProvider()
        val backZonePx = (geom.density.coerceAtLeast(1f) * BACK_GESTURE_EDGE_DP).roundToInt()
        val defaultSign = if (random.nextBoolean()) 1f else -1f
        val candPlusX = (fromX + toX) * 0.5f + perpX * bowPx
        val candMinusX = (fromX + toX) * 0.5f - perpX * bowPx
        val sign = when {
            (fromCol == 0 || toCol == 0) && region.left < backZonePx ->
                if (candPlusX >= candMinusX) 1f else -1f
            (fromCol == 7 || toCol == 7) && geom.widthPx > 0 && region.right > geom.widthPx - backZonePx ->
                if (candPlusX <= candMinusX) 1f else -1f
            else -> defaultSign
        }

        val rawCtrlX = ((fromX + toX) * 0.5f + sign * perpX * bowPx).roundToInt()
        val rawCtrlY = ((fromY + toY) * 0.5f + sign * perpY * bowPx).roundToInt()
        val (ctrlX, ctrlY) = clampPoint(rawCtrlX, rawCtrlY, region)

        return GestureStrokeSpec(
            startX = fromX.toFloat(),
            startY = fromY.toFloat(),
            endX = toX.toFloat(),
            endY = toY.toFloat(),
            controlX = ctrlX.toFloat(),
            controlY = ctrlY.toFloat(),
            startTimeMs = 0L,
            durationMs = duration,
        )
    }

    private suspend fun executeTapTap(
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        timingProfile: ScrambleTimingProfile? = null,
    ): Boolean {
        if (!tapSquare(fromSq, region, orientation, config, timingProfile)) {
            return false
        }
        val pauseMs = if (timingProfile?.isTimeScramble == true) {
            timingProfile.interTapDelayMs.coerceAtLeast(0L)
        } else {
            random.nextLong(MIN_TAP_PAUSE_MS, MAX_TAP_PAUSE_MS + 1L)
        }
        if (!waitInterruptible(pauseMs)) {
            return false
        }
        return tapSquare(toSq, region, orientation, config, timingProfile)
    }

    private suspend fun executeCurvedDrag(
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        timingProfile: ScrambleTimingProfile? = null,
    ): Boolean {
        if (!isSafeToDispatch()) return false
        val dragStroke = buildCurvedDragStroke(
            fromSq = fromSq,
            toSq = toSq,
            region = region,
            orientation = orientation,
            pixelJitter = config.pixelJitter,
            timingProfile = timingProfile,
        )
        return dispatcher.dispatch(dragStroke, null)
    }

    internal fun clampPoint(x: Int, y: Int, region: ScreenRect): Pair<Int, Int> =
        region.clampPoint(x, y, region.defaultBoardMargin())

    internal fun applyPixelJitter(
        x: Int,
        y: Int,
        region: ScreenRect,
        pixelJitter: Int,
    ): Pair<Int, Int> {
        val minSq = minOf(region.squareWidth, region.squareHeight)
        val maxJit = minOf(pixelJitter.coerceAtLeast(0), (minSq * 0.25f).toInt())
        if (maxJit <= 0) return clampPoint(x, y, region)
        val dx = random.nextInt(-maxJit, maxJit + 1)
        val dy = random.nextInt(-maxJit, maxJit + 1)
        return clampPoint(x + dx, y + dy, region)
    }

    private suspend fun waitInterruptible(totalMs: Long): Boolean {
        if (totalMs <= 0L) return isSafeToDispatch()
        var remaining = totalMs
        while (remaining > 0L) {
            if (!isSafeToDispatch()) return false
            val slice = minOf(ABORT_POLL_SLICE_MS, remaining)
            delay(slice)
            remaining -= slice
        }
        return isSafeToDispatch()
    }

    companion object {
        const val TAP_DURATION_MS: Long = 50L
        const val PROMO_TAP_DURATION_MS: Long = 85L
        const val MIN_TAP_PAUSE_MS: Long = 75L
        const val MAX_TAP_PAUSE_MS: Long = 115L
        const val MIN_DRAG_DURATION_MS: Long = 160L
        const val MAX_DRAG_DURATION_MS: Long = 220L
        const val SCRAMBLE_MIN_DRAG_DURATION_MS: Long = 110L
        const val SCRAMBLE_MAX_DRAG_DURATION_MS: Long = 145L
        const val ULTRA_BULLET_MIN_DRAG_DURATION_MS: Long = 85L
        const val ULTRA_BULLET_MAX_DRAG_DURATION_MS: Long = 115L
        const val MIN_ARC_BOW_PX: Float = 3f
        const val MAX_ARC_BOW_PX: Float = 8f
        const val BACK_GESTURE_EDGE_DP: Float = 28f
        private const val ABORT_POLL_SLICE_MS: Long = 20L

        fun defaultDisplayGeometry(): DisplayGeometry = try {
            val dm = Resources.getSystem().displayMetrics
            DisplayGeometry(
                widthPx = dm.widthPixels,
                heightPx = dm.heightPixels,
                density = if (dm.density > 0f) dm.density else 2.5f,
            )
        } catch (_: Throwable) {
            DisplayGeometry(widthPx = 0, heightPx = 0, density = 2.5f)
        }
    }
}
