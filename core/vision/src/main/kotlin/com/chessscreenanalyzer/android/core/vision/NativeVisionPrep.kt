package com.chessscreenanalyzer.android.core.vision

import java.nio.ByteBuffer
import java.nio.FloatBuffer

/**
 * Low-level JNI bridge to `libvision_prep.so` (C++17 NEON stride-safe image preprocessing).
 *
 * Falls back gracefully when running on host JVM unit tests where Android `.so` cannot load.
 */
object NativeVisionPrep {
    @Volatile
    var loadError: String? = null
        private set

    val isNativeLoaded: Boolean = try {
        System.loadLibrary("vision_prep")
        true
    } catch (e: UnsatisfiedLinkError) {
        loadError = e.message ?: "UnsatisfiedLinkError"
        runCatching { android.util.Log.e("ChessScreenAnalyzer", "Failed loading libvision_prep.so: $loadError", e) }
        false
    } catch (e: SecurityException) {
        loadError = e.message ?: "SecurityException"
        runCatching { android.util.Log.e("ChessScreenAnalyzer", "SecurityException loading libvision_prep.so: $loadError", e) }
        false
    }

    @JvmStatic
    external fun nativePing(): Int

    @JvmStatic
    external fun nativePrepareReaderTensor(
        rgbaBuffer: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropX: Int,
        cropY: Int,
        cropW: Int,
        cropH: Int,
        blackBottomFlip: Boolean,
        sourceIsBgr: Boolean,
        outTensorBuffer: FloatBuffer,
    ): Int

    @JvmStatic
    external fun nativePrepareYoloTensor(
        rgbaBuffer: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        excludeRects: IntArray?,
        sourceIsBgr: Boolean,
        outTensorBuffer: FloatBuffer,
    ): Int

    @JvmStatic
    external fun nativeSampleTileGridLuma(
        rgbaBuffer: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        boardX: Int,
        boardY: Int,
        boardW: Int,
        boardH: Int,
        sourceIsBgr: Boolean,
        outLumas576: IntArray,
    ): Int
}
