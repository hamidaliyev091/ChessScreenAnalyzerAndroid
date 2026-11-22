package com.chessscreenanalyzer.android.service.autoclick

import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Compact pixel statistics extracted from a [com.chessscreenanalyzer.android.core.controller.CapturedFrame]
 * before closing the underlying `Image`. Never retains references to the `ByteBuffer`.
 */
data class BoardPixelMetrics(
    val boardMeanLuma: Float,
    val slotRgbVectors: Map<String, IntArray>,
)

/**
 * Stride-safe ROI sampler for promotion slot diffs and scrim luma drop detection.
 * Works directly on `RGBA_8888` (`pixelStride >= 4`) or `BGR` (`pixelStride >= 3`) buffers
 * without allocating full-frame bitmaps.
 */
internal object FrameLumaSampler {
    private val SQUARE_SAMPLE_FRACS = floatArrayOf(0.20f, 0.35f, 0.50f, 0.65f, 0.80f)
    private const val BOARD_GRID_SAMPLES = 16

    fun sampleBoardMetrics(
        buffer: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        isBgr: Boolean,
        boardRect: ScreenRect,
        orientation: BoardOrientation,
        squaresToTrack: List<String>,
    ): BoardPixelMetrics? {
        if (imgWidth <= 0 || imgHeight <= 0 || pixelStride < 3 || rowStride < imgWidth * pixelStride) {
            return null
        }
        if (!boardRect.isValid) return null

        val src = if (buffer.position() != 0) buffer.slice() else buffer
        val minNeeded = (imgHeight - 1) * rowStride + (imgWidth - 1) * pixelStride + 3
        if (src.remaining() < minNeeded) return null

        val rOff = if (isBgr) 2 else 0
        val gOff = 1
        val bOff = if (isBgr) 0 else 2

        val boardLuma = computeBoardMeanLuma(
            src = src,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            rOff = rOff,
            gOff = gOff,
            bOff = bOff,
            boardRect = boardRect,
        )

        val vectors = HashMap<String, IntArray>(squaresToTrack.size)
        for (sq in squaresToTrack) {
            vectors[sq] = sampleSquareRgbVector(
                src = src,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                rOff = rOff,
                gOff = gOff,
                bOff = bOff,
                sqBounds = boardRect.squareBounds(sq, orientation),
            )
        }

        return BoardPixelMetrics(
            boardMeanLuma = boardLuma,
            slotRgbVectors = vectors,
        )
    }

    fun meanAbsSquareDiff(
        pre: BoardPixelMetrics?,
        cur: BoardPixelMetrics?,
        square: String,
    ): Float {
        if (pre == null || cur == null) return 0f
        val a = pre.slotRgbVectors[square] ?: return 0f
        val b = cur.slotRgbVectors[square] ?: return 0f
        if (a.size != b.size || a.isEmpty()) return 0f
        var sum = 0L
        for (i in a.indices) {
            sum += abs(b[i] - a[i])
        }
        return sum.toFloat() / a.size.toFloat()
    }

    fun computeLumaDrop(pre: BoardPixelMetrics?, cur: BoardPixelMetrics?): Float {
        if (pre == null || cur == null) return 0f
        val preLuma = pre.boardMeanLuma
        val curLuma = cur.boardMeanLuma
        return (preLuma - curLuma) / maxOf(1.0f, preLuma)
    }

    /**
     * Detects bright circular/square promotion picker tiles along [slotSquares] compared
     * to the overall board luminance (effective even when `preSnapshot` is unavailable).
     */
    fun hasVerticalPromotionDisks(
        buffer: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        isBgr: Boolean,
        boardRect: ScreenRect,
        orientation: BoardOrientation,
        slotSquares: List<String>,
    ): Boolean {
        if (slotSquares.size < 4 || imgWidth <= 0 || imgHeight <= 0 || pixelStride < 3 || !boardRect.isValid) {
            return false
        }
        val src = if (buffer.position() != 0) buffer.slice() else buffer
        val minNeeded = (imgHeight - 1) * rowStride + (imgWidth - 1) * pixelStride + 3
        if (src.remaining() < minNeeded) return false

        val rOff = if (isBgr) 2 else 0
        val gOff = 1
        val bOff = if (isBgr) 0 else 2
        val boardMean = computeBoardMeanLuma(src, imgWidth, imgHeight, rowStride, pixelStride, rOff, gOff, bOff, boardRect)

        var brightSlots = 0
        for (sq in slotSquares.take(4)) {
            val vec = sampleSquareRgbVector(
                src = src,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                rOff = rOff,
                gOff = gOff,
                bOff = bOff,
                sqBounds = boardRect.squareBounds(sq, orientation),
            )
            var sumL = 0f
            val nPx = vec.size / 3
            for (i in 0 until nPx) {
                val r = vec[i * 3]
                val g = vec[i * 3 + 1]
                val b = vec[i * 3 + 2]
                sumL += (77 * r + 150 * g + 29 * b) / 256f
            }
            val slotMean = if (nPx > 0) sumL / nPx else 0f
            if (slotMean - boardMean >= 28f) {
                brightSlots++
            }
        }
        return brightSlots >= 3
    }

    private fun computeBoardMeanLuma(
        src: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        rOff: Int,
        gOff: Int,
        bOff: Int,
        boardRect: ScreenRect,
    ): Float {
        var sum = 0L
        var count = 0
        for (gy in 0 until BOARD_GRID_SAMPLES) {
            val py = (boardRect.top + ((gy + 0.5f) * boardRect.height / BOARD_GRID_SAMPLES).toInt())
                .coerceIn(0, imgHeight - 1)
            val rowBase = py * rowStride
            for (gx in 0 until BOARD_GRID_SAMPLES) {
                val px = (boardRect.left + ((gx + 0.5f) * boardRect.width / BOARD_GRID_SAMPLES).toInt())
                    .coerceIn(0, imgWidth - 1)
                val off = rowBase + px * pixelStride
                val r = src.get(off + rOff).toInt() and 0xFF
                val g = src.get(off + gOff).toInt() and 0xFF
                val b = src.get(off + bOff).toInt() and 0xFF
                sum += (77 * r + 150 * g + 29 * b) shr 8
                count++
            }
        }
        return if (count > 0) sum.toFloat() / count.toFloat() else 0f
    }

    private fun sampleSquareRgbVector(
        src: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        rOff: Int,
        gOff: Int,
        bOff: Int,
        sqBounds: ScreenRect,
    ): IntArray {
        val n = SQUARE_SAMPLE_FRACS.size
        val out = IntArray(n * n * 3)
        var idx = 0
        for (fy in SQUARE_SAMPLE_FRACS) {
            val py = (sqBounds.top + (fy * sqBounds.height).toInt()).coerceIn(0, imgHeight - 1)
            val rowBase = py * rowStride
            for (fx in SQUARE_SAMPLE_FRACS) {
                val px = (sqBounds.left + (fx * sqBounds.width).toInt()).coerceIn(0, imgWidth - 1)
                val off = rowBase + px * pixelStride
                out[idx++] = src.get(off + rOff).toInt() and 0xFF
                out[idx++] = src.get(off + gOff).toInt() and 0xFF
                out[idx++] = src.get(off + bOff).toInt() and 0xFF
            }
        }
        return out
    }
}
