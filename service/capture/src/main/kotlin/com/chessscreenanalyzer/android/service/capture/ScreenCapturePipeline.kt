package com.chessscreenanalyzer.android.service.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.view.Surface
import com.chessscreenanalyzer.android.core.controller.AnalysisStateMachine
import com.chessscreenanalyzer.android.core.controller.CapturedFrame
import com.chessscreenanalyzer.android.core.controller.OverlayController
import com.chessscreenanalyzer.android.core.controller.ScreenFrameSource
import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class RawAcquiredImage(
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val pixelStride: Int,
    val timestampNs: Long,
    val copyIntoDirectBuffer: (allocateOrReuse: (Int) -> ByteBuffer) -> ByteBuffer?,
)

interface FrameReaderHandle : AutoCloseable {
    val surface: Surface?
    fun acquireLatestImageCopy(allocateOrReuse: (Int) -> ByteBuffer): AcquiredBufferResult?
    fun setOnImageAvailableListener(listener: (() -> Unit)?)
    fun drainPendingImages() {}
}

data class AcquiredBufferResult(
    val buffer: ByteBuffer,
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val pixelStride: Int,
    val timestampNs: Long,
)

interface VirtualDisplayHandle : AutoCloseable {
    fun resize(width: Int, height: Int, densityDpi: Int, surface: Surface?)
}

interface FrameReaderFactory {
    fun create(width: Int, height: Int, handler: Handler?): FrameReaderHandle
}

interface VirtualDisplayFactory {
    fun create(
        projection: MediaProjection,
        width: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface?,
        handler: Handler?,
    ): VirtualDisplayHandle?
}

@SuppressLint("WrongConstant")
class AndroidFrameReaderFactory : FrameReaderFactory {
    override fun create(width: Int, height: Int, handler: Handler?): FrameReaderHandle {
        val reader = ImageReader.newInstance(
            width.coerceAtLeast(1),
            height.coerceAtLeast(1),
            PixelFormat.RGBA_8888,
            2,
        )
        return object : FrameReaderHandle {
            override val surface: Surface
                get() = reader.surface

            override fun acquireLatestImageCopy(
                allocateOrReuse: (Int) -> ByteBuffer,
            ): AcquiredBufferResult? {
                val image = reader.acquireLatestImage() ?: return null
                return try {
                    val planes = image.planes
                    if (planes.isEmpty()) return null
                    val plane = planes[0]
                    val src = plane.buffer.duplicate().apply { rewind() }
                    val needed = src.remaining()
                    if (needed <= 0) return null
                    val dst = allocateOrReuse(needed)
                    dst.clear()
                    dst.put(src)
                    dst.flip()
                    AcquiredBufferResult(
                        buffer = dst,
                        width = image.width,
                        height = image.height,
                        rowStride = plane.rowStride,
                        pixelStride = plane.pixelStride,
                        timestampNs = image.timestamp,
                    )
                } finally {
                    image.close()
                }
            }

            override fun setOnImageAvailableListener(listener: (() -> Unit)?) {
                if (listener == null) {
                    reader.setOnImageAvailableListener(null, handler)
                } else {
                    reader.setOnImageAvailableListener({ listener() }, handler)
                }
            }

            override fun drainPendingImages() {
                runCatching { reader.acquireLatestImage()?.close() }
            }

            override fun close() {
                runCatching { reader.setOnImageAvailableListener(null, null) }
                runCatching { reader.close() }
            }
        }
    }
}

class AndroidVirtualDisplayFactory : VirtualDisplayFactory {
    override fun create(
        projection: MediaProjection,
        width: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface?,
        handler: Handler?,
    ): VirtualDisplayHandle? {
        val vd: VirtualDisplay = projection.createVirtualDisplay(
            "ChessScreenAnalyzerCapture",
            width.coerceAtLeast(1),
            height.coerceAtLeast(1),
            densityDpi.coerceAtLeast(1),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            handler,
        ) ?: return null
        return object : VirtualDisplayHandle {
            override fun resize(width: Int, height: Int, densityDpi: Int, surface: Surface?) {
                vd.setSurface(surface)
                vd.resize(width.coerceAtLeast(1), height.coerceAtLeast(1), densityDpi.coerceAtLeast(1))
            }

            override fun close() {
                runCatching { vd.release() }
            }
        }
    }
}

/**
 * High-efficiency MediaProjection -> ImageReader (`RGBA_8888`, `maxImages=2`) pipeline implementing [ScreenFrameSource].
 *
 * Key guarantees:
 * - Always wraps `acquireLatestImage()` inside `try/finally { image.close() }`
 * - 120 Hz LTPO VRR safe: `acquireLatestImage() == null` returns the cached snapshot without throwing or counting errors
 * - Registers `MediaProjection.Callback` *before* `createVirtualDisplay()`
 * - Listens to `DisplayManager.DisplayListener` for rotation/resize and notifies `stateMachine.onDisplayGeometryChanged`
 * - Provides Single-App HUD visibility probing (`probeSingleAppHudVisibility`)
 */
class ScreenCapturePipeline(
    private val context: Context,
    private val displayMetricsProvider: DisplayMetricsProvider = AndroidDisplayMetricsProvider(context),
    private val frameReaderFactory: FrameReaderFactory = AndroidFrameReaderFactory(),
    private val virtualDisplayFactory: VirtualDisplayFactory = AndroidVirtualDisplayFactory(),
) : ScreenFrameSource {

    private class SnapshotSlot(
        val buffer: ByteBuffer,
        var width: Int = 0,
        var height: Int = 0,
        var rowStride: Int = 0,
        var pixelStride: Int = 0,
        var timestampNs: Long = 0L,
        var seq: Long = 0L,
        val inUse: AtomicInteger = AtomicInteger(0),
    )

    private val _captureBounds = MutableStateFlow<ScreenRect?>(null)
    override val captureBounds: StateFlow<ScreenRect?> = _captureBounds.asStateFlow()

    private val _singleAppDetected = MutableStateFlow(false)
    override val singleAppDetected: StateFlow<Boolean> = _singleAppDetected.asStateFlow()

    private val _captureActive = MutableStateFlow(false)
    override val captureActive: StateFlow<Boolean> = _captureActive.asStateFlow()

    private val pipelineLock = Any()
    private val waitersLock = Any()
    private val frameWaiters = ArrayList<CompletableDeferred<Unit>>()

    private val bufferPool = ArrayList<SnapshotSlot>(4)
    private var cachedSlot: SnapshotSlot? = null
    private var frameSeq: Long = 0L
    private var lastReturnedSeq: Long = 0L

    private val nullAcquireCountCounter = AtomicLong(0L)
    private val errorCountCounter = AtomicInteger(0)

    val ltpoNullAcquireCount: Long
        get() = nullAcquireCountCounter.get()

    val captureErrorCount: Int
        get() = errorCountCounter.get()

    @Volatile
    private var stateMachine: AnalysisStateMachine? = null

    @Volatile
    private var overlayController: OverlayController? = null

    @Volatile
    private var onProjectionStoppedListener: (() -> Unit)? = null

    private var handlerThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var frameReader: FrameReaderHandle? = null
    private var virtualDisplay: VirtualDisplayHandle? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var currentRotation: Int = -1

    fun attachStateMachine(machine: AnalysisStateMachine?) {
        stateMachine = machine
    }

    fun attachOverlayController(controller: OverlayController?) {
        overlayController = controller
    }

    fun startProjection(
        projection: MediaProjection,
        onStopped: (() -> Unit)? = null,
    ) {
        stopCapture(notifyStateMachine = false)

        val bounds = displayMetricsProvider.getPhysicalDisplayBounds()
        val dpi = displayMetricsProvider.getDensityDpi()
        val rot = displayMetricsProvider.getRotation()

        val thread = HandlerThread("ChessScreenCapture").apply { start() }
        val handler = Handler(thread.looper)

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                onProjectionStoppedCallback()
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                onCapturedContentVisibilityChangedCallback(isVisible)
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                onCapturedContentResizeCallback(width, height)
            }
        }

        // CRITICAL Android 14+ invariant: register callback BEFORE createVirtualDisplay()
        projection.registerCallback(callback, handler)

        val reader = frameReaderFactory.create(bounds.width, bounds.height, handler)
        reader.setOnImageAvailableListener {
            synchronized(pipelineLock) {
                if (_captureActive.value && cachedSlot == null) {
                    val cur = frameReader
                    if (cur != null) {
                        runCatching { acquireAndCacheLocked(cur) }.onFailure { err ->
                            val count = errorCountCounter.incrementAndGet()
                            if (count <= 5L || count % 50L == 0L) {
                                runCatching { android.util.Log.w("ChessScreenAnalyzer", "ImageReader listener acquire failed (#$count): ${err.message}", err) }
                            }
                        }
                    }
                }
            }
            notifyFrameWaiters()
        }

        val vd = try {
            virtualDisplayFactory.create(
                projection = projection,
                width = bounds.width,
                height = bounds.height,
                densityDpi = dpi,
                surface = reader.surface,
                handler = handler,
            )
        } catch (t: Throwable) {
            reader.close()
            runCatching { projection.unregisterCallback(callback) }
            thread.quitSafely()
            errorCountCounter.incrementAndGet()
            throw t
        }

        val dm = context.getSystemService(DisplayManager::class.java)
        val dispListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    checkAndHandleDisplayGeometryChange()
                }
            }
        }
        dm?.registerDisplayListener(dispListener, handler)

        synchronized(pipelineLock) {
            handlerThread = thread
            captureHandler = handler
            mediaProjection = projection
            projectionCallback = callback
            frameReader = reader
            virtualDisplay = vd
            displayListener = dispListener
            currentRotation = rot
            onProjectionStoppedListener = onStopped
            _singleAppDetected.value = false
            _captureBounds.value = bounds
            _captureActive.value = true
        }
    }

    internal fun onProjectionStoppedCallback() {
        stopCapture(notifyStateMachine = true)
    }

    internal fun onCapturedContentVisibilityChangedCallback(isVisible: Boolean) {
        if (!_captureActive.value) return
        if (!isVisible) {
            _singleAppDetected.value = true
            stateMachine?.disarmAutoclick()
            stateMachine?.setPaused(true)
            overlayController?.setWarning(
                "Capture hidden or Single-App mode active — grant 'Entire screen'",
                null,
            )
        } else if (_singleAppDetected.value) {
            _singleAppDetected.value = false
            overlayController?.setWarning(null, null)
        }
    }

    internal fun onCapturedContentResizeCallback(width: Int, height: Int) {
        if (!_captureActive.value || width <= 0 || height <= 0) return
        val phys = displayMetricsProvider.getPhysicalDisplayBounds()
        val matchesCurrent = (width == phys.width && height == phys.height)
        val matchesSwapped = (width == phys.height && height == phys.width)
        if (!matchesCurrent && !matchesSwapped) {
            _singleAppDetected.value = true
            stateMachine?.disarmAutoclick()
            overlayController?.setWarning(
                "Single-App capture (${width}×${height}) detected — grant 'Entire screen'",
                null,
            )
        }
    }

    /**
     * Starts pipeline with injectable handles for Robolectric / JVM tests without a real [MediaProjection].
     */
    fun startWithHandlesForTest(
        bounds: ScreenRect = displayMetricsProvider.getPhysicalDisplayBounds(),
        rotation: Int = displayMetricsProvider.getRotation(),
        virtualDisplayHandle: VirtualDisplayHandle? = null,
    ) {
        stopCapture(notifyStateMachine = false)
        val reader = frameReaderFactory.create(bounds.width, bounds.height, null)
        reader.setOnImageAvailableListener {
            synchronized(pipelineLock) {
                if (_captureActive.value && cachedSlot == null) {
                    val cur = frameReader
                    if (cur != null) {
                        runCatching { acquireAndCacheLocked(cur) }.onFailure { err ->
                            val count = errorCountCounter.incrementAndGet()
                            if (count <= 5L || count % 50L == 0L) {
                                runCatching { android.util.Log.w("ChessScreenAnalyzer", "ImageReader listener acquire failed (#$count): ${err.message}", err) }
                            }
                        }
                    }
                }
            }
            notifyFrameWaiters()
        }
        synchronized(pipelineLock) {
            frameReader = reader
            virtualDisplay = virtualDisplayHandle
            currentRotation = rotation
            _singleAppDetected.value = false
            _captureBounds.value = bounds
            _captureActive.value = true
        }
    }

    fun checkAndHandleDisplayGeometryChange() {
        if (!_captureActive.value) return
        val newRot = displayMetricsProvider.getRotation()
        val newBounds = displayMetricsProvider.getPhysicalDisplayBounds()
        val newDpi = displayMetricsProvider.getDensityDpi()
        if (!newBounds.isValid) return

        val changed = synchronized(pipelineLock) {
            if (!_captureActive.value) {
                false
            } else if (newRot == currentRotation && newBounds == _captureBounds.value) {
                false
            } else {
                val oldReader = frameReader
                val newReader = frameReaderFactory.create(newBounds.width, newBounds.height, captureHandler)
                newReader.setOnImageAvailableListener { notifyFrameWaiters() }
                virtualDisplay?.resize(newBounds.width, newBounds.height, newDpi, newReader.surface)
                oldReader?.close()
                frameReader = newReader
                cachedSlot = null
                lastReturnedSeq = frameSeq
                bufferPool.clear()
                currentRotation = newRot
                _captureBounds.value = newBounds
                true
            }
        }

        if (changed) {
            stateMachine?.onDisplayGeometryChanged(newBounds)
        }
    }

    fun stopCapture(notifyStateMachine: Boolean = false) {
        val stoppedCallback: (() -> Unit)?
        synchronized(pipelineLock) {
            val wasActive = _captureActive.value
            _captureActive.value = false
            stoppedCallback = if (notifyStateMachine && wasActive) onProjectionStoppedListener else null
            onProjectionStoppedListener = null

            val dm = context.getSystemService(DisplayManager::class.java)
            displayListener?.let { l -> runCatching { dm?.unregisterDisplayListener(l) } }
            displayListener = null

            virtualDisplay?.close()
            virtualDisplay = null

            frameReader?.close()
            frameReader = null

            val proj = mediaProjection
            val cb = projectionCallback
            mediaProjection = null
            projectionCallback = null
            if (proj != null) {
                if (cb != null) runCatching { proj.unregisterCallback(cb) }
                runCatching { proj.stop() }
            }

            handlerThread?.quitSafely()
            handlerThread = null
            captureHandler = null

            cachedSlot = null
            lastReturnedSeq = frameSeq
            bufferPool.clear()
        }

        notifyFrameWaiters()

        if (notifyStateMachine) {
            stateMachine?.onProjectionStopped()
            stoppedCallback?.invoke()
        }
    }

    override fun invalidateCachedFrame() {
        synchronized(pipelineLock) {
            cachedSlot = null
            lastReturnedSeq = frameSeq
            frameReader?.drainPendingImages()
        }
    }

    override suspend fun acquireLatestFrame(): CapturedFrame? {
        return synchronized(pipelineLock) {
            if (!_captureActive.value) return@synchronized null
            val reader = frameReader ?: return@synchronized null
            val fresh = try {
                acquireAndCacheLocked(reader)
            } catch (t: Throwable) {
                val count = errorCountCounter.incrementAndGet()
                if (count <= 5L || count % 50L == 0L) {
                    runCatching { android.util.Log.w("ChessScreenAnalyzer", "acquireAndCacheLocked failed (#$count): ${t.message}", t) }
                }
                null
            }
            if (fresh != null) {
                lastReturnedSeq = fresh.seq
                wrapSlot(fresh)
            } else {
                val cached = cachedSlot
                if (cached != null && cached.seq > lastReturnedSeq) {
                    lastReturnedSeq = cached.seq
                    wrapSlot(cached)
                } else {
                    // LTPO 120 Hz VRR static screen: null image is normal — return cached frame cleanly.
                    nullAcquireCountCounter.incrementAndGet()
                    cached?.let(::wrapSlot)
                }
            }
        }
    }

    override suspend fun acquireNextNonNullFrame(timeoutMs: Long): CapturedFrame? {
        if (!_captureActive.value) return null

        // Immediate attempt in case an unconsumed image or pre-cached initial frame is available
        val seqBefore = synchronized(pipelineLock) {
            val reader = frameReader ?: return null
            val fresh = try {
                acquireAndCacheLocked(reader)
            } catch (t: Throwable) {
                val count = errorCountCounter.incrementAndGet()
                if (count <= 5L || count % 50L == 0L) {
                    runCatching { android.util.Log.w("ChessScreenAnalyzer", "acquireAndCacheLocked failed (#$count): ${t.message}", t) }
                }
                null
            }
            if (fresh != null) {
                lastReturnedSeq = fresh.seq
                return wrapSlot(fresh)
            }
            val unconsumedCached = cachedSlot?.takeIf { it.seq > lastReturnedSeq }
            if (unconsumedCached != null) {
                lastReturnedSeq = unconsumedCached.seq
                return wrapSlot(unconsumedCached)
            }
            frameSeq
        }

        if (timeoutMs <= 0L) return null

        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        while (_captureActive.value) {
            val remMs = (deadlineNs - System.nanoTime()) / 1_000_000L
            if (remMs <= 0L) break

            val waiter = CompletableDeferred<Unit>()
            synchronized(waitersLock) {
                frameWaiters.add(waiter)
            }
            withTimeoutOrNull(remMs) {
                waiter.await()
            }
            synchronized(waitersLock) {
                frameWaiters.remove(waiter)
            }

            if (!_captureActive.value) return null
            synchronized(pipelineLock) {
                val reader = frameReader ?: return null
                val fresh = try {
                    acquireAndCacheLocked(reader)
                } catch (t: Throwable) {
                    val count = errorCountCounter.incrementAndGet()
                    if (count <= 5L || count % 50L == 0L) {
                        runCatching { android.util.Log.w("ChessScreenAnalyzer", "acquireAndCacheLocked failed (#$count): ${t.message}", t) }
                    }
                    null
                }
                if (fresh != null) {
                    lastReturnedSeq = fresh.seq
                    return wrapSlot(fresh)
                }
                val listenerCached = cachedSlot?.takeIf { it.seq > seqBefore }
                if (listenerCached != null) {
                    lastReturnedSeq = listenerCached.seq
                    return wrapSlot(listenerCached)
                }
            }
        }
        return null
    }

    /**
     * Waits for the first non-null frame after rendering a non-secure HUD pill at [hudRegion]
     * and verifies whether [expectedArgb] appears in `ImageReader`.
     *
     * Returns `true` if Single-App capture is detected (HUD missing from captured display),
     * or `false` if full-display capture is confirmed (or inconclusive because no frame arrived).
     */
    suspend fun probeSingleAppHudVisibility(
        hudRegion: ScreenRect,
        expectedArgb: Int,
        timeoutMs: Long = 1000L,
        tolerance: Int = 28,
    ): Boolean {
        val frame = acquireNextNonNullFrame(timeoutMs) ?: acquireLatestFrame() ?: return false
        val hudVisible = frame.use { f ->
            regionContainsColor(f, hudRegion, expectedArgb, tolerance)
        }
        if (!hudVisible) {
            _singleAppDetected.value = true
            stateMachine?.disarmAutoclick()
            overlayController?.setWarning(
                "Single-App capture detected — re-grant capture choosing 'Entire screen'",
                null,
            )
            return true
        }
        _singleAppDetected.value = false
        return false
    }

    private fun acquireAndCacheLocked(reader: FrameReaderHandle): SnapshotSlot? {
        var pickedSlot: SnapshotSlot? = null
        val acquired = reader.acquireLatestImageCopy { neededBytes ->
            val slot = selectOrAllocateSlotLocked(neededBytes)
            pickedSlot = slot
            slot.buffer
        } ?: return null

        val slot = pickedSlot ?: return null
        slot.width = acquired.width
        slot.height = acquired.height
        slot.rowStride = acquired.rowStride
        slot.pixelStride = acquired.pixelStride
        slot.timestampNs = acquired.timestampNs
        slot.seq = ++frameSeq
        cachedSlot = slot
        return slot
    }

    private fun selectOrAllocateSlotLocked(neededBytes: Int): SnapshotSlot {
        val reusable = bufferPool.firstOrNull {
            it !== cachedSlot && it.inUse.get() == 0 && it.buffer.capacity() >= neededBytes
        }
        if (reusable != null) {
            return reusable
        }
        val allocated = SnapshotSlot(ByteBuffer.allocateDirect(neededBytes))
        if (bufferPool.size < 4) {
            bufferPool.add(allocated)
        }
        return allocated
    }

    private fun wrapSlot(slot: SnapshotSlot): CapturedFrame {
        slot.inUse.incrementAndGet()
        val view = slot.buffer.duplicate().apply {
            position(0)
            limit(capacity().coerceAtMost(slot.rowStride * slot.height))
        }
        return CapturedFrame(
            buffer = view,
            width = slot.width,
            height = slot.height,
            rowStride = slot.rowStride,
            pixelStride = slot.pixelStride,
            timestampNs = slot.timestampNs,
            isBgr = false,
            releaseAction = { slot.inUse.decrementAndGet() },
        )
    }

    private fun notifyFrameWaiters() {
        val toComplete: List<CompletableDeferred<Unit>>
        synchronized(waitersLock) {
            if (frameWaiters.isEmpty()) return
            toComplete = frameWaiters.toList()
            frameWaiters.clear()
        }
        for (waiter in toComplete) {
            waiter.complete(Unit)
        }
    }

    companion object {
        fun regionContainsColor(
            frame: CapturedFrame,
            region: ScreenRect,
            expectedArgb: Int,
            tolerance: Int = 28,
        ): Boolean {
            if (!region.isValid || frame.width <= 0 || frame.height <= 0 || frame.pixelStride < 3) {
                return false
            }
            val x1 = region.left.coerceIn(0, frame.width - 1)
            val y1 = region.top.coerceIn(0, frame.height - 1)
            val x2 = region.right.coerceIn(x1 + 1, frame.width)
            val y2 = region.bottom.coerceIn(y1 + 1, frame.height)
            val w = x2 - x1
            val h = y2 - y1
            if (w <= 0 || h <= 0) return false

            val expR = (expectedArgb ushr 16) and 0xFF
            val expG = (expectedArgb ushr 8) and 0xFF
            val expB = expectedArgb and 0xFF
            val rOff = if (frame.isBgr) 2 else 0
            val gOff = 1
            val bOff = if (frame.isBgr) 0 else 2

            val buf = frame.buffer
            var matches = 0
            var total = 0
            val grid = 5
            for (gy in 0 until grid) {
                val fracY = 0.2 + 0.6 * (gy.toDouble() / (grid - 1))
                val py = (y1 + (h * fracY).toInt()).coerceIn(y1, y2 - 1)
                val rowBase = py * frame.rowStride
                for (gx in 0 until grid) {
                    val fracX = 0.2 + 0.6 * (gx.toDouble() / (grid - 1))
                    val px = (x1 + (w * fracX).toInt()).coerceIn(x1, x2 - 1)
                    val off = rowBase + px * frame.pixelStride
                    if (off + 2 >= buf.limit()) continue
                    val r = buf.get(off + rOff).toInt() and 0xFF
                    val g = buf.get(off + gOff).toInt() and 0xFF
                    val b = buf.get(off + bOff).toInt() and 0xFF
                    total++
                    if (abs(r - expR) <= tolerance &&
                        abs(g - expG) <= tolerance &&
                        abs(b - expB) <= tolerance
                    ) {
                        matches++
                    }
                }
            }
            return total > 0 && matches * 2 >= total
        }
    }
}
