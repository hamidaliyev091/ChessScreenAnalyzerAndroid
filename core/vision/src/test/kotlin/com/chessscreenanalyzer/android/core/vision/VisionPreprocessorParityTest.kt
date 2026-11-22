package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest

class VisionPreprocessorParityTest {
    private fun findContractsFile(): File {
        val candidates = listOf(
            File("contracts/parity_vectors.json"),
            File("../contracts/parity_vectors.json"),
            File("../../contracts/parity_vectors.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate contracts/parity_vectors.json from ${File(".").absolutePath}")
    }

    private fun buildSynthetic800Bgr(): ByteArray {
        val out = ByteArray(800 * 800 * 3)
        var idx = 0
        for (y in 0 until 800) {
            for (x in 0 until 800) {
                out[idx++] = ((x * 7 + y * 3) % 256).toByte()
                out[idx++] = ((x * 5 + y * 11) % 256).toByte()
                out[idx++] = ((x * 13 + y * 2) % 256).toByte()
            }
        }
        return out
    }

    private fun sha256FloatTensorLittleEndian(buf: FloatBuffer, count: Int): String {
        val byteBuf = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            byteBuf.putFloat(buf.get(i))
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(byteBuf.array())
        return digest.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun readerTensorAndUprightFlipMatchDesktopParityVectorsBitForBit() {
        val root = Json.parseToJsonElement(findContractsFile().readText()).jsonObject
        val vt = root.getValue("vision_tensor").jsonObject
        val expectedSha = vt.getValue("tensor_sha256").jsonPrimitive.content
        val expectedFlippedSha = vt.getValue("flipped_tensor_sha256").jsonPrimitive.content
        val expectedFirst8 = vt.getValue("sample_tensor_first8").jsonArray.map { it.jsonPrimitive.float }

        val bgr = buildSynthetic800Bgr()
        val tensor = VisionPreprocessor.prepareReaderTensorFromBgr(bgr, 800, 800, blackBottomFlip = false)
        assertEquals(VisionPreprocessor.READER_FLOATS, tensor.remaining())
        for (i in 0 until 8) {
            assertEquals("first8[$i]", expectedFirst8[i], tensor.get(i), 1e-5f)
        }
        val actualSha = sha256FloatTensorLittleEndian(tensor, VisionPreprocessor.READER_FLOATS)
        assertEquals("Unflipped tensor SHA-256 must match desktop OpenCV/NumPy", expectedSha, actualSha)

        val flippedTensor = VisionPreprocessor.prepareReaderTensorFromBgr(bgr, 800, 800, blackBottomFlip = true)
        val actualFlippedSha = sha256FloatTensorLittleEndian(flippedTensor, VisionPreprocessor.READER_FLOATS)
        assertEquals("Flipped tensor SHA-256 must match desktop flip_board_keep_pieces_upright", expectedFlippedSha, actualFlippedSha)
    }

    @Test
    fun strideSafeRgbaCropNormalizesToBgrNchwAndUprightFlipPreservesOrientation() {
        val imgW = 860
        val imgH = 840
        val pixelStride = 4
        val rowStride = imgW * pixelStride + 64 // extra row-stride padding
        val crop = ScreenRect(left = 40, top = 20, width = 800, height = 800)

        val rgba = ByteBuffer.allocateDirect(imgH * rowStride)
        // Fill crop with solid RGB=(10, 20, 250) -> BGR=(250, 20, 10)
        // plus an asymmetric green block inside top-left cell a8 (y in 10..40, x in 20..80)
        for (y in 0 until imgH) {
            for (x in 0 until imgW) {
                val off = y * rowStride + x * pixelStride
                var r = 10
                var g = 20
                var b = 250
                if (x in crop.left + 20 until crop.left + 80 && y in crop.top + 10 until crop.top + 40) {
                    r = 0
                    g = 255
                    b = 0
                }
                rgba.put(off + 0, r.toByte())
                rgba.put(off + 1, g.toByte())
                rgba.put(off + 2, b.toByte())
                rgba.put(off + 3, 255.toByte())
            }
        }
        rgba.rewind()

        // Verify unflipped BGR normalization: B=250 -> +0.96078, G=20 -> -0.84314, R=10 -> -0.92157
        val tNormal = VisionPreprocessor.prepareReaderTensor(
            rgba = rgba,
            imgWidth = imgW,
            imgHeight = imgH,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cropRect = crop,
            blackBottomFlip = false,
        )
        val hw = 300 * 300
        // Sample bottom-right pixel (y=290, x=290), outside a8 green block
        val sampleIdx = 290 * 300 + 290
        assertEquals(250f / 127.5f - 1f, tNormal.get(0 * hw + sampleIdx), 1e-4f)
        assertEquals(20f / 127.5f - 1f, tNormal.get(1 * hw + sampleIdx), 1e-4f)
        assertEquals(10f / 127.5f - 1f, tNormal.get(2 * hw + sampleIdx), 1e-4f)

        // Verify flipped upright: a8 green block (top half of a8) moves to h1 (y in 700..800, x in 700..800)
        // AND stays in the TOP half of h1 (y ~ 710..740 -> in 300px: y ~ 268..276, x ~ 270..290)
        val tFlipped = VisionPreprocessor.prepareReaderTensor(
            rgba = rgba,
            imgWidth = imgW,
            imgHeight = imgH,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cropRect = crop,
            blackBottomFlip = true,
        )
        val topHalfH1 = 272 * 300 + 280
        val botHalfH1 = 290 * 300 + 280
        assertTrue("Top half of h1 should have high green channel", tFlipped.get(1 * hw + topHalfH1) > 0.8f)
        assertTrue("Bottom half of h1 should stay base green=20", tFlipped.get(1 * hw + botHalfH1) < -0.5f)
    }

    @Test
    fun yoloPreprocessLetterboxesWith114AndMasksExcludeRectsTo128InRgb() {
        val imgW = 1920
        val imgH = 1080
        val pixelStride = 4
        val rowStride = imgW * pixelStride + 32
        val rgba = ByteBuffer.allocateDirect(imgH * rowStride)
        for (y in 0 until imgH) {
            for (x in 0 until imgW) {
                val off = y * rowStride + x * pixelStride
                rgba.put(off + 0, 200.toByte()) // R
                rgba.put(off + 1, 50.toByte())  // G
                rgba.put(off + 2, 10.toByte())  // B
                rgba.put(off + 3, 255.toByte())
            }
        }
        rgba.rewind()

        val excludes = listOf(ScreenRect(100, 100, 300, 300))
        val prep = VisionPreprocessor.prepareYoloTensor(
            rgba = rgba,
            imgWidth = imgW,
            imgHeight = imgH,
            rowStride = rowStride,
            pixelStride = pixelStride,
            excludeRects = excludes,
        )
        assertEquals(1.0 / 3.0, prep.scale, 1e-6)
        assertEquals(0, prep.padLeft)
        assertEquals(140, prep.padTop)

        val hw = 640 * 640
        // Top letterbox padding row (y=10, x=100) must be 114/255 across RGB
        val padIdx = 10 * 640 + 100
        assertEquals(114f / 255f, prep.tensor.get(0 * hw + padIdx), 1e-5f)
        assertEquals(114f / 255f, prep.tensor.get(1 * hw + padIdx), 1e-5f)
        assertEquals(114f / 255f, prep.tensor.get(2 * hw + padIdx), 1e-5f)

        // Exclude rect center (x=250, y=250) -> in 640 canvas: cx = 250/3 = 83, cy = 140 + 250/3 = 223 -> 128/255
        val exIdx = 223 * 640 + 83
        assertEquals(128f / 255f, prep.tensor.get(0 * hw + exIdx), 1e-5f)
        assertEquals(128f / 255f, prep.tensor.get(1 * hw + exIdx), 1e-5f)
        assertEquals(128f / 255f, prep.tensor.get(2 * hw + exIdx), 1e-5f)

        // Unmasked image region (x=1500, y=600) -> cx=500, cy=340 -> RGB=(200/255, 50/255, 10/255)
        val liveIdx = 340 * 640 + 500
        assertEquals(200f / 255f, prep.tensor.get(0 * hw + liveIdx), 1e-5f)
        assertEquals(50f / 255f, prep.tensor.get(1 * hw + liveIdx), 1e-5f)
        assertEquals(10f / 255f, prep.tensor.get(2 * hw + liveIdx), 1e-5f)
    }
}
