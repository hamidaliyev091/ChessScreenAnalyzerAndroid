package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin, zero-native-dependency 8x8 checkerboard & grid-periodicity fallback locator.
 *
 * Used both as a combined ranking signal for YOLO candidates and as a full-screen multi-scale
 * fallback when `chess_yolo.onnx` returns zero accepted boards (e.g. custom Chess.com themes,
 * dark mode, untimed bot dialogs, or unusual aspect ratios).
 */
object CheckerboardFallbackLocator {

    fun scoreCheckerboard8x8(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        rect: ScreenRect,
        sourceIsBgr: Boolean = false,
    ): Float {
        if (imgWidth <= 0 || imgHeight <= 0 || pixelStride < 3) return 0f
        val safe = SobelBoardSnapper.clampToImage(rect, imgWidth, imgHeight)
        if (min(safe.width, safe.height) < 96) return 0f

        val rOff = if (sourceIsBgr) 2 else 0
        val gOff = 1
        val bOff = if (sourceIsBgr) 0 else 2
        val src = if (rgba.position() != 0) rgba.slice() else rgba

        val tileLuma = FloatArray(64)
        var lightSum = 0f
        var darkSum = 0f
        var lightCount = 0
        var darkCount = 0

        val cellW = safe.width / 8.0f
        val cellH = safe.height / 8.0f

        for (r in 0 until 8) {
            val y0 = (safe.top + ((r + 0.14f) * cellH).toInt()).coerceIn(0, imgHeight - 1)
            val y1 = (safe.top + ((r + 0.86f) * cellH).toInt()).coerceIn(y0, imgHeight - 1)
            val ym = (y0 + y1) / 2
            val sampleYs = intArrayOf(y0, ym, y1)
            for (c in 0 until 8) {
                val x0 = (safe.left + ((c + 0.14f) * cellW).toInt()).coerceIn(0, imgWidth - 1)
                val x1 = (safe.left + ((c + 0.86f) * cellW).toInt()).coerceIn(x0, imgWidth - 1)
                val xm = (x0 + x1) / 2
                val sampleXs = intArrayOf(x0, xm, x1)

                var lumaSum = 0f
                var cnt = 0
                for (sy in sampleYs) {
                    val rowBase = sy * rowStride
                    for (sx in sampleXs) {
                        val off = rowBase + sx * pixelStride
                        val rv = src.get(off + rOff).toInt() and 0xFF
                        val gv = src.get(off + gOff).toInt() and 0xFF
                        val bv = src.get(off + bOff).toInt() and 0xFF
                        lumaSum += 0.299f * rv + 0.587f * gv + 0.114f * bv
                        cnt++
                    }
                }
                val meanL = lumaSum / cnt.coerceAtLeast(1)
                tileLuma[r * 8 + c] = meanL
                if ((r + c) % 2 == 0) {
                    lightSum += meanL
                    lightCount++
                } else {
                    darkSum += meanL
                    darkCount++
                }
            }
        }

        val meanEven = lightSum / lightCount.coerceAtLeast(1)
        val meanOdd = darkSum / darkCount.coerceAtLeast(1)
        val polarity = if (meanEven >= meanOdd) 1f else -1f

        var weightedPairs = 0f
        var agreedPairs = 0f

        for (r in 0 until 8) {
            val rowWeight = if (r in 2..5) 2.0f else 1.0f
            for (c in 0 until 8) {
                val curSign = if ((r + c) % 2 == 0) polarity else -polarity
                val cur = tileLuma[r * 8 + c]
                if (c < 7) {
                    val right = tileLuma[r * 8 + c + 1]
                    val diff = (cur - right) * curSign
                    weightedPairs += rowWeight
                    if (diff >= 4.0f) agreedPairs += rowWeight
                }
                if (r < 7) {
                    val down = tileLuma[(r + 1) * 8 + c]
                    val diff = (cur - down) * curSign
                    weightedPairs += rowWeight
                    if (diff >= 4.0f) agreedPairs += rowWeight
                }
            }
        }

        val parityFraction = if (weightedPairs > 0f) agreedPairs / weightedPairs else 0f

        var varSum = 0f
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val clsMean = if ((r + c) % 2 == 0) meanEven else meanOdd
                val d = tileLuma[r * 8 + c] - clsMean
                varSum += d * d
            }
        }
        val withinStd = sqrt(varSum / 64f)
        val contrastScore = (abs(meanEven - meanOdd) / (withinStd + 12f)).coerceIn(0f, 1f)
        val uniformityPenalty = (withinStd / 48f).coerceIn(0f, 0.20f)
        val aspectBonus = if (abs(safe.width - safe.height) <= max(6, safe.width / 25)) 0.12f else 0f

        return (0.63f * parityFraction + 0.25f * contrastScore + aspectBonus - uniformityPenalty).coerceIn(0f, 1f)
    }

    fun locateBoardFallback(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        excludeRects: List<ScreenRect> = emptyList(),
        minBoardSize: Int = 140,
        reader: FenifyBoardReader? = null,
        sourceIsBgr: Boolean = false,
    ): YoloDetectionResult? {
        if (min(imgWidth, imgHeight) < max(120, minBoardSize)) return null
        val t0 = System.nanoTime()

        val coarseCandidates = ArrayList<Pair<ScreenRect, Float>>(16)
        if (imgWidth <= imgHeight) {
            val sides = intArrayOf(
                imgWidth,
                (imgWidth * 0.96f).toInt(),
                (imgWidth * 0.92f).toInt(),
                (imgWidth * 0.86f).toInt(),
            ).filter { it >= minBoardSize }.distinct()

            for (side in sides) {
                val left = ((imgWidth - side) / 2).coerceIn(0, max(0, imgWidth - side))
                val stepY = max(12, side / 24)
                val maxTop = max(0, imgHeight - side)
                var top = 0
                while (top <= maxTop) {
                    val cand = ScreenRect(left, top, side, side)
                    if (!SobelBoardSnapper.overlapsExcluded(cand, excludeRects)) {
                        val sc = scoreCheckerboard8x8(
                            rgba = rgba,
                            imgWidth = imgWidth,
                            imgHeight = imgHeight,
                            rowStride = rowStride,
                            pixelStride = pixelStride,
                            rect = cand,
                            sourceIsBgr = sourceIsBgr,
                        )
                        if (sc >= 0.45f) {
                            coarseCandidates.add(cand to sc)
                        }
                    }
                    top += stepY
                }
            }

            // Fine refinement around top 3 coarse candidates
            val topCoarse = coarseCandidates.sortedByDescending { it.second }.take(3)
            for ((rect, _) in topCoarse) {
                val side = rect.width
                val maxTop = max(0, imgHeight - side)
                val fineStart = max(0, rect.top - 18)
                val fineEnd = min(maxTop, rect.top + 18)
                var fy = fineStart
                while (fy <= fineEnd) {
                    val fineCand = ScreenRect(rect.left, fy, side, side)
                    if (!SobelBoardSnapper.overlapsExcluded(fineCand, excludeRects)) {
                        val sc = scoreCheckerboard8x8(
                            rgba = rgba,
                            imgWidth = imgWidth,
                            imgHeight = imgHeight,
                            rowStride = rowStride,
                            pixelStride = pixelStride,
                            rect = fineCand,
                            sourceIsBgr = sourceIsBgr,
                        )
                        if (sc >= 0.45f) {
                            coarseCandidates.add(fineCand to sc)
                        }
                    }
                    fy += 6
                }
            }
        } else {
            val sides = intArrayOf(
                (imgHeight * 0.96f).toInt(),
                (imgHeight * 0.88f).toInt(),
                (imgHeight * 0.80f).toInt(),
                (imgHeight * 0.72f).toInt(),
            ).filter { it >= minBoardSize }.distinct()

            for (side in sides) {
                val top = ((imgHeight - side) / 2).coerceIn(0, max(0, imgHeight - side))
                val stepX = max(12, side / 24)
                val maxLeft = max(0, imgWidth - side)
                var left = 0
                while (left <= maxLeft) {
                    val cand = ScreenRect(left, top, side, side)
                    if (!SobelBoardSnapper.overlapsExcluded(cand, excludeRects)) {
                        val sc = scoreCheckerboard8x8(
                            rgba = rgba,
                            imgWidth = imgWidth,
                            imgHeight = imgHeight,
                            rowStride = rowStride,
                            pixelStride = pixelStride,
                            rect = cand,
                            sourceIsBgr = sourceIsBgr,
                        )
                        if (sc >= 0.45f) {
                            coarseCandidates.add(cand to sc)
                        }
                    }
                    left += stepX
                }
            }
        }

        if (coarseCandidates.isEmpty()) return null

        val topFinalists = ArrayList<Pair<ScreenRect, Float>>(3)
        for ((rect, sc) in coarseCandidates.sortedByDescending { it.second }) {
            if (topFinalists.none { SobelBoardSnapper.boxIoU(it.first, rect) >= 0.80f }) {
                topFinalists.add(rect to sc)
                if (topFinalists.size >= 3) break
            }
        }

        var bestRect: ScreenRect? = null
        var bestScore = -1f

        for ((candRect, baseGridScore) in topFinalists) {
            val snapped = SobelBoardSnapper.snapSquareBoard(
                rgba = rgba,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                candidate = candRect,
                effMin = minBoardSize,
                sourceIsBgr = sourceIsBgr,
            )
            val evalRect = if (SobelBoardSnapper.boxIoU(candRect, snapped) >= 0.70f &&
                !SobelBoardSnapper.overlapsExcluded(snapped, excludeRects)
            ) {
                SobelBoardSnapper.clampToImage(snapped, imgWidth, imgHeight)
            } else {
                candRect
            }

            val gridScore = max(
                baseGridScore,
                scoreCheckerboard8x8(rgba, imgWidth, imgHeight, rowStride, pixelStride, evalRect, sourceIsBgr),
            )
            if (gridScore < 0.48f) continue

            var totalScore = gridScore
            if (reader != null && reader.isReady()) {
                val read = runCatching {
                    reader.readBoard(
                        rgba = rgba,
                        imgWidth = imgWidth,
                        imgHeight = imgHeight,
                        rowStride = rowStride,
                        pixelStride = pixelStride,
                        cropRect = evalRect,
                        orientation = BoardOrientation.AUTO,
                        sourceIsBgr = sourceIsBgr,
                    )
                }.getOrNull() ?: continue
                val validPl = FenValidator.validatePlacement(read.pieceChars).isValid
                val nonEmptyPieces = read.pieceChars.count { it != null }
                val acceptable = validPl || (read.meanConfidence >= 0.58f && nonEmptyPieces in 2..36)
                if (!acceptable) continue
                totalScore = gridScore * 0.50f + read.meanConfidence * 0.35f + (if (validPl) 0.15f else 0f)
            }

            if (totalScore > bestScore) {
                bestScore = totalScore
                bestRect = evalRect
            }
        }

        val chosen = bestRect ?: return null
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0f
        return YoloDetectionResult(
            rect = chosen,
            score = bestScore.coerceIn(0f, 1f),
            latencyMs = elapsedMs,
            provider = "GridFallback",
        )
    }
}
