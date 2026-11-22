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
    ): List<YoloCandidate> {
        if (min(imgWidth, imgHeight) < 120 || !backend.isAvailable()) return emptyList()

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
            minBoardSize = minBoardSize,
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
    ): YoloDetectionResult? {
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
        )

        var bestBox: ScreenRect? = null
        var bestRank = -1.0f
        var bestLowPieceConfHint = false
        var bestFallbackBox: ScreenRect? = null
        var bestFallbackRank = -1.0f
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
                    effMin = minBoardSize,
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

            var rank = if (gridScore >= 0.40f) {
                max(yoloConf, yoloConf * 0.70f + gridScore * 0.30f)
            } else {
                yoloConf
            }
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
                }.getOrNull() ?: continue
                val validPl = FenValidator.validatePlacement(read.pieceChars).isValid
                val nonEmptyPieces = read.pieceChars.count { it != null }
                val acceptable = validPl ||
                    read.meanConfidence >= 0.70f ||
                    (read.meanConfidence >= 0.58f && nonEmptyPieces in 0..36 && gridScore >= 0.42f)
                if (!acceptable) {
                    if (gridScore >= 0.55f || yoloConf >= 0.65f) {
                        val fbRank = max(yoloConf * 0.60f + gridScore * 0.30f, gridScore * 0.75f)
                        if (fbRank > bestFallbackRank) {
                            bestFallbackRank = fbRank
                            bestFallbackBox = box
                        }
                    }
                    continue
                }
                rank = max(
                    yoloConf * (0.45f + 0.55f * read.meanConfidence) + (if (validPl) 0.25f else 0.0f),
                    yoloConf * 0.35f + gridScore * 0.25f + read.meanConfidence * 0.25f + (if (validPl) 0.15f else 0.0f),
                )
            }

            if (rank > bestRank) {
                bestRank = rank
                bestBox = box
                bestLowPieceConfHint = false
            }
        }

        if (bestBox == null && bestFallbackBox != null) {
            bestBox = bestFallbackBox
            bestRank = bestFallbackRank
            bestLowPieceConfHint = true
        }

        val chosen = bestBox
        if (chosen != null) {
            val score = min(1.0f, bestRank)
            lastDiagnosticMessage = "Detect: YOLO=${candidates.size} cands, locked=${chosen.left},${chosen.top},${chosen.width}x${chosen.height} score=${"%.2f".format(score)} provider=${backend.providerName}${if (bestLowPieceConfHint) " [low-piece-conf]" else ""}"
            return YoloDetectionResult(
                rect = chosen,
                score = score,
                latencyMs = lastLatencyMs,
                provider = backend.providerName,
                lowPieceConfidenceHint = bestLowPieceConfHint,
            )
        }

        // Universal 8x8 checkerboard fallback when YOLO finds 0 accepted candidates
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
        )
        if (fallback != null) {
            lastDiagnosticMessage = "Detect: YOLO=${candidates.size} cands, FallbackGrid=${fallback.rect.left},${fallback.rect.top},${fallback.rect.width}x${fallback.rect.height} score=${"%.2f".format(fallback.score)}"
            return fallback
        }

        lastDiagnosticMessage = "Detect: YOLO=${candidates.size} cands, FallbackGrid=none (no valid 8x8 board found)"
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
        for (i in 0 until numPreds) {
            val conf = attrAt(i, 4)
            if (conf >= confThresh) {
                hitIndices.add(i)
                for (k in 0..3) {
                    val v = abs(attrAt(i, k))
                    if (v > maxCoord) maxCoord = v
                }
            }
        }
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
