package com.chessscreenanalyzer.android.service.capture

import android.content.Context
import android.media.projection.MediaProjection
import android.os.Handler
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import com.chessscreenanalyzer.android.core.controller.AnalysisStateMachine
import com.chessscreenanalyzer.android.core.controller.OverlayController
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.MachineState
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.OcclusionStroke
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class ScreenCapturePipelineTest {

    private class FakeMetricsProvider(
        var bounds: ScreenRect = ScreenRect(0, 0, 1080, 2400),
        var dpi: Int = 440,
        var rot: Int = Surface.ROTATION_0,
    ) : DisplayMetricsProvider {
        override fun getPhysicalDisplayBounds(): ScreenRect = bounds
        override fun getDensityDpi(): Int = dpi
        override fun getRotation(): Int = rot
    }

    private class FakeReaderHandle(
        val width: Int,
        val height: Int,
    ) : FrameReaderHandle {
        override val surface: Surface? = null
        var closed = false
        var listener: (() -> Unit)? = null
        val queuedFrames = ArrayDeque<AcquiredBufferResult?>()

        fun enqueueRgba(rgba: ByteArray, timestampNs: Long = System.nanoTime()) {
            val buf = ByteBuffer.allocateDirect(rgba.size).apply {
                put(rgba)
                rewind()
            }
            queuedFrames.addLast(
                AcquiredBufferResult(
                    buffer = buf,
                    width = width,
                    height = height,
                    rowStride = width * 4,
                    pixelStride = 4,
                    timestampNs = timestampNs,
                ),
            )
            listener?.invoke()
        }

        fun enqueueNullFrame() {
            queuedFrames.addLast(null)
        }

        override fun acquireLatestImageCopy(allocateOrReuse: (Int) -> ByteBuffer): AcquiredBufferResult? {
            if (queuedFrames.isEmpty()) return null
            val item = queuedFrames.removeFirst() ?: return null
            val dst = allocateOrReuse(item.buffer.remaining())
            dst.clear()
            dst.put(item.buffer.duplicate().apply { rewind() })
            dst.flip()
            return item.copy(buffer = dst)
        }

        override fun setOnImageAvailableListener(listener: (() -> Unit)?) {
            this.listener = listener
        }

        override fun drainPendingImages() {
            queuedFrames.clear()
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `ltpo null acquire returns cached frame with zero capture errors`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val metrics = FakeMetricsProvider(ScreenRect(0, 0, 120, 120))
        val createdReaders = ArrayList<FakeReaderHandle>()
        val pipeline = ScreenCapturePipeline(
            context = ctx,
            displayMetricsProvider = metrics,
            frameReaderFactory = object : FrameReaderFactory {
                override fun create(width: Int, height: Int, handler: Handler?): FrameReaderHandle =
                    FakeReaderHandle(width, height).also { createdReaders.add(it) }
            },
        )

        pipeline.startWithHandlesForTest()
        val reader = createdReaders.single()

        // Before any image arrives -> null, zero errors
        assertNull(pipeline.acquireLatestFrame())
        assertEquals(0, pipeline.captureErrorCount)
        assertEquals(1L, pipeline.ltpoNullAcquireCount)

        // Frame 1 arrives
        val pixels = ByteArray(120 * 120 * 4) { 42 }
        reader.enqueueRgba(pixels, timestampNs = 111_000L)
        val f1 = pipeline.acquireLatestFrame()
        assertNotNull(f1)
        f1!!.use {
            assertEquals(120, it.width)
            assertEquals(120 * 4, it.rowStride)
            assertEquals(4, it.pixelStride)
            assertEquals(111_000L, it.timestampNs)
            assertTrue(it.buffer.isDirect)
            assertEquals(42, it.buffer.get(0).toInt() and 0xFF)
        }

        // Static LTPO screen: acquireLatestImage returns null -> cached frame returned, 0 errors!
        reader.enqueueNullFrame()
        val fCached = pipeline.acquireLatestFrame()
        assertNotNull(fCached)
        fCached!!.use {
            assertEquals(111_000L, it.timestampNs)
            assertEquals(42, it.buffer.get(0).toInt() and 0xFF)
        }
        assertEquals(0, pipeline.captureErrorCount)
        assertEquals(2L, pipeline.ltpoNullAcquireCount)

        pipeline.stopCapture()
        assertTrue(reader.closed)
    }

    @Test
    fun `display rotation rebuilds reader, resizes virtual display, and disarms stateMachine`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val metrics = FakeMetricsProvider(ScreenRect(0, 0, 1080, 2400), rot = Surface.ROTATION_0)
        val readers = ArrayList<FakeReaderHandle>()
        val resizeCount = AtomicInteger(0)
        var lastResizedDims: Pair<Int, Int>? = null

        val sm = AnalysisStateMachine(
            initialConfig = ChessConfig(requireArm = false),
            initialRegion = ScreenRect(100, 1500, 800, 800), // out of bounds after landscape rotation
        )
        sm.armAutoclick()
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)

        val pipeline = ScreenCapturePipeline(
            context = ctx,
            displayMetricsProvider = metrics,
            frameReaderFactory = object : FrameReaderFactory {
                override fun create(width: Int, height: Int, handler: Handler?): FrameReaderHandle =
                    FakeReaderHandle(width, height).also { readers.add(it) }
            },
            virtualDisplayFactory = object : VirtualDisplayFactory {
                override fun create(
                    projection: MediaProjection,
                    width: Int,
                    height: Int,
                    densityDpi: Int,
                    surface: Surface?,
                    handler: Handler?,
                ): VirtualDisplayHandle = object : VirtualDisplayHandle {
                    override fun resize(width: Int, height: Int, densityDpi: Int, surface: Surface?) {
                        resizeCount.incrementAndGet()
                        lastResizedDims = width to height
                    }

                    override fun close() = Unit
                }
            },
        )
        pipeline.attachStateMachine(sm)
        pipeline.startWithHandlesForTest(
            virtualDisplayHandle = object : VirtualDisplayHandle {
                override fun resize(width: Int, height: Int, densityDpi: Int, surface: Surface?) {
                    resizeCount.incrementAndGet()
                    lastResizedDims = width to height
                }

                override fun close() = Unit
            },
        )
        assertEquals(ScreenRect(0, 0, 1080, 2400), pipeline.captureBounds.value)

        // Simulate device rotation to landscape
        metrics.rot = Surface.ROTATION_90
        metrics.bounds = ScreenRect(0, 0, 2400, 1080)
        pipeline.checkAndHandleDisplayGeometryChange()
        sm.processPendingCommands()

        assertEquals(2, readers.size)
        assertTrue(readers[0].closed)
        assertEquals(1, resizeCount.get())
        assertEquals(2400 to 1080, lastResizedDims)
        assertEquals(ScreenRect(0, 0, 2400, 1080), pipeline.captureBounds.value)
        assertFalse(sm.telemetry.value.autoclickArmed)
        assertEquals(MachineState.PAUSED, sm.state.value)

        // MediaProjection callbacks: resize mismatch & visibility lost & stop
        pipeline.onCapturedContentResizeCallback(540, 960)
        assertTrue(pipeline.singleAppDetected.value)
        pipeline.onCapturedContentVisibilityChangedCallback(false)
        sm.processPendingCommands()
        assertEquals(MachineState.PAUSED, sm.state.value)
        pipeline.onProjectionStoppedCallback()
        assertFalse(pipeline.captureActive.value)
    }

    @Test
    fun `acquireNextNonNullFrame wakes on frame arrival and single-app hud probe catches missing pill`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val metrics = FakeMetricsProvider(ScreenRect(0, 0, 200, 200))
        val readers = ArrayList<FakeReaderHandle>()
        val warnings = ArrayList<String?>()

        val sm = AnalysisStateMachine(initialConfig = ChessConfig(requireArm = false))
        sm.armAutoclick()
        sm.processPendingCommands()
        assertTrue(sm.telemetry.value.autoclickArmed)

        val fakeOverlay = object : OverlayController {
            override val flagSecureMode = MutableStateFlow(FlagSecureMode.UNKNOWN)
            override fun showBestMove(fromSq: String, toSq: String, region: ScreenRect, result: com.chessscreenanalyzer.android.core.model.AnalysisResult?, orientation: BoardOrientation) = Unit
            override fun setOrientation(orientation: BoardOrientation) = Unit
            override fun setWarning(message: String?, region: ScreenRect?) {
                warnings.add(message)
            }
            override fun flashBoardLocked(region: ScreenRect, durationMs: Long) = Unit
            override fun clearOverlay() = Unit
            override fun setOverlayVisible(visible: Boolean) = Unit
            override suspend fun setOverlayTemporarilyHidden(hidden: Boolean, waitSentinelCheck: Boolean) = Unit
            override fun currentOcclusionStrokes(region: ScreenRect): List<OcclusionStroke> = emptyList()
            override fun updateDisplayConfig(config: ChessConfig) = Unit
        }

        val pipeline = ScreenCapturePipeline(
            context = ctx,
            displayMetricsProvider = metrics,
            frameReaderFactory = object : FrameReaderFactory {
                override fun create(width: Int, height: Int, handler: Handler?): FrameReaderHandle =
                    FakeReaderHandle(width, height).also { readers.add(it) }
            },
        )
        pipeline.attachStateMachine(sm)
        pipeline.attachOverlayController(fakeOverlay)
        pipeline.startWithHandlesForTest()
        val reader = readers.single()

        // 1. acquireNextNonNullFrame waits and wakes when frame arrives
        val pending = async {
            pipeline.acquireNextNonNullFrame(timeoutMs = 500L)
        }
        delay(20)
        // Paint emerald HUD swatch (#10B981 -> R=0x10, G=0xB9, B=0x81) at (20,20,40,40)
        val emeraldBuf = ByteArray(200 * 200 * 4)
        for (y in 20 until 60) {
            for (x in 20 until 60) {
                val off = (y * 200 + x) * 4
                emeraldBuf[off] = 0x10.toByte()
                emeraldBuf[off + 1] = 0xB9.toByte()
                emeraldBuf[off + 2] = 0x81.toByte()
                emeraldBuf[off + 3] = 0xFF.toByte()
            }
        }
        reader.enqueueRgba(emeraldBuf)
        val nextFrame = pending.await()
        assertNotNull(nextFrame)
        nextFrame!!.close()

        // 2. Full-display probe with HUD visible -> false (NOT single-app!)
        reader.enqueueRgba(emeraldBuf)
        val fullDisplayProbe = pipeline.probeSingleAppHudVisibility(
            hudRegion = ScreenRect(20, 20, 40, 40),
            expectedArgb = 0xFF10B981.toInt(),
            timeoutMs = 200L,
        )
        assertFalse(fullDisplayProbe)
        assertFalse(pipeline.singleAppDetected.value)

        // 3. Single-App capture: HUD pill missing (black background only) -> true + auto-disarm!
        reader.enqueueRgba(ByteArray(200 * 200 * 4) { 0 })
        val singleAppProbe = pipeline.probeSingleAppHudVisibility(
            hudRegion = ScreenRect(20, 20, 40, 40),
            expectedArgb = 0xFF10B981.toInt(),
            timeoutMs = 200L,
        )
        sm.processPendingCommands()
        assertTrue(singleAppProbe)
        assertTrue(pipeline.singleAppDetected.value)
        assertFalse(sm.telemetry.value.autoclickArmed)
        assertTrue(warnings.any { it?.contains("Single-App", ignoreCase = true) == true })
    }

    @Test
    fun `invalidateCachedFrame purges stale black frame and drains pending images`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val metrics = FakeMetricsProvider(ScreenRect(0, 0, 120, 120))
        val createdReaders = ArrayList<FakeReaderHandle>()
        val pipeline = ScreenCapturePipeline(
            context = ctx,
            displayMetricsProvider = metrics,
            frameReaderFactory = object : FrameReaderFactory {
                override fun create(width: Int, height: Int, handler: Handler?): FrameReaderHandle =
                    FakeReaderHandle(width, height).also { createdReaders.add(it) }
            },
        )

        pipeline.startWithHandlesForTest()
        val reader = createdReaders.single()

        // Acquire solid-black probe/FLAG_SECURE frame into cache, plus queue another stale black frame
        reader.enqueueRgba(ByteArray(120 * 120 * 4) { 0 }, timestampNs = 10_000L)
        pipeline.acquireLatestFrame()!!.close()
        reader.enqueueRgba(ByteArray(120 * 120 * 4) { 0 }, timestampNs = 11_000L)

        // Purge cache + drain pending ImageReader queue -> static LTPO acquire returns null instead of black cache
        pipeline.invalidateCachedFrame()
        assertNull(pipeline.acquireLatestFrame())

        // Fresh lit frame arrives cleanly
        reader.enqueueRgba(ByteArray(120 * 120 * 4) { 180.toByte() }, timestampNs = 20_000L)
        val lit = pipeline.acquireLatestFrame()
        assertNotNull(lit)
        lit!!.use {
            assertEquals(20_000L, it.timestampNs)
            assertEquals(180, it.buffer.get(0).toInt() and 0xFF)
        }
        pipeline.stopCapture()
    }
}
