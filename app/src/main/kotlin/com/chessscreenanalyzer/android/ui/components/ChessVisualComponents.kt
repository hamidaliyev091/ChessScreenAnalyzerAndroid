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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chessscreenanalyzer.android.core.chess.ChessBoard
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.chess.Move
import com.chessscreenanalyzer.android.core.chess.MoveGenerator
import com.chessscreenanalyzer.android.core.chess.MoveList
import com.chessscreenanalyzer.android.core.chess.SanFormatter
import com.chessscreenanalyzer.android.core.model.AnalysisLine
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.MachineState
import com.chessscreenanalyzer.android.core.model.WdlStats
import com.chessscreenanalyzer.android.service.overlay.OverlayCanvasRenderer
import com.chessscreenanalyzer.android.ui.components.StauntonPieces.drawStauntonPiece
import com.chessscreenanalyzer.android.ui.theme.AppTheme
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

enum class PillTone {
    NEUTRAL,
    POSITIVE,
    ACCENT,
    INFO,
    WARNING,
    DESTRUCTIVE,
}

private data class PillPalette(
    val bg: Color,
    val border: Color,
    val fg: Color,
    val dot: Color,
)

@Composable
private fun resolvePillPalette(tone: PillTone): PillPalette {
    val c = AppTheme.colors
    return when (tone) {
        PillTone.NEUTRAL -> PillPalette(c.neutralSoft, c.neutralBorder, c.neutral, c.neutral)
        PillTone.POSITIVE -> PillPalette(c.positiveSoft, c.positiveBorder, c.positive, c.positive)
        PillTone.ACCENT -> PillPalette(c.primarySoft, c.primaryBorder, c.primary, c.primary)
        PillTone.INFO -> PillPalette(c.infoSoft, c.infoBorder, c.info, c.info)
        PillTone.WARNING -> PillPalette(c.warningSoft, c.warningBorder, c.warning, c.warning)
        PillTone.DESTRUCTIVE -> PillPalette(c.destructiveSoft, c.destructiveBorder, c.destructive, c.destructive)
    }
}

fun pillToneForState(state: MachineState, paused: Boolean, armed: Boolean): PillTone {
    if (armed) return PillTone.DESTRUCTIVE
    if (paused || state == MachineState.PAUSED) return PillTone.NEUTRAL
    return when (state) {
        MachineState.SHOWING_OVERLAY, MachineState.WAITING_OPPONENT, MachineState.IDLE -> PillTone.POSITIVE
        MachineState.ANALYZING, MachineState.DETECTED_MOVE -> PillTone.ACCENT
        MachineState.CALIBRATE, MachineState.REGION_SELECT -> PillTone.WARNING
        MachineState.CLICKING, MachineState.VERIFYING -> PillTone.INFO
        MachineState.INIT, MachineState.PAUSED -> PillTone.NEUTRAL
    }
}

@Composable
fun HairlineGroupCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 14.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = AppTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = c.surface,
        shape = RoundedCornerShape(cornerRadius),
        border = BorderStroke(1.dp, c.outlineVariant),
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
fun HairlineDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 1.dp,
        color = AppTheme.colors.divider,
    )
}

@Composable
fun <T> SegmentedPillControl(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    icons: Map<T, ImageVector> = emptyMap(),
    equalWidth: Boolean = false,
) {
    val c = AppTheme.colors
    Surface(
        modifier = modifier,
        color = c.pillTrack,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, c.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEach { (item, label) ->
                val isSelected = item == selected
                val icon = icons[item]
                Surface(
                    modifier = Modifier
                        .then(if (equalWidth) Modifier.weight(1f) else Modifier)
                        .clip(RoundedCornerShape(7.dp))
                        .clickable { onSelect(item) },
                    color = if (isSelected) c.pillThumb else Color.Transparent,
                    shape = RoundedCornerShape(7.dp),
                    border = if (isSelected) BorderStroke(1.dp, c.pillThumbBorder) else null,
                ) {
                    Row(
                        modifier = Modifier.padding(
                            horizontal = if (equalWidth) 8.dp else 11.dp,
                            vertical = 6.dp,
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        if (icon != null) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = if (isSelected) c.onBackground else c.onSurfaceVariant,
                                modifier = Modifier
                                    .padding(end = if (label.isNotEmpty()) 4.dp else 0.dp)
                                    .size(14.dp),
                            )
                        }
                        if (label.isNotEmpty()) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (isSelected) c.onBackground else c.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun StatusPillBadge(
    text: String,
    tone: PillTone,
    modifier: Modifier = Modifier,
    showDot: Boolean = true,
) {
    val palette = resolvePillPalette(tone)
    Surface(
        modifier = modifier,
        color = palette.bg,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, palette.border),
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
                        .background(palette.dot),
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.fg,
                ),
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
    val c = AppTheme.colors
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
            .background(c.evalBlack)
            .border(1.dp, c.outline, RoundedCornerShape(8.dp)),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val whiteH = size.height * ratio.coerceIn(0.02f, 0.98f)
            val topY = if (orientation == BoardOrientation.BLACK_BOTTOM) 0f else size.height - whiteH
            drawRect(
                color = c.evalWhite,
                topLeft = Offset(0f, topY),
                size = Size(size.width, whiteH),
            )
            val midY = size.height * 0.5f
            drawLine(
                color = c.mutedInk.copy(alpha = 0.65f),
                start = Offset(3.dp.toPx(), midY),
                end = Offset(size.width - 3.dp.toPx(), midY),
                strokeWidth = 1.dp.toPx(),
            )
        }

        val labelAtBottom = (whiteAhead && orientation != BoardOrientation.BLACK_BOTTOM) ||
            (!whiteAhead && orientation == BoardOrientation.BLACK_BOTTOM)
        Text(
            text = evalText,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                color = if (whiteAhead) c.evalBlack else c.evalWhite,
            ),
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
    val c = AppTheme.colors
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
    val originTint = c.warning.copy(alpha = 0.28f)
    val destTint = c.positive.copy(alpha = 0.30f)
    val arrowMain = c.primary.copy(alpha = 0.90f)
    val arrowHalo = Color(0x883C2A1E)

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(10.dp))
            .border(1.2.dp, c.outline, RoundedCornerShape(10.dp)),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val sqSize = size.width / 8f
            for (fenIdx in 0 until 64) {
                val r = fenIdx / 8
                val cIdx = fenIdx % 8
                val sr = if (blackBottom) 7 - r else r
                val sc = if (blackBottom) 7 - cIdx else cIdx
                val x = sc * sqSize
                val y = sr * sqSize
                val isLight = (r + cIdx) % 2 == 0
                drawRect(
                    color = if (isLight) c.boardLight else c.boardDark,
                    topLeft = Offset(x, y),
                    size = Size(sqSize + 0.5f, sqSize + 0.5f),
                )

                if (moveCoords != null) {
                    if (fenIdx == moveCoords.first) {
                        drawRect(
                            color = originTint,
                            topLeft = Offset(x, y),
                            size = Size(sqSize, sqSize),
                        )
                    } else if (fenIdx == moveCoords.second) {
                        drawRect(
                            color = destTint,
                            topLeft = Offset(x, y),
                            size = Size(sqSize, sqSize),
                        )
                    }
                }

                pieces[fenIdx]?.let { piece ->
                    drawStauntonPiece(piece, x, y, sqSize)
                }
            }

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
                    color = arrowHalo,
                    start = p1,
                    end = tipEnd,
                    strokeWidth = sw + 2.5f,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = arrowMain,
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
                drawPath(tri, color = arrowMain)
                drawPath(tri, color = arrowHalo, style = Stroke(width = 1.3f))
            }
        }
    }
}

@Composable
fun WdlMicroBar(
    wdl: WdlStats,
    modifier: Modifier = Modifier,
) {
    val c = AppTheme.colors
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
                .clip(RoundedCornerShape(3.dp))
                .border(0.6.dp, c.outline, RoundedCornerShape(3.dp)),
        ) {
            val ww = size.width * pw
            val dw = size.width * pd
            val lw = max(0f, size.width - ww - dw)
            drawRoundRect(
                color = c.neutral,
                size = size,
                cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            )
            drawRect(color = c.evalWhite, topLeft = Offset.Zero, size = Size(ww, size.height))
            drawRect(color = c.mutedInk, topLeft = Offset(ww, 0f), size = Size(dw, size.height))
            drawRect(color = c.evalBlack, topLeft = Offset(ww + dw, 0f), size = Size(lw, size.height))
        }
        Text(
            text = pctText,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.5.sp,
                color = c.onSurfaceVariant,
            ),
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
    val c = AppTheme.colors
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
        "Waiting for position"
    }

    HairlineGroupCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Engine Analysis",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = c.onBackground,
                    maxLines = 1,
                )
                Text(
                    text = summary,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        color = c.mutedInk,
                    ),
                    maxLines = 1,
                )
            }
            top?.wdl?.let { wdl ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Win / Draw / Loss",
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 11.sp,
                            color = c.mutedInk,
                        ),
                        maxLines = 1,
                    )
                    WdlMicroBar(wdl)
                }
            }
        }

        HairlineDivider()

        if (lines.isEmpty()) {
            MultiPvLineRow(
                line = AnalysisLine(multipv = 1, move = "-"),
                fen = currentFen,
                onCopyLine = {},
            )
        } else {
            lines.take(3).forEachIndexed { idx, line ->
                if (idx > 0) HairlineDivider()
                MultiPvLineRow(
                    line = line,
                    fen = currentFen,
                    onCopyLine = onCopyText,
                )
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
    val c = AppTheme.colors
    var expanded by remember { mutableStateOf(false) }

    val (moveDisplay, inlineCont, fullPvText) = remember(line, fen) {
        formatPvDisplay(line, fen)
    }
    val scoreStr = AnalysisResult.formatScoreWhite(line.scoreWhiteCp, line.mateWhite)
    val scoreTone = when {
        line.mateWhite != null -> if (line.mateWhite!! > 0) PillTone.POSITIVE else PillTone.DESTRUCTIVE
        line.scoreWhiteCp != null -> if (line.scoreWhiteCp!! >= 0) PillTone.POSITIVE else PillTone.DESTRUCTIVE
        else -> PillTone.NEUTRAL
    }
    val accentColor = when (line.multipv) {
        1 -> c.primary
        2 -> c.positive
        else -> c.info
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = fullPvText.isNotEmpty()) { expanded = !expanded }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(20.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(accentColor),
            )
            Text(
                text = "#${line.multipv}",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = accentColor,
            )
            StatusPillBadge(
                text = scoreStr,
                tone = scoreTone,
                showDot = false,
            )
            Text(
                text = moveDisplay,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = c.onBackground,
            )
            Text(
                text = inlineCont,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.Normal,
                    color = c.onSurfaceVariant,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (line.depth > 0) {
                Text(
                    text = "d${line.depth}",
                    style = MaterialTheme.typography.labelSmall,
                    color = c.mutedInk,
                )
            }
            if (fullPvText.isNotEmpty()) {
                IconButton(
                    onClick = { onCopyLine(fullPvText) },
                    modifier = Modifier.size(26.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = "Copy line",
                        tint = c.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "Expand PV",
                    tint = c.onSurfaceVariant,
                    modifier = Modifier.size(17.dp),
                )
            }
        }

        AnimatedVisibility(visible = expanded && fullPvText.isNotEmpty()) {
            Text(
                text = fullPvText,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 11.5.sp,
                    color = c.onSurfaceVariant,
                ),
                modifier = Modifier.padding(start = 15.dp),
            )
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
            val parsed = Move.fromUci(uci) ?: break
            val legal = MoveList(128)
            MoveGenerator.generateLegalMoves(tmp, legal)
            var matched: Move? = null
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
