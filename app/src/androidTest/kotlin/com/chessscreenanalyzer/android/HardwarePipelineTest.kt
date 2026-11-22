package com.chessscreenanalyzer.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.os.Debug
import android.util.Log
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.vector.PathParser
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.engine.StockfishUciClient
import com.chessscreenanalyzer.android.core.engine.ThermalGovernor
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.FenifyBoardReader
import com.chessscreenanalyzer.android.core.vision.ModelManager
import com.chessscreenanalyzer.android.core.vision.ModelPreparationResult
import com.chessscreenanalyzer.android.core.vision.NativeVisionPrep
import com.chessscreenanalyzer.android.core.vision.YoloBoardLocator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Real-hardware instrumented verification for `:app`:
 * 1) Renders synthetic chess board bitmaps (`white_bottom`, `black_bottom`, `g2g1q` promotion)
 * 2) Runs `ModelManager.ensureModelsReady()` + `OrtSessionFactory` (`XNNPACK`) + `FenifyBoardReader`
 *    + `YoloBoardLocator.locateBoard(...)` + immediate `closeYolo()`
 * 3) Runs live `StockfishUciClient` (`libstockfish.so` via `libsf_reap_wrapper.so`) returning `uciok`,
 *    `bestmove`, and `wdl` on real arm64 hardware.
 */
@RunWith(AndroidJUnit4::class)
class HardwarePipelineTest {

    companion object {
        private const val TAG = "HardwarePipelineTest"
    }

    private fun readProcMemorySummary(): String {
        val statusText = runCatching { File("/proc/self/status").readText() }.getOrDefault("")
        var vmHwm = "?"
        var vmRss = "?"
        for (line in statusText.lineSequence()) {
            when {
                line.startsWith("VmHWM:") -> vmHwm = line.removePrefix("VmHWM:").trim()
                line.startsWith("VmRSS:") -> vmRss = line.removePrefix("VmRSS:").trim()
            }
        }
        val memInfo = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        return "VmHWM=$vmHwm VmRSS=$vmRss totalPssKb=${memInfo.totalPss}"
    }

    @Test
    fun realHardwareVisionAndStockfishPipeline(): Unit = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()

        // 1) Stockfish 19 native binary via libsf_reap_wrapper.so
        val governor = ThermalGovernor(context)
        val stockfish = StockfishUciClient(
            context = context,
            thermalGovernor = governor,
            initialConfig = governor.defaultConfig(),
        )
        stockfish.start()
        try {
            assertTrue("Stockfish failed to start", stockfish.isRunning)
            assertTrue("Expected Stockfish 19", stockfish.engineName.contains("Stockfish", ignoreCase = true))
            assertTrue("Expected UCI_ShowWDL support", stockfish.supportsWdl)

            val startFen = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
            val startRes = stockfish.analysePosition(startFen, depth = 10, timeLimitMs = 1500L, multipv = 3)
            assertNotNull("Expected non-null Stockfish analysis", startRes)
            assertTrue("Expected 3 MultiPV lines", startRes!!.lines.size >= 3)
            val bestStart = startRes.bestMove
            assertNotNull("Expected bestmove", bestStart)
            assertTrue("Best move must be legal", FenValidator.isLegalMove(startFen, bestStart!!))
            val wdl = startRes.lines.first().wdl
            assertNotNull("Expected WDL permilles from UCI_ShowWDL", wdl)
            assertEquals(1000, wdl!!.total)
            val firstLine = startRes.lines.first()
            Log.i(
                TAG,
                "STOCKFISH_START engine=${stockfish.engineName} best=$bestStart depth=${firstLine.depth} " +
                    "nps=${firstLine.nps} nodes=${firstLine.nodes} elapsedMs=${startRes.elapsedMs} " +
                    "lines=${startRes.lines.size} wdl=${wdl.win}/${wdl.draw}/${wdl.loss}",
            )

            val promoFen = "8/8/8/8/8/7P/5kpK/8 b - - 0 1"
            val promoRes = stockfish.analysePosition(promoFen, depth = 10, timeLimitMs = 1200L, multipv = 1)
            assertNotNull(promoRes)
            assertEquals("g2g1q", promoRes!!.bestMove)
            val promoLine = promoRes.lines.firstOrNull()
            Log.i(
                TAG,
                "STOCKFISH_PROMO best=${promoRes.bestMove} depth=${promoLine?.depth} " +
                    "nps=${promoLine?.nps} elapsedMs=${promoRes.elapsedMs}",
            )
        } finally {
            stockfish.stop()
        }

        // 2) Verify native NEON preprocessing library load
        assertTrue("Expected libvision_prep.so loaded on arm64 hardware", NativeVisionPrep.isNativeLoaded)
        assertEquals("Expected nativePing() == 1", 1, NativeVisionPrep.nativePing())
        Log.i(TAG, "NEON_JNI loaded=${NativeVisionPrep.isNativeLoaded} ping=${NativeVisionPrep.nativePing()}")

        // 3) ONNX Vision pipeline (full flavor bundles models; slim skips gracefully if unimported)
        val modelManager = ModelManager(context)
        val prep = modelManager.ensureModelsReady()
        assumeTrue(
            "Skipping ONNX model test when slim flavor has no imported models ($prep)",
            prep is ModelPreparationResult.Ready,
        )

        val reader = FenifyBoardReader(modelManager)
        val yolo = YoloBoardLocator(modelManager)
        try {
            val startPlacement = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"
            val promoPlacement = "4k3/8/8/8/8/8/8/4K1q1"

            // Full 1080x1920 mobile scene containing an 800x800 chessboard for YOLO + Reader
            val sceneWidth = 1080
            val sceneHeight = 1920
            val boardRect = ScreenRect(140, 560, 800, 800)

            val whiteScene = renderSceneBitmap(
                sceneWidth = sceneWidth,
                sceneHeight = sceneHeight,
                boardRect = boardRect,
                placement = startPlacement,
                orientation = BoardOrientation.WHITE_BOTTOM,
            )
            val whiteBuf = bitmapToRgbaDirectBuffer(whiteScene)

            val yoloStartNs = System.nanoTime()
            val yoloResult = yolo.locateBoard(
                rgba = whiteBuf,
                imgWidth = sceneWidth,
                imgHeight = sceneHeight,
                rowStride = sceneWidth * 4,
                pixelStride = 4,
                reader = reader,
            )
            val yoloMs = (System.nanoTime() - yoloStartNs) / 1_000_000f
            assertNotNull("YOLO must detect synthetic board in scene", yoloResult)
            val detected = yoloResult!!.rect
            val iou = computeIoU(boardRect, detected)
            assertTrue("Expected YOLO IoU >= 0.85, got $iou ($detected)", iou >= 0.85f)
            val yoloProvider = modelManager.activeYoloProvider
            Log.i(
                TAG,
                "YOLO_DETECT provider=$yoloProvider elapsedMs=$yoloMs rect=$detected iou=$iou " +
                    "memBeforeClose=${readProcMemorySummary()}",
            )
            modelManager.closeYolo()
            assertTrue("Expected YOLO provider cleared after closeYolo()", modelManager.activeYoloProvider.isEmpty())
            Log.i(
                TAG,
                "YOLO_CLOSED activeYoloProvider='${modelManager.activeYoloProvider}' " +
                    "memAfterClose=${readProcMemorySummary()}",
            )

            // Warm reader passes on white_bottom, black_bottom, and g2g1q promotion
            val whiteRead = reader.readBoard(
                rgba = whiteBuf,
                imgWidth = sceneWidth,
                imgHeight = sceneHeight,
                rowStride = sceneWidth * 4,
                pixelStride = 4,
                cropRect = boardRect,
                orientation = BoardOrientation.WHITE_BOTTOM,
            )
            assertNotNull(whiteRead)
            assertEquals(64, countMatchingSquares(startPlacement, whiteRead!!.pieceChars))
            assertTrue("Warm reader latency unreasonable: ${whiteRead.latencyMs}ms", whiteRead.latencyMs > 0f)
            Log.i(
                TAG,
                "READER_WHITE provider=${whiteRead.provider} latencyMs=${whiteRead.latencyMs} " +
                    "meanConf=${whiteRead.meanConfidence} acc=64/64",
            )

            val blackScene = renderSceneBitmap(
                sceneWidth = sceneWidth,
                sceneHeight = sceneHeight,
                boardRect = boardRect,
                placement = startPlacement,
                orientation = BoardOrientation.BLACK_BOTTOM,
            )
            val blackBuf = bitmapToRgbaDirectBuffer(blackScene)
            val blackRead = reader.readBoard(
                rgba = blackBuf,
                imgWidth = sceneWidth,
                imgHeight = sceneHeight,
                rowStride = sceneWidth * 4,
                pixelStride = 4,
                cropRect = boardRect,
                orientation = BoardOrientation.BLACK_BOTTOM,
            )
            assertNotNull(blackRead)
            assertEquals(64, countMatchingSquares(startPlacement, blackRead!!.pieceChars))
            Log.i(
                TAG,
                "READER_BLACK provider=${blackRead.provider} latencyMs=${blackRead.latencyMs} " +
                    "meanConf=${blackRead.meanConfidence} acc=64/64",
            )

            val promoScene = renderSceneBitmap(
                sceneWidth = sceneWidth,
                sceneHeight = sceneHeight,
                boardRect = boardRect,
                placement = promoPlacement,
                orientation = BoardOrientation.WHITE_BOTTOM,
            )
            val promoBuf = bitmapToRgbaDirectBuffer(promoScene)
            val promoRead = reader.readBoard(
                rgba = promoBuf,
                imgWidth = sceneWidth,
                imgHeight = sceneHeight,
                rowStride = sceneWidth * 4,
                pixelStride = 4,
                cropRect = boardRect,
                orientation = BoardOrientation.WHITE_BOTTOM,
            )
            assertNotNull(promoRead)
            assertEquals(64, countMatchingSquares(promoPlacement, promoRead!!.pieceChars))
            Log.i(
                TAG,
                "READER_PROMO provider=${promoRead.provider} latencyMs=${promoRead.latencyMs} " +
                    "meanConf=${promoRead.meanConfidence} acc=64/64",
            )
            Log.i(TAG, "PIPELINE_PEAK_MEM ${readProcMemorySummary()}")
        } finally {
            modelManager.closeAll()
        }
    }

    private fun countMatchingSquares(expectedPlacement: String, actual: List<Char?>): Int {
        val expected = FenValidator.parseFenPlacement("$expectedPlacement w - - 0 1") ?: return 0
        var matches = 0
        for (i in 0 until 64) {
            if (expected[i] == actual[i]) matches++
        }
        return matches
    }

    private fun computeIoU(a: ScreenRect, b: ScreenRect): Float {
        val ix1 = max(a.left, b.left)
        val iy1 = max(a.top, b.top)
        val ix2 = min(a.right, b.right)
        val iy2 = min(a.bottom, b.bottom)
        val iw = max(0, ix2 - ix1)
        val ih = max(0, iy2 - iy1)
        val inter = iw.toLong() * ih.toLong()
        val union = a.width.toLong() * a.height + b.width.toLong() * b.height - inter
        return if (union <= 0L) 0f else inter.toFloat() / union.toFloat()
    }

    private fun bitmapToRgbaDirectBuffer(bitmap: Bitmap): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(bitmap.byteCount)
        bitmap.copyPixelsToBuffer(buf)
        buf.rewind()
        return buf
    }

    private fun renderSceneBitmap(
        sceneWidth: Int,
        sceneHeight: Int,
        boardRect: ScreenRect,
        placement: String,
        orientation: BoardOrientation,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(sceneWidth, sceneHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(22, 21, 18)) // Dark Lichess/Chess UI background

        val pieces = FenValidator.parseFenPlacement("$placement w - - 0 1")!!
        val sqSize = boardRect.width / 8f
        val lightPaint = Paint().apply { color = Color.rgb(240, 217, 181) }
        val darkPaint = Paint().apply { color = Color.rgb(181, 136, 99) }
        val blackBottom = orientation == BoardOrientation.BLACK_BOTTOM

        for (idx in 0 until 64) {
            val r = idx / 8
            val c = idx % 8
            val sr = if (blackBottom) 7 - r else r
            val sc = if (blackBottom) 7 - c else c
            val x = boardRect.left + sc * sqSize
            val y = boardRect.top + sr * sqSize
            val isLight = (r + c) % 2 == 0
            canvas.drawRect(x, y, x + sqSize, y + sqSize, if (isLight) lightPaint else darkPaint)

            pieces[idx]?.let { ch ->
                drawCburnettPiece(canvas, ch, x, y, sqSize)
            }
        }
        return bmp
    }

    private fun parseSvgPath(d: String): Path =
        PathParser().parsePathString(d).toPath().asAndroidPath()

    private fun drawCburnettPiece(
        canvas: Canvas,
        piece: Char,
        left: Float,
        top: Float,
        squareSize: Float,
    ) {
        val isWhite = piece.isUpperCase()
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isWhite) Color.WHITE else Color.rgb(20, 20, 20)
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = if (isWhite) Color.BLACK else Color.BLACK
        }
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.3f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = if (isWhite) Color.BLACK else Color.WHITE
        }

        val scale = squareSize / 45f
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(left, top)
        }
        canvas.save()
        canvas.concat(matrix)

        fun drawFilled(d: String) {
            val p = parseSvgPath(d)
            canvas.drawPath(p, fillPaint)
            canvas.drawPath(p, strokePaint)
        }

        when (piece.lowercaseChar()) {
            'p' -> drawFilled(
                "M22.5 9c-2.21 0-4 1.79-4 4 0 .89.29 1.71.78 2.38C17.33 16.5 16 18.59 16 21" +
                    "c0 2.03.94 3.84 2.41 5.03-3 1.06-7.41 5.55-7.41 13.47h23c0-7.92-4.41-12.41-7.41-13.47" +
                    "C28.06 24.84 29 23.03 29 21c0-2.41-1.33-4.5-3.28-5.62.49-.67.78-1.49.78-2.38 0-2.21-1.79-4-4-4z",
            )
            'r' -> {
                drawFilled("M9 39h27v-3H9v3zM12 36v-4h21v4H12zM11 14V9h4v2h5V9h5v2h5V9h4v5")
                drawFilled("M34 14l-3 3H14l-3-3")
                drawFilled("M31 17v12.5H14V17")
                drawFilled("M31 29.5l1.5 2.5h-20l1.5-2.5")
                canvas.drawPath(parseSvgPath("M14 17h17M14 29.5h17"), accentPaint)
            }
            'n' -> {
                drawFilled("M22 10c10.5 1 16.5 8 16 29H15c0-9 10-6.5 8-21")
                drawFilled(
                    "M24 18c.38 2.91-5.55 7.37-8 9-3 2-2.82 4.34-5 4-1.04-.94 1.41-3.04 0-3" +
                        "-1 0 .19 1.23-1 2-1 0-4 1-4-4 0-2 6-12 6-12s1.89-1.9 2-3.5c-.73-.99-.5-2-.5-3" +
                        " 1-1 3 2.5 3 2.5h2s.78-1.99 2.5-3c1 0 1 3 1 3",
                )
                val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = accentPaint.color
                }
                canvas.drawCircle(15f, 15.5f, 1.1f, eyePaint)
            }
            'b' -> {
                drawFilled(
                    "M9 36c3.39-.97 10.11.43 13.5-2 3.39 2.43 10.11 1.03 13.5 2 0 0 1.65.54 3 2" +
                        "-.68.97-1.65.99-3 .5-3.39-.97-10.11.46-13.5-1-3.39 1.46-10.11.03-13.5 1" +
                        "-1.35.49-2.32.47-3-.5 1.35-1.94 3-2 3-2z",
                )
                drawFilled(
                    "M15 32c2.5 2.5 12.5 2.5 15 0 .5-1.5 0-2 0-2 0-2.5-2.5-4-2.5-4" +
                        " 5.5-1.5 6-11.5-5-15.5-11 4-10.5 14-5 15.5 0 0-2.5 1.5-2.5 4 0 0-.5.5 0 2z",
                )
                canvas.drawCircle(22.5f, 8f, 2.5f, fillPaint)
                canvas.drawCircle(22.5f, 8f, 2.5f, strokePaint)
                canvas.drawPath(parseSvgPath("M17.5 26h10M15 30h15M22.5 15.5v5M20 18h5"), accentPaint)
            }
            'q' -> {
                val tips = listOf(6f to 12f, 14f to 9f, 22.5f to 8f, 31f to 9f, 39f to 12f)
                for ((cx, cy) in tips) {
                    canvas.drawCircle(cx, cy, 2.5f, fillPaint)
                    canvas.drawCircle(cx, cy, 2.5f, strokePaint)
                }
                drawFilled(
                    "M9 26c8.5-1.5 21-1.5 27 0l2.5-12.5L31 25l-.3-14.1-5.2 13.6-3-14.5-3 14.5" +
                        "-5.2-13.6L14 25 6.5 13.5 9 26z",
                )
                drawFilled(
                    "M9 26c0 2 1.5 2 2.5 4 1 1.5 1 1 .5 3.5-1.5 1-1.5 2.5-1.5 2.5-1.5 1.5.5 2.5.5 2.5" +
                        " 6.5 1 16.5 1 23 0 0 0 1.5-1 0-2.5 0 0 .5-1.5-1-2.5-.5-2.5-.5-2 .5-3.5" +
                        " 1-2 2.5-2 2.5-4-8.5-1.5-18.5-1.5-27 0z",
                )
                canvas.drawPath(parseSvgPath("M11.5 30c3.5-1 18.5-1 22 0M12 33.5c6-1 15-1 21 0"), accentPaint)
            }
            'k' -> {
                canvas.drawPath(parseSvgPath("M22.5 11.63V6M20 8h5"), strokePaint)
                drawFilled("M22.5 25s4.5-7.5 3-10.5c0 0-1-2.5-3-2.5s-3 2.5-3 2.5c-1.5 3 3 10.5 3 10.5")
                drawFilled(
                    "M11.5 37c5.5 3.5 15.5 3.5 21 0v-7s9-4.5 6-10.5c-4-6.5-13.5-3.5-16 4V27v-3.5" +
                        "c-3.5-7.5-13-10.5-16-4-3 6 5 10 5 10V37z",
                )
                canvas.drawPath(
                    parseSvgPath("M11.5 30c5.5-3 15.5-3 21 0M11.5 33.5c5.5-3 15.5-3 21 0M11.5 37c5.5-3 15.5-3 21 0"),
                    accentPaint,
                )
            }
        }
        canvas.restore()
    }
}
