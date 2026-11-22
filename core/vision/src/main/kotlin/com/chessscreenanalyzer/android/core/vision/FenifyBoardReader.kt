package com.chessscreenanalyzer.android.core.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ScreenRect
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.exp

interface BoardReaderBackend {
    val providerName: String
    fun isReady(): Boolean
    fun run(inputTensor: FloatBuffer): FloatArray
}

class OrtBoardReaderBackend(
    private val modelManager: ModelManager,
) : BoardReaderBackend {
    override val providerName: String
        get() = modelManager.activeReaderProvider

    override fun isReady(): Boolean = modelManager.isReaderReady()

    override fun run(inputTensor: FloatBuffer): FloatArray {
        val session = modelManager.getOrLoadReaderSession()
        val env = OrtEnvironment.getEnvironment()
        val inputName = session.inputNames.first()
        inputTensor.rewind()
        val shape = longArrayOf(1L, 3L, VisionPreprocessor.READER_SIZE.toLong(), VisionPreprocessor.READER_SIZE.toLong())
        OnnxTensor.createTensor(env, inputTensor, shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val outValue = result[0].value
                return flattenReaderOutput(outValue)
            }
        }
    }

    private fun flattenReaderOutput(value: Any?): FloatArray {
        val out = FloatArray(64 * 13)
        @Suppress("UNCHECKED_CAST")
        when (value) {
            is Array<*> -> {
                val first = value.firstOrNull()
                if (first is Array<*>) {
                    // [1, 64, 13]
                    val rows = first as Array<FloatArray>
                    for (r in 0 until 64) {
                        System.arraycopy(rows[r], 0, out, r * 13, 13)
                    }
                } else {
                    // [64, 13]
                    val rows = value as Array<FloatArray>
                    for (r in 0 until 64) {
                        System.arraycopy(rows[r], 0, out, r * 13, 13)
                    }
                }
            }
            is FloatArray -> {
                System.arraycopy(value, 0, out, 0, minOf(out.size, value.size))
            }
            else -> error("Unexpected board_reader ONNX output type: ${value?.javaClass?.name}")
        }
        return out
    }
}

data class NeuralBoardRead(
    val pieceChars: List<Char?>,
    val screenPieces: List<Char?>,
    val squareConfidences: List<Float>,
    val squareProbs64x13: Array<FloatArray>,
    val meanConfidence: Float,
    val minConfidence: Float,
    val resolvedOrientation: BoardOrientation,
    val latencyMs: Float,
    val provider: String,
    val ambiguousColorSquares: Set<Int> = emptySet(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NeuralBoardRead) return false
        return pieceChars == other.pieceChars &&
            screenPieces == other.screenPieces &&
            squareConfidences == other.squareConfidences &&
            squareProbs64x13.contentDeepEquals(other.squareProbs64x13) &&
            meanConfidence == other.meanConfidence &&
            minConfidence == other.minConfidence &&
            resolvedOrientation == other.resolvedOrientation &&
            latencyMs == other.latencyMs &&
            provider == other.provider &&
            ambiguousColorSquares == other.ambiguousColorSquares
    }

    override fun hashCode(): Int {
        var result = pieceChars.hashCode()
        result = 31 * result + screenPieces.hashCode()
        result = 31 * result + squareConfidences.hashCode()
        result = 31 * result + squareProbs64x13.contentDeepHashCode()
        result = 31 * result + meanConfidence.hashCode()
        result = 31 * result + minConfidence.hashCode()
        result = 31 * result + resolvedOrientation.hashCode()
        result = 31 * result + latencyMs.hashCode()
        result = 31 * result + provider.hashCode()
        result = 31 * result + ambiguousColorSquares.hashCode()
        return result
    }
}

/**
 * Direct 64-square ONNX board reader matching desktop `NeuralBoardReader`:
 * `(7 - r) * 8 + c` bottom-up decode, softmax guard, upright `black_bottom` flip,
 * and spatial orientation inference (`K=1.4, P=1.1, other=0.7`, `±0.8 / ±0.4`).
 */
class FenifyBoardReader(
    private val backend: BoardReaderBackend,
) {
    constructor(modelManager: ModelManager) : this(OrtBoardReaderBackend(modelManager))

    private val reusableTensorBuffer: FloatBuffer = VisionPreprocessor.allocateReaderBuffer()

    val provider: String
        get() = backend.providerName

    fun isReady(): Boolean = backend.isReady()

    fun readBoard(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropRect: ScreenRect,
        orientation: BoardOrientation = BoardOrientation.AUTO,
        fallbackOrientation: BoardOrientation = BoardOrientation.WHITE_BOTTOM,
        sourceIsBgr: Boolean = false,
    ): NeuralBoardRead? {
        if (cropRect.width < 32 || cropRect.height < 32) return null
        if (!backend.isReady()) return null

        if (orientation == BoardOrientation.BLACK_BOTTOM) {
            val (decodedPieces, confs, probs, latMs) = inferSingle(
                rgba, imgWidth, imgHeight, rowStride, pixelStride, cropRect,
                blackBottomFlip = true, sourceIsBgr = sourceIsBgr,
            )
            val pieces = repairInvalidPlacementFromProbs(decodedPieces, probs)
            val verified = PieceColorVerifier.verifyAndCorrect(
                rgba = rgba,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                cropRect = cropRect,
                pieceChars = pieces,
                squareConfidences = confs,
                squareProbs64x13 = probs,
                resolvedOrientation = BoardOrientation.BLACK_BOTTOM,
                sourceIsBgr = sourceIsBgr,
            )
            return NeuralBoardRead(
                pieceChars = verified.correctedPieces,
                screenPieces = verified.correctedScreenPieces,
                squareConfidences = confs,
                squareProbs64x13 = probs,
                meanConfidence = confs.average().toFloat(),
                minConfidence = confs.minOrNull() ?: 0f,
                resolvedOrientation = BoardOrientation.BLACK_BOTTOM,
                latencyMs = latMs,
                provider = backend.providerName,
                ambiguousColorSquares = verified.ambiguousSquares,
            )
        }

        val (decodedRawPieces, rawConfs, rawProbs, lat1) = inferSingle(
            rgba, imgWidth, imgHeight, rowStride, pixelStride, cropRect,
            blackBottomFlip = false, sourceIsBgr = sourceIsBgr,
        )
        val repairedRawPieces = repairInvalidPlacementFromProbs(decodedRawPieces, rawProbs)
        if (orientation == BoardOrientation.WHITE_BOTTOM) {
            val verified = PieceColorVerifier.verifyAndCorrect(
                rgba = rgba,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                cropRect = cropRect,
                pieceChars = repairedRawPieces,
                squareConfidences = rawConfs,
                squareProbs64x13 = rawProbs,
                resolvedOrientation = BoardOrientation.WHITE_BOTTOM,
                sourceIsBgr = sourceIsBgr,
            )
            return NeuralBoardRead(
                pieceChars = verified.correctedPieces,
                screenPieces = verified.correctedScreenPieces,
                squareConfidences = rawConfs,
                squareProbs64x13 = rawProbs,
                meanConfidence = rawConfs.average().toFloat(),
                minConfidence = rawConfs.minOrNull() ?: 0f,
                resolvedOrientation = BoardOrientation.WHITE_BOTTOM,
                latencyMs = lat1,
                provider = backend.providerName,
                ambiguousColorSquares = verified.ambiguousSquares,
            )
        }

        // AUTO orientation: whole-board color verification + screen-row center-of-mass + sanity guard
        val verifiedRaw = PieceColorVerifier.verifyAndCorrect(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cropRect = cropRect,
            pieceChars = repairedRawPieces,
            squareConfidences = rawConfs,
            squareProbs64x13 = rawProbs,
            resolvedOrientation = BoardOrientation.WHITE_BOTTOM,
            sourceIsBgr = sourceIsBgr,
        )
        val rawPieces = verifiedRaw.correctedPieces
        val dist = computeScreenRowDistribution(rawPieces)
        val inferred = inferOrientationFromDistribution(dist, fallbackOrientation)
        val rawValid = FenValidator.validatePlacement(rawPieces).isValid
        val rawUpsideDown = isUpsideDownBoardPlacement(rawPieces)
        val rawMean = rawConfs.average().toFloat()

        val allowFlipPass = when {
            dist.strongOrientation == BoardOrientation.WHITE_BOTTOM -> false
            dist.strongOrientation == BoardOrientation.BLACK_BOTTOM -> true
            rawUpsideDown -> true
            inferred == BoardOrientation.BLACK_BOTTOM || !rawValid -> true
            else -> false
        }

        if (allowFlipPass) {
            val (decodedFlipPieces, flipConfs, flipProbs, lat2) = inferSingle(
                rgba, imgWidth, imgHeight, rowStride, pixelStride, cropRect,
                blackBottomFlip = true, sourceIsBgr = sourceIsBgr,
            )
            val repairedFlipPieces = repairInvalidPlacementFromProbs(decodedFlipPieces, flipProbs)
            val verifiedFlip = PieceColorVerifier.verifyAndCorrect(
                rgba = rgba,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                cropRect = cropRect,
                pieceChars = repairedFlipPieces,
                squareConfidences = flipConfs,
                squareProbs64x13 = flipProbs,
                resolvedOrientation = BoardOrientation.BLACK_BOTTOM,
                sourceIsBgr = sourceIsBgr,
            )
            val flipPieces = verifiedFlip.correctedPieces
            val flipValid = FenValidator.validatePlacement(flipPieces).isValid
            val flipUpsideDown = isUpsideDownBoardPlacement(flipPieces)
            val flipMean = flipConfs.average().toFloat()
            val totalLat = lat1 + lat2

            val useFlipped = !flipUpsideDown && when {
                dist.strongOrientation == BoardOrientation.BLACK_BOTTOM -> flipValid || !rawValid || rawUpsideDown
                inferred == BoardOrientation.BLACK_BOTTOM && (flipValid || !rawValid) -> true
                !rawValid && flipValid -> true
                !rawValid && !flipValid && flipMean > rawMean + 0.05f -> true
                else -> false
            }
            if (useFlipped) {
                return NeuralBoardRead(
                    pieceChars = flipPieces,
                    screenPieces = verifiedFlip.correctedScreenPieces,
                    squareConfidences = flipConfs,
                    squareProbs64x13 = flipProbs,
                    meanConfidence = flipMean,
                    minConfidence = flipConfs.minOrNull() ?: 0f,
                    resolvedOrientation = BoardOrientation.BLACK_BOTTOM,
                    latencyMs = totalLat,
                    provider = backend.providerName,
                    ambiguousColorSquares = verifiedFlip.ambiguousSquares,
                )
            }
        }

        return NeuralBoardRead(
            pieceChars = rawPieces,
            screenPieces = verifiedRaw.correctedScreenPieces,
            squareConfidences = rawConfs,
            squareProbs64x13 = rawProbs,
            meanConfidence = rawMean,
            minConfidence = rawConfs.minOrNull() ?: 0f,
            resolvedOrientation = BoardOrientation.WHITE_BOTTOM,
            latencyMs = lat1,
            provider = backend.providerName,
            ambiguousColorSquares = verifiedRaw.ambiguousSquares,
        )
    }

    fun readBoardFromBgr(
        bgrBytes: ByteArray,
        width: Int,
        height: Int,
        orientation: BoardOrientation = BoardOrientation.AUTO,
        fallbackOrientation: BoardOrientation = BoardOrientation.WHITE_BOTTOM,
    ): NeuralBoardRead? {
        val buf = ByteBuffer.allocateDirect(bgrBytes.size).apply {
            put(bgrBytes)
            rewind()
        }
        return readBoard(
            rgba = buf,
            imgWidth = width,
            imgHeight = height,
            rowStride = width * 3,
            pixelStride = 3,
            cropRect = ScreenRect(0, 0, width, height),
            orientation = orientation,
            fallbackOrientation = fallbackOrientation,
            sourceIsBgr = true,
        )
    }

    private data class SinglePassResult(
        val pieces: List<Char?>,
        val confidences: List<Float>,
        val probs: Array<FloatArray>,
        val latencyMs: Float,
    )

    private fun inferSingle(
        rgba: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropRect: ScreenRect,
        blackBottomFlip: Boolean,
        sourceIsBgr: Boolean,
    ): SinglePassResult {
        val tensor = VisionPreprocessor.prepareReaderTensor(
            rgba = rgba,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cropRect = cropRect,
            blackBottomFlip = blackBottomFlip,
            sourceIsBgr = sourceIsBgr,
            outBuffer = reusableTensorBuffer,
        )
        val t0 = System.nanoTime()
        val rawOut = backend.run(tensor)
        val latMs = (System.nanoTime() - t0) / 1_000_000.0f
        val decoded = decodeProbsWithMatrix(rawOut)
        return SinglePassResult(decoded.first, decoded.second, decoded.third, latMs)
    }

    companion object {
        val READER_CLASSES: List<Char?> = listOf(
            null, 'P', 'N', 'B', 'R', 'Q', 'K', 'p', 'n', 'b', 'r', 'q', 'k',
        )

        fun decodeProbsWithMatrix(
            rawOut: FloatArray,
        ): Triple<List<Char?>, List<Float>, Array<FloatArray>> {
            require(rawOut.size >= 64 * 13) { "Expected >= ${64 * 13} output floats, got ${rawOut.size}" }

            val probs = Array(64) { sq ->
                FloatArray(13) { cls -> rawOut[sq * 13 + cls] }
            }

            var row0Sum = 0.0f
            for (c in 0 until 13) row0Sum += probs[0][c]
            var minVal = Float.POSITIVE_INFINITY
            for (sq in 0 until 64) {
                for (c in 0 until 13) {
                    val v = probs[sq][c]
                    if (v < minVal) minVal = v
                }
            }

            if (abs(row0Sum - 1.0f) > 0.05f || minVal < -1e-4f) {
                for (sq in 0 until 64) {
                    val row = probs[sq]
                    var maxLogit = Float.NEGATIVE_INFINITY
                    for (c in 0 until 13) {
                        if (row[c] > maxLogit) maxLogit = row[c]
                    }
                    var sumExp = 0.0f
                    for (c in 0 until 13) {
                        val e = exp((row[c] - maxLogit).toDouble()).toFloat()
                        row[c] = e
                        sumExp += e
                    }
                    val denom = maxOf(sumExp, 1e-8f)
                    for (c in 0 until 13) {
                        row[c] = row[c] / denom
                    }
                }
            }

            val grid = MutableList<Char?>(64) { null }
            val confs = MutableList(64) { 0.0f }
            val fenProbs = Array(64) { FloatArray(13) }

            for (r in 0 until 8) {
                for (c in 0 until 8) {
                    val modelSq = (7 - r) * 8 + c
                    val row = probs[modelSq]
                    var bestCls = 0
                    var bestProb = row[0]
                    for (cls in 1 until 13) {
                        if (row[cls] > bestProb) {
                            bestProb = row[cls]
                            bestCls = cls
                        }
                    }
                    val fenIdx = r * 8 + c
                    grid[fenIdx] = READER_CLASSES[bestCls]
                    confs[fenIdx] = bestProb
                    fenProbs[fenIdx] = row
                }
            }

            return Triple(grid, confs, fenProbs)
        }

        data class ScreenRowDistribution(
            val avgWhiteRow: Double,
            val avgBlackRow: Double,
            val whiteCount: Int,
            val blackCount: Int,
            val weightedScore: Double,
            val strongOrientation: BoardOrientation?,
        )

        fun computeScreenRowDistribution(screenPieces: List<Char?>): ScreenRowDistribution {
            if (screenPieces.size != 64) {
                return ScreenRowDistribution(
                    avgWhiteRow = 3.5,
                    avgBlackRow = 3.5,
                    whiteCount = 0,
                    blackCount = 0,
                    weightedScore = 0.0,
                    strongOrientation = null,
                )
            }

            var score = 0.0
            var wWeightedRowSum = 0.0
            var wWeightSum = 0.0
            var wCount = 0
            var bWeightedRowSum = 0.0
            var bWeightSum = 0.0
            var bCount = 0

            for (idx in 0 until 64) {
                val ch = screenPieces[idx] ?: continue
                val r = idx / 8
                val centered = r - 3.5
                val weight = when (ch.lowercaseChar()) {
                    'k' -> 1.5
                    'p' -> 1.3
                    else -> 1.0
                }
                if (ch.isUpperCase()) {
                    score += centered * weight
                    wWeightedRowSum += r * weight
                    wWeightSum += weight
                    wCount++
                } else {
                    score -= centered * weight
                    bWeightedRowSum += r * weight
                    bWeightSum += weight
                    bCount++
                }
            }

            val avgWhiteRow = if (wWeightSum > 0.0) wWeightedRowSum / wWeightSum else 3.5
            val avgBlackRow = if (bWeightSum > 0.0) bWeightedRowSum / bWeightSum else 3.5
            val strongOrientation = if (wCount > 0 && bCount > 0) {
                when {
                    avgWhiteRow > avgBlackRow + 0.8 -> BoardOrientation.WHITE_BOTTOM
                    avgBlackRow > avgWhiteRow + 0.8 -> BoardOrientation.BLACK_BOTTOM
                    else -> null
                }
            } else {
                null
            }

            return ScreenRowDistribution(
                avgWhiteRow = avgWhiteRow,
                avgBlackRow = avgBlackRow,
                whiteCount = wCount,
                blackCount = bCount,
                weightedScore = score,
                strongOrientation = strongOrientation,
            )
        }

        fun inferOrientationFromDistribution(
            dist: ScreenRowDistribution,
            fallback: BoardOrientation = BoardOrientation.WHITE_BOTTOM,
        ): BoardOrientation {
            val fb = if (fallback == BoardOrientation.WHITE_BOTTOM || fallback == BoardOrientation.BLACK_BOTTOM) {
                fallback
            } else {
                BoardOrientation.WHITE_BOTTOM
            }
            if (dist.strongOrientation != null) return dist.strongOrientation
            if (dist.weightedScore >= 0.8) return BoardOrientation.WHITE_BOTTOM
            if (dist.weightedScore <= -0.8) return BoardOrientation.BLACK_BOTTOM
            if (dist.whiteCount > 0 && dist.blackCount > 0) {
                val meanDiff = dist.avgWhiteRow - dist.avgBlackRow
                if (meanDiff >= 0.4) return BoardOrientation.WHITE_BOTTOM
                if (meanDiff <= -0.4) return BoardOrientation.BLACK_BOTTOM
            }
            return fb
        }

        fun inferOrientationFromPieces(
            screenPieces: List<Char?>,
            fallback: BoardOrientation = BoardOrientation.WHITE_BOTTOM,
        ): BoardOrientation {
            val fb = if (fallback == BoardOrientation.WHITE_BOTTOM || fallback == BoardOrientation.BLACK_BOTTOM) {
                fallback
            } else {
                BoardOrientation.WHITE_BOTTOM
            }
            if (screenPieces.size != 64) return fb
            return inferOrientationFromDistribution(computeScreenRowDistribution(screenPieces), fb)
        }

        /**
         * Sanity check rejecting impossible 180°-inverted FEN placements where White pawns sit on
         * rank 7 (`row 1`) and Black pawns sit on rank 2 (`row 6`), or kings sit inverted alongside >= 5 pawns.
         */
        fun isUpsideDownBoardPlacement(pieceChars: List<Char?>): Boolean {
            if (pieceChars.size != 64) return false
            var whitePawnsOnRank7 = 0
            var blackPawnsOnRank2 = 0
            var whiteKingRow = -1
            var blackKingRow = -1

            for (idx in 0 until 64) {
                val ch = pieceChars[idx] ?: continue
                val r = idx / 8
                when (ch) {
                    'P' -> if (r == 1) whitePawnsOnRank7++
                    'p' -> if (r == 6) blackPawnsOnRank2++
                    'K' -> whiteKingRow = r
                    'k' -> blackKingRow = r
                }
            }

            if (whitePawnsOnRank7 >= 4 && blackPawnsOnRank2 >= 4) {
                return true
            }
            if ((whitePawnsOnRank7 >= 5 || blackPawnsOnRank2 >= 5) &&
                whiteKingRow in 0..1 &&
                blackKingRow in 6..7
            ) {
                return true
            }
            return false
        }

        /**
         * Repairs up to 2 local placement violations (back-rank pawns or duplicate kings) using
         * the classifier's probability matrix when a clean legal placement exists.
         */
        fun repairInvalidPlacementFromProbs(
            pieceChars: List<Char?>,
            squareProbs64x13: Array<FloatArray>,
        ): List<Char?> {
            if (pieceChars.size != 64 || squareProbs64x13.size != 64) return pieceChars
            if (FenValidator.validatePlacement(pieceChars).isValid) return pieceChars
            val pieceCount = pieceChars.count { it != null }
            if (pieceCount !in 2..32) return pieceChars

            val violations = LinkedHashSet<Int>()
            val wkIndices = ArrayList<Int>(2)
            val bkIndices = ArrayList<Int>(2)

            for (idx in 0 until 64) {
                val ch = pieceChars[idx] ?: continue
                if ((idx < 8 || idx >= 56) && (ch == 'P' || ch == 'p')) {
                    violations.add(idx)
                }
                if (ch == 'K') wkIndices.add(idx)
                if (ch == 'k') bkIndices.add(idx)
            }

            if (wkIndices.size > 1) {
                val keepIdx = wkIndices.maxByOrNull { squareProbs64x13[it][6] }
                for (idx in wkIndices) {
                    if (idx != keepIdx) violations.add(idx)
                }
            }
            if (bkIndices.size > 1) {
                val keepIdx = bkIndices.maxByOrNull { squareProbs64x13[it][12] }
                for (idx in bkIndices) {
                    if (idx != keepIdx) violations.add(idx)
                }
            }

            if (violations.isEmpty() || violations.size > 2) return pieceChars

            val repaired = pieceChars.toMutableList()
            for (idx in violations) {
                repaired[idx] = null
            }

            for (idx in violations) {
                val probs = squareProbs64x13[idx]
                if (probs.size < 13) return pieceChars
                val onBackRank = idx < 8 || idx >= 56
                val wasBackRankPawn = onBackRank && (pieceChars[idx] == 'P' || pieceChars[idx] == 'p')
                val hasWk = repaired.any { it == 'K' }
                val hasBk = repaired.any { it == 'k' }

                var bestCls = -1
                var bestProb = -1f
                var bestNonEmptyCls = -1
                var bestNonEmptyProb = -1f

                for (cls in 0 until 13) {
                    val candChar = READER_CLASSES[cls]
                    if (onBackRank && (candChar == 'P' || candChar == 'p')) continue
                    if (hasWk && candChar == 'K') continue
                    if (hasBk && candChar == 'k') continue
                    val p = probs[cls]
                    if (p > bestProb) {
                        bestProb = p
                        bestCls = cls
                    }
                    if (candChar != null && p > bestNonEmptyProb) {
                        bestNonEmptyProb = p
                        bestNonEmptyCls = cls
                    }
                }

                if (bestCls < 0) return pieceChars
                repaired[idx] = when {
                    bestProb >= 0.05f -> READER_CLASSES[bestCls]
                    wasBackRankPawn && bestNonEmptyCls >= 0 && bestNonEmptyProb >= 0.02f -> READER_CLASSES[bestNonEmptyCls]
                    else -> return pieceChars
                }
            }

            return if (FenValidator.validatePlacement(repaired).isValid) repaired else pieceChars
        }

        /** Return probability of [pieceChar] at algebraic square [squareName] (e.g. "g1"). */
        fun probabilityForSquarePiece(read: NeuralBoardRead, squareName: String, pieceChar: Char): Float {
            val fenIdx = FenValidator.squareToIndex(squareName)
            val clsIdx = READER_CLASSES.indexOf(pieceChar)
            if (clsIdx < 0) return 0f
            return read.squareProbs64x13[fenIdx][clsIdx]
        }
    }
}
