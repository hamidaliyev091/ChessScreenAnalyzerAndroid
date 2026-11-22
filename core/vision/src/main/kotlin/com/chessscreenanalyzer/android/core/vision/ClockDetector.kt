package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.model.ClockSnapshot
import com.chessscreenanalyzer.android.core.model.ClockTurnState
import com.chessscreenanalyzer.android.core.model.GameOverReason
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class ClockPolarity {
    LIGHT_ON_DARK,
    DARK_ON_LIGHT,
}

/**
 * Pure-Kotlin, zero-native-dependency on-device chess clock & turn detector.
 *
 * Layer 1 (< 1 ms): Measures ticking delta across a rolling 1.5 s window and compares
 * active vs. inactive pill background highlight/saturation between top (opponent) and
 * bottom (player) clock bands relative to the locked `boardRect`.
 *
 * Layer 2: Segments digital clock characters (`0-9`, `:`, `.`) via dual-polarity adaptive
 * contrast binarization and `8x12` template matching to parse `MM:SS` / `SS.d` remaining time.
 */
class ClockDetector(
    private val tickWindowMs: Long = 1500L,
) {
    private data class BandReading(
        val timeMs: Long?,
        val formatted: String?,
        val bgLuma: Float,
        val greenExcess: Float,
        val redExcess: Float,
        val polarity: ClockPolarity,
        val signature: IntArray?,
        val score: Float,
    )

    private data class HistorySample(
        val timestampMs: Long,
        val topTimeMs: Long?,
        val bottomTimeMs: Long?,
        val topSig: IntArray?,
        val bottomSig: IntArray?,
    )

    private val history = ArrayDeque<HistorySample>(16)
    private var consecutiveSelfZeroFrames: Int = 0
    private var consecutiveOpponentZeroFrames: Int = 0

    var lastDiagnosticMessage: String = ""
        private set

    @Synchronized
    fun reset() {
        history.clear()
        resetZeroCounters()
        lastDiagnosticMessage = ""
    }

    private fun resetZeroCounters() {
        consecutiveSelfZeroFrames = 0
        consecutiveOpponentZeroFrames = 0
    }

    @Synchronized
    fun detect(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        boardRect: ScreenRect,
        sourceIsBgr: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): ClockSnapshot {
        if (imgWidth <= 0 || imgHeight <= 0 || pixelStride < 3 || !boardRect.isValid) {
            resetZeroCounters()
            lastDiagnosticMessage = "topRaw=— botRaw=— topPol=— botPol=— myMs=null oppMs=null turn=UNKNOWN flag=NONE"
            return ClockSnapshot()
        }

        val bandHeight = (boardRect.height * 0.16f).toInt().coerceAtLeast(16)
        val topY0 = (boardRect.top - bandHeight).coerceIn(0, imgHeight)
        val topY1 = boardRect.top.coerceIn(0, imgHeight)
        val botY0 = boardRect.bottom.coerceIn(0, imgHeight)
        val botY1 = (boardRect.bottom + bandHeight).coerceIn(0, imgHeight)
        val x0 = boardRect.left.coerceIn(0, imgWidth)
        val x1 = boardRect.right.coerceIn(0, imgWidth)

        if (x1 - x0 < 32 || (topY1 - topY0) < 14 || (botY1 - botY0) < 14) {
            resetZeroCounters()
            lastDiagnosticMessage = "topRaw=— botRaw=— topPol=— botPol=— myMs=null oppMs=null turn=UNKNOWN flag=NONE"
            return ClockSnapshot()
        }

        val topReading = readClockBand(rgba, rowStride, pixelStride, x0, topY0, x1, topY1, sourceIsBgr)
        val bottomReading = readClockBand(rgba, rowStride, pixelStride, x0, botY0, x1, botY1, sourceIsBgr)

        // Require both opponent and player clocks so untimed bot games never trigger false clock states
        if (topReading == null || bottomReading == null) {
            resetZeroCounters()
            lastDiagnosticMessage = "topRaw=${topReading?.formatted ?: "—"} botRaw=${bottomReading?.formatted ?: "—"} topPol=${topReading?.polarity ?: "—"} botPol=${bottomReading?.polarity ?: "—"} myMs=null oppMs=null turn=UNKNOWN flag=NONE"
            return ClockSnapshot()
        }

        val myTimeMs = bottomReading.timeMs
        val oppTimeMs = topReading.timeMs
        if (myTimeMs == 0L && oppTimeMs != null && oppTimeMs > 0L) {
            consecutiveSelfZeroFrames++
            consecutiveOpponentZeroFrames = 0
        } else if (oppTimeMs == 0L && myTimeMs != null && myTimeMs > 0L) {
            consecutiveOpponentZeroFrames++
            consecutiveSelfZeroFrames = 0
        } else {
            resetZeroCounters()
        }

        val confirmedFlagReason = when {
            consecutiveSelfZeroFrames >= 2 -> GameOverReason.FLAGGED_SELF
            consecutiveOpponentZeroFrames >= 2 -> GameOverReason.FLAGGED_OPPONENT
            else -> GameOverReason.NONE
        }

        // Prune expired rolling-window samples
        while (history.isNotEmpty() && nowMs - history.first().timestampMs > tickWindowMs) {
            history.removeFirst()
        }

        val tickCue = evaluateTickingCue(
            topTimeMs = oppTimeMs,
            bottomTimeMs = myTimeMs,
            topSig = topReading.signature,
            bottomSig = bottomReading.signature,
        )
        val highlightCue = evaluateHighlightCue(topReading, bottomReading)

        val turnState = when {
            tickCue != ClockTurnState.UNKNOWN -> tickCue
            else -> highlightCue
        }

        history.addLast(
            HistorySample(
                timestampMs = nowMs,
                topTimeMs = oppTimeMs,
                bottomTimeMs = myTimeMs,
                topSig = topReading.signature,
                bottomSig = bottomReading.signature,
            ),
        )

        lastDiagnosticMessage = "topRaw=${topReading.formatted ?: "—"} botRaw=${bottomReading.formatted ?: "—"} topPol=${topReading.polarity} botPol=${bottomReading.polarity} myMs=$myTimeMs oppMs=$oppTimeMs turn=$turnState flag=$confirmedFlagReason"

        return ClockSnapshot(
            myTimeMs = myTimeMs,
            opponentTimeMs = oppTimeMs,
            turnState = turnState,
            myFormatted = bottomReading.formatted,
            opponentFormatted = topReading.formatted,
            confirmedFlagReason = confirmedFlagReason,
        )
    }

    private fun evaluateTickingCue(
        topTimeMs: Long?,
        bottomTimeMs: Long?,
        topSig: IntArray?,
        bottomSig: IntArray?,
    ): ClockTurnState {
        if (history.isEmpty()) return ClockTurnState.UNKNOWN

        var topTicked = false
        var bottomTicked = false
        for (sample in history) {
            if (topTimeMs != null && sample.topTimeMs != null && topTimeMs < sample.topTimeMs) {
                topTicked = true
            }
            if (bottomTimeMs != null && sample.bottomTimeMs != null && bottomTimeMs < sample.bottomTimeMs) {
                bottomTicked = true
            }
            if (!topTicked && topSig != null && sample.topSig != null &&
                signatureChanged(topSig, sample.topSig)
            ) {
                topTicked = true
            }
            if (!bottomTicked && bottomSig != null && sample.bottomSig != null &&
                signatureChanged(bottomSig, sample.bottomSig)
            ) {
                bottomTicked = true
            }
        }
        return when {
            bottomTicked && !topTicked -> ClockTurnState.MY_CLOCK_ACTIVE
            topTicked && !bottomTicked -> ClockTurnState.OPPONENT_CLOCK_ACTIVE
            else -> ClockTurnState.UNKNOWN
        }
    }

    private fun evaluateHighlightCue(
        top: BandReading?,
        bottom: BandReading?,
    ): ClockTurnState {
        if (top == null || bottom == null) return ClockTurnState.UNKNOWN
        // Lichess active green clock box vs inactive neutral box
        val greenDelta = bottom.greenExcess - top.greenExcess
        if (greenDelta >= 12f) return ClockTurnState.MY_CLOCK_ACTIVE
        if (greenDelta <= -12f) return ClockTurnState.OPPONENT_CLOCK_ACTIVE

        // Flagged / low-time maroon pill vs neutral dark box
        val redDelta = bottom.redExcess - top.redExcess
        if (redDelta >= 14f) return ClockTurnState.MY_CLOCK_ACTIVE
        if (redDelta <= -14f) return ClockTurnState.OPPONENT_CLOCK_ACTIVE

        // Chess.com active bright/high-contrast pill vs dimmed inactive pill
        val lumaDelta = bottom.bgLuma - top.bgLuma
        if (lumaDelta >= 24f) return ClockTurnState.MY_CLOCK_ACTIVE
        if (lumaDelta <= -24f) return ClockTurnState.OPPONENT_CLOCK_ACTIVE

        return ClockTurnState.UNKNOWN
    }

    private fun signatureChanged(a: IntArray, b: IntArray): Boolean {
        if (a.size != b.size) return false
        var changed = 0
        for (i in a.indices) {
            if (abs(a[i] - b[i]) >= 32) {
                changed++
            }
        }
        return changed >= (a.size / 12).coerceAtLeast(3)
    }

    private fun readClockBand(
        rgba: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        sourceIsBgr: Boolean,
    ): BandReading? {
        val bandW = x1 - x0
        val bandH = y1 - y0
        val activeCol = BooleanArray(bandW)
        val colStepY = if (bandH > 96) 2 else 1

        // Find columns with sharp vertical luminance transitions (digit strokes inside pill)
        val scanYStart = y0 + (bandH / 8)
        val scanYEnd = y1 - (bandH / 8)
        for (dx in 0 until bandW) {
            val x = x0 + dx
            var minL = 255
            var maxL = 0
            var y = scanYStart
            while (y < scanYEnd) {
                val off = y * rowStride + x * pixelStride
                val r = rgba.get(off + if (sourceIsBgr) 2 else 0).toInt() and 0xFF
                val g = rgba.get(off + 1).toInt() and 0xFF
                val b = rgba.get(off + if (sourceIsBgr) 0 else 2).toInt() and 0xFF
                val luma = (77 * r + 150 * g + 29 * b) ushr 8
                if (luma < minL) minL = luma
                if (luma > maxL) maxL = luma
                y += colStepY
            }
            if (maxL - minL >= 32) {
                activeCol[dx] = true
            }
        }

        // Group adjacent active columns into candidate clock clusters
        val clusters = ArrayList<Pair<Int, Int>>(4)
        val maxGap = max(8, (bandH * 0.25f).toInt())
        var cStart = -1
        var lastTrue = -1
        for (dx in 0 until bandW) {
            if (activeCol[dx]) {
                if (cStart < 0) cStart = dx
                lastTrue = dx
            } else if (cStart >= 0 && (dx - lastTrue) > maxGap) {
                clusters.add(cStart to lastTrue)
                cStart = -1
            }
        }
        if (cStart >= 0) {
            clusters.add(cStart to lastTrue)
        }

        var best: BandReading? = null
        for ((relStart, relEnd) in clusters) {
            val cw = relEnd - relStart + 1
            if (cw < 16 || cw > (bandW * 0.72f).toInt()) continue
            val cand = parseCluster(
                rgba = rgba,
                rowStride = rowStride,
                pixelStride = pixelStride,
                cx0 = x0 + relStart,
                cy0 = y0,
                cx1 = x0 + relEnd + 1,
                cy1 = y1,
                sourceIsBgr = sourceIsBgr,
            ) ?: continue
            if (best == null || cand.score > best.score) {
                best = cand
            }
        }
        return best
    }

    private data class BgSample(val r: Int, val g: Int, val b: Int, val luma: Int)

    private data class GlyphBox(val x0: Int, val y0: Int, val x1: Int, val y1: Int)

    private fun parseCluster(
        rgba: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        cx0: Int,
        cy0: Int,
        cx1: Int,
        cy1: Int,
        sourceIsBgr: Boolean,
    ): BandReading? {
        val w = cx1 - cx0
        val h = cy1 - cy0
        if (w < 16 || h < 12) return null

        // Find exact text bounding box using horizontal step transitions inside the cluster
        var textY0 = cy1
        var textY1 = cy0
        var textX0 = cx1
        var textX1 = cx0
        for (y in cy0 until cy1) {
            val rowOff = y * rowStride
            var prevL = -1
            var transitions = 0
            var rowFirstX = Int.MAX_VALUE
            var rowLastX = Int.MIN_VALUE
            for (x in cx0 until cx1) {
                val off = rowOff + x * pixelStride
                val r = rgba.get(off + if (sourceIsBgr) 2 else 0).toInt() and 0xFF
                val g = rgba.get(off + 1).toInt() and 0xFF
                val b = rgba.get(off + if (sourceIsBgr) 0 else 2).toInt() and 0xFF
                val luma = (77 * r + 150 * g + 29 * b) ushr 8
                if (prevL >= 0 && abs(luma - prevL) >= 28) {
                    transitions++
                    if (x < rowFirstX) rowFirstX = x
                    if (x > rowLastX) rowLastX = x
                }
                prevL = luma
            }
            if (transitions >= 3 && rowFirstX < rowLastX) {
                if (y < textY0) textY0 = y
                if (y > textY1) textY1 = y
                if (rowFirstX < textX0) textX0 = rowFirstX
                if (rowLastX > textX1) textX1 = rowLastX
            }
        }
        if (textY0 > textY1 || textX0 >= textX1) return null

        // Collect pill interior padding samples from top/bottom rows and side margins around text
        val samples = ArrayList<BgSample>(128)
        val topSampleY = (textY0 - 2).coerceAtLeast(cy0)
        val botSampleY = (textY1 + 2).coerceAtMost(cy1 - 1)
        val sampleRows = intArrayOf(topSampleY, botSampleY)
        for (sy in sampleRows) {
            var sx = cx0
            while (sx < cx1) {
                val off = sy * rowStride + sx * pixelStride
                val r = rgba.get(off + if (sourceIsBgr) 2 else 0).toInt() and 0xFF
                val g = rgba.get(off + 1).toInt() and 0xFF
                val b = rgba.get(off + if (sourceIsBgr) 0 else 2).toInt() and 0xFF
                val luma = (77 * r + 150 * g + 29 * b) ushr 8
                samples.add(BgSample(r, g, b, luma))
                sx += 2
            }
        }
        val padLeftX1 = (textX0 - 2).coerceAtLeast(cx0)
        val padRightX0 = (textX1 + 2).coerceAtMost(cx1)
        var py = textY0
        while (py <= textY1) {
            val rowOff = py * rowStride
            var sx = cx0
            while (sx < padLeftX1) {
                val off = rowOff + sx * pixelStride
                val r = rgba.get(off + if (sourceIsBgr) 2 else 0).toInt() and 0xFF
                val g = rgba.get(off + 1).toInt() and 0xFF
                val b = rgba.get(off + if (sourceIsBgr) 0 else 2).toInt() and 0xFF
                val luma = (77 * r + 150 * g + 29 * b) ushr 8
                samples.add(BgSample(r, g, b, luma))
                sx += 2
            }
            sx = padRightX0
            while (sx < cx1) {
                val off = rowOff + sx * pixelStride
                val r = rgba.get(off + if (sourceIsBgr) 2 else 0).toInt() and 0xFF
                val g = rgba.get(off + 1).toInt() and 0xFF
                val b = rgba.get(off + if (sourceIsBgr) 0 else 2).toInt() and 0xFF
                val luma = (77 * r + 150 * g + 29 * b) ushr 8
                samples.add(BgSample(r, g, b, luma))
                sx += 2
            }
            py += 2
        }
        if (samples.isEmpty()) return null
        samples.sortBy { it.luma }

        val lightOnDark = tryParseClusterWithPolarity(
            rgba = rgba,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cx0 = cx0,
            cy0 = cy0,
            cx1 = cx1,
            cy1 = cy1,
            textY0 = textY0,
            textY1 = textY1,
            sourceIsBgr = sourceIsBgr,
            samples = samples,
            polarity = ClockPolarity.LIGHT_ON_DARK,
        )
        val darkOnLight = tryParseClusterWithPolarity(
            rgba = rgba,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cx0 = cx0,
            cy0 = cy0,
            cx1 = cx1,
            cy1 = cy1,
            textY0 = textY0,
            textY1 = textY1,
            sourceIsBgr = sourceIsBgr,
            samples = samples,
            polarity = ClockPolarity.DARK_ON_LIGHT,
        )
        return when {
            lightOnDark == null -> darkOnLight
            darkOnLight == null -> lightOnDark
            darkOnLight.score > lightOnDark.score -> darkOnLight
            else -> lightOnDark
        }
    }

    private fun tryParseClusterWithPolarity(
        rgba: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        cx0: Int,
        cy0: Int,
        cx1: Int,
        cy1: Int,
        textY0: Int,
        textY1: Int,
        sourceIsBgr: Boolean,
        samples: List<BgSample>,
        polarity: ClockPolarity,
    ): BandReading? {
        val sampleRange = if (polarity == ClockPolarity.LIGHT_ON_DARK) {
            0 until max(1, (samples.size + 1) / 2)
        } else {
            (samples.size / 2) until samples.size
        }
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var bgCount = 0
        for (i in sampleRange) {
            val s = samples[i]
            sumR += s.r
            sumG += s.g
            sumB += s.b
            bgCount++
        }
        if (bgCount == 0) return null
        val bgR = (sumR / bgCount).toInt()
        val bgG = (sumG / bgCount).toInt()
        val bgB = (sumB / bgCount).toInt()
        val bgLuma = (77 * bgR + 150 * bgG + 29 * bgB) / 256f
        val greenExcess = bgG - max(bgR, bgB).toFloat()
        val redExcess = bgR - max(bgG, bgB).toFloat()

        val binX0 = cx0
        val binX1 = cx1 - 1
        val binW = (binX1 - binX0 + 1).coerceAtLeast(1)
        val binY0 = textY0.coerceAtLeast(cy0)
        val binY1 = textY1.coerceAtMost(cy1 - 1)
        val binH = (binY1 - binY0 + 1).coerceAtLeast(1)
        val fg = BooleanArray(binW * binH)
        var fgTotal = 0
        for (dy in 0 until binH) {
            val y = binY0 + dy
            val rowOff = y * rowStride
            for (dx in 0 until binW) {
                val off = rowOff + (binX0 + dx) * pixelStride
                val r = rgba.get(off + if (sourceIsBgr) 2 else 0).toInt() and 0xFF
                val g = rgba.get(off + 1).toInt() and 0xFF
                val b = rgba.get(off + if (sourceIsBgr) 0 else 2).toInt() and 0xFF
                val luma = (77 * r + 150 * g + 29 * b) ushr 8
                val maxChDiff = max(abs(r - bgR), max(abs(g - bgG), abs(b - bgB)))
                val signedDiff = if (polarity == ClockPolarity.LIGHT_ON_DARK) {
                    luma - bgLuma
                } else {
                    bgLuma - luma
                }
                if (signedDiff >= 26f || (signedDiff >= 18f && maxChDiff >= 36)) {
                    fg[dy * binW + dx] = true
                    fgTotal++
                }
            }
        }
        if (fgTotal == 0 || fgTotal.toFloat() / (binW * binH).toFloat() > 0.78f) {
            return null
        }

        // Strip full-width horizontal border rows (>85% active pixels) before segmentation
        val maxRowFg = (binW * 85) / 100
        for (dy in 0 until binH) {
            val rowOff = dy * binW
            var rowCount = 0
            for (dx in 0 until binW) {
                if (fg[rowOff + dx]) rowCount++
            }
            if (rowCount > maxRowFg) {
                for (dx in 0 until binW) {
                    fg[rowOff + dx] = false
                }
            }
        }

        val colCounts = IntArray(binW)
        for (dy in 0 until binH) {
            val rowOff = dy * binW
            for (dx in 0 until binW) {
                if (fg[rowOff + dx]) colCounts[dx]++
            }
        }

        // Segment horizontal glyph boxes
        val rawBoxes = ArrayList<GlyphBox>(12)
        var inGlyph = false
        var gx0 = 0
        for (dx in 0 until binW) {
            if (colCounts[dx] > 0) {
                if (!inGlyph) {
                    inGlyph = true
                    gx0 = dx
                }
            } else if (inGlyph) {
                inGlyph = false
                val box = tightBox(fg, binW, binH, gx0, dx - 1)
                if (box != null) rawBoxes.add(GlyphBox(box[0], box[1], box[2], box[3]))
            }
        }
        if (inGlyph) {
            val box = tightBox(fg, binW, binH, gx0, binW - 1)
            if (box != null) rawBoxes.add(GlyphBox(box[0], box[1], box[2], box[3]))
        }

        val digitHeights = rawBoxes.map { it.y1 - it.y0 + 1 }.filter { it >= 7 }.sorted()
        if (digitHeights.isEmpty()) return null
        val medianH = digitHeights[digitHeights.size / 2]

        // Split overly wide touching digit pairs
        val boxes = ArrayList<GlyphBox>(rawBoxes.size + 2)
        for (b in rawBoxes) {
            val bw = b.x1 - b.x0 + 1
            val bh = b.y1 - b.y0 + 1
            if (bh >= (medianH * 0.6f).toInt() && bw > (medianH * 1.05f).toInt()) {
                val midStart = b.x0 + bw / 3
                val midEnd = b.x0 + (2 * bw) / 3
                var bestSplit = (b.x0 + b.x1) / 2
                var bestCount = Int.MAX_VALUE
                for (x in midStart..midEnd) {
                    if (colCounts[x] < bestCount) {
                        bestCount = colCounts[x]
                        bestSplit = x
                    }
                }
                tightBox(fg, binW, binH, b.x0, bestSplit)?.let {
                    boxes.add(GlyphBox(it[0], it[1], it[2], it[3]))
                }
                tightBox(fg, binW, binH, bestSplit + 1, b.x1)?.let {
                    boxes.add(GlyphBox(it[0], it[1], it[2], it[3]))
                }
            } else {
                boxes.add(b)
            }
        }

        // Filter to main text baseline and recognize ':', '.', smaller tenths, and '0'..'9'
        val filtered = boxes.filter { box ->
            val bh = box.y1 - box.y0 + 1
            val bw = box.x1 - box.x0 + 1
            bw >= 1 && bh >= 2 && (
                bh >= max(5, (medianH * 0.40f).toInt()) ||
                    isDotBox(box.x0, box.y0, box.x1, box.y1, medianH) ||
                    (bw <= (bh * 0.55f).toInt() && isColonBox(fg, binW, box.x0, box.y0, box.x1, box.y1))
                )
        }
        if (filtered.size < 3) return null

        val sb = StringBuilder(filtered.size)
        var scoreSum = 0f
        var digitCount = 0
        var seenDot = false
        for (b in filtered) {
            val bw = b.x1 - b.x0 + 1
            val bh = b.y1 - b.y0 + 1
            if (isDotBox(b.x0, b.y0, b.x1, b.y1, medianH) && bw <= (medianH * 0.45f).toInt()) {
                sb.append('.')
                seenDot = true
                continue
            }
            if (bw <= (bh * 0.55f).toInt() && isColonBox(fg, binW, b.x0, b.y0, b.x1, b.y1)) {
                sb.append(':')
                continue
            }
            val minDigitH = if (seenDot) {
                max(5, (medianH * 0.40f).toInt())
            } else {
                (medianH * 0.60f).toInt()
            }
            if (bh < minDigitH) continue
            val (ch, sim) = classifyDigit(fg, binW, b.x0, b.y0, b.x1, b.y1)
            if (sim < 0.35f) continue
            sb.append(ch)
            scoreSum += sim
            digitCount++
        }

        if (digitCount < 2) return null
        val text = sb.toString()
        val parsedMs = parseClockTextToMs(text) ?: return null
        val avgScore = scoreSum / digitCount.toFloat()

        // Capture compact 24x10 signature over bounding text region
        val sig = buildSignature(
            rgba = rgba,
            rowStride = rowStride,
            pixelStride = pixelStride,
            tx0 = binX0 + filtered.first().x0,
            ty0 = binY0 + (filtered.minOf { it.y0 }),
            tx1 = binX0 + filtered.last().x1 + 1,
            ty1 = binY0 + (filtered.maxOf { it.y1 }) + 1,
            sourceIsBgr = sourceIsBgr,
        )

        return BandReading(
            timeMs = parsedMs,
            formatted = text,
            bgLuma = bgLuma,
            greenExcess = greenExcess,
            redExcess = redExcess,
            polarity = polarity,
            signature = sig,
            score = avgScore + digitCount * 0.05f,
        )
    }

    private fun tightBox(fg: BooleanArray, w: Int, h: Int, xStart: Int, xEnd: Int): IntArray? {
        var minX = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var minY = Int.MAX_VALUE
        var maxY = Int.MIN_VALUE
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in xStart..xEnd) {
                if (fg[rowOff + x]) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (minX <= maxX && minY <= maxY) intArrayOf(minX, minY, maxX, maxY) else null
    }

    private fun isDotBox(x0: Int, y0: Int, x1: Int, y1: Int, medianH: Int): Boolean {
        val bh = y1 - y0 + 1
        val bw = x1 - x0 + 1
        return bh <= max(4, (medianH * 0.40f).toInt()) && bw <= max(4, (medianH * 0.40f).toInt())
    }

    private fun isColonBox(fg: BooleanArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Boolean {
        val bh = y1 - y0 + 1
        if (bh < 6) return false
        var topFg = 0
        var midFg = 0
        var botFg = 0
        val midStart = y0 + (bh / 3)
        val midEnd = y0 + (2 * bh) / 3
        for (y in y0..y1) {
            val rowOff = y * w
            var rowHas = false
            for (x in x0..x1) {
                if (fg[rowOff + x]) {
                    rowHas = true
                    break
                }
            }
            if (rowHas) {
                when {
                    y < midStart -> topFg++
                    y <= midEnd -> midFg++
                    else -> botFg++
                }
            }
        }
        return topFg >= 1 && botFg >= 1 && midFg == 0
    }

    private fun classifyDigit(fg: BooleanArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Pair<Char, Float> {
        val bw = (x1 - x0 + 1).coerceAtLeast(1)
        val bh = (y1 - y0 + 1).coerceAtLeast(1)

        // Narrow tall stroke is almost always '1'
        if (bw.toFloat() / bh.toFloat() <= 0.34f) {
            return '1' to 0.90f
        }

        val norm = FloatArray(TEMPLATE_W * TEMPLATE_H)
        for (ty in 0 until TEMPLATE_H) {
            val sy0 = y0 + (ty * bh) / TEMPLATE_H
            val sy1 = (y0 + ((ty + 1) * bh) / TEMPLATE_H - 1).coerceAtLeast(sy0).coerceAtMost(y1)
            for (tx in 0 until TEMPLATE_W) {
                val sx0 = x0 + (tx * bw) / TEMPLATE_W
                val sx1 = (x0 + ((tx + 1) * bw) / TEMPLATE_W - 1).coerceAtLeast(sx0).coerceAtMost(x1)
                var on = 0
                var total = 0
                for (sy in sy0..sy1) {
                    val rowOff = sy * w
                    for (sx in sx0..sx1) {
                        if (fg[rowOff + sx]) on++
                        total++
                    }
                }
                norm[ty * TEMPLATE_W + tx] = if (total > 0) on.toFloat() / total.toFloat() else 0f
            }
        }

        var bestDigit = '0'
        var bestScore = -1e9f
        for (d in 0..9) {
            val tmpl = DIGIT_TEMPLATES[d]
            var dot = 0f
            var normSq = 0f
            var tmplSq = 0f
            for (i in tmpl.indices) {
                val a = norm[i]
                val b = tmpl[i]
                dot += a * b
                normSq += a * a
                tmplSq += b * b
            }
            val denom = kotlin.math.sqrt((normSq * tmplSq).coerceAtLeast(1e-6f))
            val cos = dot / denom
            if (cos > bestScore) {
                bestScore = cos
                bestDigit = ('0'.code + d).toChar()
            }
        }
        return bestDigit to bestScore
    }

    private fun buildSignature(
        rgba: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        tx0: Int,
        ty0: Int,
        tx1: Int,
        ty1: Int,
        sourceIsBgr: Boolean,
    ): IntArray? {
        val tw = tx1 - tx0
        val th = ty1 - ty0
        if (tw < 8 || th < 4) return null
        val out = IntArray(SIG_W * SIG_H)
        for (sy in 0 until SIG_H) {
            val y = (ty0 + (sy * th) / SIG_H).coerceIn(ty0, ty1 - 1)
            val rowOff = y * rowStride
            for (sx in 0 until SIG_W) {
                val x = (tx0 + (sx * tw) / SIG_W).coerceIn(tx0, tx1 - 1)
                val off = rowOff + x * pixelStride
                val r = rgba.get(off + if (sourceIsBgr) 2 else 0).toInt() and 0xFF
                val g = rgba.get(off + 1).toInt() and 0xFF
                val b = rgba.get(off + if (sourceIsBgr) 0 else 2).toInt() and 0xFF
                out[sy * SIG_W + sx] = (77 * r + 150 * g + 29 * b) ushr 8
            }
        }
        return out
    }

    companion object {
        private const val TEMPLATE_W = 8
        private const val TEMPLATE_H = 12
        private const val SIG_W = 24
        private const val SIG_H = 10

        private val DIGIT_STRINGS = arrayOf(
            // 0
            "01111110" +
                "11111111" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11111111" +
                "01111110",
            // 1
            "00011100" +
                "00111100" +
                "01111100" +
                "00011100" +
                "00011100" +
                "00011100" +
                "00011100" +
                "00011100" +
                "00011100" +
                "00011100" +
                "01111111" +
                "01111111",
            // 2
            "01111110" +
                "11111111" +
                "11000011" +
                "00000011" +
                "00000110" +
                "00011100" +
                "00111000" +
                "01110000" +
                "11100000" +
                "11000000" +
                "11111111" +
                "11111111",
            // 3
            "01111110" +
                "11111111" +
                "00000011" +
                "00000011" +
                "00000110" +
                "00111100" +
                "00111110" +
                "00000011" +
                "00000011" +
                "11000011" +
                "11111111" +
                "01111110",
            // 4
            "00001110" +
                "00011110" +
                "00110110" +
                "01100110" +
                "11000110" +
                "11000110" +
                "11111111" +
                "11111111" +
                "00000110" +
                "00000110" +
                "00000110" +
                "00000110",
            // 5
            "11111111" +
                "11111111" +
                "11000000" +
                "11000000" +
                "11111110" +
                "11111111" +
                "00000011" +
                "00000011" +
                "00000011" +
                "11000011" +
                "11111111" +
                "01111110",
            // 6
            "01111110" +
                "11111111" +
                "11000000" +
                "11000000" +
                "11111110" +
                "11111111" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11111111" +
                "01111110",
            // 7
            "11111111" +
                "11111111" +
                "00000011" +
                "00000110" +
                "00001100" +
                "00001100" +
                "00011000" +
                "00011000" +
                "00110000" +
                "00110000" +
                "00110000" +
                "00110000",
            // 8
            "01111110" +
                "11111111" +
                "11000011" +
                "11000011" +
                "01111110" +
                "01111110" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11111111" +
                "01111110",
            // 9
            "01111110" +
                "11111111" +
                "11000011" +
                "11000011" +
                "11000011" +
                "11111111" +
                "01111111" +
                "00000011" +
                "00000011" +
                "00000011" +
                "11111111" +
                "01111110",
        )

        private val DIGIT_TEMPLATES: Array<FloatArray> = Array(10) { d ->
            val str = DIGIT_STRINGS[d]
            FloatArray(TEMPLATE_W * TEMPLATE_H) { i ->
                if (str[i] == '1') 1f else 0f
            }
        }

        fun parseClockTextToMs(text: String): Long? {
            val clean = text.trim().trimEnd('.')
            if (clean.isEmpty()) return null
            val parts = clean.split(':')
            return when (parts.size) {
                3 -> {
                    val h = parts[0].toLongOrNull() ?: return null
                    val m = parts[1].toLongOrNull()?.takeIf { it in 0..59 } ?: return null
                    val s = parts[2].toDoubleOrNull()?.takeIf { it >= 0.0 && it < 60.0 } ?: return null
                    ((h * 3600L + m * 60L) * 1000L + (s * 1000.0).toLong())
                }
                2 -> {
                    val m = parts[0].toLongOrNull()?.takeIf { it in 0..999 } ?: return null
                    val s = parts[1].toDoubleOrNull()?.takeIf { it >= 0.0 && it < 60.0 } ?: return null
                    (m * 60_000L + (s * 1000.0).toLong())
                }
                1 -> {
                    if (!clean.contains('.')) return null
                    val s = clean.toDoubleOrNull()?.takeIf { it >= 0.0 && it < 600.0 } ?: return null
                    (s * 1000.0).toLong()
                }
                else -> null
            }
        }

        /**
         * Renders synthetic Lichess/Chess.com-style clock pills above and below [boardRect]
         * onto an RGBA direct [ByteBuffer] for deterministic unit & regression testing.
         */
        fun renderSyntheticClockFrame(
            imgWidth: Int,
            imgHeight: Int,
            boardRect: ScreenRect,
            topText: String,
            bottomText: String,
            topActiveGreen: Boolean = false,
            bottomActiveGreen: Boolean = false,
            topActiveBright: Boolean = false,
            bottomActiveBright: Boolean = false,
            topBgRgb: IntArray? = null,
            topFgRgb: IntArray? = null,
            bottomBgRgb: IntArray? = null,
            bottomFgRgb: IntArray? = null,
            smallTenths: Boolean = false,
        ): ByteBuffer {
            val buf = ByteBuffer.allocateDirect(imgWidth * imgHeight * 4)
            // Neutral dark Obsidian background (#181C24)
            for (i in 0 until imgWidth * imgHeight) {
                val off = i * 4
                buf.put(off, 0x18.toByte())
                buf.put(off + 1, 0x1C.toByte())
                buf.put(off + 2, 0x24.toByte())
                buf.put(off + 3, 0xFF.toByte())
            }

            val bandH = (boardRect.height * 0.16f).toInt().coerceAtLeast(32)
            val topBandY = (boardRect.top - bandH + bandH / 5).coerceAtLeast(2)
            val botBandY = (boardRect.bottom + bandH / 5).coerceAtMost(imgHeight - 38)
            val pillX = (boardRect.right - 220).coerceAtLeast(boardRect.left + 8)

            drawClockPill(
                buf = buf,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                x = pillX,
                y = topBandY,
                text = topText,
                bgRgb = topBgRgb ?: when {
                    topActiveGreen -> intArrayOf(38, 108, 52)
                    topActiveBright -> intArrayOf(235, 238, 244)
                    else -> intArrayOf(42, 46, 54)
                },
                fgRgb = topFgRgb ?: if (topActiveBright) intArrayOf(24, 28, 36) else intArrayOf(240, 244, 248),
                smallTenths = smallTenths,
            )
            drawClockPill(
                buf = buf,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                x = pillX,
                y = botBandY,
                text = bottomText,
                bgRgb = bottomBgRgb ?: when {
                    bottomActiveGreen -> intArrayOf(38, 108, 52)
                    bottomActiveBright -> intArrayOf(235, 238, 244)
                    else -> intArrayOf(42, 46, 54)
                },
                fgRgb = bottomFgRgb ?: if (bottomActiveBright) intArrayOf(24, 28, 36) else intArrayOf(240, 244, 248),
                smallTenths = smallTenths,
            )
            return buf
        }

        private fun drawClockPill(
            buf: ByteBuffer,
            imgWidth: Int,
            imgHeight: Int,
            x: Int,
            y: Int,
            text: String,
            bgRgb: IntArray,
            fgRgb: IntArray,
            smallTenths: Boolean = false,
        ) {
            val scale = 2
            val glyphW = TEMPLATE_W * scale
            val glyphH = TEMPLATE_H * scale
            val sepW = 6
            val gap = 4
            var totalW = 24
            var widthSeenDot = false
            for (ch in text) {
                totalW += when {
                    ch == ':' || ch == '.' -> {
                        if (ch == '.') widthSeenDot = true
                        sepW + gap
                    }
                    smallTenths && widthSeenDot -> TEMPLATE_W + gap
                    else -> glyphW + gap
                }
            }
            val pillW = totalW
            val pillH = glyphH + 16
            for (py in y until min(imgHeight, y + pillH)) {
                for (px in x until min(imgWidth, x + pillW)) {
                    val off = (py * imgWidth + px) * 4
                    buf.put(off, bgRgb[0].toByte())
                    buf.put(off + 1, bgRgb[1].toByte())
                    buf.put(off + 2, bgRgb[2].toByte())
                    buf.put(off + 3, 0xFF.toByte())
                }
            }

            var cursorX = x + 12
            val baseY = y + 8
            var seenDot = false
            for (ch in text) {
                when (ch) {
                    ':' -> {
                        fillBlock(buf, imgWidth, imgHeight, cursorX + 1, baseY + 5, 4, 4, fgRgb)
                        fillBlock(buf, imgWidth, imgHeight, cursorX + 1, baseY + 15, 4, 4, fgRgb)
                        cursorX += sepW + gap
                    }
                    '.' -> {
                        fillBlock(buf, imgWidth, imgHeight, cursorX + 1, baseY + glyphH - 4, 4, 4, fgRgb)
                        seenDot = true
                        cursorX += sepW + gap
                    }
                    in '0'..'9' -> {
                        val dScale = if (smallTenths && seenDot) 1 else scale
                        val dBaseY = if (smallTenths && seenDot) baseY + glyphH - TEMPLATE_H else baseY
                        val tmpl = DIGIT_STRINGS[ch - '0']
                        for (ty in 0 until TEMPLATE_H) {
                            for (tx in 0 until TEMPLATE_W) {
                                if (tmpl[ty * TEMPLATE_W + tx] == '1') {
                                    fillBlock(
                                        buf = buf,
                                        imgWidth = imgWidth,
                                        imgHeight = imgHeight,
                                        x0 = cursorX + tx * dScale,
                                        y0 = dBaseY + ty * dScale,
                                        bw = dScale,
                                        bh = dScale,
                                        rgb = fgRgb,
                                    )
                                }
                            }
                        }
                        cursorX += TEMPLATE_W * dScale + gap
                    }
                }
            }
        }

        private fun fillBlock(
            buf: ByteBuffer,
            imgWidth: Int,
            imgHeight: Int,
            x0: Int,
            y0: Int,
            bw: Int,
            bh: Int,
            rgb: IntArray,
        ) {
            for (py in y0 until min(imgHeight, y0 + bh)) {
                for (px in x0 until min(imgWidth, x0 + bw)) {
                    val off = (py * imgWidth + px) * 4
                    buf.put(off, rgb[0].toByte())
                    buf.put(off + 1, rgb[1].toByte())
                    buf.put(off + 2, rgb[2].toByte())
                    buf.put(off + 3, 0xFF.toByte())
                }
            }
        }
    }
}
