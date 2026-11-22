package com.chessscreenanalyzer.android.service.autoclick

import com.chessscreenanalyzer.android.core.chess.BoardDiffMatcher
import com.chessscreenanalyzer.android.core.chess.ChessBoard
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.chess.Piece
import com.chessscreenanalyzer.android.core.chess.SquareIndex
import com.chessscreenanalyzer.android.core.controller.CapturedFrame
import com.chessscreenanalyzer.android.core.controller.MoveDispatchResult
import com.chessscreenanalyzer.android.core.controller.MoveDispatchStatus
import com.chessscreenanalyzer.android.core.controller.ScreenFrameSource
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.PromotionProfile
import com.chessscreenanalyzer.android.core.model.ScrambleTimingProfile
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.FenifyBoardReader
import com.chessscreenanalyzer.android.core.vision.NeuralBoardRead
import kotlinx.coroutines.delay

/**
 * Coordinates hybrid promotion execution across Lichess, Chess.com, Auto-Queen,
 * fast opponent premoves, vertical inward-file pickers, landscape horizontal modals,
 * and dark-scrim fallback recovery.
 */
class PromotionCoordinator(
    private val gestureExecutor: GestureExecutor,
    private val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS,
    private val pollTimeoutMs: Long = DEFAULT_POLL_TIMEOUT_MS,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val displayGeometryProvider: () -> DisplayGeometry = { GestureExecutor.defaultDisplayGeometry() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private sealed interface PromotionAction {
        data object Landed : PromotionAction
        data class ClickPoint(val x: Int, val y: Int) : PromotionAction
        data object Wait : PromotionAction
    }

    private data class PreMoveSnapshot(
        val resolvedOrientation: BoardOrientation,
        val pieces: List<Char?>?,
        val pixelMetrics: BoardPixelMetrics?,
    )

    suspend fun executeMove(
        fromSq: String,
        toSq: String,
        promotion: Char?,
        frameSource: ScreenFrameSource?,
        reader: FenifyBoardReader?,
        preBoardFen: String?,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        profileOverride: PromotionProfile? = null,
        inferredProfile: PromotionProfile? = null,
        timingProfile: ScrambleTimingProfile? = null,
    ): MoveDispatchResult {
        if (!gestureExecutor.isSafeToDispatch() || !region.isValid) {
            return MoveDispatchResult(MoveDispatchStatus.ABORTED_OR_DISARMED, didClickMove = false)
        }

        val promoChar = promotion?.lowercaseChar()?.takeIf { it in PROMO_CHARS }
        val preBoard = parsePreBoard(preBoardFen, fromSq)

        val preSnapshot = if (promoChar != null) {
            capturePreMoveSnapshot(
                toSq = toSq,
                frameSource = frameSource,
                reader = reader,
                preBoardFen = preBoardFen,
                region = region,
                orientation = orientation,
            )
        } else {
            null
        }

        if (!gestureExecutor.isSafeToDispatch()) {
            return MoveDispatchResult(MoveDispatchStatus.ABORTED_OR_DISARMED, didClickMove = false)
        }

        val moveOrientation = preSnapshot?.resolvedOrientation
            ?: if (orientation == BoardOrientation.AUTO) BoardOrientation.WHITE_BOTTOM else orientation

        val primaryOk = gestureExecutor.executePrimaryMove(
            fromSq = fromSq,
            toSq = toSq,
            region = region,
            orientation = moveOrientation,
            config = config,
            timingProfile = if (promoChar == null) timingProfile else null,
        )
        if (!primaryOk) {
            val status = if (!gestureExecutor.isSafeToDispatch()) {
                MoveDispatchStatus.ABORTED_OR_DISARMED
            } else {
                MoveDispatchStatus.FAILED
            }
            return MoveDispatchResult(status, didClickMove = false)
        }

        if (promoChar == null) {
            return MoveDispatchResult(MoveDispatchStatus.LANDED_OR_CLICKED, didClickMove = true)
        }

        if (!waitInterruptible(settleDelayMs)) {
            return MoveDispatchResult(MoveDispatchStatus.ABORTED_OR_DISARMED, didClickMove = true)
        }

        if (frameSource == null) {
            return MoveDispatchResult(MoveDispatchStatus.PROMOTION_UNRESOLVED, didClickMove = true)
        }

        val effProfile = resolveEffectiveProfile(profileOverride, config.promotionProfile, inferredProfile)
        val deadline = clockMs() + pollTimeoutMs
        var isFirstPoll = true

        while (true) {
            if (!gestureExecutor.isSafeToDispatch()) {
                return MoveDispatchResult(MoveDispatchStatus.ABORTED_OR_DISARMED, didClickMove = true)
            }

            var usedBlockingWait = false
            val frame = if (isFirstPoll) {
                usedBlockingWait = true
                frameSource.acquireNextNonNullFrame(pollIntervalMs) ?: frameSource.acquireLatestFrame()
            } else {
                frameSource.acquireLatestFrame() ?: run {
                    usedBlockingWait = true
                    frameSource.acquireNextNonNullFrame(pollIntervalMs)
                }
            }
            isFirstPoll = false

            if (frame != null) {
                val action = frame.use { cur ->
                    evaluatePromotionFrame(
                        frame = cur,
                        fromSq = fromSq,
                        toSq = toSq,
                        promoChar = promoChar,
                        preSnapshot = preSnapshot,
                        preBoard = preBoard,
                        region = region,
                        orientation = orientation,
                        config = config,
                        effectiveProfile = effProfile,
                        profileOverride = profileOverride,
                        reader = reader,
                    )
                }

                when (action) {
                    PromotionAction.Landed ->
                        return MoveDispatchResult(MoveDispatchStatus.LANDED_OR_CLICKED, didClickMove = true)

                    is PromotionAction.ClickPoint -> {
                        val tapped = gestureExecutor.tapPromotionPoint(action.x, action.y, region)
                        return when {
                            tapped -> MoveDispatchResult(MoveDispatchStatus.LANDED_OR_CLICKED, didClickMove = true)
                            !gestureExecutor.isSafeToDispatch() ->
                                MoveDispatchResult(MoveDispatchStatus.ABORTED_OR_DISARMED, didClickMove = true)
                            else -> MoveDispatchResult(MoveDispatchStatus.PROMOTION_UNRESOLVED, didClickMove = true)
                        }
                    }

                    PromotionAction.Wait -> Unit
                }
            }

            if (clockMs() >= deadline) {
                break
            }
            if (!usedBlockingWait || frame != null) {
                if (!waitInterruptible(pollIntervalMs)) {
                    return MoveDispatchResult(MoveDispatchStatus.ABORTED_OR_DISARMED, didClickMove = true)
                }
            }
        }

        return MoveDispatchResult(MoveDispatchStatus.PROMOTION_UNRESOLVED, didClickMove = true)
    }

    /**
     * Retry clicking ONLY the promotion picker slot without touching `fromSq`
     * (which would cancel open Lichess promotion pickers).
     */
    suspend fun clickPromotionSlot(
        toSq: String,
        promotion: Char,
        frameSource: ScreenFrameSource?,
        reader: FenifyBoardReader?,
        preBoardFen: String?,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        profileOverride: PromotionProfile? = null,
        inferredProfile: PromotionProfile? = null,
    ): Boolean {
        if (!gestureExecutor.isSafeToDispatch() || !region.isValid) {
            return false
        }
        val promoChar = promotion.lowercaseChar().let { if (it in PROMO_CHARS) it else 'q' }
        val effProfile = resolveEffectiveProfile(profileOverride, config.promotionProfile, inferredProfile)
        var effOrientation = if (orientation == BoardOrientation.AUTO) BoardOrientation.WHITE_BOTTOM else orientation
        var targetPoint: Pair<Int, Int>? = null

        val preBoard = parsePreBoard(preBoardFen, fromSq = null)
        val prePieces = preBoardFen?.let { FenValidator.parseFenPlacement(it) }

        if (frameSource != null && reader != null) {
            val frame = frameSource.acquireLatestFrame() ?: frameSource.acquireNextNonNullFrame(pollIntervalMs)
            if (frame != null) {
                var alreadyLanded = false
                frame.use { cur ->
                    val read = reader.readBoard(
                        rgba = cur.buffer,
                        imgWidth = cur.width,
                        imgHeight = cur.height,
                        rowStride = cur.rowStride,
                        pixelStride = cur.pixelStride,
                        cropRect = region,
                        orientation = orientation,
                        fallbackOrientation = effOrientation,
                        sourceIsBgr = cur.isBgr,
                    )
                    if (read != null) {
                        effOrientation = resolveEffectiveOrientation(orientation, read, effOrientation)

                        if (preBoard != null) {
                            val targetBoardFen = FenValidator.buildFen(read.pieceChars).substringBefore(' ')
                            val matchedOne = BoardDiffMatcher.matchOnePlyWithMove(preBoard, targetBoardFen)
                            val dst = SquareIndex.parse(toSq)
                            if (matchedOne != null && matchedOne.second.to == dst && matchedOne.second.isPromotion) {
                                alreadyLanded = true
                                return@use
                            }
                            val matchedTwo = BoardDiffMatcher.matchTwoPlyWithMoves(preBoard, targetBoardFen)
                            if (matchedTwo != null && matchedTwo.second.first().let { it.to == dst && it.isPromotion }) {
                                alreadyLanded = true
                                return@use
                            }
                        }

                        val slotSquares = region.promotionSlotSquares(toSq, effOrientation)
                        val slotCenters = region.promotionSlotCenters(toSq, effOrientation)
                        val distinctVertical = countDistinctPromoTypes(read, slotSquares)
                        val hasDisks = FrameLumaSampler.hasVerticalPromotionDisks(
                            buffer = cur.buffer,
                            imgWidth = cur.width,
                            imgHeight = cur.height,
                            rowStride = cur.rowStride,
                            pixelStride = cur.pixelStride,
                            isBgr = cur.isBgr,
                            boardRect = region,
                            orientation = effOrientation,
                            slotSquares = slotSquares,
                        )
                        val verticalSlotsActive = hasDisks || distinctVertical >= 2 ||
                            !FenValidator.validatePlacement(read.pieceChars).isValid
                        val verticalMatch = findBestNeuralSlot(read, slotSquares, promoChar)
                        targetPoint = when {
                            promoChar == 'q' && verticalSlotsActive -> {
                                if (distinctVertical >= 4 && verticalMatch != null && verticalMatch.second >= 0.85f) {
                                    slotCenters[verticalMatch.first]
                                } else {
                                    slotCenters[0]
                                }
                            }
                            verticalMatch != null && verticalMatch.second >= NEURAL_PROMO_CONF_THRESHOLD && distinctVertical >= 2 -> {
                                slotCenters[verticalMatch.first]
                            }
                            verticalSlotsActive -> {
                                slotCenters[effProfile.slotIndexFor(promoChar)]
                            }
                            else -> scanHorizontalModalPoint(
                                read = read,
                                promoChar = promoChar,
                                prePieces = prePieces,
                                preMetrics = null,
                                curMetrics = null,
                                region = region,
                                effOrientation = effOrientation,
                                config = config,
                                effectiveProfile = effProfile,
                                profileOverride = profileOverride,
                                verticalSlotsActive = false,
                                requireChangeEvidence = prePieces != null,
                            )
                        }
                    }
                }
                if (alreadyLanded) return true
            }
        }

        if (!gestureExecutor.isSafeToDispatch()) return false

        val (tx, ty) = targetPoint ?: run {
            val slotCenters = region.promotionSlotCenters(toSq, effOrientation)
            slotCenters[effProfile.slotIndexFor(promoChar)]
        }
        return gestureExecutor.tapPromotionPoint(tx, ty, region)
    }

    private suspend fun capturePreMoveSnapshot(
        toSq: String,
        frameSource: ScreenFrameSource?,
        reader: FenifyBoardReader?,
        preBoardFen: String?,
        region: ScreenRect,
        orientation: BoardOrientation,
    ): PreMoveSnapshot? {
        val fenPieces = preBoardFen?.let { FenValidator.parseFenPlacement(it) }
        val fallbackOrient = if (orientation == BoardOrientation.AUTO) BoardOrientation.WHITE_BOTTOM else orientation
        if (frameSource == null) {
            return PreMoveSnapshot(fallbackOrient, fenPieces, null)
        }
        val frame = frameSource.acquireLatestFrame() ?: return PreMoveSnapshot(fallbackOrient, fenPieces, null)
        return frame.use { pre ->
            val preRead = if (fenPieces == null && reader != null || orientation == BoardOrientation.AUTO && reader != null) {
                reader.readBoard(
                    rgba = pre.buffer,
                    imgWidth = pre.width,
                    imgHeight = pre.height,
                    rowStride = pre.rowStride,
                    pixelStride = pre.pixelStride,
                    cropRect = region,
                    orientation = orientation,
                    fallbackOrientation = fallbackOrient,
                    sourceIsBgr = pre.isBgr,
                )
            } else {
                null
            }
            val resolvedOrient = resolveEffectiveOrientation(orientation, preRead, fallbackOrient)
            val trackedSquares = buildTrackedSquares(toSq, region, resolvedOrient)
            val metrics = FrameLumaSampler.sampleBoardMetrics(
                buffer = pre.buffer,
                imgWidth = pre.width,
                imgHeight = pre.height,
                rowStride = pre.rowStride,
                pixelStride = pre.pixelStride,
                isBgr = pre.isBgr,
                boardRect = region,
                orientation = resolvedOrient,
                squaresToTrack = trackedSquares,
            )
            PreMoveSnapshot(
                resolvedOrientation = resolvedOrient,
                pieces = fenPieces ?: preRead?.pieceChars,
                pixelMetrics = metrics,
            )
        }
    }

    private fun evaluatePromotionFrame(
        frame: CapturedFrame,
        fromSq: String,
        toSq: String,
        promoChar: Char,
        preSnapshot: PreMoveSnapshot?,
        preBoard: ChessBoard?,
        region: ScreenRect,
        orientation: BoardOrientation,
        config: ChessConfig,
        effectiveProfile: PromotionProfile,
        profileOverride: PromotionProfile?,
        reader: FenifyBoardReader?,
    ): PromotionAction {
        val fallbackOrient = preSnapshot?.resolvedOrientation
            ?: if (orientation == BoardOrientation.AUTO) BoardOrientation.WHITE_BOTTOM else orientation

        val read = reader?.readBoard(
            rgba = frame.buffer,
            imgWidth = frame.width,
            imgHeight = frame.height,
            rowStride = frame.rowStride,
            pixelStride = frame.pixelStride,
            cropRect = region,
            orientation = orientation,
            fallbackOrientation = fallbackOrient,
            sourceIsBgr = frame.isBgr,
        )

        val effOrientation = resolveEffectiveOrientation(orientation, read, fallbackOrient)
        val slotSquares = region.promotionSlotSquares(toSq, effOrientation)
        val slotCenters = region.promotionSlotCenters(toSq, effOrientation)
        val trackedSquares = buildTrackedSquares(toSq, region, effOrientation)

        val curMetrics = FrameLumaSampler.sampleBoardMetrics(
            buffer = frame.buffer,
            imgWidth = frame.width,
            imgHeight = frame.height,
            rowStride = frame.rowStride,
            pixelStride = frame.pixelStride,
            isBgr = frame.isBgr,
            boardRect = region,
            orientation = effOrientation,
            squaresToTrack = trackedSquares,
        )

        val preMetrics = preSnapshot?.pixelMetrics
        val slotDiffs = slotSquares.map { sq ->
            FrameLumaSampler.meanAbsSquareDiff(preMetrics, curMetrics, sq)
        }
        val slotsPixelChanged = slotDiffs.count { it > DIALOG_DIFF_THRESHOLD }
        val lumaDrop = FrameLumaSampler.computeLumaDrop(preMetrics, curMetrics)
        val prePieces = preSnapshot?.pieces

        if (read != null) {
            // Step 1: 1-ply + 2-ply legal diff FIRST (absorbs Auto-Queen ON & fast opponent premoves)
            if (preBoard != null) {
                val targetBoardFen = FenValidator.buildFen(read.pieceChars).substringBefore(' ')
                if (BoardDiffMatcher.matchPromotionMove(preBoard, fromSq, toSq, targetBoardFen) != null) {
                    return PromotionAction.Landed
                }
            }

            val validPlacement = FenValidator.validatePlacement(read.pieceChars).isValid
            val slotsClassChanged = if (prePieces != null) {
                slotSquares.count { sq ->
                    val idx = FenValidator.squareToIndex(sq)
                    read.pieceChars[idx] != prePieces[idx]
                }
            } else {
                0
            }

            val hasDisks = FrameLumaSampler.hasVerticalPromotionDisks(
                buffer = frame.buffer,
                imgWidth = frame.width,
                imgHeight = frame.height,
                rowStride = frame.rowStride,
                pixelStride = frame.pixelStride,
                isBgr = frame.isBgr,
                boardRect = region,
                orientation = effOrientation,
                slotSquares = slotSquares,
            )
            val distinctVertical = countDistinctPromoTypes(read, slotSquares)
            val noBaselineSignature = prePieces == null && preMetrics == null && distinctVertical >= 3

            val pickerEvidence =
                slotsClassChanged >= 2 ||
                    slotsPixelChanged >= 2 ||
                    !validPlacement ||
                    lumaDrop >= SCRIM_LUMA_DROP_THRESHOLD ||
                    hasDisks ||
                    noBaselineSignature

            val verticalSlotsActive = slotsClassChanged >= 2 ||
                slotsPixelChanged >= 2 ||
                hasDisks ||
                distinctVertical >= 2

            // Step 2: Vertical-first Queen & neural picker localization along inward file slots
            val verticalBest = findBestNeuralSlot(read, slotSquares, promoChar)
            if (pickerEvidence && promoChar == 'q' && verticalSlotsActive) {
                val idx = if (distinctVertical >= 4 && verticalBest != null && verticalBest.second >= 0.85f) {
                    verticalBest.first
                } else {
                    0
                }
                val (cx, cy) = slotCenters[idx]
                return PromotionAction.ClickPoint(cx, cy)
            }
            if (verticalBest != null && verticalBest.second >= NEURAL_PROMO_CONF_THRESHOLD && pickerEvidence) {
                val (cx, cy) = slotCenters[verticalBest.first]
                return PromotionAction.ClickPoint(cx, cy)
            }

            // Step 2b: Horizontal modal scan around board center (landscape / centered modals)
            val horizontalPoint = scanHorizontalModalPoint(
                read = read,
                promoChar = promoChar,
                prePieces = prePieces,
                preMetrics = preMetrics,
                curMetrics = curMetrics,
                region = region,
                effOrientation = effOrientation,
                config = config,
                effectiveProfile = effectiveProfile,
                profileOverride = profileOverride,
                verticalSlotsActive = verticalSlotsActive,
                requireChangeEvidence = true,
            )
            if (horizontalPoint != null) {
                return PromotionAction.ClickPoint(horizontalPoint.first, horizontalPoint.second)
            }

            // Step 3: Strict guarded geometric profile fallback (capped at 1 tap)
            val changedSlotsCount = maxOf(slotsPixelChanged, slotsClassChanged)
            val safetyGate =
                !config.autoQueen ||
                    !validPlacement ||
                    (changedSlotsCount >= 2 && lumaDrop >= SCRIM_LUMA_DROP_THRESHOLD)

            if (pickerEvidence && safetyGate) {
                val idx = effectiveProfile.slotIndexFor(promoChar)
                val (cx, cy) = slotCenters[idx]
                return PromotionAction.ClickPoint(cx, cy)
            }

            return PromotionAction.Wait
        }

        // Non-neural fallback: slots[2..3] never change on normal or Auto-Queen moves
        val deeperChanged = slotDiffs.drop(2).any { it > DIALOG_DIFF_THRESHOLD }
        val nonNeuralOpen =
            deeperChanged ||
                lumaDrop >= SCRIM_LUMA_DROP_THRESHOLD ||
                (!config.autoQueen && slotsPixelChanged >= 3)
        if (nonNeuralOpen) {
            val idx = effectiveProfile.slotIndexFor(promoChar)
            val (cx, cy) = slotCenters[idx]
            return PromotionAction.ClickPoint(cx, cy)
        }

        return PromotionAction.Wait
    }

    private fun countDistinctPromoTypes(
        read: NeuralBoardRead,
        squares: List<String>,
    ): Int = squares.mapNotNull { sq ->
        read.pieceChars[FenValidator.squareToIndex(sq)]?.lowercaseChar()?.takeIf { it in PROMO_CHARS }
    }.toSet().size

    private fun findBestNeuralSlot(
        read: NeuralBoardRead,
        slotSquares: List<String>,
        promoChar: Char,
    ): Pair<Int, Float>? {
        val promoLo = promoChar.lowercaseChar()
        if (promoLo !in PROMO_CHARS || slotSquares.isEmpty()) return null
        val promoHi = promoLo.uppercaseChar()
        var bestIdx = 0
        var bestScore = -1f
        for (i in slotSquares.indices) {
            val sq = slotSquares[i]
            val score = FenifyBoardReader.probabilityForSquarePiece(read, sq, promoLo) +
                FenifyBoardReader.probabilityForSquarePiece(read, sq, promoHi)
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        return bestIdx to bestScore
    }

    private fun scanHorizontalModalPoint(
        read: NeuralBoardRead,
        promoChar: Char,
        prePieces: List<Char?>?,
        preMetrics: BoardPixelMetrics?,
        curMetrics: BoardPixelMetrics?,
        region: ScreenRect,
        effOrientation: BoardOrientation,
        config: ChessConfig,
        effectiveProfile: PromotionProfile,
        profileOverride: PromotionProfile?,
        verticalSlotsActive: Boolean,
        requireChangeEvidence: Boolean,
    ): Pair<Int, Int>? {
        val geom = displayGeometryProvider()
        val isLandscape = (geom.widthPx > 0 && geom.heightPx > 0 && geom.widthPx > geom.heightPx) ||
            region.left > geom.widthPx / 6
        val hasExplicitOverride = profileOverride != null && profileOverride != PromotionProfile.AUTO
        val scanEnabled = hasExplicitOverride || isLandscape || !FenValidator.validatePlacement(read.pieceChars).isValid
        if (!scanEnabled) return null

        val lumaDrop = FrameLumaSampler.computeLumaDrop(preMetrics, curMetrics)
        val validPlacement = FenValidator.validatePlacement(read.pieceChars).isValid

        for (sr in CENTER_MODAL_ROWS) {
            val stripSquares = CENTER_MODAL_COLS.map { sc ->
                region.gridCoordsToSquare(sr, sc, effOrientation)
            }
            val classChanged = if (prePieces != null) {
                stripSquares.count { sq ->
                    val idx = FenValidator.squareToIndex(sq)
                    read.pieceChars[idx] != prePieces[idx]
                }
            } else {
                0
            }
            val pixelChanged = stripSquares.count { sq ->
                FrameLumaSampler.meanAbsSquareDiff(preMetrics, curMetrics, sq) > DIALOG_DIFF_THRESHOLD
            }
            val distinctPromoTypes = countDistinctPromoTypes(read, stripSquares)

            val hasNeuralStripEvidence = if (requireChangeEvidence) {
                distinctPromoTypes >= 2 && (classChanged >= 2 || pixelChanged >= 2)
            } else {
                distinctPromoTypes >= 3
            }

            if (hasNeuralStripEvidence) {
                val best = findBestNeuralSlot(read, stripSquares, promoChar)
                if (best != null && best.second >= NEURAL_PROMO_CONF_THRESHOLD) {
                    return region.squareToScreen(stripSquares[best.first], effOrientation)
                }
            }

            // Guard geometric fallback in horizontal scan so it never steals a vertical scrim picker
            val allowHorizontalGeometric =
                !verticalSlotsActive &&
                    (distinctPromoTypes >= 2 || (isLandscape && profileOverride != null))
            val changedCount = maxOf(classChanged, pixelChanged)
            val safetyGate =
                !config.autoQueen ||
                    !validPlacement ||
                    (changedCount >= 2 && lumaDrop >= SCRIM_LUMA_DROP_THRESHOLD)
            if (allowHorizontalGeometric && safetyGate && (lumaDrop >= SCRIM_LUMA_DROP_THRESHOLD || !validPlacement || changedCount >= 3)) {
                val idx = effectiveProfile.slotIndexFor(promoChar)
                return region.squareToScreen(stripSquares[idx], effOrientation)
            }
        }
        return null
    }

    private fun buildTrackedSquares(
        toSq: String,
        region: ScreenRect,
        resolvedOrient: BoardOrientation,
    ): List<String> {
        val set = LinkedHashSet<String>(16)
        set.addAll(region.promotionSlotSquares(toSq, resolvedOrient))
        set.addAll(region.promotionSlotSquares(toSq, BoardOrientation.WHITE_BOTTOM))
        set.addAll(region.promotionSlotSquares(toSq, BoardOrientation.BLACK_BOTTOM))
        for (sr in CENTER_MODAL_ROWS) {
            for (sc in CENTER_MODAL_COLS) {
                set.add(region.gridCoordsToSquare(sr, sc, resolvedOrient))
            }
        }
        return set.toList()
    }

    private fun parsePreBoard(preBoardFen: String?, fromSq: String?): ChessBoard? {
        if (preBoardFen.isNullOrBlank()) return null
        val board = ChessBoard.fromFenOrNull(preBoardFen) ?: return null
        val hasTurnToken = preBoardFen.trim().split(Regex("\\s+")).size >= 2
        if (!hasTurnToken && fromSq != null) {
            val src = SquareIndex.parse(fromSq)
            if (src != SquareIndex.NO_SQUARE) {
                val p = board.pieceAt(src)
                if (p != Piece.NONE) {
                    board.sideToMove = Piece.colorOf(p)
                }
            }
        }
        return board
    }

    private fun resolveEffectiveOrientation(
        requested: BoardOrientation,
        read: NeuralBoardRead?,
        fallback: BoardOrientation,
    ): BoardOrientation = when (requested) {
        BoardOrientation.WHITE_BOTTOM, BoardOrientation.BLACK_BOTTOM -> requested
        BoardOrientation.AUTO -> read?.resolvedOrientation ?: fallback
    }

    private fun resolveEffectiveProfile(
        profileOverride: PromotionProfile?,
        configProfile: PromotionProfile,
        inferredProfile: PromotionProfile?,
    ): PromotionProfile = when {
        profileOverride != null && profileOverride != PromotionProfile.AUTO -> profileOverride
        configProfile != PromotionProfile.AUTO -> configProfile
        inferredProfile != null && inferredProfile != PromotionProfile.AUTO -> inferredProfile
        else -> PromotionProfile.AUTO
    }

    private suspend fun waitInterruptible(totalMs: Long): Boolean {
        if (totalMs <= 0L) return gestureExecutor.isSafeToDispatch()
        var remaining = totalMs
        while (remaining > 0L) {
            if (!gestureExecutor.isSafeToDispatch()) return false
            val slice = minOf(ABORT_POLL_SLICE_MS, remaining)
            delay(slice)
            remaining -= slice
        }
        return gestureExecutor.isSafeToDispatch()
    }

    companion object {
        const val DIALOG_DIFF_THRESHOLD: Float = 6.0f
        const val NEURAL_PROMO_CONF_THRESHOLD: Float = 0.45f
        const val SCRIM_LUMA_DROP_THRESHOLD: Float = 0.20f
        const val DEFAULT_SETTLE_DELAY_MS: Long = 360L
        const val DEFAULT_POLL_TIMEOUT_MS: Long = 2000L
        const val DEFAULT_POLL_INTERVAL_MS: Long = 100L
        private const val ABORT_POLL_SLICE_MS: Long = 20L

        private val PROMO_CHARS = setOf('q', 'n', 'r', 'b')
        private val CENTER_MODAL_ROWS = intArrayOf(3, 4)
        private val CENTER_MODAL_COLS = intArrayOf(2, 3, 4, 5)
    }
}
