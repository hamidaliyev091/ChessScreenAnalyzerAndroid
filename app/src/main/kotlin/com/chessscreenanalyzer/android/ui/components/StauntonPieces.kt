package com.chessscreenanalyzer.android.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser

/**
 * Vector Staunton chess piece renderer using the canonical 45x45 cburnett geometry matching
 * desktop `src/ui/widgets.py`. Renders crisp vector pieces at any MiniBoard resolution and in `@Preview`.
 */
object StauntonPieces {

    private val WHITE_FILL = Color(0xFFFFFDF2)
    private val WHITE_STROKE = Color(0xFF3C2A1E)
    private val BLACK_FILL = Color(0xFF322923)
    private val BLACK_STROKE = Color(0xFFE6D9B8)
    private val BLACK_ACCENT = Color(0xFFC9BD99)

    private fun parsePath(d: String): Path = PathParser().parsePathString(d).toPath()

    private val pawnPath by lazy {
        parsePath(
            "M22.5 9c-2.21 0-4 1.79-4 4 0 .89.29 1.71.78 2.38C17.33 16.5 16 18.59 16 21" +
                "c0 2.03.94 3.84 2.41 5.03-3 1.06-7.41 5.55-7.41 13.47h23c0-7.92-4.41-12.41-7.41-13.47" +
                "C28.06 24.84 29 23.03 29 21c0-2.41-1.33-4.5-3.28-5.62.49-.67.78-1.49.78-2.38 0-2.21-1.79-4-4-4z",
        )
    }

    private val rookBasePath by lazy {
        parsePath("M9 39h27v-3H9v3zM12 36v-4h21v4H12zM11 14V9h4v2h5V9h5v2h5V9h4v5")
    }
    private val rookTopBevel by lazy { parsePath("M34 14l-3 3H14l-3-3") }
    private val rookBody by lazy { parsePath("M31 17v12.5H14V17") }
    private val rookBottomBevel by lazy { parsePath("M31 29.5l1.5 2.5h-20l1.5-2.5") }
    private val rookAccent by lazy { parsePath("M14 17h17M14 29.5h17") }

    private val knightBody by lazy {
        parsePath("M22 10c10.5 1 16.5 8 16 29H15c0-9 10-6.5 8-21")
    }
    private val knightHead by lazy {
        parsePath(
            "M24 18c.38 2.91-5.55 7.37-8 9-3 2-2.82 4.34-5 4-1.04-.94 1.41-3.04 0-3" +
                "-1 0 .19 1.23-1 2-1 0-4 1-4-4 0-2 6-12 6-12s1.89-1.9 2-3.5c-.73-.99-.5-2-.5-3" +
                " 1-1 3 2.5 3 2.5h2s.78-1.99 2.5-3c1 0 1 3 1 3",
        )
    }

    private val bishopBase by lazy {
        parsePath(
            "M9 36c3.39-.97 10.11.43 13.5-2 3.39 2.43 10.11 1.03 13.5 2 0 0 1.65.54 3 2" +
                "-.68.97-1.65.99-3 .5-3.39-.97-10.11.46-13.5-1-3.39 1.46-10.11.03-13.5 1" +
                "-1.35.49-2.32.47-3-.5 1.35-1.94 3-2 3-2z",
        )
    }
    private val bishopBody by lazy {
        parsePath(
            "M15 32c2.5 2.5 12.5 2.5 15 0 .5-1.5 0-2 0-2 0-2.5-2.5-4-2.5-4" +
                " 5.5-1.5 6-11.5-5-15.5-11 4-10.5 14-5 15.5 0 0-2.5 1.5-2.5 4 0 0-.5.5 0 2z",
        )
    }
    private val bishopAccent by lazy {
        parsePath("M17.5 26h10M15 30h15M22.5 15.5v5M20 18h5")
    }

    private val queenCrown by lazy {
        parsePath(
            "M9 26c8.5-1.5 21-1.5 27 0l2.5-12.5L31 25l-.3-14.1-5.2 13.6-3-14.5-3 14.5" +
                "-5.2-13.6L14 25 6.5 13.5 9 26z",
        )
    }
    private val queenBase by lazy {
        parsePath(
            "M9 26c0 2 1.5 2 2.5 4 1 1.5 1 1 .5 3.5-1.5 1-1.5 2.5-1.5 2.5-1.5 1.5.5 2.5.5 2.5" +
                " 6.5 1 16.5 1 23 0 0 0 1.5-1 0-2.5 0 0 .5-1.5-1-2.5-.5-2.5-.5-2 .5-3.5" +
                " 1-2 2.5-2 2.5-4-8.5-1.5-18.5-1.5-27 0z",
        )
    }
    private val queenAccent by lazy {
        parsePath("M11.5 30c3.5-1 18.5-1 22 0M12 33.5c6-1 15-1 21 0")
    }
    private val queenTipCircles = listOf(
        Offset(6f, 12f),
        Offset(14f, 9f),
        Offset(22.5f, 8f),
        Offset(31f, 9f),
        Offset(39f, 12f),
    )

    private val kingCross by lazy { parsePath("M22.5 11.63V6M20 8h5") }
    private val kingMitre by lazy {
        parsePath("M22.5 25s4.5-7.5 3-10.5c0 0-1-2.5-3-2.5s-3 2.5-3 2.5c-1.5 3 3 10.5 3 10.5")
    }
    private val kingBody by lazy {
        parsePath(
            "M11.5 37c5.5 3.5 15.5 3.5 21 0v-7s9-4.5 6-10.5c-4-6.5-13.5-3.5-16 4V27v-3.5" +
                "c-3.5-7.5-13-10.5-16-4-3 6 5 10 5 10V37z",
        )
    }
    private val kingAccent by lazy {
        parsePath("M11.5 30c5.5-3 15.5-3 21 0M11.5 33.5c5.5-3 15.5-3 21 0M11.5 37c5.5-3 15.5-3 21 0")
    }

    fun DrawScope.drawStauntonPiece(
        piece: Char,
        left: Float,
        top: Float,
        squareSize: Float,
    ) {
        val isWhite = piece.isUpperCase()
        val fill = if (isWhite) WHITE_FILL else BLACK_FILL
        val stroke = if (isWhite) WHITE_STROKE else BLACK_STROKE
        val accent = if (isWhite) WHITE_STROKE else BLACK_ACCENT

        val pad = squareSize * 0.08f
        val inner = (squareSize - 2f * pad).coerceAtLeast(1f)
        val s = inner / 45f
        val strokeStyle = Stroke(width = 1.55f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val accentStyle = Stroke(width = 1.2f, cap = StrokeCap.Round, join = StrokeJoin.Round)

        withTransform({
            translate(left + pad, top + pad)
            scale(s, s, pivot = Offset.Zero)
        }) {
            when (piece.lowercaseChar()) {
                'p' -> {
                    drawPath(pawnPath, color = fill, style = Fill)
                    drawPath(pawnPath, color = stroke, style = strokeStyle)
                }
                'r' -> {
                    for (p in listOf(rookBasePath, rookTopBevel, rookBody, rookBottomBevel)) {
                        drawPath(p, color = fill, style = Fill)
                        drawPath(p, color = stroke, style = strokeStyle)
                    }
                    drawPath(rookAccent, color = accent, style = accentStyle)
                }
                'n' -> {
                    drawPath(knightBody, color = fill, style = Fill)
                    drawPath(knightBody, color = stroke, style = strokeStyle)
                    drawPath(knightHead, color = fill, style = Fill)
                    drawPath(knightHead, color = stroke, style = strokeStyle)
                    drawCircle(color = accent, radius = 1.1f, center = Offset(15f, 15.5f))
                }
                'b' -> {
                    drawPath(bishopBase, color = fill, style = Fill)
                    drawPath(bishopBase, color = stroke, style = strokeStyle)
                    drawPath(bishopBody, color = fill, style = Fill)
                    drawPath(bishopBody, color = stroke, style = strokeStyle)
                    drawCircle(color = fill, radius = 2.5f, center = Offset(22.5f, 8f))
                    drawCircle(color = stroke, radius = 2.5f, center = Offset(22.5f, 8f), style = strokeStyle)
                    drawPath(bishopAccent, color = accent, style = accentStyle)
                }
                'q' -> {
                    for (pt in queenTipCircles) {
                        drawCircle(color = fill, radius = 2.5f, center = pt)
                        drawCircle(color = stroke, radius = 2.5f, center = pt, style = strokeStyle)
                    }
                    drawPath(queenCrown, color = fill, style = Fill)
                    drawPath(queenCrown, color = stroke, style = strokeStyle)
                    drawPath(queenBase, color = fill, style = Fill)
                    drawPath(queenBase, color = stroke, style = strokeStyle)
                    drawPath(queenAccent, color = accent, style = accentStyle)
                }
                'k' -> {
                    drawPath(kingCross, color = stroke, style = strokeStyle)
                    drawPath(kingMitre, color = fill, style = Fill)
                    drawPath(kingMitre, color = stroke, style = strokeStyle)
                    drawPath(kingBody, color = fill, style = Fill)
                    drawPath(kingBody, color = stroke, style = strokeStyle)
                    drawPath(kingAccent, color = accent, style = accentStyle)
                }
            }
        }
    }
}
