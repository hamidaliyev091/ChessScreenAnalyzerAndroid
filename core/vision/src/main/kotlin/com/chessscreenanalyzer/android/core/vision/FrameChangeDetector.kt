package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class OcclusionStroke(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val halfWidthPx: Float,
)

data class OcclusionRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

enum class FrameChangeDecision {
    FIRST_FRAME,
    UNCHANGED,
    SETTLING,
    CHANGED,
}

data class FrameChangeEvaluation(
    val decision: FrameChangeDecision,
    val maxTileDelta: Float,
    val changedTileCount: Int,
    val needsPeriodicPeek: Boolean,
)

/**
 * Low-power, mask-aware `8x8` tile-grid (`3x3` luma sample points per tile) change detector
 * with animation-settle gating so ONNX runs only on settled board changes.
 */
class FrameChangeDetector(
    private val changeThreshold: Float = DEFAULT_CHANGE_THRESHOLD,
    private val settleThreshold: Float = DEFAULT_SETTLE_THRESHOLD,
    private val maxSettleSkips: Int = DEFAULT_MAX_SETTLE_SKIPS,
) {
    private var prevLumas: IntArray? = null
    private var lastBoardRect: ScreenRect? = null
    private var pendingChange: Boolean = false
    private var settleSkipCount: Int = 0

    var lastMaxTileDelta: Float = 0f
        private set

    fun reset() {
        prevLumas = null
        lastBoardRect = null
        pendingChange = false
        settleSkipCount = 0
        lastMaxTileDelta = 0f
    }

    /**
     * Build a 576-entry mask (`true` = sample point occluded by rendered overlay strokes/rects).
     * Only pixels near rendered arrow strokes or solid occlusion rects are skipped, leaving
     * >70% of squares clear even under hollow endpoint brackets.
     */
    fun buildSampleMask(
        imgWidth: Int,
        imgHeight: Int,
        boardRect: ScreenRect,
        occlusionStrokes: List<OcclusionStroke> = emptyList(),
        occlusionRects: List<OcclusionRect> = emptyList(),
    ): BooleanArray {
        val mask = BooleanArray(VisionPreprocessor.TILE_SAMPLE_COUNT)
        if (occlusionStrokes.isEmpty() && occlusionRects.isEmpty()) return mask

        val coords = VisionPreprocessor.tileSampleCoordinates(imgWidth, imgHeight, boardRect)
        for (i in 0 until VisionPreprocessor.TILE_SAMPLE_COUNT) {
            val px = coords[i * 2].toFloat()
            val py = coords[i * 2 + 1].toFloat()
            var occluded = false

            for (rIdx in occlusionRects.indices) {
                val r = occlusionRects[rIdx]
                if (px in r.left..r.right && py in r.top..r.bottom) {
                    occluded = true
                    break
                }
            }
            if (!occluded) {
                for (sIdx in occlusionStrokes.indices) {
                    val s = occlusionStrokes[sIdx]
                    if (pointToSegmentDistanceSq(px, py, s.x1, s.y1, s.x2, s.y2) <= s.halfWidthPx * s.halfWidthPx) {
                        occluded = true
                        break
                    }
                }
            }
            mask[i] = occluded
        }
        return mask
    }

    fun evaluate(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        boardRect: ScreenRect,
        sampleMask: BooleanArray? = null,
        bypassDiff: Boolean = false,
        sourceIsBgr: Boolean = false,
    ): FrameChangeEvaluation {
        val currLumas = VisionPreprocessor.sampleTileGridLuma(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            boardRect = boardRect,
            sourceIsBgr = sourceIsBgr,
        )
        return evaluateLumas(currLumas, boardRect, sampleMask, bypassDiff)
    }

    fun evaluateLumas(
        currLumas: IntArray,
        boardRect: ScreenRect,
        sampleMask: BooleanArray? = null,
        bypassDiff: Boolean = false,
    ): FrameChangeEvaluation {
        require(currLumas.size >= VisionPreprocessor.TILE_SAMPLE_COUNT) {
            "Expected >= ${VisionPreprocessor.TILE_SAMPLE_COUNT} sample lumas"
        }

        val previous = prevLumas
        if (previous == null || lastBoardRect != boardRect) {
            prevLumas = currLumas.copyOf(VisionPreprocessor.TILE_SAMPLE_COUNT)
            lastBoardRect = boardRect
            pendingChange = false
            settleSkipCount = 0
            lastMaxTileDelta = 0f
            return FrameChangeEvaluation(
                decision = FrameChangeDecision.FIRST_FRAME,
                maxTileDelta = 0f,
                changedTileCount = 0,
                needsPeriodicPeek = false,
            )
        }

        var maxTileDelta = 0f
        var changedTiles = 0
        var needsPeriodicPeek = false

        for (tile in 0 until 64) {
            val base = tile * 9
            var sumDelta = 0
            var unmaskedCount = 0
            for (k in 0 until 9) {
                val p = base + k
                if (sampleMask == null || !sampleMask[p]) {
                    sumDelta += abs(currLumas[p] - previous[p])
                    unmaskedCount++
                }
            }
            if (unmaskedCount < 2) {
                needsPeriodicPeek = true
            }
            if (unmaskedCount == 0) {
                continue
            }
            val tileDelta = sumDelta / unmaskedCount.toFloat()
            if (tileDelta > maxTileDelta) {
                maxTileDelta = tileDelta
            }
            if (tileDelta >= changeThreshold) {
                changedTiles++
            }
        }

        prevLumas = currLumas.copyOf(VisionPreprocessor.TILE_SAMPLE_COUNT)
        lastMaxTileDelta = maxTileDelta

        if (bypassDiff) {
            pendingChange = false
            settleSkipCount = 0
            return FrameChangeEvaluation(
                decision = FrameChangeDecision.CHANGED,
                maxTileDelta = maxTileDelta,
                changedTileCount = changedTiles,
                needsPeriodicPeek = needsPeriodicPeek,
            )
        }

        val currentIsMoving = maxTileDelta > settleThreshold

        // Animation settle gate:
        // When a frame exhibits significant motion (> settleThreshold), hold as SETTLING until
        // the next frame quiets (<= settleThreshold), capped at maxSettleSkips so continuous clocks
        // or animations never starve inference.
        if (currentIsMoving && settleSkipCount < maxSettleSkips) {
            pendingChange = true
            settleSkipCount++
            return FrameChangeEvaluation(
                decision = FrameChangeDecision.SETTLING,
                maxTileDelta = maxTileDelta,
                changedTileCount = changedTiles,
                needsPeriodicPeek = needsPeriodicPeek,
            )
        }

        if (maxTileDelta >= changeThreshold || pendingChange) {
            pendingChange = false
            settleSkipCount = 0
            return FrameChangeEvaluation(
                decision = FrameChangeDecision.CHANGED,
                maxTileDelta = maxTileDelta,
                changedTileCount = changedTiles,
                needsPeriodicPeek = needsPeriodicPeek,
            )
        }

        settleSkipCount = 0
        return FrameChangeEvaluation(
            decision = FrameChangeDecision.UNCHANGED,
            maxTileDelta = maxTileDelta,
            changedTileCount = 0,
            needsPeriodicPeek = needsPeriodicPeek,
        )
    }

    private fun pointToSegmentDistanceSq(
        px: Float,
        py: Float,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
    ): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 1e-6f) {
            val ox = px - x1
            val oy = py - y1
            return ox * ox + oy * oy
        }
        val t = max(0f, min(1f, ((px - x1) * dx + (py - y1) * dy) / lenSq))
        val projX = x1 + t * dx
        val projY = y1 + t * dy
        val ox = px - projX
        val oy = py - projY
        return ox * ox + oy * oy
    }

    companion object {
        const val DEFAULT_CHANGE_THRESHOLD = 8.0f
        const val DEFAULT_SETTLE_THRESHOLD = 14.0f
        const val DEFAULT_MAX_SETTLE_SKIPS = 2
    }
}
