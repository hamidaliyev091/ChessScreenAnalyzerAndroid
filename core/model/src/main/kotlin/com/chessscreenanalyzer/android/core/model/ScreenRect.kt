package com.chessscreenanalyzer.android.core.model

import kotlinx.serialization.Serializable

@Serializable
data class ScreenRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
) {
    val right: Int
        get() = left + width

    val bottom: Int
        get() = top + height

    val centerX: Int
        get() = left + width / 2

    val centerY: Int
        get() = top + height / 2

    val squareWidth: Float
        get() = width / 8f

    val squareHeight: Float
        get() = height / 8f

    val isValid: Boolean
        get() = width > 0 && height > 0

    fun clampPoint(x: Int, y: Int, margin: Int = 0): Pair<Int, Int> {
        val m = margin.coerceAtLeast(0)
        val maxX = left + maxOf(0, width - 1)
        val maxY = top + maxOf(0, height - 1)
        val minX = minOf(maxX, left + m)
        val minY = minOf(maxY, top + m)
        val effMaxX = maxOf(minX, maxX - m)
        val effMaxY = maxOf(minY, maxY - m)
        return x.coerceIn(minX, effMaxX) to y.coerceIn(minY, effMaxY)
    }

    fun defaultBoardMargin(): Int = minOf(2, maxOf(0, minOf(width, height) / 8))

    fun squareToGridCoords(square: String, orientation: BoardOrientation): Pair<Int, Int> {
        require(square.length == 2) { "Invalid square: '$square'" }
        val fileCh = square[0].lowercaseChar()
        val rankCh = square[1]
        require(fileCh in 'a'..'h' && rankCh in '1'..'8') { "Invalid square: '$square'" }
        val fileIdx = fileCh - 'a'
        val rankIdx = rankCh - '1'
        return if (orientation == BoardOrientation.BLACK_BOTTOM) {
            rankIdx to (7 - fileIdx)
        } else {
            (7 - rankIdx) to fileIdx
        }
    }

    fun gridCoordsToSquare(screenRow: Int, screenCol: Int, orientation: BoardOrientation): String {
        val sr = screenRow.coerceIn(0, 7)
        val sc = screenCol.coerceIn(0, 7)
        val rankIdx: Int
        val fileIdx: Int
        if (orientation == BoardOrientation.BLACK_BOTTOM) {
            rankIdx = sr
            fileIdx = 7 - sc
        } else {
            rankIdx = 7 - sr
            fileIdx = sc
        }
        return "${'a' + fileIdx}${rankIdx + 1}"
    }

    fun squareToScreen(
        square: String,
        orientation: BoardOrientation,
        insetEdgeMarginPx: Int = 0,
    ): Pair<Int, Int> {
        require(width > 0 && height > 0) { "ScreenRect must have positive size: $width x $height" }
        val (screenRow, screenCol) = squareToGridCoords(square, orientation)
        val x = left + ((screenCol + 0.5) * (width / 8.0)).toInt()
        val y = top + ((screenRow + 0.5) * (height / 8.0)).toInt()
        val baseMargin = defaultBoardMargin()
        val margin = if (insetEdgeMarginPx > 0) maxOf(baseMargin, insetEdgeMarginPx) else baseMargin
        return clampPoint(x, y, margin)
    }

    fun squareBounds(square: String, orientation: BoardOrientation): ScreenRect {
        val (sr, sc) = squareToGridCoords(square, orientation)
        val x1 = left + (sc * width / 8.0).toInt()
        val y1 = top + (sr * height / 8.0).toInt()
        val x2 = left + ((sc + 1) * width / 8.0).toInt()
        val y2 = top + ((sr + 1) * height / 8.0).toInt()
        return ScreenRect(x1, y1, maxOf(1, x2 - x1), maxOf(1, y2 - y1))
    }

    /** Return the 4 algebraic squares extending inward from [toSq] along the file. */
    fun promotionSlotSquares(toSq: String, orientation: BoardOrientation): List<String> {
        val (destRow, destCol) = squareToGridCoords(toSq, orientation)
        val stepRow = if (destRow < 4) 1 else -1
        return (0 until 4).map { k ->
            gridCoordsToSquare(destRow + k * stepRow, destCol, orientation)
        }
    }

    /** Return clamped screen centers for promotion picker slots 0..3. */
    fun promotionSlotCenters(
        toSq: String,
        orientation: BoardOrientation,
        insetEdgeMarginPx: Int = 0,
    ): List<Pair<Int, Int>> =
        promotionSlotSquares(toSq, orientation).map { sq ->
            squareToScreen(sq, orientation, insetEdgeMarginPx)
        }
}
