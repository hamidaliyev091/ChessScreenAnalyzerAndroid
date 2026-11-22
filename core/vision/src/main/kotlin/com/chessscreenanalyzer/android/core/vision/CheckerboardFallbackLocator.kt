package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Pure-Kotlin, zero-native-dependency universal 8x8 checkerboard & structural edge-grid locator.
 *
 * Uses 2D integral images for fast O(1) multi-scale full-screen scanning (`25%..100%` of
 * `min(imgWidth, imgHeight)` at any `(x, y)`), combined with 5x5 per-tile averaging and an
 * 8x8 internal grid-line comb (`scoreGridComb8x8`) so both standard themes and textured/holiday
 * boards localize reliably in portrait, landscape, split-screen, or tablet windows.
 */
object CheckerboardFallbackLocator {

    private val TILE_OFFSETS = floatArrayOf(0.18f, 0.34f, 0.50f, 0.66f, 0.82f)
    private val SCALE_FRACTIONS = floatArrayOf(
        1.00f, 0.96f, 0.92f, 0.86f, 0.80f, 0.72f, 0.64f,
        0.56f, 0.48f, 0.42f, 0.36f, 0.3333f, 0.29f, 0.25f,
    )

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
            val ys = IntArray(5) { k ->
                (safe.top + ((r + TILE_OFFSETS[k]) * cellH).toInt()).coerceIn(0, imgHeight - 1)
            }
            for (c in 0 until 8) {
                val xs = IntArray(5) { k ->
                    (safe.left + ((c + TILE_OFFSETS[k]) * cellW).toInt()).coerceIn(0, imgWidth - 1)
                }

                var lumaSum = 0f
                var cnt = 0
                for (sy in ys) {
                    val rowBase = sy * rowStride
                    for (sx in xs) {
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
                    if (diff >= 3.5f) agreedPairs += rowWeight
                }
                if (r < 7) {
                    val down = tileLuma[(r + 1) * 8 + c]
                    val diff = (cur - down) * curSign
                    weightedPairs += rowWeight
                    if (diff >= 3.5f) agreedPairs += rowWeight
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
        val uniformityPenalty = (withinStd / 52f).coerceIn(0f, 0.20f)
        val aspectBonus = if (abs(safe.width - safe.height) <= max(6, safe.width / 25)) 0.12f else 0f
        val tileScore = (0.63f * parityFraction + 0.25f * contrastScore + aspectBonus - uniformityPenalty).coerceIn(0f, 1f)

        val combScore = scoreGridComb8x8(
            rgba = src,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            rect = safe,
            sourceIsBgr = sourceIsBgr,
        )

        return if (combScore > 0.35f) {
            max(tileScore, 0.62f * tileScore + 0.38f * combScore)
        } else {
            tileScore
        }.coerceIn(0f, 1f)
    }

    fun scoreGridComb8x8(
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
        val w = safe.width
        val h = safe.height
        if (min(w, h) < 96) return 0f

        val src = if (rgba.position() != 0) rgba.slice() else rgba
        val rOff = if (sourceIsBgr) 2 else 0
        val gOff = 1
        val bOff = if (sourceIsBgr) 0 else 2

        val gridN = min(256, min(w, h)).coerceAtLeast(64)
        val gray = FloatArray(gridN * gridN)
        for (gy in 0 until gridN) {
            val py = (safe.top + ((gy + 0.5f) * h / gridN).toInt()).coerceIn(0, imgHeight - 1)
            val rowBase = py * rowStride
            for (gx in 0 until gridN) {
                val px = (safe.left + ((gx + 0.5f) * w / gridN).toInt()).coerceIn(0, imgWidth - 1)
                val off = rowBase + px * pixelStride
                val rv = (src.get(off + rOff).toInt() and 0xFF).toFloat()
                val gv = (src.get(off + gOff).toInt() and 0xFF).toFloat()
                val bv = (src.get(off + bOff).toInt() and 0xFF).toFloat()
                gray[gy * gridN + gx] = 0.299f * rv + 0.587f * gv + 0.114f * bv
            }
        }

        val (sxProf, syProf) = SobelBoardSnapper.computeSobelAxisProfiles(gray, gridN, gridN)
        val xScore = evaluateAxisGridComb(sxProf, gridN)
        val yScore = evaluateAxisGridComb(syProf, gridN)
        return (0.5f * (xScore + yScore)).coerceIn(0f, 1f)
    }

    private fun evaluateAxisGridComb(prof: FloatArray, len: Int): Float {
        val step = len / 8.0
        val win = max(1, round(step / 14.0).toInt())
        var linePeakSum = 0f
        var midSum = 0f
        var lineHits = 0

        val midVals = FloatArray(8)
        for (c in 0 until 8) {
            val mc = round((c + 0.5) * step).toInt().coerceIn(1, len - 2)
            val mVal = (prof[mc - 1] + prof[mc] + prof[mc + 1]) / 3f
            midVals[c] = mVal
            midSum += mVal
        }
        val avgMid = midSum / 8f

        for (k in 1..7) {
            val center = round(k * step).toInt()
            val lo = max(1, center - win)
            val hi = min(len - 2, center + win)
            var maxVal = 0f
            for (i in lo..hi) {
                if (prof[i] > maxVal) maxVal = prof[i]
            }
            linePeakSum += maxVal
            if (maxVal > avgMid * 1.18f + 1.5f) {
                lineHits++
            }
        }
        val avgLine = linePeakSum / 7f
        val hitFrac = lineHits / 7f
        val ratioScore = ((avgLine - avgMid) / (avgLine + avgMid + 4f)).coerceIn(0f, 1f)
        return (0.55f * hitFrac + 0.45f * ratioScore).coerceIn(0f, 1f)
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
        passiveMode: Boolean = false,
    ): YoloDetectionResult? {
        val minDim = min(imgWidth, imgHeight)
        val effMinSize = if (passiveMode) {
            max(minBoardSize, (minDim * 0.45f).toInt())
        } else {
            min(minBoardSize, (minDim * 0.24f).toInt()).coerceAtLeast(96)
        }
        if (minDim < effMinSize) return null
        val t0 = System.nanoTime()

        val src = if (rgba.position() != 0) rgba.slice() else rgba
        val rOff = if (sourceIsBgr) 2 else 0
        val gOff = 1
        val bOff = if (sourceIsBgr) 0 else 2

        // Build downsampled working grid + 2D integral images for fast full-screen multi-scale search
        val ds = max(1, minDim / 320)
        val workW = (imgWidth / ds).coerceAtLeast(32)
        val workH = (imgHeight / ds).coerceAtLeast(32)
        val strideW = workW + 1

        val gray = FloatArray(workW * workH)
        for (wy in 0 until workH) {
            val py = (wy * ds + ds / 2).coerceIn(0, imgHeight - 1)
            val rowBase = py * rowStride
            val gRow = wy * workW
            for (wx in 0 until workW) {
                val px = (wx * ds + ds / 2).coerceIn(0, imgWidth - 1)
                val off = rowBase + px * pixelStride
                val rv = (src.get(off + rOff).toInt() and 0xFF).toFloat()
                val gv = (src.get(off + gOff).toInt() and 0xFF).toFloat()
                val bv = (src.get(off + bOff).toInt() and 0xFF).toFloat()
                gray[gRow + wx] = 0.299f * rv + 0.587f * gv + 0.114f * bv
            }
        }

        val intLuma = FloatArray((workW + 1) * (workH + 1))
        val intGx = FloatArray((workW + 1) * (workH + 1))
        val intGy = FloatArray((workW + 1) * (workH + 1))

        for (y in 0 until workH) {
            var rowL = 0f
            var rowGx = 0f
            var rowGy = 0f
            val yPrev = max(0, y - 1)
            val yNext = min(workH - 1, y + 1)
            val prevIntRow = y * strideW
            val curIntRow = (y + 1) * strideW
            for (x in 0 until workW) {
                val xPrev = max(0, x - 1)
                val xNext = min(workW - 1, x + 1)
                val l = gray[y * workW + x]
                val gx = abs(gray[y * workW + xNext] - gray[y * workW + xPrev])
                val gy = abs(gray[yNext * workW + x] - gray[yPrev * workW + x])
                rowL += l
                rowGx += gx
                rowGy += gy
                intLuma[curIntRow + x + 1] = intLuma[prevIntRow + x + 1] + rowL
                intGx[curIntRow + x + 1] = intGx[prevIntRow + x + 1] + rowGx
                intGy[curIntRow + x + 1] = intGy[prevIntRow + x + 1] + rowGy
            }
        }

        fun boxMean(sat: FloatArray, x0: Int, y0: Int, x1: Int, y1: Int): Float {
            val cx0 = x0.coerceIn(0, workW - 1)
            val cy0 = y0.coerceIn(0, workH - 1)
            val cx1 = x1.coerceIn(cx0 + 1, workW)
            val cy1 = y1.coerceIn(cy0 + 1, workH)
            val sum = sat[cy1 * strideW + cx1] - sat[cy0 * strideW + cx1] - sat[cy1 * strideW + cx0] + sat[cy0 * strideW + cx0]
            return sum / ((cx1 - cx0) * (cy1 - cy0)).toFloat()
        }

        val sides = SCALE_FRACTIONS
            .map { (minDim * it).toInt() }
            .filter { it in effMinSize..minDim }
            .distinct()

        val tileMeans = FloatArray(64)
        val coarseCandidates = ArrayList<Pair<ScreenRect, Float>>(32)

        for (side in sides) {
            val stepPx = max(ds * 2, side / 16)
            val maxLeft = max(0, imgWidth - side)
            val maxTop = max(0, imgHeight - side)

            val xs = buildAxisPositions(maxLeft, stepPx)
            val ys = buildAxisPositions(maxTop, stepPx)
            val wSide = side.toFloat() / ds.toFloat()
            val wCell = wSide / 8.0f

            for (top in ys) {
                val wyBase = top.toFloat() / ds.toFloat()
                for (left in xs) {
                    val cand = ScreenRect(left, top, side, side)
                    if (SobelBoardSnapper.overlapsExcluded(cand, excludeRects)) continue
                    val wxBase = left.toFloat() / ds.toFloat()

                    // 64-tile inner luma via integral image
                    var evenSum = 0f
                    var oddSum = 0f
                    for (r in 0 until 8) {
                        val iy0 = (wyBase + (r + 0.16f) * wCell).toInt()
                        val iy1 = (wyBase + (r + 0.84f) * wCell).toInt().coerceAtLeast(iy0 + 1)
                        for (c in 0 until 8) {
                            val ix0 = (wxBase + (c + 0.16f) * wCell).toInt()
                            val ix1 = (wxBase + (c + 0.84f) * wCell).toInt().coerceAtLeast(ix0 + 1)
                            val m = boxMean(intLuma, ix0, iy0, ix1, iy1)
                            tileMeans[r * 8 + c] = m
                            if ((r + c) % 2 == 0) evenSum += m else oddSum += m
                        }
                    }

                    val meanEven = evenSum / 32f
                    val meanOdd = oddSum / 32f
                    val pol = if (meanEven >= meanOdd) 1f else -1f
                    var agreed = 0
                    var pairs = 0
                    for (r in 0 until 8) {
                        for (c in 0 until 8) {
                            val sign = if ((r + c) % 2 == 0) pol else -pol
                            val cur = tileMeans[r * 8 + c]
                            if (c < 7) {
                                pairs++
                                if ((cur - tileMeans[r * 8 + c + 1]) * sign >= 3.0f) agreed++
                            }
                            if (r < 7) {
                                pairs++
                                if ((cur - tileMeans[(r + 1) * 8 + c]) * sign >= 3.0f) agreed++
                            }
                        }
                    }
                    val parityFrac = agreed.toFloat() / pairs.toFloat()

                    var allVarSum = 0f
                    var midEvenSum = 0f
                    var midOddSum = 0f
                    var midVarSum = 0f
                    for (r in 2..5) {
                        for (c in 0 until 8) {
                            if ((r + c) % 2 == 0) midEvenSum += tileMeans[r * 8 + c] else midOddSum += tileMeans[r * 8 + c]
                        }
                    }
                    val midMeanEven = midEvenSum / 16f
                    val midMeanOdd = midOddSum / 16f
                    for (r in 0 until 8) {
                        for (c in 0 until 8) {
                            val clsMean = if ((r + c) % 2 == 0) meanEven else meanOdd
                            val d = tileMeans[r * 8 + c] - clsMean
                            allVarSum += d * d
                            if (r in 2..5) {
                                val midClsMean = if ((r + c) % 2 == 0) midMeanEven else midMeanOdd
                                val dm = tileMeans[r * 8 + c] - midClsMean
                                midVarSum += dm * dm
                            }
                        }
                    }
                    val withinStd = 0.65f * sqrt(allVarSum / 64f) + 0.35f * sqrt(midVarSum / 32f)
                    val contrast = (abs(meanEven - meanOdd) / (withinStd + 12f)).coerceIn(0f, 1f)
                    val tileFast = (0.68f * parityFrac + 0.32f * contrast - (withinStd / 56f).coerceIn(0f, 0.20f)).coerceIn(0f, 1f)

                    // Structural 7x7 internal border-line gradient comb via intGx / intGy
                    val gxBox0 = wxBase.toInt()
                    val gyBox0 = wyBase.toInt()
                    val gxBox1 = (wxBase + wSide).toInt().coerceAtLeast(gxBox0 + 1)
                    val gyBox1 = (wyBase + wSide).toInt().coerceAtLeast(gyBox0 + 1)
                    val halfStrip = max(1, (wCell * 0.12f).toInt())

                    var vLineEnergy = 0f
                    var hLineEnergy = 0f
                    for (k in 1..7) {
                        val vx = (wxBase + k * wCell).toInt()
                        vLineEnergy += boxMean(intGx, vx - halfStrip, gyBox0, vx + halfStrip + 1, gyBox1)
                        val hy = (wyBase + k * wCell).toInt()
                        hLineEnergy += boxMean(intGy, gxBox0, hy - halfStrip, gxBox1, hy + halfStrip + 1)
                    }
                    val avgLineGx = vLineEnergy / 7f
                    val avgLineGy = hLineEnergy / 7f
                    val bgGx = boxMean(intGx, gxBox0, gyBox0, gxBox1, gyBox1)
                    val bgGy = boxMean(intGy, gxBox0, gyBox0, gxBox1, gyBox1)
                    val combFast = (
                        0.5f * ((avgLineGx - bgGx) / (avgLineGx + bgGx + 3f)).coerceIn(0f, 1f) +
                            0.5f * ((avgLineGy - bgGy) / (avgLineGy + bgGy + 3f)).coerceIn(0f, 1f)
                        ).coerceIn(0f, 1f)

                    val fastScore = max(tileFast, 0.62f * tileFast + 0.38f * combFast)
                    if (fastScore >= 0.40f) {
                        coarseCandidates.add(cand to fastScore)
                    }
                }
            }
        }

        if (coarseCandidates.isEmpty()) return null

        // Keep top 8 distinct coarse finalists (NMS IoU < 0.50)
        val topFinalists = ArrayList<Pair<ScreenRect, Float>>(8)
        for ((rect, sc) in coarseCandidates.sortedByDescending { it.second }) {
            if (topFinalists.none { SobelBoardSnapper.boxIoU(it.first, rect) >= 0.50f }) {
                topFinalists.add(rect to sc)
                if (topFinalists.size >= 8) break
            }
        }

        var bestRect: ScreenRect? = null
        var bestScore = -1f
        var bestLowPieceConfHint = false
        var bestRead: NeuralBoardRead? = null
        var bestGridScore = 0f
        var bestFallbackRect: ScreenRect? = null
        var bestFallbackScore = -1f

        for ((candRect, _) in topFinalists) {
            // Coarse-to-fine coordinate & scale refinement
            val refinedCand = refineCandidateLocal(
                rgba = src,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                seed = candRect,
                minSize = effMinSize,
                maxSize = minDim,
                excludeRects = excludeRects,
                sourceIsBgr = sourceIsBgr,
            )

            val snapped = SobelBoardSnapper.snapSquareBoard(
                rgba = src,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                candidate = refinedCand,
                effMin = effMinSize,
                sourceIsBgr = sourceIsBgr,
            )
            val evalRect = if (SobelBoardSnapper.boxIoU(refinedCand, snapped) >= 0.65f &&
                !SobelBoardSnapper.overlapsExcluded(snapped, excludeRects)
            ) {
                SobelBoardSnapper.clampToImage(snapped, imgWidth, imgHeight)
            } else {
                refinedCand
            }

            val gridScore = scoreCheckerboard8x8(src, imgWidth, imgHeight, rowStride, pixelStride, evalRect, sourceIsBgr)
            if (gridScore < 0.45f) continue

            var totalScore = gridScore + 0.05f * (evalRect.width.toFloat() / minDim.toFloat())
            var acceptedRead: NeuralBoardRead? = null
            if (reader != null && reader.isReady()) {
                val read = runCatching {
                    reader.readBoard(
                        rgba = src,
                        imgWidth = imgWidth,
                        imgHeight = imgHeight,
                        rowStride = rowStride,
                        pixelStride = pixelStride,
                        cropRect = evalRect,
                        orientation = BoardOrientation.AUTO,
                        sourceIsBgr = sourceIsBgr,
                    )
                }.onFailure { err ->
                    runCatching { android.util.Log.e("ChessScreenAnalyzer", "CheckerboardFallbackLocator readBoard failed: ${err.message}", err) }
                }.getOrNull() ?: continue
                val validPl = FenValidator.validatePlacement(read.pieceChars).isValid &&
                    !FenifyBoardReader.isUpsideDownBoardPlacement(read.pieceChars)
                val nonEmptyPieces = read.pieceChars.count { it != null }
                val acceptable = validPl || (read.meanConfidence >= 0.55f && nonEmptyPieces in 2..36)
                if (!acceptable) {
                    if (gridScore >= 0.55f && gridScore > bestFallbackScore) {
                        bestFallbackScore = gridScore * 0.80f
                        bestFallbackRect = evalRect
                    }
                    continue
                }
                acceptedRead = read
                totalScore = gridScore * 0.45f +
                    read.meanConfidence * 0.35f +
                    (if (validPl) 0.15f else 0f) +
                    0.05f * (evalRect.width.toFloat() / minDim.toFloat())
            }

            if (totalScore > bestScore) {
                bestScore = totalScore
                bestRect = evalRect
                bestLowPieceConfHint = false
                bestRead = acceptedRead
                bestGridScore = gridScore
            }
        }

        if (bestRect == null && bestFallbackRect != null) {
            bestRect = bestFallbackRect
            bestScore = bestFallbackScore
            bestLowPieceConfHint = true
            bestRead = null
            bestGridScore = bestFallbackScore / 0.80f
        }

        val chosen = bestRect ?: return null
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0f
        return YoloDetectionResult(
            rect = chosen,
            score = bestScore.coerceIn(0f, 1f),
            latencyMs = elapsedMs,
            provider = "GridFallback",
            lowPieceConfidenceHint = bestLowPieceConfHint,
            initialRead = if (!bestLowPieceConfHint) bestRead else null,
            gridScore = bestGridScore,
        )
    }

    private fun buildAxisPositions(maxOffset: Int, step: Int): IntArray {
        if (maxOffset <= 0) return intArrayOf(0)
        val set = LinkedHashSet<Int>()
        var p = 0
        while (p <= maxOffset) {
            set.add(p)
            p += step
        }
        set.add(maxOffset / 2)
        set.add(maxOffset)
        return set.toIntArray()
    }

    private fun refineCandidateLocal(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        seed: ScreenRect,
        minSize: Int,
        maxSize: Int,
        excludeRects: List<ScreenRect>,
        sourceIsBgr: Boolean,
    ): ScreenRect {
        var best = seed
        var bestScore = scoreCheckerboard8x8(rgba, imgWidth, imgHeight, rowStride, pixelStride, best, sourceIsBgr)

        val steps = intArrayOf(max(8, seed.width / 24), 4, 2)
        for (step in steps) {
            var improved = true
            var guard = 0
            while (improved && guard < 4) {
                improved = false
                guard++
                val base = best
                val deltas = arrayOf(
                    ScreenRect(base.left - step, base.top, base.width, base.height),
                    ScreenRect(base.left + step, base.top, base.width, base.height),
                    ScreenRect(base.left, base.top - step, base.width, base.height),
                    ScreenRect(base.left, base.top + step, base.width, base.height),
                    ScreenRect(base.left, base.top, base.width + step, base.height + step),
                    ScreenRect(base.left, base.top, base.width - step, base.height - step),
                    ScreenRect(base.left - step / 2, base.top - step / 2, base.width + step, base.height + step),
                )
                for (cand in deltas) {
                    if (cand.left < 0 || cand.top < 0) continue
                    if (cand.right > imgWidth || cand.bottom > imgHeight) continue
                    if (cand.width < minSize || cand.width > maxSize) continue
                    if (SobelBoardSnapper.overlapsExcluded(cand, excludeRects)) continue
                    val sc = scoreCheckerboard8x8(rgba, imgWidth, imgHeight, rowStride, pixelStride, cand, sourceIsBgr)
                    if (sc > bestScore + 0.002f) {
                        bestScore = sc
                        best = cand
                        improved = true
                    }
                }
            }
        }
        return best
    }
}
