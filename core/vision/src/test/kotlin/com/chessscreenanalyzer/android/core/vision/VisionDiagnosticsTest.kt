package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.FloatBuffer

class VisionDiagnosticsTest {
    @Test
    fun `sampleFrameLuminanceStats distinguishes blank frames from rendered content`() {
        val width = 64
        val height = 64
        val black = ByteBuffer.allocateDirect(width * height * 4)
        val blackStats = VisionPreprocessor.sampleFrameLuminanceStats(
            rgba = black,
            imgWidth = width,
            imgHeight = height,
            rowStride = width * 4,
            pixelStride = 4,
        )
        assertTrue(blackStats.sampleCount > 0)
        assertTrue(blackStats.isBlankOrSecureBlocked)
        assertEquals(0, blackStats.maxLuma)

        val lit = ByteBuffer.allocateDirect(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = (y * width + x) * 4
                val valByte = if (x >= 32 && y >= 32) 180.toByte() else 0.toByte()
                lit.put(idx, valByte)
                lit.put(idx + 1, valByte)
                lit.put(idx + 2, valByte)
                lit.put(idx + 3, 255.toByte())
            }
        }
        val topLeftStats = VisionPreprocessor.sampleFrameLuminanceStats(
            rgba = lit,
            imgWidth = width,
            imgHeight = height,
            rowStride = width * 4,
            pixelStride = 4,
            cropRect = ScreenRect(0, 0, 32, 32),
        )
        assertTrue(topLeftStats.isBlankOrSecureBlocked)

        val fullStats = VisionPreprocessor.sampleFrameLuminanceStats(
            rgba = lit,
            imgWidth = width,
            imgHeight = height,
            rowStride = width * 4,
            pixelStride = 4,
        )
        assertFalse(fullStats.isBlankOrSecureBlocked)
        assertEquals(180, fullStats.maxLuma)
    }

    @Test
    fun `locateBoard reports blank frame and max YOLO confidence when no board found`() {
        val rows = 5
        val cols = 6
        val data = FloatArray(rows * cols).apply {
            this[0 * cols + 0] = 320f
            this[1 * cols + 0] = 320f
            this[2 * cols + 0] = 400f
            this[3 * cols + 0] = 400f
            this[4 * cols + 0] = 0.17f
        }
        val locator = YoloBoardLocator(
            backend = object : YoloLocatorBackend {
                override val providerName: String = "XNNPACK"
                override fun isAvailable(): Boolean = true
                override fun run(inputTensor: FloatBuffer): YoloRawOutput = YoloRawOutput(data, rows, cols)
                override fun close() = Unit
            },
        )
        val width = 640
        val height = 640
        val black = ByteBuffer.allocateDirect(width * height * 4)
        val result = locator.locateBoard(
            rgba = black,
            imgWidth = width,
            imgHeight = height,
            rowStride = width * 4,
            pixelStride = 4,
        )
        assertNull(result)
        assertEquals(0.17f, locator.lastMaxRawConfidence, 0.001f)
        assertTrue(locator.lastFrameStats?.isBlankOrSecureBlocked == true)
        assertTrue(locator.lastDiagnosticMessage.contains("BLANK_OR_SECURE_FRAME"))
        assertTrue(locator.lastDiagnosticMessage.contains("maxYoloConf=0.170"))
    }

    @Test
    fun `locateBoard captures throwing reader error in lastDiagnosticMessage`() {
        val width = 640
        val height = 640
        val lit = ByteBuffer.allocateDirect(width * height * 4)
        val arr = ByteArray(width * height * 4) { 100.toByte() }
        lit.put(arr)
        lit.rewind()

        val rows = 5
        val cols = 6
        val data = FloatArray(rows * cols).apply {
            this[0 * cols + 0] = 320f
            this[1 * cols + 0] = 320f
            this[2 * cols + 0] = 400f
            this[3 * cols + 0] = 400f
            this[4 * cols + 0] = 0.91f
        }
        val locator = YoloBoardLocator(
            backend = object : YoloLocatorBackend {
                override val providerName: String = "CPU"
                override fun isAvailable(): Boolean = true
                override fun run(inputTensor: FloatBuffer): YoloRawOutput = YoloRawOutput(data, rows, cols)
                override fun close() = Unit
            },
        )
        val throwingReader = FenifyBoardReader(
            backend = object : BoardReaderBackend {
                override val providerName: String = "CPU"
                override fun isReady(): Boolean = true
                override fun run(inputTensor: FloatBuffer): FloatArray {
                    throw IllegalStateException("ORT boom")
                }
            },
        )

        val highConfResult = locator.locateBoard(
            rgba = lit,
            imgWidth = width,
            imgHeight = height,
            rowStride = width * 4,
            pixelStride = 4,
            reader = throwingReader,
        )
        assertTrue(highConfResult != null && highConfResult.lowPieceConfidenceHint)
        assertEquals("ORT boom", locator.lastReaderError)
        assertTrue(locator.lastDiagnosticMessage.contains("readerErr=ORT boom"))

        data[4 * cols + 0] = 0.20f
        val lowConfResult = locator.locateBoard(
            rgba = lit,
            imgWidth = width,
            imgHeight = height,
            rowStride = width * 4,
            pixelStride = 4,
            confThresh = 0.15f,
            reader = throwingReader,
        )
        assertNull(lowConfResult)
        assertEquals("ORT boom", locator.lastReaderError)
        assertTrue(locator.lastDiagnosticMessage.contains("readerErr=ORT boom"))
        assertFalse(locator.lastDiagnosticMessage.contains("BLANK_OR_SECURE_FRAME"))
    }

    @Test
    fun `ModelsManifest preserves SerialName snake_case schema round-trip`() {
        val raw = """
            {
              "schema_version": 2,
              "generated_at_utc": "2026-11-22T00:00:00Z",
              "selected_format": "FP32",
              "gate_passed": true,
              "models": {
                "chess_yolo.onnx": {
                  "file": "chess_yolo.onnx",
                  "format": "FP32",
                  "size_bytes": 12345,
                  "sha256": "ABCDEF",
                  "source_fp32_size_bytes": 12345,
                  "source_fp32_sha256": "ABCDEF"
                }
              }
            }
        """.trimIndent()
        val json = Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString<ModelsManifest>(raw)
        assertEquals(2, decoded.schemaVersion)
        assertEquals("FP32", decoded.selectedFormat)
        assertTrue(decoded.gatePassed)
        val entry = decoded.models["chess_yolo.onnx"]
        assertEquals(12345L, entry?.sizeBytes)
        assertEquals("ABCDEF", entry?.sha256)
    }

    @Test
    fun `sampleFrameLuminanceStats detects near-black FLAG_SECURE frame with lit top HUD strip`() {
        val width = 144
        val height = 320
        val buf = ByteBuffer.allocateDirect(width * height * 4)
        // Lit status/HUD top bar (< 10% height, y in 0..19) while board center is black (meanLuma ~ 1.4, maxLuma = 20)
        for (y in 0 until 20) {
            for (x in 0 until width) {
                val off = (y * width + x) * 4
                buf.put(off, 20.toByte())
                buf.put(off + 1, 20.toByte())
                buf.put(off + 2, 20.toByte())
                buf.put(off + 3, 255.toByte())
            }
        }
        val stats = VisionPreprocessor.sampleFrameLuminanceStats(
            rgba = buf,
            imgWidth = width,
            imgHeight = height,
            rowStride = width * 4,
            pixelStride = 4,
        )
        assertTrue(stats.isBlankOrSecureBlocked)
        assertTrue(stats.p95Luma < 12)
        assertTrue(stats.meanLuma < 2.5f)
    }
}
