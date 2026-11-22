package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.model.ScreenRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.FloatBuffer

private class FakeYoloBackend(
    private val boxesCxCyBwBhConf: List<FloatArray>,
) : YoloLocatorBackend {
    var closedCount: Int = 0
    var lastInputSnapshot: FloatArray? = null

    override val providerName: String = "XNNPACK"

    override fun isAvailable(): Boolean = true

    override fun run(inputTensor: FloatBuffer): YoloRawOutput {
        val snap = FloatArray(inputTensor.capacity())
        for (i in snap.indices) snap[i] = inputTensor.get(i)
        lastInputSnapshot = snap

        // Emit [17, N] layout with N >= 32 (mirrors YOLOv8 [1, 17, 8400])
        val cols = maxOf(32, boxesCxCyBwBhConf.size)
        val rows = 17
        val flat = FloatArray(rows * cols)
        for (i in boxesCxCyBwBhConf.indices) {
            val b = boxesCxCyBwBhConf[i]
            flat[0 * cols + i] = b[0]
            flat[1 * cols + i] = b[1]
            flat[2 * cols + i] = b[2]
            flat[3 * cols + i] = b[3]
            flat[4 * cols + i] = b[4]
        }
        return YoloRawOutput(flat, rows, cols)
    }

    override fun close() {
        closedCount++
    }
}

class YoloLocatorAndChangeDetectorTest {
    @Test
    fun yoloLocatorTransposesUnletterboxesFiltersExcludesAppliesNmsAndClosesSessionImmediately() {
        // 1920x1080 -> scale=1/3, padTop=140. Target board at (980, 180, 720, 720) -> center (1340, 540)
        // Normalized coords in 640x640: (1340/1920, (540/3+140)/640, 720/1920, 720/1920)
        val fakeYolo = FakeYoloBackend(
            listOf(
                // Excluded mini-board inside (20, 60, 420, 500) with conf=0.99 -> must be rejected
                floatArrayOf(200f / 1920f, (280f / 3f + 140f) / 640f, 320f / 1920f, 320f / 1920f, 0.99f),
                // Real target board (slightly off-square 724x718, below edge-snap diff threshold)
                floatArrayOf(1340f / 1920f, (540f / 3f + 140f) / 640f, 720f / 1920f, 720f / 1920f, 0.94f),
                // Duplicate overlapping box suppressed by NMS
                floatArrayOf(1345f / 1920f, (542f / 3f + 140f) / 640f, 710f / 1920f, 710f / 1920f, 0.80f),
                // Bad aspect ratio box (200x400) -> rejected
                floatArrayOf(400f / 1920f, (600f / 3f + 140f) / 640f, 200f / 1920f, 400f / 1920f, 0.92f),
            ),
        )
        val locator = YoloBoardLocator(fakeYolo)
        val imgW = 1920
        val imgH = 1080
        val rgba = ByteBuffer.allocateDirect(imgW * imgH * 4)

        val result = locator.locateBoard(
            rgba = rgba,
            imgWidth = imgW,
            imgHeight = imgH,
            rowStride = imgW * 4,
            pixelStride = 4,
            excludeRects = listOf(ScreenRect(20, 60, 420, 500)),
        )
        assertNotNull(result)
        result!!
        assertTrue(
            "Expected IoU > 0.97, got ${SobelBoardSnapper.boxIoU(result.rect, ScreenRect(980, 180, 720, 720))}",
            SobelBoardSnapper.boxIoU(result.rect, ScreenRect(980, 180, 720, 720)) > 0.97f,
        )
        assertTrue(result.score > 0.90f)
        assertEquals("YOLO session MUST close immediately after locateBoard", 1, fakeYolo.closedCount)
    }

    @Test
    fun yoloLocatorClosesSessionEvenWhenZeroCandidatesMatch() {
        val emptyYolo = FakeYoloBackend(
            listOf(floatArrayOf(0.5f, 0.5f, 0.4f, 0.4f, 0.15f)), // below 0.30 confThresh
        )
        val locator = YoloBoardLocator(emptyYolo)
        val rgba = ByteBuffer.allocateDirect(1080 * 1920 * 4)
        val result = locator.locateBoard(rgba, 1080, 1920, 1080 * 4, 4)
        assertEquals(null, result)
        assertEquals("YOLO session must still close when no board found", 1, emptyYolo.closedCount)
    }

    @Test
    fun sobelEdgeSnapTightensElongatedBoxToCheckerboardBounds() {
        val imgW = 800
        val imgH = 800
        val rgba = ByteBuffer.allocateDirect(imgW * imgH * 4)
        // Draw crisp 8x8 80x80 checkerboard (640x640) at (80, 80)
        for (y in 0 until imgH) {
            for (x in 0 until imgW) {
                val off = (y * imgW + x) * 4
                val v = if (x in 80 until 720 && y in 80 until 720) {
                    val c = (x - 80) / 80
                    val r = (y - 80) / 80
                    if ((r + c) % 2 == 0) 225 else 75
                } else {
                    30
                }
                rgba.put(off, v.toByte())
                rgba.put(off + 1, v.toByte())
                rgba.put(off + 2, v.toByte())
                rgba.put(off + 3, 255.toByte())
            }
        }
        rgba.rewind()

        // Elongated candidate (height includes sidebar bleed) -> snapped back to ~640x640 square
        val elongated = ScreenRect(80, 80, 640, 680)
        val snapped = SobelBoardSnapper.snapSquareBoard(
            rgba = rgba,
            imgWidth = imgW,
            imgHeight = imgH,
            rowStride = imgW * 4,
            pixelStride = 4,
            candidate = elongated,
            effMin = 200,
        )
        assertTrue(
            "Snapped box should be close to square (w=${snapped.width}, h=${snapped.height})",
            kotlin.math.abs(snapped.width - snapped.height) <= 4,
        )
        assertTrue(
            "Snapped box IoU vs ground truth >= 0.95 (got ${SobelBoardSnapper.boxIoU(snapped, ScreenRect(80, 80, 640, 640))})",
            SobelBoardSnapper.boxIoU(snapped, ScreenRect(80, 80, 640, 640)) >= 0.95f,
        )
    }

    @Test
    fun frameChangeDetectorSkipsOccludedArrowPixelsAndEnforcesSettleGate() {
        val board = ScreenRect(0, 0, 800, 800)
        val detector = FrameChangeDetector(changeThreshold = 8.0f, settleThreshold = 14.0f)

        val baseFrame = ByteBuffer.allocateDirect(800 * 800 * 4)
        // Thin arrow from e2 (center ~450,650) to e4 (center ~450,450): halfWidth=10 leaves 6/9 points clear per square
        val arrowStroke = listOf(OcclusionStroke(450f, 650f, 450f, 450f, halfWidthPx = 10f))
        val mask = detector.buildSampleMask(800, 800, board, occlusionStrokes = arrowStroke)
        assertTrue("Arrow path should mask center sample points", mask.any { it })
        assertTrue("Majority of board remains unmasked", mask.count { !it } > 550)

        // Heavy MultiPV=3 corridor mask (halfWidth=40) covers all 9 points of tile -> flags needsPeriodicPeek
        val heavyMask = detector.buildSampleMask(
            800,
            800,
            board,
            occlusionStrokes = listOf(OcclusionStroke(450f, 650f, 450f, 450f, halfWidthPx = 40f)),
        )
        assertTrue(heavyMask.count { it } >= 27)

        // Frame 0: initial baseline
        val d0 = detector.evaluate(baseFrame, 800, 800, 800 * 4, 4, board, sampleMask = mask)
        assertEquals(FrameChangeDecision.FIRST_FRAME, d0.decision)

        // Frame 1: draw bright green arrow pixels ONLY inside the masked thin arrow corridor (x in 442..458)
        val arrowOnlyFrame = ByteBuffer.allocateDirect(800 * 800 * 4)
        for (y in 442..658) {
            for (x in 442..458) {
                val off = (y * 800 + x) * 4
                arrowOnlyFrame.put(off, 16.toByte())
                arrowOnlyFrame.put(off + 1, 185.toByte())
                arrowOnlyFrame.put(off + 2, 129.toByte())
            }
        }
        val d1 = detector.evaluate(arrowOnlyFrame, 800, 800, 800 * 4, 4, board, sampleMask = mask)
        assertEquals(FrameChangeDecision.UNCHANGED, d1.decision)
        assertFalse(d1.needsPeriodicPeek)

        // Heavy mask reports needsPeriodicPeek = true
        val dHeavy = detector.evaluate(arrowOnlyFrame, 800, 800, 800 * 4, 4, board, sampleMask = heavyMask)
        assertTrue(dHeavy.needsPeriodicPeek)

        // Frame 2: real pawn move on a2 (col=0, row=6 -> x in 0..100, y in 600..700)
        val moveFrame = ByteBuffer.allocateDirect(800 * 800 * 4)
        for (y in 600 until 700) {
            for (x in 0 until 100) {
                val off = (y * 800 + x) * 4
                moveFrame.put(off, 200.toByte())
                moveFrame.put(off + 1, 200.toByte())
                moveFrame.put(off + 2, 200.toByte())
            }
        }
        // Spike > settleThreshold -> first tick holds as SETTLING
        val d2 = detector.evaluate(moveFrame, 800, 800, 800 * 4, 4, board, sampleMask = mask)
        assertEquals(FrameChangeDecision.SETTLING, d2.decision)

        // Frame 3: animation settled (identical frame -> delta=0) -> emits CHANGED immediately
        val d3 = detector.evaluate(moveFrame, 800, 800, 800 * 4, 4, board, sampleMask = mask)
        assertEquals(FrameChangeDecision.CHANGED, d3.decision)

        // Frame 4: still identical -> UNCHANGED
        val d4 = detector.evaluate(moveFrame, 800, 800, 800 * 4, 4, board, sampleMask = mask)
        assertEquals(FrameChangeDecision.UNCHANGED, d4.decision)
    }

    @Test
    fun edgeToEdgePortraitLichess1440x3168BoardSnapsClampedWithoutOob() {
        val imgW = 1440
        val imgH = 3168
        val trueBoard = ScreenRect(0, 864, 1440, 1440)
        val rgba = ByteBuffer.allocateDirect(imgW * imgH * 4)

        for (y in 0 until imgH) {
            val inY = y in trueBoard.top until trueBoard.bottom
            val rowOff = y * imgW * 4
            for (x in 0 until imgW) {
                val off = rowOff + x * 4
                val v = if (inY) {
                    val r = ((y - trueBoard.top) * 8) / trueBoard.height
                    val c = (x * 8) / trueBoard.width
                    if ((r + c) % 2 == 0) 240 else 130
                } else {
                    22
                }
                rgba.put(off, v.toByte())
                rgba.put(off + 1, v.toByte())
                rgba.put(off + 2, v.toByte())
                rgba.put(off + 3, 255.toByte())
            }
        }
        rgba.rewind()

        // Slightly vertically stretched YOLO candidate spanning full 0..1440 width
        val yoloCand = ScreenRect(0, 830, 1440, 1500)
        val snapped = SobelBoardSnapper.snapSquareBoard(
            rgba = rgba,
            imgWidth = imgW,
            imgHeight = imgH,
            rowStride = imgW * 4,
            pixelStride = 4,
            candidate = yoloCand,
            effMin = 140,
        )
        assertTrue("Expected left >= 0, got ${snapped.left}", snapped.left >= 0)
        assertTrue("Expected right <= 1440, got ${snapped.right}", snapped.right <= imgW)
        assertTrue("Expected bottom <= 3168, got ${snapped.bottom}", snapped.bottom <= imgH)
        assertEquals(1440, snapped.width)
        assertEquals(1440, snapped.height)
        val iou = SobelBoardSnapper.boxIoU(snapped, trueBoard)
        assertTrue("Expected portrait edge-to-edge IoU >= 0.96, got $iou ($snapped)", iou >= 0.96f)

        // Also test via YoloBoardLocator with normalized coords in 640x640 letterbox (scale=640/3168, padLeft=(640-nw)/2)
        val scale = 640.0 / imgH.toDouble()
        val nw = kotlin.math.round(imgW * scale).toInt()
        val padLeft = (640 - nw) / 2
        val cxNorm = ((720.0 * scale) + padLeft).toFloat() / 640.0f
        val cyNorm = (1580.0 * scale).toFloat() / 640.0f
        val bwNorm = (1440.0 * scale).toFloat() / 640.0f
        val bhNorm = (1500.0 * scale).toFloat() / 640.0f
        val locator = YoloBoardLocator(FakeYoloBackend(listOf(floatArrayOf(cxNorm, cyNorm, bwNorm, bhNorm, 0.93f))))

        val result = locator.locateBoard(rgba, imgW, imgH, imgW * 4, 4)
        assertNotNull(result)
        val det = result!!.rect
        assertTrue("Locator rect right must stay <= 1440, got ${det.right}", det.right <= imgW)
        assertTrue("Locator IoU >= 0.96, got ${SobelBoardSnapper.boxIoU(det, trueBoard)}", SobelBoardSnapper.boxIoU(det, trueBoard) >= 0.96f)
    }

    @Test
    fun `CheckerboardFallbackLocator detects untimed Chesscom green cream 1440x3168 board when YOLO returns empty`() {
        val imgW = 1440
        val imgH = 3168
        val trueBoard = ScreenRect(0, 720, 1440, 1440)
        val rgba = ByteBuffer.allocateDirect(imgW * imgH * 4)

        // Dark Chess.com UI background (#312E2B) + Chess.com green (#769656) / cream (#EEEED2) board
        for (y in 0 until imgH) {
            for (x in 0 until imgW) {
                val off = (y * imgW + x) * 4
                if (y in trueBoard.top until trueBoard.bottom) {
                    val r = ((y - trueBoard.top) * 8) / trueBoard.height
                    val c = (x * 8) / trueBoard.width
                    val light = (r + c) % 2 == 0
                    rgba.put(off, (if (light) 238 else 118).toByte())
                    rgba.put(off + 1, (if (light) 238 else 150).toByte())
                    rgba.put(off + 2, (if (light) 210 else 86).toByte())
                } else {
                    rgba.put(off, 49.toByte())
                    rgba.put(off + 1, 46.toByte())
                    rgba.put(off + 2, 43.toByte())
                }
                rgba.put(off + 3, 255.toByte())
            }
        }
        rgba.rewind()

        // YOLO returns 0 candidates -> YoloBoardLocator falls back to CheckerboardFallbackLocator
        val locator = YoloBoardLocator(FakeYoloBackend(emptyList()))
        val result = locator.locateBoard(rgba, imgW, imgH, imgW * 4, 4)
        assertNotNull("Fallback locator must detect Chess.com green/cream board", result)
        assertEquals("GridFallback", result!!.provider)
        val iou = SobelBoardSnapper.boxIoU(result.rect, trueBoard)
        assertTrue("Expected fallback IoU >= 0.96, got $iou (${result.rect})", iou >= 0.96f)
        assertTrue(locator.lastDiagnosticMessage.contains("FallbackGrid="))
    }
}
