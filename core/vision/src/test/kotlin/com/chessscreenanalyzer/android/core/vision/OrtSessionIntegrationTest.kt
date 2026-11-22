package com.chessscreenanalyzer.android.core.vision

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ScreenRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
class OrtSessionIntegrationTest {
    private fun findFullModelsDir(): File {
        val candidates = listOf(
            File("app/src/full/assets/models"),
            File("../app/src/full/assets/models"),
            File("../../app/src/full/assets/models"),
        )
        return candidates.firstOrNull { File(it, ModelManager.BOARD_READER_FILE).isFile }
            ?: error("Could not locate app/src/full/assets/models from ${File(".").absolutePath}")
    }

    @Test
    fun modelManagerAndOrtBackendsRunRealBoardReaderAndCloseYoloImmediately() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val modelsDir = findFullModelsDir()
        val manager = ModelManager(ctx, modelsDir = modelsDir)
        assertTrue(manager.areModelsPresent())

        try {
            // 1. Real board_reader.onnx via ModelManager + OrtBoardReaderBackend + FenifyBoardReader
            val reader = FenifyBoardReader(manager)
            val boardRgba = renderCheckerboardRgba(640, 640)
            val read = reader.readBoard(
                rgba = boardRgba,
                imgWidth = 640,
                imgHeight = 640,
                rowStride = 640 * 4,
                pixelStride = 4,
                cropRect = ScreenRect(0, 0, 640, 640),
                orientation = BoardOrientation.WHITE_BOTTOM,
            )
            assertNotNull(read)
            read!!
            assertEquals(64, read.pieceChars.size)
            assertTrue("Empty board should predict mostly empty squares", read.pieceChars.count { it == null } >= 56)
            assertEquals(1.0f, read.squareProbs64x13[0].sum(), 1e-3f)
            assertTrue(read.provider == "XNNPACK" || read.provider == "CPU")

            // 2. Real chess_yolo.onnx via ModelManager + OrtYoloLocatorBackend + YoloBoardLocator
            val locator = YoloBoardLocator(manager)
            val sceneRgba = renderSceneWithCheckerboardRgba(1280, 960, ScreenRect(320, 160, 640, 640))
            val detected = locator.locateBoard(
                rgba = sceneRgba,
                imgWidth = 1280,
                imgHeight = 960,
                rowStride = 1280 * 4,
                pixelStride = 4,
                reader = reader,
            )
            assertNotNull("YOLO should detect rendered 640x640 chessboard", detected)
            val iou = SobelBoardSnapper.boxIoU(detected!!.rect, ScreenRect(320, 160, 640, 640))
            assertTrue("Expected detected board IoU > 0.85, got $iou", iou > 0.85f)
            // Verify YOLO session was immediately unloaded right after locateBoard()
            assertEquals("", manager.activeYoloProvider)

            // 3. Synthetic 1440x3168 portrait full-width edge-to-edge board (x = 0..1440)
            val portraitBoard = ScreenRect(0, 864, 1440, 1440)
            val portraitScene = renderSceneWithCheckerboardRgba(1440, 3168, portraitBoard)
            val portraitDetected = locator.locateBoard(
                rgba = portraitScene,
                imgWidth = 1440,
                imgHeight = 3168,
                rowStride = 1440 * 4,
                pixelStride = 4,
                reader = reader,
            )
            assertNotNull("YOLO should detect 1440x3168 edge-to-edge portrait board", portraitDetected)
            val pRect = portraitDetected!!.rect
            assertTrue("Portrait rect right must be <= 1440 (got ${pRect.right})", pRect.right <= 1440)
            assertTrue("Portrait rect left must be >= 0 (got ${pRect.left})", pRect.left >= 0)
            val pIoU = SobelBoardSnapper.boxIoU(pRect, portraitBoard)
            assertTrue("Expected 1440x3168 edge-to-edge IoU >= 0.96, got $pIoU ($pRect)", pIoU >= 0.96f)
            assertEquals("", manager.activeYoloProvider)
        } finally {
            manager.closeAll()
        }
    }

    private fun renderCheckerboardRgba(w: Int, h: Int): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        for (y in 0 until h) {
            val r = (y * 8) / h
            for (x in 0 until w) {
                val c = (x * 8) / w
                val isLight = (r + c) % 2 == 0
                val off = (y * w + x) * 4
                buf.put(off + 0, (if (isLight) 240 else 181).toByte())
                buf.put(off + 1, (if (isLight) 217 else 136).toByte())
                buf.put(off + 2, (if (isLight) 181 else 99).toByte())
                buf.put(off + 3, 255.toByte())
            }
        }
        buf.rewind()
        return buf
    }

    private fun renderSceneWithCheckerboardRgba(w: Int, h: Int, board: ScreenRect): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val off = (y * w + x) * 4
                if (x in board.left until board.right && y in board.top until board.bottom) {
                    val r = ((y - board.top) * 8) / board.height
                    val c = ((x - board.left) * 8) / board.width
                    val isLight = (r + c) % 2 == 0
                    buf.put(off + 0, (if (isLight) 240 else 181).toByte())
                    buf.put(off + 1, (if (isLight) 217 else 136).toByte())
                    buf.put(off + 2, (if (isLight) 181 else 99).toByte())
                } else {
                    buf.put(off + 0, 24.toByte())
                    buf.put(off + 1, 24.toByte())
                    buf.put(off + 2, 24.toByte())
                }
                buf.put(off + 3, 255.toByte())
            }
        }
        buf.rewind()
        return buf
    }
}
