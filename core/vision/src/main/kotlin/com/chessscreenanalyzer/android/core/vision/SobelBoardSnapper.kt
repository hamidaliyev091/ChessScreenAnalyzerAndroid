package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Pure-Kotlin port of `src/vision/grid.py` Sobel 8x8 board snapping and exclude-rect overlap checks.
 */
object SobelBoardSnapper {
    fun clampToImage(rect: ScreenRect, imgWidth: Int, imgHeight: Int): ScreenRect {
        val safeW = imgWidth.coerceAtLeast(1)
        val safeH = imgHeight.coerceAtLeast(1)
        val l = rect.left.coerceIn(0, safeW - 1)
        val t = rect.top.coerceIn(0, safeH - 1)
        val r = rect.right.coerceIn(l + 1, safeW)
        val b = rect.bottom.coerceIn(t + 1, safeH)
        return ScreenRect(l, t, r - l, b - t)
    }

    fun boxIoU(a: ScreenRect, b: ScreenRect): Float {
        val ix1 = max(a.left, b.left)
        val iy1 = max(a.top, b.top)
        val ix2 = min(a.right, b.right)
        val iy2 = min(a.bottom, b.bottom)
        val inter = max(0, ix2 - ix1).toLong() * max(0, iy2 - iy1).toLong()
        if (inter <= 0L) return 0f
        val union = a.width.toLong() * a.height.toLong() + b.width.toLong() * b.height.toLong() - inter
        return if (union > 0L) inter.toFloat() / union.toFloat() else 0f
    }

    fun overlapsExcluded(rect: ScreenRect, excludeRects: List<ScreenRect>): Boolean {
        if (excludeRects.isEmpty()) return false
        if (rect.width <= 0 || rect.height <= 0) return true
        val cx = rect.left + rect.width * 0.5
        val cy = rect.top + rect.height * 0.5
        val area = rect.width.toDouble() * rect.height.toDouble()
        for (ex in excludeRects) {
            if (ex.width <= 0 || ex.height <= 0) continue
            if (cx in ex.left.toDouble()..ex.right.toDouble() &&
                cy in ex.top.toDouble()..ex.bottom.toDouble()
            ) {
                return true
            }
            val ix = max(0, min(rect.right, ex.right) - max(rect.left, ex.left))
            val iy = max(0, min(rect.bottom, ex.bottom) - max(rect.top, ex.top))
            if ((ix.toDouble() * iy.toDouble()) / area > 0.25) {
                return true
            }
        }
        return false
    }

    fun snapSquareBoard(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        candidate: ScreenRect,
        effMin: Int,
        sourceIsBgr: Boolean = false,
    ): ScreenRect {
        val safeCandidate = clampToImage(candidate, imgWidth, imgHeight)
        val fx = safeCandidate.left
        val fy = safeCandidate.top
        val fw = safeCandidate.width
        val fh = safeCandidate.height
        val pad = max(6, round(max(fw, fh) * 0.03).toInt())
        val sx0 = max(0, fx - pad)
        val sy0 = max(0, fy - pad)
        val sx1 = min(imgWidth, fx + fw + pad)
        val sy1 = min(imgHeight, fy + fh + pad)
        val swC = sx1 - sx0
        val shC = sy1 - sy0
        val edgeTol = max(8, (imgWidth * 0.045f).toInt())
        val touchesHorizontalEdges = fx <= edgeTol && (fx + fw) >= imgWidth - edgeTol

        if (touchesHorizontalEdges && imgWidth <= imgHeight && fw >= effMin && shC >= fw) {
            val side = fw.coerceAtMost(imgWidth)
            val pitch = side / 8.0
            val grayS = extractGrayCrop(rgba, rowStride, pixelStride, sx0, sy0, swC, shC, sourceIsBgr)
            val (_, syProf) = computeSobelAxisProfiles(grayS, swC, shC)
            val bestStart = combPeakStarts(syProf, pitch, topK = 1).firstOrNull()
            val rawTop = if (bestStart != null) sy0 + bestStart else fy + (fh - side) / 2
            val snappedLeft = fx.coerceIn(0, max(0, imgWidth - side))
            val snappedTop = rawTop.coerceIn(0, max(0, imgHeight - side))
            return clampToImage(ScreenRect(snappedLeft, snappedTop, side, side), imgWidth, imgHeight)
        }

        if (min(swC, shC) >= 64) {
            val grayS = extractGrayCrop(rgba, rowStride, pixelStride, sx0, sy0, swC, shC, sourceIsBgr)
            val (sxProf, syProf) = computeSobelAxisProfiles(grayS, swC, shC)
            val rx = fitAxisLines(sxProf, swC)
            val ry = fitAxisLines(syProf, shC)
            if (rx != null && ry != null) {
                val (x0, x1, px) = rx
                val (y0, y1, py) = ry
                val pxLen = x1 - x0
                val pyLen = y1 - y0
                if (min(pxLen, pyLen) >= effMin * 0.9f) {
                    if (abs(pxLen - pyLen) <= 4.0f) {
                        val w = min(imgWidth, round(pxLen).toInt() + 1)
                        val h = min(imgHeight, round(pyLen).toInt() + 1)
                        val l = (sx0 + round(x0).toInt()).coerceIn(0, max(0, imgWidth - w))
                        val t = (sy0 + round(y0).toInt()).coerceIn(0, max(0, imgHeight - h))
                        return clampToImage(ScreenRect(l, t, w, h), imgWidth, imgHeight)
                    }
                    if (px >= py) {
                        val pitch = pxLen / 8.0
                        val side = min(round(8.0 * pitch).toInt(), min(imgWidth, imgHeight))
                        val starts = combPeakStarts(syProf, pitch, topK = 1)
                        val ny0 = starts.firstOrNull() ?: round(
                            max(0.0, min((shC - side).toDouble(), y0 + 0.5 * (pyLen - side))),
                        ).toInt()
                        val l = (sx0 + round(x0).toInt()).coerceIn(0, max(0, imgWidth - side))
                        val t = (sy0 + ny0).coerceIn(0, max(0, imgHeight - side))
                        return clampToImage(ScreenRect(l, t, side, side), imgWidth, imgHeight)
                    } else {
                        val pitch = pyLen / 8.0
                        val side = min(round(8.0 * pitch).toInt(), min(imgWidth, imgHeight))
                        val starts = combPeakStarts(sxProf, pitch, topK = 1)
                        val nx0 = starts.firstOrNull() ?: round(
                            max(0.0, min((swC - side).toDouble(), x0 + 0.5 * (pxLen - side))),
                        ).toInt()
                        val l = (sx0 + nx0).coerceIn(0, max(0, imgWidth - side))
                        val t = (sy0 + round(y0).toInt()).coerceIn(0, max(0, imgHeight - side))
                        return clampToImage(ScreenRect(l, t, side, side), imgWidth, imgHeight)
                    }
                }
            }
        }

        val diff = abs(fw - fh)
        if (diff in 5..max(8, round(0.08 * min(fw, fh)).toInt())) {
            val side = min(fw, fh)
            val pitch = side / 8.0
            val grayC = extractGrayCrop(rgba, rowStride, pixelStride, fx, fy, fw, fh, sourceIsBgr)
            val (sxProf, syProf) = computeSobelAxisProfiles(grayC, fw, fh)
            return if (fw > fh) {
                val starts = combPeakStarts(sxProf, pitch, topK = 1)
                val nx = starts.firstOrNull() ?: ((fw - side) / 2)
                clampToImage(ScreenRect(fx + nx, fy, side, side), imgWidth, imgHeight)
            } else {
                val starts = combPeakStarts(syProf, pitch, topK = 1)
                val ny = starts.firstOrNull() ?: ((fh - side) / 2)
                clampToImage(ScreenRect(fx, fy + ny, side, side), imgWidth, imgHeight)
            }
        }
        return clampToImage(candidate, imgWidth, imgHeight)
    }

    internal fun extractGrayCrop(
        rgba: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        x0: Int,
        y0: Int,
        w: Int,
        h: Int,
        sourceIsBgr: Boolean,
    ): FloatArray {
        val src = if (rgba.position() != 0) rgba.slice() else rgba
        val rOff = if (sourceIsBgr) 2 else 0
        val gOff = 1
        val bOff = if (sourceIsBgr) 0 else 2
        val gray = FloatArray(w * h)
        var dst = 0
        for (y in 0 until h) {
            val rowBase = (y0 + y) * rowStride + x0 * pixelStride
            for (x in 0 until w) {
                val off = rowBase + x * pixelStride
                val r = (src.get(off + rOff).toInt() and 0xFF).toFloat()
                val g = (src.get(off + gOff).toInt() and 0xFF).toFloat()
                val b = (src.get(off + bOff).toInt() and 0xFF).toFloat()
                gray[dst++] = 0.299f * r + 0.587f * g + 0.114f * b
            }
        }
        return gray
    }

    internal fun computeSobelAxisProfiles(
        gray: FloatArray,
        w: Int,
        h: Int,
    ): Pair<FloatArray, FloatArray> {
        val sxProf = FloatArray(w)
        val syProf = FloatArray(h)

        fun at(x: Int, y: Int): Float {
            val cx = x.coerceIn(0, w - 1)
            val cy = y.coerceIn(0, h - 1)
            return gray[cy * w + cx]
        }

        for (y in 0 until h) {
            var rowSySum = 0f
            for (x in 0 until w) {
                val tl = at(x - 1, y - 1)
                val tc = at(x, y - 1)
                val tr = at(x + 1, y - 1)
                val ml = at(x - 1, y)
                val mr = at(x + 1, y)
                val bl = at(x - 1, y + 1)
                val bc = at(x, y + 1)
                val br = at(x + 1, y + 1)

                val gx = abs((tr + 2f * mr + br) - (tl + 2f * ml + bl))
                val gy = abs((bl + 2f * bc + br) - (tl + 2f * tc + tr))
                sxProf[x] += gx
                rowSySum += gy
            }
            syProf[y] = rowSySum / w.toFloat()
        }
        val invH = 1f / h.toFloat()
        for (x in 0 until w) {
            sxProf[x] *= invH
        }
        return sxProf to syProf
    }

    internal fun fitAxisLines(profile: FloatArray, length: Int): Triple<Float, Float, Float>? {
        if (length < 64 || profile.size != length) return null
        var med = median(profile)
        if (med <= 1e-5f) {
            med = (profile.sum() / profile.size) * 0.5f + 1e-5f
        }

        val estStep = length / 8.0
        val win = max(4, round(estStep * 0.42).toInt())
        val peaks = IntArray(7)
        for (k in 1..7) {
            val center = round(k * estStep).toInt()
            val lo = max(1, center - win)
            val hi = min(length - 1, center + win + 1)
            if (hi <= lo) return null
            var bestIdx = lo
            var bestVal = profile[lo]
            for (i in lo + 1 until hi) {
                if (profile[i] > bestVal) {
                    bestVal = profile[i]
                    bestIdx = i
                }
            }
            peaks[k - 1] = bestIdx
        }

        val diffs = FloatArray(6)
        for (i in 0 until 6) {
            val d = peaks[i + 1] - peaks[i]
            if (d <= 4) return null
            diffs[i] = d.toFloat()
        }
        var step = median(diffs).toDouble()
        if (step < length * 0.08 || step > length * 0.16) return null

        val x0Candidates = FloatArray(7) { k -> (peaks[k] - (k + 1) * step).toFloat() }
        val x0Est = median(x0Candidates).toDouble()

        val refined = IntArray(7)
        val refinedVals = FloatArray(7)
        val snapWin = max(2, round(step * 0.08).toInt())
        for (k in 1..7) {
            val pred = round(x0Est + k * step).toInt()
            val lo = max(0, pred - snapWin)
            val hi = min(length, pred + snapWin + 1)
            if (hi <= lo) return null
            var bestIdx = lo
            var bestVal = profile[lo]
            for (i in lo + 1 until hi) {
                if (profile[i] > bestVal) {
                    bestVal = profile[i]
                    bestIdx = i
                }
            }
            refined[k - 1] = bestIdx
            refinedVals[k - 1] = bestVal
        }

        val refinedDiffs = FloatArray(6) { i -> (refined[i + 1] - refined[i]).toFloat() }
        step = median(refinedDiffs).toDouble()
        var maxDev = 0.0
        for (d in refinedDiffs) {
            val dev = abs(d - step)
            if (dev > maxDev) maxDev = dev
        }
        if (maxDev > max(4.0, step * 0.09)) return null

        val prominence = (refinedVals.sum() / 7f) / max(med, 1e-5f)
        if (prominence < 1.35f) return null

        val x0Fit = median(FloatArray(7) { k -> (refined[k] - (k + 1) * step).toFloat() }).toDouble()
        val outerStart = max(0.0, x0Fit)
        val outerEnd = min((length - 1).toDouble(), x0Fit + 8.0 * step)
        if (outerEnd - outerStart < length * 0.70) return null

        return Triple(outerStart.toFloat(), outerEnd.toFloat(), prominence)
    }

    internal fun combPeakStarts(profile: FloatArray, step: Double, topK: Int = 3): List<Int> {
        val length = profile.size
        val size = round(8.0 * step).toInt()
        val maxStart = length - size
        if (maxStart <= 0 || size < 64) return emptyList()

        val lineOffs = IntArray(7) { k -> round((k + 1) * step).toInt() }
        val midOffs = IntArray(8) { k -> round((k + 0.5) * step).toInt() }

        val scores = FloatArray(maxStart)
        for (s in 0 until maxStart) {
            var lineSum = 0f
            for (o in lineOffs) lineSum += profile[s + o]
            var midSum = 0f
            for (o in midOffs) midSum += profile[s + o]
            scores[s] = lineSum - 0.35f * midSum
        }

        val order = (0 until maxStart).sortedByDescending { scores[it] }
        val minSep = max(16, round(step * 2.0).toInt())
        val picked = ArrayList<Int>(topK)
        for (s in order) {
            if (scores[s] <= 0f) break
            if (picked.all { abs(s - it) >= minSep }) {
                picked.add(s)
                if (picked.size >= topK) break
            }
        }
        return picked
    }

    private fun median(values: FloatArray): Float {
        if (values.isEmpty()) return 0f
        val copy = values.copyOf()
        copy.sort()
        val mid = copy.size / 2
        return if (copy.size % 2 == 1) copy[mid] else (copy[mid - 1] + copy[mid]) * 0.5f
    }
}
