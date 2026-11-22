package com.chessscreenanalyzer.android.core.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

data class YoloRawOutput(
    val data: FloatArray,
    val rows: Int,
    val cols: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is YoloRawOutput) return false
        return rows == other.rows && cols == other.cols && data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = data.contentHashCode()
        result = 31 * result + rows
        result = 31 * result + cols
        return result
    }
}

interface YoloLocatorBackend {
    val providerName: String
    fun isAvailable(): Boolean
    fun run(inputTensor: FloatBuffer): YoloRawOutput
    fun close()
}

class OrtYoloLocatorBackend(
    private val modelManager: ModelManager,
) : YoloLocatorBackend {
    override val providerName: String
        get() = modelManager.activeYoloProvider

    override fun isAvailable(): Boolean = modelManager.isYoloReady()

    override fun run(inputTensor: FloatBuffer): YoloRawOutput {
        val session = modelManager.getOrLoadYoloSession()
        val env = OrtEnvironment.getEnvironment()
        val inputName = session.inputNames.first()
        inputTensor.rewind()
        val shape = longArrayOf(1L, 3L, VisionPreprocessor.YOLO_SIZE.toLong(), VisionPreprocessor.YOLO_SIZE.toLong())
        OnnxTensor.createTensor(env, inputTensor, shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                return extractYoloOutput(result[0].value)
            }
        }
    }

    override fun close() {
        modelManager.closeYolo()
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractYoloOutput(value: Any?): YoloRawOutput {
        val matrix: Array<FloatArray> = when (value) {
            is Array<*> -> {
                val first = value.firstOrNull()
                if (first is Array<*>) {
                    // [1, R, C]
                    first as Array<FloatArray>
                } else {
                    // [R, C]
                    value as Array<FloatArray>
                }
            }
            else -> error("Unexpected chess_yolo ONNX output type: ${value?.javaClass?.name}")
        }
        val rows = matrix.size
        val cols = if (rows > 0) matrix[0].size else 0
        val flat = FloatArray(rows * cols)
        for (r in 0 until rows) {
            System.arraycopy(matrix[r], 0, flat, r * cols, cols)
        }
        return YoloRawOutput(flat, rows, cols)
    }
}

data class YoloCandidate(
    val rect: ScreenRect,
    val confidence: Float,
)

data class YoloDetectionResult(
    val rect: ScreenRect,
    val score: Float,
    val latencyMs: Float,
    val provider: String,
    val lowPieceConfidenceHint: Boolean = false,
    val initialRead: NeuralBoardRead? = null,
    val gridScore: Float = 0f,
)

/**
 * Lazy-loaded YOLOv8m board locator matching desktop `NeuralBoardLocator`.
 *
 * Always invokes `backend.close()` immediately in a `finally` block after inference so YOLO's
 * ~150-250 MB RSS is released right after Auto-Detect locks the board.
 */
class YoloBoardLocator(
    private val backend: YoloLocatorBackend,
) {
    constructor(modelManager: ModelManager) : this(OrtYoloLocatorBackend(modelManager))

    var lastLatencyMs: Float = 0f
        private set

    var lastDiagnosticMessage: String = ""
        private set

    var lastMaxRawConfidence: Float = 0f
        private set

    var lastReaderError: String? = null
        private set

    var lastFrameStats: FrameLuminanceStats? = null
        private set

    fun isAvailable(): Boolean = backend.isAvailable()

    fun locateBoardCandidates(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        excludeRects: List<ScreenRect> = emptyList(),
        confThresh: Float = DEFAULT_CONF_THRESH,
        minBoardSize: Int = DEFAULT_MIN_BOARD_SIZE,
        topK: Int = DEFAULT_TOP_K,
        sourceIsBgr: Boolean = false,
        passiveMode: Boolean = false,
    ): List<YoloCandidate> {
        if (min(imgWidth, imgHeight) < 120 || !backend.isAvailable()) return emptyList()
        val effMinBoardSize = if (passiveMode) {
            max(minBoardSize, (min(imgWidth, imgHeight) * 0.45f).toInt())
        } else {
            min(minBoardSize, (min(imgWidth, imgHeight) * 0.25f).toInt()).coerceAtLeast(96)
        }

        val prep = VisionPreprocessor.prepareYoloTensor(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            excludeRects = excludeRects,
            sourceIsBgr = sourceIsBgr,
        )

        val rawOut: YoloRawOutput = try {
            val t0 = System.nanoTime()
            val out = backend.run(prep.tensor)
            lastLatencyMs = (System.nanoTime() - t0) / 1_000_000.0f
            out
        } finally {
            // Unload YOLO session immediately to release ~150-250 MB RAM
            backend.close()
        }

        return decodeCandidates(
            rawOut = rawOut,
            prep = prep,
            excludeRects = excludeRects,
            confThresh = confThresh,
            minBoardSize = effMinBoardSize,
            topK = topK,
        )
    }

    fun locateBoard(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        excludeRects: List<ScreenRect> = emptyList(),
        confThresh: Float = DEFAULT_CONF_THRESH,
        minBoardSize: Int = DEFAULT_MIN_BOARD_SIZE,
        reader: FenifyBoardReader? = null,
        sourceIsBgr: Boolean = false,
        passiveMode: Boolean = false,
    ): YoloDetectionResult? {
        lastMaxRawConfidence = 0f
        lastReaderError = null
        lastFrameStats = null
        val candidates = locateBoardCandidates(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            excludeRects = excludeRects,
            confThresh = confThresh,
            minBoardSize = minBoardSize,
            sourceIsBgr = sourceIsBgr,
            passiveMode = passiveMode,
        )

        val minDim = min(imgWidth, imgHeight).coerceAtLeast(1)
        val effMinBoardSize = if (passiveMode) {
            max(minBoardSize, (minDim * 0.45f).toInt())
        } else {
            min(minBoardSize, (minDim * 0.25f).toInt()).coerceAtLeast(96)
        }
        var bestBox: ScreenRect? = null
        var bestRank = -1.0f
        var bestGridScore = 0f
        var bestMeanConf = -1f
        var bestPieceCount = -1
        var bestValidPlacement = false
        var bestRead: NeuralBoardRead? = null

        var bestFallbackBox: ScreenRect? = null
        var bestFallbackRank = -1.0f
        var bestFallbackGridScore = 0f
        var bestFallbackMeanConf = -1f
        var bestFallbackPieceCount = -1
        var bestFallbackValidPlacement = false
        val edgeTol = max(8, (imgWidth * 0.045f).toInt())

        for ((rawBox, yoloConf) in candidates) {
            var box = SobelBoardSnapper.clampToImage(rawBox, imgWidth, imgHeight)
            val touchesHorizontalEdges = box.left <= edgeTol && box.right >= imgWidth - edgeTol
            if (touchesHorizontalEdges ||
                abs(box.width - box.height) > max(6, round(0.025 * max(box.width, box.height)).toInt())
            ) {
                val snapped = SobelBoardSnapper.snapSquareBoard(
                    rgba = rgba,
                    imgWidth = imgWidth,
                    imgHeight = imgHeight,
                    rowStride = rowStride,
                    pixelStride = pixelStride,
                    candidate = box,
                    effMin = effMinBoardSize,
                    sourceIsBgr = sourceIsBgr,
                )
                if (SobelBoardSnapper.boxIoU(box, snapped) >= 0.62f &&
                    !SobelBoardSnapper.overlapsExcluded(snapped, excludeRects)
                ) {
                    box = SobelBoardSnapper.clampToImage(snapped, imgWidth, imgHeight)
                }
            }

            val gridScore = CheckerboardFallbackLocator.scoreCheckerboard8x8(
                rgba = rgba,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                rect = box,
                sourceIsBgr = sourceIsBgr,
            )

            val sizeBonus = 0.06f * (box.width.toFloat() / minDim.toFloat())
            var rank = if (gridScore >= 0.40f) {
                max(yoloConf, yoloConf * 0.70f + gridScore * 0.30f) + sizeBonus
            } else {
                yoloConf + sizeBonus
            }
            var readMeanConf = -1f
            var readPieces = -1
            var readValidPl = false
            var acceptedRead: NeuralBoardRead? = null

            if (reader != null && reader.isReady()) {
                val read = runCatching {
                    reader.readBoard(
                        rgba = rgba,
                        imgWidth = imgWidth,
                        imgHeight = imgHeight,
                        rowStride = rowStride,
                        pixelStride = pixelStride,
                        cropRect = box,
                        orientation = BoardOrientation.AUTO,
                        sourceIsBgr = sourceIsBgr,
                    )
                }.onFailure { err ->
                    lastReaderError = err.message ?: err::class.java.simpleName
                    runCatching { android.util.Log.e("ChessScreenAnalyzer", "YoloBoardLocator readBoard failed: ${err.message}", err) }
                }.getOrNull()
                if (read == null) {
                    if (yoloConf >= 0.25f || gridScore >= 0.45f) {
                        val fbRank = max(yoloConf * 0.70f + gridScore * 0.30f, gridScore * 0.75f) + sizeBonus
                        if (fbRank > bestFallbackRank) {
                            bestFallbackRank = fbRank
                            bestFallbackBox = box
                            bestFallbackGridScore = gridScore
                        }
                    }
                    continue
                }
                readMeanConf = read.meanConfidence
                readPieces = read.pieceChars.count { it != null }
                readValidPl = FenValidator.validatePlacement(read.pieceChars).isValid &&
                    !FenifyBoardReader.isUpsideDownBoardPlacement(read.pieceChars)
                val acceptable = readValidPl ||
                    readMeanConf >= 0.55f ||
                    (readPieces in 0..36 && gridScore >= 0.40f && readMeanConf >= 0.45f)
                if (!acceptable) {
                    if (yoloConf >= 0.25f || gridScore >= 0.45f) {
                        val fbRank = max(yoloConf * 0.60f + gridScore * 0.30f, gridScore * 0.75f) + sizeBonus
                        if (fbRank > bestFallbackRank) {
                            bestFallbackRank = fbRank
                            bestFallbackBox = box
                            bestFallbackGridScore = gridScore
                            bestFallbackMeanConf = readMeanConf
                            bestFallbackPieceCount = readPieces
                            bestFallbackValidPlacement = readValidPl
                        }
                    }
                    continue
                }
                acceptedRead = read
                rank = max(
                    yoloConf * (0.45f + 0.55f * readMeanConf) + (if (readValidPl) 0.25f else 0.0f),
                    yoloConf * 0.35f + gridScore * 0.25f + readMeanConf * 0.25f + (if (readValidPl) 0.15f else 0.0f),
                ) + sizeBonus
            }

            if (rank > bestRank) {
                bestRank = rank
                bestBox = box
                bestGridScore = gridScore
                bestMeanConf = readMeanConf
                bestPieceCount = readPieces
                bestValidPlacement = readValidPl
                bestRead = acceptedRead
            }
        }

        // Never let CheckerboardFallbackLocator override a valid YOLO candidate; use low-conf YOLO box if available
        var lowPieceHint = false
        if (bestBox == null && bestFallbackBox != null) {
            bestBox = bestFallbackBox
            bestRank = bestFallbackRank
            bestGridScore = bestFallbackGridScore
            bestMeanConf = bestFallbackMeanConf
            bestPieceCount = bestFallbackPieceCount
            bestValidPlacement = bestFallbackValidPlacement
            lowPieceHint = true
        }

        val chosen = bestBox
        if (chosen != null) {
            val score = min(1.0f, bestRank)
            val confStr = if (bestMeanConf >= 0f) "%.2f".format(bestMeanConf) else "n/a"
            val readerErrSuffix = lastReaderError?.let { " readerErr=$it" }.orEmpty()
            lastDiagnosticMessage = "Detect: source=YOLO rect=(${chosen.left},${chosen.top},${chosen.width},${chosen.height}) yoloCands=${candidates.size} score=${"%.2f".format(score)} grid=${"%.2f".format(bestGridScore)} meanConf=$confStr pieces=$bestPieceCount valid=$bestValidPlacement provider=${backend.providerName}$readerErrSuffix"
            return YoloDetectionResult(
                rect = chosen,
                score = score,
                latencyMs = lastLatencyMs,
                provider = backend.providerName,
                lowPieceConfidenceHint = lowPieceHint,
                initialRead = if (!lowPieceHint) bestRead else null,
                gridScore = bestGridScore,
            )
        }

        // Universal 8x8 checkerboard fallback only when YOLO yielded zero usable candidates
        val fallback = CheckerboardFallbackLocator.locateBoardFallback(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            excludeRects = excludeRects,
            minBoardSize = minBoardSize,
            reader = reader,
            sourceIsBgr = sourceIsBgr,
            passiveMode = passiveMode,
        )
        if (fallback != null) {
            val fr = fallback.rect
            lastDiagnosticMessage = "Detect: source=Fallback rect=(${fr.left},${fr.top},${fr.width},${fr.height}) yoloCands=${candidates.size} score=${"%.2f".format(fallback.score)} lowPieceConf=${fallback.lowPieceConfidenceHint}"
            return fallback
        }

        val frameStats = VisionPreprocessor.sampleFrameLuminanceStats(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            sourceIsBgr = sourceIsBgr,
        )
        lastFrameStats = frameStats
        val extraInfo = buildString {
            append(" maxYoloConf=").append("%.3f".format(java.util.Locale.US, lastMaxRawConfidence))
            append(" meanLuma=").append("%.1f".format(java.util.Locale.US, frameStats.meanLuma))
            append(" p95Luma=").append(frameStats.p95Luma)
            append(" maxLuma=").append(frameStats.maxLuma)
            if (frameStats.isBlankOrSecureBlocked) {
                append(" BLANK_OR_SECURE_FRAME (FLAG_SECURE / ColorOS Screen-Share Protection)")
            }
            lastReaderError?.let { err ->
                append(" readerErr=").append(err)
            }
        }
        lastDiagnosticMessage = "Detect: source=NONE yoloCands=${candidates.size} (no valid 8x8 board found, passive=$passiveMode$extraInfo)"
        return null
    }

    fun refineManualRegion(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        physRect: ScreenRect,
        reader: FenifyBoardReader? = null,
        sourceIsBgr: Boolean = false,
    ): ScreenRect {
        if (physRect.width < 64 || physRect.height < 64 || !backend.isAvailable()) {
            return physRect
        }
        val pad = max(16, round(max(physRect.width, physRect.height) * 0.04).toInt())
        val cx1 = max(0, physRect.left - pad)
        val cy1 = max(0, physRect.top - pad)
        val cx2 = min(imgWidth, physRect.right + pad)
        val cy2 = min(imgHeight, physRect.bottom + pad)
        val subW = cx2 - cx1
        val subH = cy2 - cy1
        if (subW < 120 || subH < 120) return physRect

        val subBgr = VisionPreprocessor.extractBgrCrop(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            rect = ScreenRect(cx1, cy1, subW, subH),
            sourceIsBgr = sourceIsBgr,
        )
        val subBuf = ByteBuffer.allocateDirect(subBgr.size).apply {
            put(subBgr)
            rewind()
        }

        val minSize = max(96, (min(physRect.width, physRect.height) * 0.65).toInt())
        val found = locateBoard(
            rgba = subBuf,
            imgWidth = subW,
            imgHeight = subH,
            rowStride = subW * 3,
            pixelStride = 3,
            minBoardSize = minSize,
            reader = null,
            sourceIsBgr = true,
        ) ?: return physRect

        val refined = ScreenRect(
            left = cx1 + found.rect.left,
            top = cy1 + found.rect.top,
            width = found.rect.width,
            height = found.rect.height,
        )

        if (SobelBoardSnapper.boxIoU(physRect, refined) < 0.72f) return physRect
        if (abs(refined.left - physRect.left) <= 10 &&
            abs(refined.top - physRect.top) <= 10 &&
            abs(refined.width - physRect.width) <= 10 &&
            abs(refined.height - physRect.height) <= 10
        ) {
            return physRect
        }

        if (reader != null && reader.isReady()) {
            val read = reader.readBoard(
                rgba = rgba,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                cropRect = refined,
                orientation = BoardOrientation.AUTO,
                sourceIsBgr = sourceIsBgr,
            ) ?: return physRect
            if (read.meanConfidence < 0.85f || !FenValidator.validatePlacement(read.pieceChars).isValid) {
                return physRect
            }
        }
        return refined
    }

    internal fun decodeCandidates(
        rawOut: YoloRawOutput,
        prep: YoloPrepResult,
        excludeRects: List<ScreenRect>,
        confThresh: Float,
        minBoardSize: Int,
        topK: Int,
    ): List<YoloCandidate> {
        val rows = rawOut.rows
        val cols = rawOut.cols
        val data = rawOut.data
        if (rows == 0 || cols == 0) return emptyList()

        // YOLOv8 output is [17, 8400] (rows < cols -> transpose virtually to [8400, 17])
        val transposed = rows < cols
        val numPreds = if (transposed) cols else rows
        val numAttrs = if (transposed) rows else cols
        if (numAttrs < 5) return emptyList()

        fun attrAt(predIdx: Int, attrIdx: Int): Float =
            if (transposed) data[attrIdx * numPreds + predIdx] else data[predIdx * numAttrs + attrIdx]

        val hitIndices = ArrayList<Int>()
        var maxCoord = 0.0f
        var maxRawConf = 0.0f
        for (i in 0 until numPreds) {
            val conf = attrAt(i, 4)
            if (conf > maxRawConf) {
                maxRawConf = conf
            }
            if (conf >= confThresh) {
                hitIndices.add(i)
                for (k in 0..3) {
                    val v = abs(attrAt(i, k))
                    if (v > maxCoord) maxCoord = v
                }
            }
        }
        lastMaxRawConfidence = maxRawConf
        if (hitIndices.isEmpty()) return emptyList()

        val normalized = maxCoord <= 2.0f
        val rawBoxes = ArrayList<YoloCandidate>(hitIndices.size)

        for (i in hitIndices) {
            var cx = attrAt(i, 0).toDouble()
            var cy = attrAt(i, 1).toDouble()
            var bw = attrAt(i, 2).toDouble()
            var bh = attrAt(i, 3).toDouble()
            val score = attrAt(i, 4)
            if (normalized) {
                cx *= 640.0
                cy *= 640.0
                bw *= 640.0
                bh *= 640.0
            }
            val x1 = round((cx - bw * 0.5 - prep.padLeft) / prep.scale).toInt().coerceIn(0, prep.imageWidth - 1)
            val y1 = round((cy - bh * 0.5 - prep.padTop) / prep.scale).toInt().coerceIn(0, prep.imageHeight - 1)
            val x2 = round((cx + bw * 0.5 - prep.padLeft) / prep.scale).toInt().coerceIn(x1 + 1, prep.imageWidth)
            val y2 = round((cy + bh * 0.5 - prep.padTop) / prep.scale).toInt().coerceIn(y1 + 1, prep.imageHeight)
            val box = ScreenRect(x1, y1, x2 - x1, y2 - y1)

            if (min(box.width, box.height) < minBoardSize) continue
            val aspect = box.width.toFloat() / max(1, box.height).toFloat()
            if (aspect !in 0.75f..1.33f) continue
            if (SobelBoardSnapper.overlapsExcluded(box, excludeRects)) continue

            rawBoxes.add(YoloCandidate(box, score))
        }

        return nmsBoxes(rawBoxes, DEFAULT_NMS_IOU).take(topK)
    }

    private fun nmsBoxes(items: List<YoloCandidate>, iouThresh: Float): List<YoloCandidate> {
        val ordered = items.sortedByDescending { it.confidence }
        val kept = ArrayList<YoloCandidate>(ordered.size)
        for (item in ordered) {
            if (kept.all { SobelBoardSnapper.boxIoU(item.rect, it.rect) < iouThresh }) {
                kept.add(item)
            }
        }
        return kept
    }

    companion object {
        const val DEFAULT_CONF_THRESH = 0.18f
        const val DEFAULT_MIN_BOARD_SIZE = 140
        const val DEFAULT_TOP_K = 8
        const val DEFAULT_NMS_IOU = 0.45f
    }
}
