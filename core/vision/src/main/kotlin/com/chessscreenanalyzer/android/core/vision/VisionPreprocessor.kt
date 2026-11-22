package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.round

data class FrameLuminanceStats(
    val sampleCount: Int,
    val meanLuma: Float,
    val maxLuma: Int,
    val nonBlackRatio: Float,
    val p95Luma: Int = maxLuma,
    val minLuma: Int = 0,
) {
    val isBlankOrSecureBlocked: Boolean
        get() = sampleCount > 0 && meanLuma < 2.5f && p95Luma < 12 && nonBlackRatio < 0.08f
}

data class YoloPrepResult(
    val tensor: FloatBuffer,
    val scale: Double,
    val padLeft: Int,
    val padTop: Int,
    val imageWidth: Int,
    val imageHeight: Int,
)

/**
 * Stride-safe image preprocessing for Fenify (`300x300` BGR `[-1, 1]` NCHW),
 * YOLOv8 (`640x640` RGB `[0, 1]` letterbox `114` + `(128,128,128)` exclude masks),
 * and `8x8` x `3x3` luma grid sampling.
 *
 * Uses `libvision_prep.so` NEON JNI on device when direct buffers are supplied,
 * and falls back cleanly to bit-exact Kotlin math on JVM host tests.
 */
object VisionPreprocessor {
    const val READER_SIZE = 300
    const val READER_FLOATS = 3 * READER_SIZE * READER_SIZE
    const val YOLO_SIZE = 640
    const val YOLO_FLOATS = 3 * YOLO_SIZE * YOLO_SIZE
    const val TILE_SAMPLE_COUNT = 64 * 9

    private val TILE_FRACS = doubleArrayOf(0.25, 0.50, 0.75)

    fun allocateReaderBuffer(): FloatBuffer =
        ByteBuffer.allocateDirect(READER_FLOATS * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

    fun allocateYoloBuffer(): FloatBuffer =
        ByteBuffer.allocateDirect(YOLO_FLOATS * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

    fun prepareReaderTensorFromBgr(
        bgrBytes: ByteArray,
        width: Int,
        height: Int,
        blackBottomFlip: Boolean = false,
        outBuffer: FloatBuffer? = null,
    ): FloatBuffer {
        val buf = ByteBuffer.allocateDirect(bgrBytes.size).apply {
            put(bgrBytes)
            rewind()
        }
        return prepareReaderTensor(
            rgba = buf,
            imgWidth = width,
            imgHeight = height,
            rowStride = width * 3,
            pixelStride = 3,
            cropRect = ScreenRect(0, 0, width, height),
            blackBottomFlip = blackBottomFlip,
            sourceIsBgr = true,
            outBuffer = outBuffer,
        )
    }

    fun prepareReaderTensor(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropRect: ScreenRect,
        blackBottomFlip: Boolean,
        sourceIsBgr: Boolean = false,
        outBuffer: FloatBuffer? = null,
    ): FloatBuffer {
        require(imgWidth > 0 && imgHeight > 0) { "Invalid image dims: $imgWidth x $imgHeight" }
        require(pixelStride >= 3) { "pixelStride must be >= 3, got $pixelStride" }
        require(rowStride >= imgWidth * pixelStride) { "rowStride $rowStride < width*pixelStride" }
        require(
            cropRect.left >= 0 && cropRect.top >= 0 &&
                cropRect.width >= 32 && cropRect.height >= 32 &&
                cropRect.right <= imgWidth && cropRect.bottom <= imgHeight,
        ) { "Crop $cropRect out of bounds for $imgWidth x $imgHeight" }

        val out = outBuffer ?: allocateReaderBuffer()
        require(out.capacity() >= READER_FLOATS) { "Output FloatBuffer capacity < $READER_FLOATS" }
        out.clear()

        val src = if (rgba.position() != 0) rgba.slice() else rgba
        if (NativeVisionPrep.isNativeLoaded && src.isDirect && out.isDirect) {
            val rc = NativeVisionPrep.nativePrepareReaderTensor(
                rgbaBuffer = src,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                cropX = cropRect.left,
                cropY = cropRect.top,
                cropW = cropRect.width,
                cropH = cropRect.height,
                blackBottomFlip = blackBottomFlip,
                sourceIsBgr = sourceIsBgr,
                outTensorBuffer = out,
            )
            if (rc == 0) {
                out.limit(READER_FLOATS)
                out.position(0)
                return out
            }
        }

        val bgr300 = if (blackBottomFlip) {
            val bgr800 = resizeRoiToBgrU8(
                src = src,
                rowStride = rowStride,
                pixelStride = pixelStride,
                cropX = cropRect.left,
                cropY = cropRect.top,
                cropW = cropRect.width,
                cropH = cropRect.height,
                sourceIsBgr = sourceIsBgr,
                dstW = 800,
                dstH = 800,
            )
            val flipped800 = flip800KeepPiecesUpright(bgr800)
            resizeContiguousBgrU8(flipped800, 800, 800, READER_SIZE, READER_SIZE)
        } else {
            resizeRoiToBgrU8(
                src = src,
                rowStride = rowStride,
                pixelStride = pixelStride,
                cropX = cropRect.left,
                cropY = cropRect.top,
                cropW = cropRect.width,
                cropH = cropRect.height,
                sourceIsBgr = sourceIsBgr,
                dstW = READER_SIZE,
                dstH = READER_SIZE,
            )
        }

        writeBgr300ToNchw(bgr300, out)
        out.limit(READER_FLOATS)
        out.position(0)
        return out
    }

    fun prepareYoloTensorFromBgr(
        bgrBytes: ByteArray,
        width: Int,
        height: Int,
        excludeRects: List<ScreenRect> = emptyList(),
        outBuffer: FloatBuffer? = null,
    ): YoloPrepResult {
        val buf = ByteBuffer.allocateDirect(bgrBytes.size).apply {
            put(bgrBytes)
            rewind()
        }
        return prepareYoloTensor(
            rgba = buf,
            imgWidth = width,
            imgHeight = height,
            rowStride = width * 3,
            pixelStride = 3,
            excludeRects = excludeRects,
            sourceIsBgr = true,
            outBuffer = outBuffer,
        )
    }

    fun prepareYoloTensor(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        excludeRects: List<ScreenRect> = emptyList(),
        sourceIsBgr: Boolean = false,
        outBuffer: FloatBuffer? = null,
    ): YoloPrepResult {
        require(imgWidth >= 16 && imgHeight >= 16) { "Image too small for YOLO: $imgWidth x $imgHeight" }
        require(pixelStride >= 3) { "pixelStride must be >= 3, got $pixelStride" }
        require(rowStride >= imgWidth * pixelStride) { "rowStride $rowStride < width*pixelStride" }

        val out = outBuffer ?: allocateYoloBuffer()
        require(out.capacity() >= YOLO_FLOATS) { "Output FloatBuffer capacity < $YOLO_FLOATS" }
        out.clear()

        val scale = min(YOLO_SIZE.toDouble() / imgWidth.toDouble(), YOLO_SIZE.toDouble() / imgHeight.toDouble())
        val nw = maxOf(1, round(imgWidth * scale).toInt())
        val nh = maxOf(1, round(imgHeight * scale).toInt())
        val padLeft = (YOLO_SIZE - nw) / 2
        val padTop = (YOLO_SIZE - nh) / 2

        val flatExcludes = if (excludeRects.isEmpty()) {
            null
        } else {
            IntArray(excludeRects.size * 4).also { arr ->
                for (i in excludeRects.indices) {
                    val r = excludeRects[i]
                    arr[i * 4 + 0] = r.left
                    arr[i * 4 + 1] = r.top
                    arr[i * 4 + 2] = r.width
                    arr[i * 4 + 3] = r.height
                }
            }
        }

        val src = if (rgba.position() != 0) rgba.slice() else rgba
        if (NativeVisionPrep.isNativeLoaded && src.isDirect && out.isDirect) {
            val rc = NativeVisionPrep.nativePrepareYoloTensor(
                rgbaBuffer = src,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                excludeRects = flatExcludes,
                sourceIsBgr = sourceIsBgr,
                outTensorBuffer = out,
            )
            if (rc == 0) {
                out.limit(YOLO_FLOATS)
                out.position(0)
                return YoloPrepResult(out, scale, padLeft, padTop, imgWidth, imgHeight)
            }
        }

        // Pure-Kotlin fallback matching C++ & OpenCV INTER_LINEAR + RGB [0, 1] + (114) letterbox
        val cleanExcludes = excludeRects.mapNotNull { r ->
            val x1 = maxOf(0, r.left)
            val y1 = maxOf(0, r.top)
            val x2 = minOf(imgWidth, r.right)
            val y2 = minOf(imgHeight, r.bottom)
            if (x2 > x1 && y2 > y1) ScreenRect(x1, y1, x2 - x1, y2 - y1) else null
        }

        val hw = YOLO_SIZE * YOLO_SIZE
        val padNorm = 114.0f / 255.0f
        for (i in 0 until 3 * hw) {
            out.put(i, padNorm)
        }

        val wx = buildBilinearTable(imgWidth, nw)
        val wy = buildBilinearTable(imgHeight, nh)
        val rOff = if (sourceIsBgr) 2 else 0
        val gOff = 1
        val bOff = if (sourceIsBgr) 0 else 2

        for (dy in 0 until nh) {
            val sy0 = wy.starts[dy]
            val syLen = wy.lens[dy]
            val wyOff = wy.wOffsets[dy]
            val rowOff = (padTop + dy) * YOLO_SIZE + padLeft

            for (dx in 0 until nw) {
                val sx0 = wx.starts[dx]
                val sxLen = wx.lens[dx]
                val wxOff = wx.wOffsets[dx]

                var rAcc = 0f
                var gAcc = 0f
                var bAcc = 0f
                for (ky in 0 until syLen) {
                    val sy = sy0 + ky
                    val wyVal = wy.weights[wyOff + ky]
                    val rowBase = sy * rowStride
                    for (kx in 0 until sxLen) {
                        val sx = sx0 + kx
                        val w = wyVal * wx.weights[wxOff + kx]
                        if (isInRects(sx, sy, cleanExcludes)) {
                            rAcc += 128f * w
                            gAcc += 128f * w
                            bAcc += 128f * w
                        } else {
                            val off = rowBase + sx * pixelStride
                            rAcc += (src.get(off + rOff).toInt() and 0xFF) * w
                            gAcc += (src.get(off + gOff).toInt() and 0xFF) * w
                            bAcc += (src.get(off + bOff).toInt() and 0xFF) * w
                        }
                    }
                }
                val outIdx = rowOff + dx
                out.put(outIdx, clampRoundToU8(rAcc) / 255.0f)
                out.put(hw + outIdx, clampRoundToU8(gAcc) / 255.0f)
                out.put(2 * hw + outIdx, clampRoundToU8(bAcc) / 255.0f)
            }
        }

        out.limit(YOLO_FLOATS)
        out.position(0)
        return YoloPrepResult(out, scale, padLeft, padTop, imgWidth, imgHeight)
    }

    fun sampleTileGridLuma(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        boardRect: ScreenRect,
        sourceIsBgr: Boolean = false,
        outLumas576: IntArray = IntArray(TILE_SAMPLE_COUNT),
    ): IntArray {
        require(imgWidth > 0 && imgHeight > 0) { "Invalid image dims: $imgWidth x $imgHeight" }
        require(pixelStride >= 3 && rowStride >= imgWidth * pixelStride) { "Invalid stride $rowStride / $pixelStride" }
        require(boardRect.width >= 8 && boardRect.height >= 8) { "Board rect too small: $boardRect" }
        require(outLumas576.size >= TILE_SAMPLE_COUNT) { "outLumas576 must have size >= $TILE_SAMPLE_COUNT" }

        val src = if (rgba.position() != 0) rgba.slice() else rgba
        if (NativeVisionPrep.isNativeLoaded && src.isDirect) {
            val rc = NativeVisionPrep.nativeSampleTileGridLuma(
                rgbaBuffer = src,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                boardX = boardRect.left,
                boardY = boardRect.top,
                boardW = boardRect.width,
                boardH = boardRect.height,
                sourceIsBgr = sourceIsBgr,
                outLumas576 = outLumas576,
            )
            if (rc == 0) return outLumas576
        }

        val rOff = if (sourceIsBgr) 2 else 0
        val gOff = 1
        val bOff = if (sourceIsBgr) 0 else 2
        var idx = 0
        for (tileR in 0 until 8) {
            for (tileC in 0 until 8) {
                for (syIdx in 0 until 3) {
                    val py = (boardRect.top + (((tileR + TILE_FRACS[syIdx]) * boardRect.height) / 8.0).toInt())
                        .coerceIn(0, imgHeight - 1)
                    val rowBase = py * rowStride
                    for (sxIdx in 0 until 3) {
                        val px = (boardRect.left + (((tileC + TILE_FRACS[sxIdx]) * boardRect.width) / 8.0).toInt())
                            .coerceIn(0, imgWidth - 1)
                        val off = rowBase + px * pixelStride
                        val r = src.get(off + rOff).toInt() and 0xFF
                        val g = src.get(off + gOff).toInt() and 0xFF
                        val b = src.get(off + bOff).toInt() and 0xFF
                        outLumas576[idx++] = (77 * r + 150 * g + 29 * b) shr 8
                    }
                }
            }
        }
        return outLumas576
    }

    /** Compute screen `(x, y)` coordinates for all `64 * 9 = 576` tile sample points. */
    fun tileSampleCoordinates(imgWidth: Int, imgHeight: Int, boardRect: ScreenRect): IntArray {
        val coords = IntArray(TILE_SAMPLE_COUNT * 2)
        var idx = 0
        for (tileR in 0 until 8) {
            for (tileC in 0 until 8) {
                for (syIdx in 0 until 3) {
                    val py = (boardRect.top + (((tileR + TILE_FRACS[syIdx]) * boardRect.height) / 8.0).toInt())
                        .coerceIn(0, imgHeight - 1)
                    for (sxIdx in 0 until 3) {
                        val px = (boardRect.left + (((tileC + TILE_FRACS[sxIdx]) * boardRect.width) / 8.0).toInt())
                            .coerceIn(0, imgWidth - 1)
                        coords[idx++] = px
                        coords[idx++] = py
                    }
                }
            }
        }
        return coords
    }

    /** Extract a contiguous BGR uint8 crop around [rect] for Sobel edge snapping. */
    fun extractBgrCrop(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        rect: ScreenRect,
        sourceIsBgr: Boolean = false,
    ): ByteArray {
        val x1 = rect.left.coerceIn(0, imgWidth - 1)
        val y1 = rect.top.coerceIn(0, imgHeight - 1)
        val x2 = rect.right.coerceIn(x1 + 1, imgWidth)
        val y2 = rect.bottom.coerceIn(y1 + 1, imgHeight)
        val cw = x2 - x1
        val ch = y2 - y1
        val out = ByteArray(cw * ch * 3)
        val src = if (rgba.position() != 0) rgba.slice() else rgba
        val bOff = if (sourceIsBgr) 0 else 2
        val gOff = 1
        val rOff = if (sourceIsBgr) 2 else 0

        var dstIdx = 0
        for (y in y1 until y2) {
            val rowBase = y * rowStride
            for (x in x1 until x2) {
                val off = rowBase + x * pixelStride
                out[dstIdx++] = src.get(off + bOff)
                out[dstIdx++] = src.get(off + gOff)
                out[dstIdx++] = src.get(off + rOff)
            }
        }
        return out
    }

    private class ResizeTable(
        val starts: IntArray,
        val lens: IntArray,
        val wOffsets: IntArray,
        val weights: FloatArray,
    )

    private fun buildAreaDownsampleTable(srcSize: Int, dstSize: Int): ResizeTable {
        val starts = IntArray(dstSize)
        val lens = IntArray(dstSize)
        val wOffsets = IntArray(dstSize)
        val scale = srcSize.toDouble() / dstSize.toDouble()
        val weightList = ArrayList<Float>(dstSize * (ceil(scale).toInt() + 3))

        for (d in 0 until dstSize) {
            val f1 = d * scale
            val f2 = f1 + scale
            val s1 = ceil(f1).toInt()
            val s2 = floor(f2).toInt()

            val offset = weightList.size
            var start = -1
            if (s1 - f1 > 1e-3 && s1 - 1 in 0 until srcSize) {
                start = s1 - 1
                weightList.add(((s1 - f1) / scale).toFloat())
            }
            val loopStart = maxOf(0, s1)
            val loopEnd = minOf(s2, srcSize)
            if (loopStart < loopEnd && start < 0) {
                start = loopStart
            }
            for (s in loopStart until loopEnd) {
                weightList.add((1.0 / scale).toFloat())
            }
            if (s2 in 0 until srcSize && f2 - s2 > 1e-3) {
                if (start < 0) start = s2
                weightList.add(((f2 - s2) / scale).toFloat())
            }

            val len = weightList.size - offset
            if (len <= 0) {
                starts[d] = floor(f1).toInt().coerceIn(0, srcSize - 1)
                lens[d] = 1
                wOffsets[d] = offset
                weightList.add(1.0f)
            } else {
                starts[d] = start
                lens[d] = len
                wOffsets[d] = offset
            }
        }
        return ResizeTable(starts, lens, wOffsets, weightList.toFloatArray())
    }

    private fun buildBilinearTable(srcSize: Int, dstSize: Int): ResizeTable {
        val starts = IntArray(dstSize)
        val lens = IntArray(dstSize)
        val wOffsets = IntArray(dstSize)
        val weights = FloatArray(dstSize * 2)
        val scale = srcSize.toDouble() / dstSize.toDouble()
        var wIdx = 0

        for (d in 0 until dstSize) {
            val sf = ((d + 0.5) * scale - 0.5).coerceIn(0.0, (srcSize - 1).toDouble())
            val s0 = floor(sf).toInt()
            val s1 = minOf(s0 + 1, srcSize - 1)
            val alpha = (sf - s0).toFloat()
            wOffsets[d] = wIdx
            starts[d] = s0
            if (s0 == s1) {
                lens[d] = 1
                weights[wIdx++] = 1.0f
            } else {
                lens[d] = 2
                weights[wIdx++] = 1.0f - alpha
                weights[wIdx++] = alpha
            }
        }
        return ResizeTable(starts, lens, wOffsets, weights.copyOf(wIdx))
    }

    private fun buildResizeTable(srcSize: Int, dstSize: Int): ResizeTable =
        if (srcSize >= dstSize) buildAreaDownsampleTable(srcSize, dstSize) else buildBilinearTable(srcSize, dstSize)

    private fun clampRoundToU8(v: Float): Int {
        val r = round(v)
        return when {
            r <= 0f -> 0
            r >= 255f -> 255
            else -> r.toInt()
        }
    }

    private fun resizeRoiToBgrU8(
        src: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        cropX: Int,
        cropY: Int,
        cropW: Int,
        cropH: Int,
        sourceIsBgr: Boolean,
        dstW: Int,
        dstH: Int,
    ): ByteArray {
        val out = ByteArray(dstW * dstH * 3)
        val bOff = if (sourceIsBgr) 0 else 2
        val gOff = 1
        val rOff = if (sourceIsBgr) 2 else 0

        if (cropW == dstW && cropH == dstH) {
            var dstIdx = 0
            for (y in 0 until dstH) {
                val rowBase = (cropY + y) * rowStride + cropX * pixelStride
                for (x in 0 until dstW) {
                    val off = rowBase + x * pixelStride
                    out[dstIdx++] = src.get(off + bOff)
                    out[dstIdx++] = src.get(off + gOff)
                    out[dstIdx++] = src.get(off + rOff)
                }
            }
            return out
        }

        val wx = buildResizeTable(cropW, dstW)
        val wy = buildResizeTable(cropH, dstH)
        val horiz = FloatArray(cropH * dstW * 3)

        for (sy in 0 until cropH) {
            val rowBase = (cropY + sy) * rowStride + cropX * pixelStride
            val hRowBase = sy * dstW * 3
            for (dx in 0 until dstW) {
                val sx0 = wx.starts[dx]
                val sLen = wx.lens[dx]
                val wOff = wx.wOffsets[dx]
                var b = 0f
                var g = 0f
                var r = 0f
                for (k in 0 until sLen) {
                    val pxOff = rowBase + (sx0 + k) * pixelStride
                    val w = wx.weights[wOff + k]
                    b += (src.get(pxOff + bOff).toInt() and 0xFF) * w
                    g += (src.get(pxOff + gOff).toInt() and 0xFF) * w
                    r += (src.get(pxOff + rOff).toInt() and 0xFF) * w
                }
                val hIdx = hRowBase + dx * 3
                horiz[hIdx] = b
                horiz[hIdx + 1] = g
                horiz[hIdx + 2] = r
            }
        }

        val hRowStride = dstW * 3
        for (dy in 0 until dstH) {
            val sy0 = wy.starts[dy]
            val sLen = wy.lens[dy]
            val wOff = wy.wOffsets[dy]
            val dstRowBase = dy * dstW * 3
            for (dx in 0 until dstW) {
                var b = 0f
                var g = 0f
                var r = 0f
                for (k in 0 until sLen) {
                    val hIdx = (sy0 + k) * hRowStride + dx * 3
                    val w = wy.weights[wOff + k]
                    b += horiz[hIdx] * w
                    g += horiz[hIdx + 1] * w
                    r += horiz[hIdx + 2] * w
                }
                val outIdx = dstRowBase + dx * 3
                out[outIdx] = clampRoundToU8(b).toByte()
                out[outIdx + 1] = clampRoundToU8(g).toByte()
                out[outIdx + 2] = clampRoundToU8(r).toByte()
            }
        }
        return out
    }

    private fun resizeContiguousBgrU8(
        srcBgr: ByteArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
    ): ByteArray {
        val buf = ByteBuffer.wrap(srcBgr)
        return resizeRoiToBgrU8(
            src = buf,
            rowStride = srcW * 3,
            pixelStride = 3,
            cropX = 0,
            cropY = 0,
            cropW = srcW,
            cropH = srcH,
            sourceIsBgr = true,
            dstW = dstW,
            dstH = dstH,
        )
    }

    private fun flip800KeepPiecesUpright(src800: ByteArray): ByteArray {
        val dst800 = ByteArray(800 * 800 * 3)
        val cell = 100
        val rowBytes = 800 * 3
        val cellRowBytes = cell * 3
        for (tr in 0 until 8) {
            val sr = 7 - tr
            for (tc in 0 until 8) {
                val sc = 7 - tc
                for (iy in 0 until cell) {
                    val srcPos = (sr * cell + iy) * rowBytes + sc * cellRowBytes
                    val dstPos = (tr * cell + iy) * rowBytes + tc * cellRowBytes
                    System.arraycopy(src800, srcPos, dst800, dstPos, cellRowBytes)
                }
            }
        }
        return dst800
    }

    private fun writeBgr300ToNchw(bgr300: ByteArray, out: FloatBuffer) {
        val hw = READER_SIZE * READER_SIZE
        for (i in 0 until hw) {
            val b = (bgr300[i * 3].toInt() and 0xFF).toFloat()
            val g = (bgr300[i * 3 + 1].toInt() and 0xFF).toFloat()
            val r = (bgr300[i * 3 + 2].toInt() and 0xFF).toFloat()
            out.put(i, (b / 127.5f) - 1.0f)
            out.put(hw + i, (g / 127.5f) - 1.0f)
            out.put(2 * hw + i, (r / 127.5f) - 1.0f)
        }
    }

    fun sampleFrameLuminanceStats(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropRect: ScreenRect? = null,
        sourceIsBgr: Boolean = false,
        gridSteps: Int = 12,
    ): FrameLuminanceStats {
        if (imgWidth <= 0 || imgHeight <= 0 || rowStride <= 0 || pixelStride < 3) {
            return FrameLuminanceStats(sampleCount = 0, meanLuma = 0f, maxLuma = 0, nonBlackRatio = 0f, p95Luma = 0, minLuma = 0)
        }
        val defaultTop = if (cropRect == null && imgHeight >= 32) (imgHeight * 0.10f).toInt() else 0
        val defaultBottom = if (cropRect == null && imgHeight >= 32) (imgHeight * 0.92f).toInt().coerceAtLeast(defaultTop + 1) else imgHeight
        val left = (cropRect?.left ?: 0).coerceIn(0, imgWidth - 1)
        val top = (cropRect?.top ?: defaultTop).coerceIn(0, imgHeight - 1)
        val right = (cropRect?.right ?: imgWidth).coerceIn(left + 1, imgWidth)
        val bottom = (cropRect?.bottom ?: defaultBottom).coerceIn(top + 1, imgHeight)
        val w = right - left
        val h = bottom - top
        val steps = gridSteps.coerceIn(4, 24)
        val buf = rgba.duplicate()
        val cap = buf.capacity()
        val samples = IntArray(steps * steps)
        var sumLuma = 0L
        var maxLuma = 0
        var nonBlack = 0
        var count = 0
        for (gy in 0 until steps) {
            val y = top + ((gy + 0.5f) * h / steps).toInt().coerceIn(0, h - 1)
            val rowBase = y * rowStride
            for (gx in 0 until steps) {
                val x = left + ((gx + 0.5f) * w / steps).toInt().coerceIn(0, w - 1)
                val idx = rowBase + x * pixelStride
                if (idx < 0 || idx + 2 >= cap) continue
                val c0 = buf.get(idx).toInt() and 0xFF
                val c1 = buf.get(idx + 1).toInt() and 0xFF
                val c2 = buf.get(idx + 2).toInt() and 0xFF
                val r = if (sourceIsBgr) c2 else c0
                val g = c1
                val b = if (sourceIsBgr) c0 else c2
                val luma = ((299 * r + 587 * g + 114 * b) / 1000).coerceIn(0, 255)
                samples[count] = luma
                sumLuma += luma
                if (luma > maxLuma) maxLuma = luma
                if (luma > 4) nonBlack++
                count++
            }
        }
        if (count == 0) {
            return FrameLuminanceStats(sampleCount = 0, meanLuma = 0f, maxLuma = 0, nonBlackRatio = 0f, p95Luma = 0, minLuma = 0)
        }
        java.util.Arrays.sort(samples, 0, count)
        val minLuma = samples[0]
        val p95Luma = samples[((count - 1) * 95) / 100]
        return FrameLuminanceStats(
            sampleCount = count,
            meanLuma = sumLuma.toFloat() / count.toFloat(),
            maxLuma = maxLuma,
            nonBlackRatio = nonBlack.toFloat() / count.toFloat(),
            p95Luma = p95Luma,
            minLuma = minLuma,
        )
    }

    private fun isInRects(x: Int, y: Int, rects: List<ScreenRect>): Boolean {
        for (i in rects.indices) {
            val r = rects[i]
            if (x >= r.left && x < r.right && y >= r.top && y < r.bottom) {
                return true
            }
        }
        return false
    }
}
