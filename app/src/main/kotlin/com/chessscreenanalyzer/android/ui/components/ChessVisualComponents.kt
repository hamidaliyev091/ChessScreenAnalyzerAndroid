package com.chessscreenanalyzer.android.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chessscreenanalyzer.android.core.chess.ChessBoard
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.chess.SanFormatter
import com.chessscreenanalyzer.android.core.model.AnalysisLine
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.MachineState
import com.chessscreenanalyzer.android.core.model.WdlStats
import com.chessscreenanalyzer.android.service.overlay.OverlayCanvasRenderer
import com.chessscreenanalyzer.android.ui.components.StauntonPieces.drawStauntonPiece
import com.chessscreenanalyzer.android.ui.theme.MatteObsidianColors
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

enum class PillTone(
    val bg: Color,
    val border: Color,
    val fg: Color,
    val dot: Color,
) {
    NEUTRAL(Color(0xFF151A24), Color(0xFF2B3445), MatteObsidianColors.TextSecondary, MatteObsidianColors.TextMuted),
    EMERALD(MatteObsidianColors.EmeraldDeep, MatteObsidianColors.Emerald, Color(0xFF34D399), MatteObsidianColors.Emerald),
    SKY(MatteObsidianColors.SkyDeep, MatteObsidianColors.Sky, Color(0xFF7DD3FC), MatteObsidianColors.Sky),
    VIOLET(MatteObsidianColors.VioletDeep, MatteObsidianColors.Violet, Color(0xFFC4B5FD), MatteObsidianColors.Violet),
    AMBER(MatteObsidianColors.AmberDeep, MatteObsidianColors.Amber, Color(0xFFFCD34D), MatteObsidianColors.Amber),
    CRIMSON(MatteObsidianColors.CrimsonDeep, MatteObsidianColors.Crimson, Color(0xFFFDA4AF), MatteObsidianColors.Crimson),
}

fun pillToneForState(state: MachineState, paused: Boolean, armed: Boolean): PillTone {
    if (armed) return PillTone.CRIMSON
    if (paused || state == MachineState.PAUSED) return PillTone.NEUTRAL
    return when (state) {
        MachineState.SHOWING_OVERLAY, MachineState.WAITING_OPPONENT, MachineState.IDLE -> PillTone.EMERALD
        MachineState.ANALYZING, MachineState.DETECTED_MOVE -> PillTone.SKY
        MachineState.CALIBRATE, MachineState.REGION_SELECT -> PillTone.AMBER
        MachineState.CLICKING, MachineState.VERIFYING -> PillTone.VIOLET
        MachineState.INIT, MachineState.PAUSED -> PillTone.NEUTRAL
    }
}

@Composable
fun StatusPillBadge(
    text: String,
    tone: PillTone,
    modifier: Modifier = Modifier,
    showDot: Boolean = true,
) {
    Surface(
        modifier = modifier,
        color = tone.bg,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, tone.border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (showDot) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(tone.dot),
                )
            }
            Text(
                text = text,
                color = tone.fg,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun AnimatedEvalBar(
    scoreWhiteCp: Int?,
    mateWhite: Int?,
    orientation: BoardOrientation,
    modifier: Modifier = Modifier,
) {
    val targetRatio = remember(scoreWhiteCp, mateWhite) {
        OverlayCanvasRenderer.evalToWhiteRatio(scoreWhiteCp, mateWhite)
    }
    val ratio by animateFloatAsState(
        targetValue = targetRatio,
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
        label = "EvalBarRatio",
    )
    val evalText = remember(scoreWhiteCp, mateWhite) {
        AnalysisResult.formatScoreWhite(scoreWhiteCp, mateWhite).let {
            if (it == "?") "0.0" else it
        }
    }
    val whiteAhead = ratio >= 0.5f

    Box(
        modifier = modifier
            .width(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF161B24))
            .border(1.dp, MatteObsidianColors.SubtleBorder, RoundedCornerShape(8.dp)),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val whiteH = size.height * ratio.coerceIn(0.02f, 0.98f)
            val topY = if (orientation == BoardOrientation.BLACK_BOTTOM) 0f else size.height - whiteH
            drawRect(
                color = MatteObsidianColors.TextPrimary,
                topLeft = Offset(0f, topY),
                size = Size(size.width, whiteH),
            )
            // Center 0.0 tick
            val midY = size.height * 0.5f
            drawLine(
                color = Color(0x8894A3B8),
                start = Offset(3.dp.toPx(), midY),
                end = Offset(size.width - 3.dp.toPx(), midY),
                strokeWidth = 1.dp.toPx(),
            )
        }

        val labelAtBottom = (whiteAhead && orientation != BoardOrientation.BLACK_BOTTOM) ||
            (!whiteAhead && orientation == BoardOrientation.BLACK_BOTTOM)
        Text(
            text = evalText,
            color = if (whiteAhead) MatteObsidianColors.VoidBg else MatteObsidianColors.TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 9.sp,
            maxLines = 1,
            modifier = Modifier
                .align(if (labelAtBottom) Alignment.BottomCenter else Alignment.TopCenter)
                .padding(vertical = 4.dp),
        )
    }
}

@Composable
fun MiniBoard(
    fen: String?,
    orientation: BoardOrientation,
    bestMoveUci: String?,
    modifier: Modifier = Modifier,
) {
    val pieces = remember(fen) {
        FenValidator.parseFenPlacement(fen.orEmpty())
            ?: FenValidator.parseFenPlacement(ChessBoard.STARTING_FEN)
            ?: List<Char?>(64) { null }
    }
    val moveCoords = remember(bestMoveUci) {
        OverlayCanvasRenderer.parseUciEndpoints(bestMoveUci)?.let { (f, t) ->
            val fIdx = runCatching { FenValidator.squareToIndex(f) }.getOrNull()
            val tIdx = runCatching { FenValidator.squareToIndex(t) }.getOrNull()
            if (fIdx != null && tIdx != null) fIdx to tIdx else null
        }
    }
    val blackBottom = orientation == BoardOrientation.BLACK_BOTTOM

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(10.dp))
            .border(1.2.dp, MatteObsidianColors.SubtleBorder, RoundedCornerShape(10.dp)),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val sqSize = size.width / 8f
            for (fenIdx in 0 until 64) {
                val r = fenIdx / 8
                val c = fenIdx % 8
                val sr = if (blackBottom) 7 - r else r
                val sc = if (blackBottom) 7 - c else c
                val x = sc * sqSize
                val y = sr * sqSize
                val isLight = (r + c) % 2 == 0
                drawRect(
                    color = if (isLight) MatteObsidianColors.BoardLight else MatteObsidianColors.BoardDark,
                    topLeft = Offset(x, y),
                    size = Size(sqSize + 0.5f, sqSize + 0.5f),
                )

                if (moveCoords != null) {
                    if (fenIdx == moveCoords.first) {
                        drawRect(
                            color = Color(0x4BF59E0B),
                            topLeft = Offset(x, y),
                            size = Size(sqSize, sqSize),
                        )
                    } else if (fenIdx == moveCoords.second) {
                        drawRect(
                            color = Color(0x5810B981),
                            topLeft = Offset(x, y),
                            size = Size(sqSize, sqSize),
                        )
                    }
                }

                pieces[fenIdx]?.let { piece ->
                    drawStauntonPiece(piece, x, y, sqSize)
                }
            }

            // Anti-aliased emerald best-move arrow
            if (moveCoords != null) {
                val (fIdx, tIdx) = moveCoords
                var fr = fIdx / 8
                var fc = fIdx % 8
                var tr = tIdx / 8
                var tc = tIdx % 8
                if (blackBottom) {
                    fr = 7 - fr
                    fc = 7 - fc
                    tr = 7 - tr
                    tc = 7 - tc
                }
                val p1 = Offset((fc + 0.5f) * sqSize, (fr + 0.5f) * sqSize)
                val p2 = Offset((tc + 0.5f) * sqSize, (tr + 0.5f) * sqSize)
                val ang = atan2((p2.y - p1.y).toDouble(), (p2.x - p1.x).toDouble())
                val head = max(10f, sqSize * 0.30f)
                val tipEnd = Offset(
                    (p2.x - head * 0.65 * cos(ang)).toFloat(),
                    (p2.y - head * 0.65 * sin(ang)).toFloat(),
                )
                val sw = max(3f, sqSize * 0.12f)
                drawLine(
                    color = Color(0x960B0D11),
                    start = p1,
                    end = tipEnd,
                    strokeWidth = sw + 2.5f,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = Color(0xE610B981),
                    start = p1,
                    end = tipEnd,
                    strokeWidth = sw,
                    cap = StrokeCap.Round,
                )
                val tri = Path().apply {
                    moveTo(p2.x, p2.y)
                    lineTo(
                        (p2.x - head * cos(ang - PI / 6)).toFloat(),
                        (p2.y - head * sin(ang - PI / 6)).toFloat(),
                    )
                    lineTo(
                        (p2.x - head * cos(ang + PI / 6)).toFloat(),
                        (p2.y - head * sin(ang + PI / 6)).toFloat(),
                    )
                    close()
                }
                drawPath(tri, color = Color(0xF010B981))
                drawPath(tri, color = Color(0x960B0D11), style = Stroke(width = 1.4f))
            }
        }
    }
}

@Composable
fun WdlMicroBar(
    wdl: WdlStats,
    modifier: Modifier = Modifier,
) {
    val total = max(1, wdl.total)
    val pw = wdl.win.toFloat() / total
    val pd = wdl.draw.toFloat() / total
    val pl = wdl.loss.toFloat() / total
    val pctText = "${(pw * 100f).roundToInt()}/${(pd * 100f).roundToInt()}/${(pl * 100f).roundToInt()}%"

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Canvas(
            modifier = Modifier
                .width(50.dp)
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
        ) {
            val ww = size.width * pw
            val dw = size.width * pd
            val lw = max(0f, size.width - ww - dw)
            drawRoundRect(
                color = Color(0xFF334155),
                size = size,
                cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            )
            drawRect(color = MatteObsidianColors.TextPrimary, topLeft = Offset.Zero, size = Size(ww, size.height))
            drawRect(color = MatteObsidianColors.TextMuted, topLeft = Offset(ww, 0f), size = Size(dw, size.height))
            drawRect(color = Color(0xFF334155), topLeft = Offset(ww + dw, 0f), size = Size(lw, size.height))
        }
        Text(
            text = pctText,
            color = MatteObsidianColors.TextSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            maxLines = 1,
        )
    }
}

@Composable
fun MultiPvCard(
    analysis: AnalysisResult?,
    currentFen: String?,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val lines = analysis?.lines.orEmpty()
    val top = lines.firstOrNull()
    val summary = if (top != null) {
        val npsTxt = when {
            top.nps >= 1_000_000L -> String.format(java.util.Locale.US, "%.2fM nps", top.nps / 1_000_000.0)
            top.nps >= 1_000L -> "${top.nps / 1_000L} kN/s"
            else -> "${top.nps} nps"
        }
        "d${top.depth} · $npsTxt · ${analysis?.elapsedMs ?: 0L} ms"
    } else {
        "Waiting for position..."
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MatteObsidianColors.CardSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "ENGINE ANALYSIS",
                        color = MatteObsidianColors.TextMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp,
                        maxLines = 1,
                    )
                    top?.wdl?.let { WdlMicroBar(it) }
                }
                Text(
                    text = summary,
                    color = MatteObsidianColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    maxLines = 1,
                )
            }

            if (lines.isEmpty()) {
                MultiPvLineRow(
                    line = AnalysisLine(multipv = 1, move = "-"),
                    fen = currentFen,
                    onCopyLine = {},
                )
            } else {
                lines.take(3).forEach { line ->
                    MultiPvLineRow(
                        line = line,
                        fen = currentFen,
                        onCopyLine = onCopyText,
                    )
                }
            }
        }
    }
}

@Composable
private fun MultiPvLineRow(
    line: AnalysisLine,
    fen: String?,
    onCopyLine: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    val (moveDisplay, inlineCont, fullPvText) = remember(line, fen) {
        formatPvDisplay(line, fen)
    }
    val scoreStr = AnalysisResult.formatScoreWhite(line.scoreWhiteCp, line.mateWhite)
    val scoreTone = when {
        line.mateWhite != null -> if (line.mateWhite!! > 0) PillTone.EMERALD else PillTone.CRIMSON
        line.scoreWhiteCp != null -> if (line.scoreWhiteCp!! >= 0) PillTone.EMERALD else PillTone.CRIMSON
        else -> PillTone.NEUTRAL
    }
    val accentColor = when (line.multipv) {
        1 -> MatteObsidianColors.Emerald
        2 -> MatteObsidianColors.Sky
        else -> MatteObsidianColors.Violet
    }

    Surface(
        color = Color(0xFF0F131A),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.PillInput),
    ) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(accentColor),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = fullPvText.isNotEmpty()) { expanded = !expanded }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "#${line.multipv}",
                        color = accentColor,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                    )
                    StatusPillBadge(
                        text = scoreStr,
                        tone = scoreTone,
                        showDot = false,
                    )
                    Text(
                        text = moveDisplay,
                        color = MatteObsidianColors.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = inlineCont,
                        color = MatteObsidianColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (line.depth > 0) {
                        Text(
                            text = "d${line.depth}",
                            color = MatteObsidianColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                        )
                    }
                    if (fullPvText.isNotEmpty()) {
                        IconButton(
                            onClick = { onCopyLine(fullPvText) },
                            modifier = Modifier.size(24.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = "Copy line",
                                tint = MatteObsidianColors.TextSecondary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                        Icon(
                            imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "Expand PV",
                            tint = MatteObsidianColors.TextSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                AnimatedVisibility(visible = expanded && fullPvText.isNotEmpty()) {
                    Text(
                        text = fullPvText,
                        color = MatteObsidianColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(start = 28.dp),
                    )
                }
            }
        }
    }
}

private fun formatPvDisplay(line: AnalysisLine, fen: String?): Triple<String, String, String> {
    if (line.move == "-" || line.move.isBlank()) {
        return Triple("-", "", "")
    }
    val pv = line.pv.ifEmpty { listOf(line.move) }
    val board = fen?.let { ChessBoard.fromFenOrNull(it) }
    if (board != null) {
        val sanList = ArrayList<String>(pv.size)
        val tmp = board.copy()
        for (uci in pv.take(12)) {
            val san = SanFormatter.formatUci(tmp, uci) ?: break
            val parsed = com.chessscreenanalyzer.android.core.chess.Move.fromUci(uci) ?: break
            val legal = com.chessscreenanalyzer.android.core.chess.MoveList(128)
            com.chessscreenanalyzer.android.core.chess.MoveGenerator.generateLegalMoves(tmp, legal)
            var matched: com.chessscreenanalyzer.android.core.chess.Move? = null
            for (i in 0 until legal.size) {
                val m = legal[i]
                if (m.from == parsed.from && m.to == parsed.to && m.promo == parsed.promo) {
                    matched = m
                    break
                }
            }
            if (matched == null) break
            tmp.push(matched)
            sanList.add(san)
        }
        if (sanList.isNotEmpty()) {
            return Triple(
                sanList.first(),
                sanList.drop(1).take(4).joinToString(" "),
                sanList.joinToString(" "),
            )
        }
    }
    return Triple(
        line.move,
        pv.drop(1).take(4).joinToString(" "),
        pv.take(12).joinToString(" "),
    )
}
