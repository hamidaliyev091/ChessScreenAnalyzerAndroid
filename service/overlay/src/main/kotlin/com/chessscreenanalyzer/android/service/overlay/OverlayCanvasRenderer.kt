package com.chessscreenanalyzer.android.service.overlay

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.OcclusionStroke
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

data class RankedMoveArrow(
    val rank: Int,
    val fromSq: String,
    val toSq: String,
)

data class OverlayRenderState(
    val region: ScreenRect? = null,
    val orientation: BoardOrientation = BoardOrientation.WHITE_BOTTOM,
    val fromSq: String? = null,
    val toSq: String? = null,
    val rankedMoves: List<RankedMoveArrow> = emptyList(),
    val threatMove: Pair<String, String>? = null,
    val evalText: String? = null,
    val scoreWhiteCp: Int? = null,
    val mateWhite: Int? = null,
    val warningMessage: String? = null,
    val warningIsError: Boolean = false,
    val flashRect: ScreenRect? = null,
    val flashLabel: String = "",
    val config: ChessConfig = ChessConfig(),
    val sentinelPoint: Pair<Int, Int>? = null,
    val overlayVisible: Boolean = true,
    val isDarkTheme: Boolean = false,
) {
    val hasActiveGraphics: Boolean
        get() = overlayVisible && (
            flashRect != null ||
                (region != null && (warningMessage != null || (fromSq != null && toSq != null)))
            )
}

/**
 * Pure Gruvbox-Material Android `Canvas` renderer with 1:1 parity to desktop `src/overlay/renderer.py`,
 * using hollow corner brackets + thin outlines on origin/target squares so >70% of every tile
 * remains clear for zero-strobing `FrameChangeDetector` monitoring.
 */
object OverlayCanvasRenderer {

    val TERRACOTTA_RGB = Triple(195, 94, 10)
    val OLIVE_RGB = Triple(91, 122, 44)
    val TEAL_RGB = Triple(61, 110, 112)
    val AMBER_RGB = Triple(180, 113, 9)
    val CRIMSON_RGB = Triple(184, 59, 42)

    val LIGHT_TEXT = Color.argb(245, 79, 56, 41)
    val LIGHT_SURFACE = Color.argb(238, 249, 245, 215)
    val LIGHT_BORDER = Color.argb(235, 201, 189, 153)

    val DARK_TEXT = Color.argb(245, 235, 219, 178)
    val DARK_SURFACE = Color.argb(238, 50, 48, 47)
    val DARK_BORDER = Color.argb(235, 90, 82, 76)

    /** Distinctive 4x4 sentinel pixel color (17, 186, 130) placed strictly outside boardRegion. */
    val SENTINEL_ARGB = Color.argb(255, 17, 186, 130)
    const val SENTINEL_SIZE_PX = 4

    fun parseUciEndpoints(uci: String?): Pair<String, String>? {
        if (uci == null || uci.length < 4) return null
        val f = uci.substring(0, 2).lowercase()
        val t = uci.substring(2, 4).lowercase()
        if (!isValidSquare(f) || !isValidSquare(t) || f == t) return null
        return f to t
    }

    fun isValidSquare(sq: String): Boolean =
        sq.length == 2 && sq[0] in 'a'..'h' && sq[1] in '1'..'8'

    fun squareCenter(
        squareName: String,
        region: ScreenRect,
        orientation: BoardOrientation,
    ): PointF {
        val fileIdx = squareName[0].lowercaseChar() - 'a'
        val rankIdx = squareName[1] - '1'
        val sw = region.width / 8f
        val sh = region.height / 8f
        val screenRow = if (orientation == BoardOrientation.BLACK_BOTTOM) rankIdx else (7 - rankIdx)
        val screenCol = if (orientation == BoardOrientation.BLACK_BOTTOM) (7 - fileIdx) else fileIdx
        return PointF(
            region.left + (screenCol + 0.5f) * sw,
            region.top + (screenRow + 0.5f) * sh,
        )
    }

    fun squareBoundsF(
        squareName: String,
        region: ScreenRect,
        orientation: BoardOrientation,
    ): RectF {
        val fileIdx = squareName[0].lowercaseChar() - 'a'
        val rankIdx = squareName[1] - '1'
        val sw = region.width / 8f
        val sh = region.height / 8f
        val sr = if (orientation == BoardOrientation.BLACK_BOTTOM) rankIdx else (7 - rankIdx)
        val sc = if (orientation == BoardOrientation.BLACK_BOTTOM) (7 - fileIdx) else fileIdx
        val x = region.left + sc * sw
        val y = region.top + sr * sh
        return RectF(x, y, x + sw, y + sh)
    }

    fun isKnightMove(fromSq: String, toSq: String): Boolean {
        if (!isValidSquare(fromSq) || !isValidSquare(toSq)) return false
        val df = abs(toSq[0].lowercaseChar() - fromSq[0].lowercaseChar())
        val dr = abs(toSq[1] - fromSq[1])
        return (df == 1 && dr == 2) || (df == 2 && dr == 1)
    }

    fun evalToWhiteRatio(scoreWhiteCp: Int?, mateWhite: Int?): Float {
        if (mateWhite != null) {
            return if (mateWhite > 0) 0.98f else 0.02f
        }
        if (scoreWhiteCp == null) return 0.5f
        val x = scoreWhiteCp.toDouble().coerceIn(-1800.0, 1800.0)
        val ratio = (1.0 / (1.0 + exp(-x / 380.0))).toFloat()
        return ratio.coerceIn(0.03f, 0.97f)
    }

    fun computeOcclusionStrokes(state: OverlayRenderState): List<OcclusionStroke> {
        val region = state.region ?: return emptyList()
        if (!state.overlayVisible || state.warningMessage != null || !state.config.showArrow) {
            return emptyList()
        }
        val moves = resolveEffectiveRankedMoves(state)
        if (moves.isEmpty()) return emptyList()

        val strokes = ArrayList<OcclusionStroke>(moves.size * 4 + 2)
        val baseWidth = scaleArrowThickness(region, state.config.arrowThicknessPx)

        if (state.config.showThreat && state.threatMove != null) {
            val w = max(3f, baseWidth * 0.72f)
            appendArrowOcclusion(
                out = strokes,
                fromSq = state.threatMove.first,
                toSq = state.threatMove.second,
                region = region,
                orientation = state.orientation,
                halfWidthPx = w * 0.75f + 4f,
            )
        }

        val maxArrows = state.config.showTopMoves.coerceIn(1, 3)
        for (move in moves) {
            if (move.rank !in 1..maxArrows) continue
            val w = when (move.rank) {
                1 -> max(4f, baseWidth)
                2 -> max(3f, baseWidth * 0.75f)
                else -> max(2.5f, baseWidth * 0.60f)
            }
            appendArrowOcclusion(
                out = strokes,
                fromSq = move.fromSq,
                toSq = move.toSq,
                region = region,
                orientation = state.orientation,
                halfWidthPx = w * 0.80f + 4f,
            )
        }
        return strokes
    }

    private fun appendArrowOcclusion(
        out: MutableList<OcclusionStroke>,
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        halfWidthPx: Float,
    ) {
        if (!isValidSquare(fromSq) || !isValidSquare(toSq)) return
        val start = squareCenter(fromSq, region, orientation)
        val end = squareCenter(toSq, region, orientation)
        if (hypot((end.x - start.x).toDouble(), (end.y - start.y).toDouble()) < 2.0) return

        if (!isKnightMove(fromSq, toSq)) {
            out.add(OcclusionStroke(start.x, start.y, end.x, end.y, halfWidthPx))
            return
        }

        // Approximate quadratic Bezier curve with 4 piecewise segments matching drawn Knight curve
        val dx = end.x - start.x
        val dy = end.y - start.y
        val cx = (start.x + end.x) * 0.5f - dy * 0.22f
        val cy = (start.y + end.y) * 0.5f + dx * 0.22f
        var prevX = start.x
        var prevY = start.y
        for (step in 1..4) {
            val t = step / 4f
            val u = 1f - t
            val px = u * u * start.x + 2f * u * t * cx + t * t * end.x
            val py = u * u * start.y + 2f * u * t * cy + t * t * end.y
            out.add(OcclusionStroke(prevX, prevY, px, py, halfWidthPx))
            prevX = px
            prevY = py
        }
    }

    fun pickOffBoardSentinelPoint(
        bounds: ScreenRect,
        boardRegion: ScreenRect?,
    ): Pair<Int, Int>? {
        if (bounds.width < 32 || bounds.height < 32) return null
        val margin = 8
        val s = SENTINEL_SIZE_PX
        val candidates = listOf(
            bounds.left + margin to bounds.top + margin,
            bounds.right - margin - s to bounds.top + margin,
            bounds.left + margin to bounds.bottom - margin - s,
            bounds.right - margin - s to bounds.bottom - margin - s,
        )
        if (boardRegion == null) return candidates.first()
        val pad = 4
        for ((px, py) in candidates) {
            val overlaps = px + s + pad >= boardRegion.left &&
                px - pad <= boardRegion.right &&
                py + s + pad >= boardRegion.top &&
                py - pad <= boardRegion.bottom
            if (!overlaps) return px to py
        }
        return null
    }

    /**
     * Render [state] onto [canvas] in physical coordinates after subtracting `(originDx, originDy)`.
     */
    fun draw(
        canvas: Canvas,
        state: OverlayRenderState,
        displayBounds: ScreenRect,
        originDx: Int = 0,
        originDy: Int = 0,
    ) {
        if (!state.overlayVisible) return
        val hasFlash = state.flashRect != null
        val hasRegionContent = state.region != null &&
            (state.warningMessage != null || (state.fromSq != null && state.toSq != null))
        if (!hasFlash && !hasRegionContent) return

        canvas.save()
        if (originDx != 0 || originDy != 0) {
            canvas.translate(-originDx.toFloat(), -originDy.toFloat())
        }

        state.flashRect?.let { flash ->
            drawFlashLockBorder(canvas, flash, state.flashLabel, displayBounds, state.isDarkTheme)
        }

        val region = state.region
        if (region != null) {
            if (state.warningMessage != null) {
                drawTrackingBanner(canvas, state.warningMessage, region, state.warningIsError, state.isDarkTheme)
            } else if (state.fromSq != null && state.toSq != null &&
                isValidSquare(state.fromSq) && isValidSquare(state.toSq)
            ) {
                val cfg = state.config
                val alpha = cfg.arrowOpacity.coerceIn(0, 255)

                if (cfg.showHighlight) {
                    drawHollowSquareBrackets(
                        canvas = canvas,
                        square = state.fromSq,
                        region = region,
                        orientation = state.orientation,
                        color = Color.argb(
                            min(225, alpha),
                            AMBER_RGB.first,
                            AMBER_RGB.second,
                            AMBER_RGB.third,
                        ),
                    )
                    drawHollowSquareBrackets(
                        canvas = canvas,
                        square = state.toSq,
                        region = region,
                        orientation = state.orientation,
                        color = Color.argb(
                            min(240, max(120, alpha)),
                            OLIVE_RGB.first,
                            OLIVE_RGB.second,
                            OLIVE_RGB.third,
                        ),
                    )
                }

                if (cfg.showArrow) {
                    val baseWidth = scaleArrowThickness(region, cfg.arrowThicknessPx)
                    val moves = resolveEffectiveRankedMoves(state)
                    drawMultiPvArrows(
                        canvas = canvas,
                        moves = moves,
                        region = region,
                        orientation = state.orientation,
                        baseOpacity = alpha,
                        baseWidth = baseWidth,
                        maxArrows = cfg.showTopMoves.coerceIn(1, 3),
                        threatMove = if (cfg.showThreat) state.threatMove else null,
                    )
                }

                if (cfg.showEvalBar && (state.scoreWhiteCp != null || state.mateWhite != null)) {
                    drawEvalBar(
                        canvas = canvas,
                        scoreWhiteCp = state.scoreWhiteCp,
                        mateWhite = state.mateWhite,
                        region = region,
                        orientation = state.orientation,
                        bounds = displayBounds,
                        isDarkTheme = state.isDarkTheme,
                    )
                }

                if (cfg.showEval && !state.evalText.isNullOrBlank()) {
                    drawEvalPill(
                        canvas = canvas,
                        text = state.evalText,
                        toSq = state.toSq,
                        region = region,
                        orientation = state.orientation,
                        bounds = displayBounds,
                        isDarkTheme = state.isDarkTheme,
                    )
                }
            }
        }

        state.sentinelPoint?.let { (sx, sy) ->
            drawSentinelPixel(canvas, sx, sy)
        }

        canvas.restore()
    }

    fun drawHollowSquareBrackets(
        canvas: Canvas,
        square: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        color: Int,
    ) {
        val rect = squareBoundsF(square, region, orientation)
        val sqMin = min(rect.width(), rect.height())
        val inset = max(2f, sqMin * 0.04f)
        val x0 = rect.left + inset
        val y0 = rect.top + inset
        val x1 = rect.right - inset
        val y1 = rect.bottom - inset
        val arm = max(7f, sqMin * 0.23f)

        // Subtle thin outer outline (still leaves >70% interior completely open!)
        val outlineColor = Color.argb((Color.alpha(color) * 0.38f).roundToInt(), Color.red(color), Color.green(color), Color.blue(color))
        val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1.5f, sqMin * 0.025f)
            this.color = outlineColor
        }
        canvas.drawRect(x0, y0, x1, y1, outlinePaint)

        // Crisp glowing corner brackets
        val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2.8f, sqMin * 0.055f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            this.color = color
        }
        val path = Path().apply {
            // Top-left
            moveTo(x0, y0 + arm)
            lineTo(x0, y0)
            lineTo(x0 + arm, y0)
            // Top-right
            moveTo(x1 - arm, y0)
            lineTo(x1, y0)
            lineTo(x1, y0 + arm)
            // Bottom-right
            moveTo(x1, y1 - arm)
            lineTo(x1, y1)
            lineTo(x1 - arm, y1)
            // Bottom-left
            moveTo(x0 + arm, y1)
            lineTo(x0, y1)
            lineTo(x0, y1 - arm)
        }
        canvas.drawPath(path, bracketPaint)
    }

    fun drawMultiPvArrows(
        canvas: Canvas,
        moves: List<RankedMoveArrow>,
        region: ScreenRect,
        orientation: BoardOrientation,
        baseOpacity: Int,
        baseWidth: Float,
        maxArrows: Int,
        threatMove: Pair<String, String>? = null,
    ) {
        if (threatMove != null && isValidSquare(threatMove.first) && isValidSquare(threatMove.second)) {
            val tAlpha = max(85, (baseOpacity * 0.78f).roundToInt())
            val tCol = Color.argb(tAlpha, CRIMSON_RGB.first, CRIMSON_RGB.second, CRIMSON_RGB.third)
            drawArrow(
                canvas = canvas,
                fromSq = threatMove.first,
                toSq = threatMove.second,
                region = region,
                color = tCol,
                width = max(3f, baseWidth * 0.72f),
                orientation = orientation,
                dashed = true,
                outline = false,
            )
        }

        // Draw rank #3 -> #2 -> #1 so rank #1 always sits cleanly on top
        val ordered = moves
            .filter { it.rank in 1..maxArrows && isValidSquare(it.fromSq) && isValidSquare(it.toSq) }
            .sortedByDescending { it.rank }

        for (m in ordered) {
            val rgb = when (m.rank) {
                1 -> TERRACOTTA_RGB
                2 -> OLIVE_RGB
                else -> TEAL_RGB
            }
            val (alpha, w) = when (m.rank) {
                1 -> baseOpacity.coerceIn(40, 255) to max(4f, baseWidth)
                2 -> max(40, (baseOpacity * 0.68f).roundToInt()) to max(3f, baseWidth * 0.74f)
                else -> max(35, (baseOpacity * 0.52f).roundToInt()) to max(2.5f, baseWidth * 0.60f)
            }
            drawArrow(
                canvas = canvas,
                fromSq = m.fromSq,
                toSq = m.toSq,
                region = region,
                color = Color.argb(alpha, rgb.first, rgb.second, rgb.third),
                width = w,
                orientation = orientation,
                dashed = false,
                outline = (m.rank == 1),
            )
        }
    }

    fun drawArrow(
        canvas: Canvas,
        fromSq: String,
        toSq: String,
        region: ScreenRect,
        color: Int,
        width: Float,
        orientation: BoardOrientation,
        dashed: Boolean = false,
        outline: Boolean = true,
    ) {
        val start = squareCenter(fromSq, region, orientation)
        val end = squareCenter(toSq, region, orientation)
        val dx = end.x - start.x
        val dy = end.y - start.y
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist < 2f) return

        val headSize = max(18f, width * 2.75f)
        val haloAlpha = min(175, (Color.alpha(color) * 0.85f).roundToInt())
        val haloColor = Color.argb(haloAlpha, 40, 32, 25)

        if (!dashed && !isKnightMove(fromSq, toSq)) {
            val path = buildTaperedStraightArrowPath(start, end, width, headSize)
            if (outline) {
                val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = max(2.4f, width * 0.36f)
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                    this.color = haloColor
                }
                canvas.drawPath(path, haloPaint)
            }
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                this.color = color
            }
            canvas.drawPath(path, fillPaint)
            return
        }

        // Knight curved path or dashed threat line
        val knight = isKnightMove(fromSq, toSq)
        val ctrl = if (knight) {
            PointF((start.x + end.x) * 0.5f - dy * 0.22f, (start.y + end.y) * 0.5f + dx * 0.22f)
        } else {
            null
        }

        val endAngleRad: Float = if (ctrl != null) {
            val fullPath = Path().apply {
                moveTo(start.x, start.y)
                quadTo(ctrl.x, ctrl.y, end.x, end.y)
            }
            val pm = PathMeasure(fullPath, false)
            val tan = FloatArray(2)
            pm.getPosTan(pm.length, null, tan)
            atan2(tan[1].toDouble(), tan[0].toDouble()).toFloat()
        } else {
            atan2(dy.toDouble(), dx.toDouble()).toFloat()
        }

        val shorten = min(dist * 0.45f, headSize * 0.70f)
        val shaftEnd = PointF(
            end.x - shorten * cos(endAngleRad),
            end.y - shorten * sin(endAngleRad),
        )
        val shaftPath = Path().apply {
            moveTo(start.x, start.y)
            if (ctrl != null) {
                quadTo(ctrl.x, ctrl.y, shaftEnd.x, shaftEnd.y)
            } else {
                lineTo(shaftEnd.x, shaftEnd.y)
            }
        }

        if (outline && !dashed) {
            val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = width + 3.5f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                this.color = haloColor
            }
            canvas.drawPath(shaftPath, haloPaint)
        }

        val shaftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = width
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            this.color = color
            if (dashed) {
                pathEffect = DashPathEffect(floatArrayOf(max(10f, width * 2.2f), max(8f, width * 1.6f)), 0f)
            }
        }
        canvas.drawPath(shaftPath, shaftPaint)

        drawArrowhead(canvas, end, endAngleRad, color, headSize, haloColor, outline)
    }

    fun buildTaperedStraightArrowPath(
        start: PointF,
        end: PointF,
        width: Float,
        headLen: Float,
    ): Path {
        val dx = end.x - start.x
        val dy = end.y - start.y
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val ux = dx / dist
        val uy = dy / dist
        val nx = -uy
        val ny = ux

        val inset = min(dist * 0.14f, width * 1.6f)
        val sx = start.x + ux * inset
        val sy = start.y + uy * inset

        val effHead = min(dist * 0.45f, headLen)
        val notch = effHead * 0.82f
        val baseX = end.x - ux * notch
        val baseY = end.y - uy * notch
        val wingX = end.x - ux * effHead
        val wingY = end.y - uy * effHead

        val wStart = max(2.2f, width * 0.36f)
        val wEnd = max(3.0f, width * 0.56f)
        val wHead = max(8.0f, width * 1.48f)

        return Path().apply {
            moveTo(sx + nx * wStart, sy + ny * wStart)
            lineTo(baseX + nx * wEnd, baseY + ny * wEnd)
            lineTo(wingX + nx * wHead, wingY + ny * wHead)
            lineTo(end.x, end.y)
            lineTo(wingX - nx * wHead, wingY - ny * wHead)
            lineTo(baseX - nx * wEnd, baseY - ny * wEnd)
            lineTo(sx - nx * wStart, sy - ny * wStart)
            close()
        }
    }

    private fun drawArrowhead(
        canvas: Canvas,
        tip: PointF,
        angleRad: Float,
        color: Int,
        size: Float,
        haloColor: Int,
        outline: Boolean,
    ) {
        val spread = (PI / 6.0).toFloat()
        val p2x = tip.x - size * cos(angleRad - spread)
        val p2y = tip.y - size * sin(angleRad - spread)
        val notchX = tip.x - size * 0.78f * cos(angleRad)
        val notchY = tip.y - size * 0.78f * sin(angleRad)
        val p3x = tip.x - size * cos(angleRad + spread)
        val p3y = tip.y - size * sin(angleRad + spread)

        val path = Path().apply {
            moveTo(tip.x, tip.y)
            lineTo(p2x, p2y)
            lineTo(notchX, notchY)
            lineTo(p3x, p3y)
            close()
        }

        if (outline) {
            val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.4f
                strokeJoin = Paint.Join.ROUND
                this.color = haloColor
            }
            canvas.drawPath(path, haloPaint)
        }

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = color
        }
        canvas.drawPath(path, fillPaint)
    }

    fun drawEvalBar(
        canvas: Canvas,
        scoreWhiteCp: Int?,
        mateWhite: Int?,
        region: ScreenRect,
        orientation: BoardOrientation,
        bounds: ScreenRect,
        isDarkTheme: Boolean = false,
    ) {
        if (region.height < 40) return
        val barW = max(14f, min(26f, region.width * 0.022f))
        val gap = max(8f, barW * 0.55f)
        var barX = if (region.left >= bounds.left + barW + gap + 6f) {
            region.left - gap - barW
        } else {
            region.right + gap
        }
        var barY = region.top.toFloat()
        barX = barX.coerceIn(bounds.left + 2f, max(bounds.left + 2f, bounds.right - barW - 2f))
        barY = barY.coerceIn(bounds.top + 2f, max(bounds.top + 2f, bounds.bottom - region.height - 2f))

        val barRect = RectF(barX, barY, barX + barW, barY + region.height)
        val ratio = evalToWhiteRatio(scoreWhiteCp, mateWhite)
        val radius = max(5f, barW * 0.35f)

        canvas.save()
        val clip = Path().apply { addRoundRect(barRect, radius, radius, Path.Direction.CW) }
        canvas.clipPath(clip)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDarkTheme) Color.argb(240, 40, 40, 40) else Color.argb(240, 79, 56, 41)
        }
        canvas.drawRect(barRect, bgPaint)

        val whiteH = region.height * ratio
        val whiteRect = if (orientation == BoardOrientation.BLACK_BOTTOM) {
            RectF(barX, barY, barX + barW, barY + whiteH)
        } else {
            RectF(barX, barY + region.height - whiteH, barX + barW, barY + region.height)
        }
        val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDarkTheme) Color.argb(245, 235, 219, 178) else Color.argb(245, 255, 253, 242)
        }
        canvas.drawRect(whiteRect, whitePaint)

        val midY = barY + region.height * 0.5f
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.argb(150, 146, 131, 116)
        }
        canvas.drawLine(barX + 2f, midY, barX + barW - 2f, midY, tickPaint)
        canvas.restore()

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = if (isDarkTheme) DARK_BORDER else LIGHT_BORDER
        }
        canvas.drawRoundRect(barRect, radius, radius, borderPaint)
    }

    fun drawEvalPill(
        canvas: Canvas,
        text: String,
        toSq: String,
        region: ScreenRect,
        orientation: BoardOrientation,
        bounds: ScreenRect,
        isDarkTheme: Boolean = false,
    ) {
        val center = squareCenter(toSq, region, orientation)
        val sqSize = min(region.squareWidth, region.squareHeight)
        val textSize = max(24f, min(42f, sqSize * 0.30f))
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDarkTheme) DARK_TEXT else LIGHT_TEXT
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            this.textSize = textSize
        }
        val textW = textPaint.measureText(text)
        val fm = textPaint.fontMetrics
        val textH = fm.descent - fm.ascent

        val padX = max(12f, textSize * 0.42f)
        val padY = max(6f, textSize * 0.24f)
        val pillW = textW + 2f * padX
        val pillH = textH + 2f * padY

        val rawX = center.x + sqSize * 0.22f
        val rawY = center.y - pillH - sqSize * 0.08f
        val px = rawX.coerceIn(bounds.left + 4f, max(bounds.left + 4f, bounds.right - pillW - 4f))
        val py = rawY.coerceIn(bounds.top + 4f, max(bounds.top + 4f, bounds.bottom - pillH - 4f))

        val pillRect = RectF(px, py, px + pillW, py + pillH)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDarkTheme) DARK_SURFACE else LIGHT_SURFACE
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = if (isDarkTheme) DARK_BORDER else LIGHT_BORDER
        }
        val radius = max(8f, pillH * 0.28f)
        canvas.drawRoundRect(pillRect, radius, radius, bgPaint)
        canvas.drawRoundRect(pillRect, radius, radius, borderPaint)

        val baselineY = py + padY - fm.ascent
        canvas.drawText(text, px + padX, baselineY, textPaint)
    }

    fun drawTrackingBanner(
        canvas: Canvas,
        text: String,
        region: ScreenRect,
        isError: Boolean,
        isDarkTheme: Boolean = false,
    ) {
        val accent = if (isError) {
            if (isDarkTheme) Color.argb(242, 234, 105, 98) else Color.argb(242, CRIMSON_RGB.first, CRIMSON_RGB.second, CRIMSON_RGB.third)
        } else {
            if (isDarkTheme) Color.argb(242, 216, 166, 87) else Color.argb(242, AMBER_RGB.first, AMBER_RGB.second, AMBER_RGB.third)
        }
        val fontSize = max(24f, min(38f, region.width * 0.032f))
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDarkTheme) DARK_TEXT else LIGHT_TEXT
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = fontSize
        }
        val maxW = max(240f, region.width - 24f)
        val measured = textPaint.measureText(text)
        val dotGap = fontSize * 1.4f
        val pillW = min(maxW, max(240f, measured + dotGap + 48f))
        val pillH = max(54f, fontSize * 1.85f)
        val pillX = region.left + (region.width - pillW) * 0.5f
        val pillY = region.top + 16f
        val rect = RectF(pillX, pillY, pillX + pillW, pillY + pillH)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDarkTheme) DARK_SURFACE else LIGHT_SURFACE
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f
            color = accent
        }
        val radius = max(12f, pillH * 0.30f)
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
        canvas.drawRoundRect(rect, radius, radius, borderPaint)

        val dotR = max(6f, fontSize * 0.22f)
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = accent
        }
        canvas.drawCircle(pillX + 20f + dotR, pillY + pillH * 0.5f, dotR, dotPaint)

        val fm = textPaint.fontMetrics
        val textY = pillY + (pillH - (fm.descent - fm.ascent)) * 0.5f - fm.ascent
        val availTextW = pillW - 44f - dotR * 2f
        val drawn = if (measured > availTextW && text.length > 6) {
            var cut = text.length
            while (cut > 4 && textPaint.measureText(text.substring(0, cut) + "…") > availTextW) {
                cut--
            }
            text.substring(0, cut) + "…"
        } else {
            text
        }
        canvas.drawText(drawn, pillX + 28f + dotR * 2f, textY, textPaint)
    }

    fun drawFlashLockBorder(
        canvas: Canvas,
        flashRect: ScreenRect,
        label: String,
        bounds: ScreenRect,
        isDarkTheme: Boolean = false,
    ) {
        val rect = RectF(
            flashRect.left.toFloat(),
            flashRect.top.toFloat(),
            flashRect.right.toFloat(),
            flashRect.bottom.toFloat(),
        )
        val oliveMain = if (isDarkTheme) Triple(169, 182, 101) else OLIVE_RGB
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(18, oliveMain.first, oliveMain.second, oliveMain.third)
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = Color.argb(235, oliveMain.first, oliveMain.second, oliveMain.third)
        }
        canvas.drawRect(rect, fillPaint)
        canvas.drawRect(rect, borderPaint)

        val arm = max(24f, min(56f, min(rect.width(), rect.height()) * 0.08f))
        val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 7f
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(255, oliveMain.first, oliveMain.second, oliveMain.third)
        }
        val corners = Path().apply {
            moveTo(rect.left, rect.top + arm); lineTo(rect.left, rect.top); lineTo(rect.left + arm, rect.top)
            moveTo(rect.right - arm, rect.top); lineTo(rect.right, rect.top); lineTo(rect.right, rect.top + arm)
            moveTo(rect.right, rect.bottom - arm); lineTo(rect.right, rect.bottom); lineTo(rect.right - arm, rect.bottom)
            moveTo(rect.left + arm, rect.bottom); lineTo(rect.left, rect.bottom); lineTo(rect.left, rect.bottom - arm)
        }
        canvas.drawPath(corners, cornerPaint)

        val effectiveLabel = label.ifBlank { "Board Locked · ${flashRect.width}×${flashRect.height} px" }
        val fontSize = max(24f, min(34f, min(rect.width(), rect.height()) * 0.032f))
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDarkTheme) DARK_TEXT else LIGHT_TEXT
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = fontSize
        }
        val pillW = max(220f, textPaint.measureText(effectiveLabel) + 34f)
        val pillH = max(46f, fontSize * 1.75f)
        val bx = (rect.left + 12f).coerceIn(bounds.left + 4f, max(bounds.left + 4f, bounds.right - pillW - 4f))
        val by = if (rect.top >= bounds.top + pillH + 14f) {
            rect.top - pillH - 10f
        } else {
            rect.top + 12f
        }
        val pill = RectF(bx, by, bx + pillW, by + pillH)
        canvas.drawRoundRect(
            pill,
            10f,
            10f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = if (isDarkTheme) DARK_SURFACE else LIGHT_SURFACE
            },
        )
        canvas.drawRoundRect(
            pill,
            10f,
            10f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = Color.argb(230, oliveMain.first, oliveMain.second, oliveMain.third)
            },
        )
        val fm = textPaint.fontMetrics
        val textY = by + (pillH - (fm.descent - fm.ascent)) * 0.5f - fm.ascent
        canvas.drawText(effectiveLabel, bx + 17f, textY, textPaint)
    }

    fun drawSentinelPixel(canvas: Canvas, sx: Int, sy: Int) {
        val paint = Paint().apply {
            style = Paint.Style.FILL
            color = SENTINEL_ARGB
            isAntiAlias = false
        }
        canvas.drawRect(
            sx.toFloat(),
            sy.toFloat(),
            (sx + SENTINEL_SIZE_PX).toFloat(),
            (sy + SENTINEL_SIZE_PX).toFloat(),
            paint,
        )
    }

    private fun resolveEffectiveRankedMoves(state: OverlayRenderState): List<RankedMoveArrow> {
        if (state.rankedMoves.isNotEmpty()) return state.rankedMoves
        val f = state.fromSq
        val t = state.toSq
        if (f != null && t != null) {
            return listOf(RankedMoveArrow(1, f, t))
        }
        return emptyList()
    }

    private fun scaleArrowThickness(region: ScreenRect, configThicknessPx: Float): Float {
        val sqSize = min(region.squareWidth, region.squareHeight)
        val proportional = sqSize * (configThicknessPx.coerceIn(2f, 16f) / 60f)
        return max(4.5f, max(configThicknessPx, proportional))
    }
}
