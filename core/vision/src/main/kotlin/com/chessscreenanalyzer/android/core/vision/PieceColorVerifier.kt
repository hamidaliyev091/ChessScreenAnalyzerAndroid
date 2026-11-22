package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class ColorVerificationResult(
    val correctedPieces: List<Char?>,
    val correctedScreenPieces: List<Char?>,
    val ambiguousSquares: Set<Int>,
    val whiteClusterLuma: Float,
    val blackClusterLuma: Float,
)

/**
 * Whole-board piece color verifier that cancels per-square highlight/tile color via the outer
 * square border ring, computes robust 40th-percentile foreground interior luminance, estimates
 * dynamic White vs. Black piece luma clusters on the current frame, and corrects color inversions
 * (such as Chess.com Neo charcoal Black Queens `q` misread as `Q`).
 */
object PieceColorVerifier {

    private val BORDER_US = floatArrayOf(0.08f, 0.25f, 0.50f, 0.75f, 0.92f)
    private val INTERIOR_COORDS = floatArrayOf(0.24f, 0.31f, 0.38f, 0.45f, 0.52f, 0.59f, 0.66f, 0.74f)

    fun verifyAndCorrect(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropRect: ScreenRect,
        pieceChars: List<Char?>,
        squareConfidences: List<Float>,
        squareProbs64x13: Array<FloatArray>,
        resolvedOrientation: BoardOrientation,
        sourceIsBgr: Boolean = false,
    ): ColorVerificationResult {
        val rawScreen = toScreenPieces(pieceChars, resolvedOrientation)
        if (pieceChars.size != 64 ||
            imgWidth <= 0 ||
            imgHeight <= 0 ||
            pixelStride < 3 ||
            cropRect.width < 32 ||
            cropRect.height < 32
        ) {
            return ColorVerificationResult(
                correctedPieces = pieceChars,
                correctedScreenPieces = rawScreen,
                ambiguousSquares = emptySet(),
                whiteClusterLuma = 0f,
                blackClusterLuma = 0f,
            )
        }

        val src = if (rgba.position() != 0) rgba.slice() else rgba
        val rOff = if (sourceIsBgr) 2 else 0
        val gOff = 1
        val bOff = if (sourceIsBgr) 0 else 2
        val safeCrop = SobelBoardSnapper.clampToImage(cropRect, imgWidth, imgHeight)
        val cellW = safeCrop.width / 8.0f
        val cellH = safeCrop.height / 8.0f

        val fgLumas = FloatArray(64) { Float.NaN }
        val brightNeutralWhiteFracs = FloatArray(64)
        val darkBodyFracs = FloatArray(64)
        val validContrast = BooleanArray(64)
        val occupiedIndices = ArrayList<Int>(32)

        for (fenIdx in 0 until 64) {
            val ch = pieceChars[fenIdx] ?: continue
            occupiedIndices.add(fenIdx)
            val fenR = fenIdx / 8
            val fenC = fenIdx % 8
            val screenR = if (resolvedOrientation == BoardOrientation.BLACK_BOTTOM) 7 - fenR else fenR
            val screenC = if (resolvedOrientation == BoardOrientation.BLACK_BOTTOM) 7 - fenC else fenC

            val sx0 = safeCrop.left + screenC * cellW
            val sy0 = safeCrop.top + screenR * cellH

            val borderRs = FloatArray(24)
            val borderGs = FloatArray(24)
            val borderBs = FloatArray(24)
            var bCnt = 0

            for (u in BORDER_US) {
                for (v in BORDER_US) {
                    val onEdge = u <= 0.16f || u >= 0.84f || v <= 0.16f || v >= 0.84f
                    if (!onEdge) continue
                    // Skip top-left and bottom-right corner label zones
                    if ((u < 0.24f && v < 0.24f) || (u > 0.76f && v > 0.76f)) continue
                    val px = (sx0 + u * cellW).toInt().coerceIn(0, imgWidth - 1)
                    val py = (sy0 + v * cellH).toInt().coerceIn(0, imgHeight - 1)
                    val off = py * rowStride + px * pixelStride
                    if (off + 2 >= src.capacity()) continue
                    borderRs[bCnt] = (src.get(off + rOff).toInt() and 0xFF).toFloat()
                    borderGs[bCnt] = (src.get(off + gOff).toInt() and 0xFF).toFloat()
                    borderBs[bCnt] = (src.get(off + bOff).toInt() and 0xFF).toFloat()
                    bCnt++
                }
            }
            if (bCnt == 0) continue

            val bgR = medianOfPrefix(borderRs, bCnt)
            val bgG = medianOfPrefix(borderGs, bCnt)
            val bgB = medianOfPrefix(borderBs, bCnt)
            val bgLuma = 0.299f * bgR + 0.587f * bgG + 0.114f * bgB

            val fgCandidates = FloatArray(64)
            val allDists = FloatArray(64)
            val allLumas = FloatArray(64)
            var fgCount = 0
            var fgDarkCount = 0
            var brightWhiteCount = 0
            var totalCount = 0
            var maxDist = 0f

            for (v in INTERIOR_COORDS) {
                val py = (sy0 + v * cellH).toInt().coerceIn(0, imgHeight - 1)
                val rowBase = py * rowStride
                for (u in INTERIOR_COORDS) {
                    val px = (sx0 + u * cellW).toInt().coerceIn(0, imgWidth - 1)
                    val off = rowBase + px * pixelStride
                    if (off + 2 >= src.capacity()) continue
                    val rv = (src.get(off + rOff).toInt() and 0xFF).toFloat()
                    val gv = (src.get(off + gOff).toInt() and 0xFF).toFloat()
                    val bv = (src.get(off + bOff).toInt() and 0xFF).toFloat()
                    val dist = abs(rv - bgR) + abs(gv - bgG) + abs(bv - bgB)
                    val luma = 0.299f * rv + 0.587f * gv + 0.114f * bv
                    val chroma = max(rv, max(gv, bv)) - min(rv, min(gv, bv))
                    if (dist > maxDist) maxDist = dist
                    allDists[totalCount] = dist
                    allLumas[totalCount] = luma
                    totalCount++

                    val isBrightWhiteFill = luma >= 188f &&
                        chroma <= 48f &&
                        (bgLuma < 175f || dist >= 18f || luma > bgLuma + 4f)
                    if (isBrightWhiteFill) {
                        brightWhiteCount++
                    }

                    val includeFg = dist >= 28f ||
                        isBrightWhiteFill ||
                        (bgLuma >= 140f && luma <= 115f)
                    if (includeFg) {
                        fgCandidates[fgCount++] = luma
                        if (luma <= 115f) {
                            fgDarkCount++
                        }
                    }
                }
            }

            if (totalCount == 0 || maxDist < 21f) continue

            val brightWhiteFrac = brightWhiteCount.toFloat() / totalCount.toFloat()
            val darkFrac: Float
            val p65Luma = if (fgCount >= 6) {
                fgCandidates.sort(0, fgCount)
                val p65 = (fgCount * 0.65f).toInt().coerceIn(0, fgCount - 1)
                darkFrac = fgDarkCount.toFloat() / fgCount.toFloat()
                fgCandidates[p65]
            } else {
                // Take top 25% highest-distance interior pixels
                val topN = max(2, totalCount / 4)
                val indices = (0 until totalCount).sortedByDescending { allDists[it] }
                val topLumas = FloatArray(topN) { i -> allLumas[indices[i]] }
                topLumas.sort()
                val p65 = (topN * 0.65f).toInt().coerceIn(0, topN - 1)
                darkFrac = topLumas.count { it <= 115f }.toFloat() / topN.toFloat()
                topLumas[p65]
            }

            fgLumas[fenIdx] = p65Luma
            brightNeutralWhiteFracs[fenIdx] = brightWhiteFrac
            darkBodyFracs[fenIdx] = darkFrac
            validContrast[fenIdx] = true
        }

        val contrastedIndices = occupiedIndices.filter { validContrast[it] }
        if (contrastedIndices.size < 2) {
            return ColorVerificationResult(
                correctedPieces = pieceChars,
                correctedScreenPieces = rawScreen,
                ambiguousSquares = emptySet(),
                whiteClusterLuma = 0f,
                blackClusterLuma = 0f,
            )
        }

        var minFg = Float.POSITIVE_INFINITY
        var maxFg = Float.NEGATIVE_INFINITY
        for (idx in contrastedIndices) {
            val l = fgLumas[idx]
            if (l < minFg) minFg = l
            if (l > maxFg) maxFg = l
        }
        if (maxFg - minFg < 45f) {
            return ColorVerificationResult(
                correctedPieces = pieceChars,
                correctedScreenPieces = rawScreen,
                ambiguousSquares = emptySet(),
                whiteClusterLuma = 0f,
                blackClusterLuma = 0f,
            )
        }

        // Dynamic White / Black cluster estimation seeded from confident non-Q/K anchors, refined via 1D 2-means
        var whiteSum = 0f
        var whiteCnt = 0
        var blackSum = 0f
        var blackCnt = 0
        for (idx in contrastedIndices) {
            val ch = pieceChars[idx] ?: continue
            val conf = squareConfidences.getOrElse(idx) { 0f }
            val lower = ch.lowercaseChar()
            if (lower != 'q' && lower != 'k' && conf >= 0.78f) {
                if (ch.isUpperCase()) {
                    whiteSum += fgLumas[idx]
                    whiteCnt++
                } else {
                    blackSum += fgLumas[idx]
                    blackCnt++
                }
            }
        }

        var blackCluster = if (blackCnt > 0) blackSum / blackCnt else minFg
        var whiteCluster = if (whiteCnt > 0) whiteSum / whiteCnt else maxFg
        if (whiteCluster - blackCluster < 45f) {
            blackCluster = minFg
            whiteCluster = maxFg
        }

        // 4 iterations of 1D 2-means refinement
        for (iter in 0 until 4) {
            var bSum = 0f
            var bN = 0
            var wSum = 0f
            var wN = 0
            for (idx in contrastedIndices) {
                val l = fgLumas[idx]
                if (abs(l - blackCluster) <= abs(l - whiteCluster)) {
                    bSum += l
                    bN++
                } else {
                    wSum += l
                    wN++
                }
            }
            if (bN > 0) blackCluster = bSum / bN
            if (wN > 0) whiteCluster = wSum / wN
        }

        val span = whiteCluster - blackCluster
        if (span < 45f) {
            return ColorVerificationResult(
                correctedPieces = pieceChars,
                correctedScreenPieces = rawScreen,
                ambiguousSquares = emptySet(),
                whiteClusterLuma = whiteCluster,
                blackClusterLuma = blackCluster,
            )
        }

        val midLuma = 0.5f * (whiteCluster + blackCluster)
        val whiteKingCount = pieceChars.count { it == 'K' }
        val blackKingCount = pieceChars.count { it == 'k' }

        val corrected = pieceChars.toMutableList()
        val ambiguous = LinkedHashSet<Int>()

        for (idx in occupiedIndices) {
            val ch = pieceChars[idx] ?: continue
            val oppChar = flipCase(ch)
            val oppCls = FenifyBoardReader.READER_CLASSES.indexOf(oppChar)
            val oppProb = if (idx < squareProbs64x13.size && oppCls in 0 until 13) {
                squareProbs64x13[idx][oppCls]
            } else {
                0f
            }

            val isKing = ch == 'K' || ch == 'k'
            val allowKingFlip = isKing && ((ch == 'K' && whiteKingCount > 1) || (ch == 'k' && blackKingCount > 1))

            if (validContrast[idx]) {
                val p65Luma = fgLumas[idx]
                val brightFrac = brightNeutralWhiteFracs[idx]
                val darkFrac = darkBodyFracs[idx]
                val shouldFlipToBlack = ch.isUpperCase() &&
                    (!isKing || allowKingFlip) &&
                    p65Luma <= blackCluster + 0.28f * span &&
                    p65Luma <= 118f &&
                    darkFrac >= 0.45f &&
                    brightFrac < 0.14f
                val shouldFlipToWhite = ch.isLowerCase() &&
                    (!isKing || allowKingFlip) &&
                    p65Luma >= whiteCluster - 0.28f * span &&
                    p65Luma >= 182f &&
                    brightFrac >= 0.26f &&
                    darkFrac < 0.36f

                if (shouldFlipToBlack) {
                    corrected[idx] = ch.lowercaseChar()
                    ambiguous.add(idx)
                } else if (shouldFlipToWhite) {
                    corrected[idx] = ch.uppercaseChar()
                    ambiguous.add(idx)
                }

                if (abs(p65Luma - midLuma) <= 0.22f * span || oppProb >= 0.04f || ch == 'Q' || ch == 'q') {
                    ambiguous.add(idx)
                }
            } else if (oppProb >= 0.04f || ch == 'Q' || ch == 'q') {
                ambiguous.add(idx)
            }
        }

        // Guard against invalid pawn ranks or broken king counts caused by a flip
        if (!FenValidator.validatePlacement(corrected).isValid) {
            for (idx in ambiguous) {
                if (corrected[idx] != pieceChars[idx]) {
                    val saved = corrected[idx]
                    corrected[idx] = pieceChars[idx]
                    if (FenValidator.validatePlacement(corrected).isValid) {
                        break
                    }
                    corrected[idx] = saved
                }
            }
            if (!FenValidator.validatePlacement(corrected).isValid && FenValidator.validatePlacement(pieceChars).isValid) {
                for (i in 0 until 64) {
                    corrected[i] = pieceChars[i]
                }
            }
        }

        return ColorVerificationResult(
            correctedPieces = corrected,
            correctedScreenPieces = toScreenPieces(corrected, resolvedOrientation),
            ambiguousSquares = ambiguous,
            whiteClusterLuma = whiteCluster,
            blackClusterLuma = blackCluster,
        )
    }

    fun flipCase(ch: Char): Char = if (ch.isUpperCase()) ch.lowercaseChar() else ch.uppercaseChar()

    private fun toScreenPieces(pieceChars: List<Char?>, orientation: BoardOrientation): List<Char?> {
        if (pieceChars.size != 64) return pieceChars
        return if (orientation == BoardOrientation.BLACK_BOTTOM) {
            List(64) { i -> pieceChars[(7 - i / 8) * 8 + (7 - i % 8)] }
        } else {
            pieceChars.toList()
        }
    }

    private fun medianOfPrefix(arr: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        val copy = arr.copyOf(count)
        copy.sort()
        val mid = count / 2
        return if (count % 2 == 1) copy[mid] else 0.5f * (copy[mid - 1] + copy[mid])
    }
}
