package com.chessscreenanalyzer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.FlipCameraAndroid
import androidx.compose.material.icons.rounded.GpsFixed
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chessscreenanalyzer.android.core.model.AnalysisLine
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.AppThemeMode
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.ClockTurnState
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.GameOverReason
import com.chessscreenanalyzer.android.core.model.MachineState
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.model.TelemetrySnapshot
import com.chessscreenanalyzer.android.core.model.WdlStats
import com.chessscreenanalyzer.android.ui.components.AnimatedEvalBar
import com.chessscreenanalyzer.android.ui.components.HairlineDivider
import com.chessscreenanalyzer.android.ui.components.HairlineGroupCard
import com.chessscreenanalyzer.android.ui.components.MiniBoard
import com.chessscreenanalyzer.android.ui.components.MultiPvCard
import com.chessscreenanalyzer.android.ui.components.PillTone
import com.chessscreenanalyzer.android.ui.components.SegmentedPillControl
import com.chessscreenanalyzer.android.ui.components.StatusPillBadge
import com.chessscreenanalyzer.android.ui.components.pillToneForState
import com.chessscreenanalyzer.android.ui.state.MainUiState
import com.chessscreenanalyzer.android.ui.state.PermissionReadiness
import com.chessscreenanalyzer.android.ui.theme.AppTheme
import com.chessscreenanalyzer.android.ui.theme.ChessAnalyzerTheme
import java.util.Locale

data class DashboardActions(
    val onToggleStartPause: () -> Unit = {},
    val onSelectRegion: () -> Unit = {},
    val onAutoDetect: () -> Unit = {},
    val onResync: () -> Unit = {},
    val onToggleArm: () -> Unit = {},
    val onToggleOverlay: () -> Unit = {},
    val onStopAndExit: () -> Unit = {},
    val onSelectOrientation: (BoardOrientation) -> Unit = {},
    val onFlipPreviewBoard: () -> Unit = {},
    val onCopyFen: (String) -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onOpenOnboarding: () -> Unit = {},
    val onOpenLogs: () -> Unit = {},
    val onImportReaderModel: () -> Unit = {},
    val onImportYoloModel: () -> Unit = {},
    val onSwatchPositioned: (LayoutCoordinates) -> Unit = {},
)

@Composable
fun DashboardScreen(
    state: MainUiState,
    actions: DashboardActions,
    modifier: Modifier = Modifier,
) {
    val c = AppTheme.colors
    val scroll = rememberScrollState()
    val t = state.telemetry
    val cfg = state.config

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.background)
            .verticalScroll(scroll)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TopEditorialHeader(
            telemetry = t,
            onOpenLogs = actions.onOpenLogs,
            onOpenOnboarding = actions.onOpenOnboarding,
            onOpenSettings = actions.onOpenSettings,
        )

        TelemetryStripCard(
            telemetry = t,
            flagSecureMode = state.flagSecureMode,
            projectionActive = state.permissions.projectionActive,
        )

        if (!state.modelsReady) {
            MissingModelsBanner(
                isSlimFlavor = state.isSlimFlavor,
                missingFiles = state.missingModelFiles,
                onImportReader = actions.onImportReaderModel,
                onImportYolo = actions.onImportYoloModel,
            )
        }

        if (!state.permissions.coreOverlayReady) {
            OnboardingCalloutBanner(
                permissions = state.permissions,
                onOpenOnboarding = actions.onOpenOnboarding,
            )
        }

        QuickActionCard(
            isPaused = t.paused || t.state == MachineState.PAUSED || !state.permissions.projectionActive,
            projectionActive = state.permissions.projectionActive,
            autoclickArmed = t.autoclickArmed,
            accessibilityEnabled = state.permissions.accessibilityEnabled,
            overlayEnabled = cfg.overlayEnabled,
            actions = actions,
        )

        PlayAsSegmentedControl(
            selectedOrientation = cfg.orientation,
            resolvedOrientation = state.effectivePreviewOrientation,
            boardRegion = state.boardRegion,
            onSelectOrientation = actions.onSelectOrientation,
            onFlip = actions.onFlipPreviewBoard,
        )

        BoardVisualizationCard(
            fen = t.currentFen,
            bestMoveUci = t.lastBestMoveUci,
            evalWhiteCp = t.evalWhiteCp,
            mateWhite = t.mateWhite,
            orientation = state.effectivePreviewOrientation,
            onCopyFen = actions.onCopyFen,
        )

        MultiPvCard(
            analysis = state.analysisResult,
            currentFen = t.currentFen,
            onCopyText = actions.onCopyFen,
        )

        StatusAndThermalFooter(
            state = state,
            onOpenOnboarding = actions.onOpenOnboarding,
        )
    }
}

@Composable
private fun TopEditorialHeader(
    telemetry: TelemetrySnapshot,
    onOpenLogs: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val c = AppTheme.colors
    val isGameOver = telemetry.gameOverReason != GameOverReason.NONE
    val stateTone = when {
        isGameOver -> PillTone.NEUTRAL
        telemetry.autoclickArmed -> PillTone.DESTRUCTIVE
        else -> pillToneForState(telemetry.state, telemetry.paused, telemetry.autoclickArmed)
    }
    val statusLabel = when {
        isGameOver -> "Game Over"
        telemetry.autoclickArmed -> "Armed"
        telemetry.paused || telemetry.state == MachineState.PAUSED -> "Paused"
        else -> when (telemetry.state) {
            MachineState.SHOWING_OVERLAY -> "Live"
            MachineState.WAITING_OPPONENT -> "Waiting"
            MachineState.DETECTED_MOVE -> "Moved"
            MachineState.REGION_SELECT -> "Region"
            MachineState.IDLE -> "Idle"
            MachineState.CALIBRATE -> "Calibrating"
            MachineState.ANALYZING -> "Analyzing"
            MachineState.CLICKING -> "Acting"
            MachineState.VERIFYING -> "Verifying"
            MachineState.INIT -> "Ready"
            MachineState.PAUSED -> "Paused"
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BrandMark(color = c.primary, innerDot = c.onPrimary)
            Text(
                text = "Chess Analyzer",
                style = MaterialTheme.typography.titleLarge,
                color = c.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            StatusPillBadge(
                text = statusLabel,
                tone = stateTone,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            IconButton(onClick = onOpenLogs, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Rounded.Terminal,
                    contentDescription = "Logs",
                    tint = c.onBackground,
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(onClick = onOpenOnboarding, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Rounded.Security,
                    contentDescription = "Permissions Wizard",
                    tint = c.onBackground,
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Rounded.Settings,
                    contentDescription = "Settings",
                    tint = c.onBackground,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun BrandMark(color: Color, innerDot: Color) {
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(color),
        contentAlignment = Alignment.Center,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Box(modifier = Modifier.size(4.5.dp).background(innerDot, RoundedCornerShape(1.dp)))
                Box(modifier = Modifier.size(4.5.dp).background(innerDot.copy(alpha = 0.45f), RoundedCornerShape(1.dp)))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Box(modifier = Modifier.size(4.5.dp).background(innerDot.copy(alpha = 0.45f), RoundedCornerShape(1.dp)))
                Box(modifier = Modifier.size(4.5.dp).background(innerDot, RoundedCornerShape(1.dp)))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TelemetryStripCard(
    telemetry: TelemetrySnapshot,
    flagSecureMode: FlagSecureMode,
    projectionActive: Boolean,
) {
    val c = AppTheme.colors
    val fpsStr = if (telemetry.fps > 0f) String.format(Locale.US, "%.1f fps", telemetry.fps) else "idle"
    val latStr = if (telemetry.visionLatencyMs > 0f) "${telemetry.visionLatencyMs.toInt()} ms" else "-- ms"
    val backendLabel = telemetry.visionBackend.ifBlank { "ONNX" }

    HairlineGroupCard(cornerRadius = 12.dp) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TelemetryPill(
                text = "Stockfish 19 · arm64",
                fg = c.onBackground,
                bg = c.pillTrack,
                border = c.outlineVariant,
            )
            if (projectionActive) {
                TelemetryPill(
                    text = "Capture ON",
                    fg = c.positive,
                    bg = c.positiveSoft,
                    border = c.positiveBorder,
                )
            }
            TelemetryPill(
                text = backendLabel,
                fg = c.onSurfaceVariant,
                bg = c.pillTrack,
                border = c.outlineVariant,
            )
            TelemetryPill(
                text = "$fpsStr · $latStr",
                fg = c.onSurfaceVariant,
                bg = c.pillTrack,
                border = c.outlineVariant,
            )
            val (clockFg, clockBg, clockBorder) = when (telemetry.clockTurnState) {
                ClockTurnState.MY_CLOCK_ACTIVE -> Triple(c.positive, c.positiveSoft, c.positiveBorder)
                ClockTurnState.OPPONENT_CLOCK_ACTIVE -> Triple(c.warning, c.warningSoft, c.warningBorder)
                ClockTurnState.UNKNOWN -> Triple(c.onSurfaceVariant, c.pillTrack, c.outlineVariant)
            }
            TelemetryPill(
                text = telemetry.clockLabel,
                fg = clockFg,
                bg = clockBg,
                border = clockBorder,
            )
            if (flagSecureMode != FlagSecureMode.UNKNOWN) {
                val secShort = when (flagSecureMode) {
                    FlagSecureMode.PASS_THROUGH -> "Secure: OK"
                    FlagSecureMode.BLACKED_OUT -> "Secure: Blocked"
                    FlagSecureMode.SELF_CAPTURED -> "Secure: Sync"
                    FlagSecureMode.UNKNOWN -> ""
                }
                TelemetryPill(
                    text = secShort,
                    fg = c.info,
                    bg = c.infoSoft,
                    border = c.infoBorder,
                )
            }
        }
    }
}

@Composable
private fun TelemetryPill(
    text: String,
    fg: Color,
    bg: Color = AppTheme.colors.pillTrack,
    border: Color = AppTheme.colors.outlineVariant,
) {
    Surface(
        color = bg,
        shape = RoundedCornerShape(7.dp),
        border = BorderStroke(1.dp, border),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = fg,
            ),
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickActionCard(
    isPaused: Boolean,
    projectionActive: Boolean,
    autoclickArmed: Boolean,
    accessibilityEnabled: Boolean,
    overlayEnabled: Boolean,
    actions: DashboardActions,
) {
    val c = AppTheme.colors

    HairlineGroupCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val primaryBg = when {
                !projectionActive -> c.primary
                isPaused -> c.positive
                else -> c.pillThumb
            }
            val primaryFg = when {
                !projectionActive -> c.onPrimary
                isPaused -> c.onPrimary
                else -> c.onBackground
            }
            val primaryBorder = if (projectionActive && !isPaused) {
                BorderStroke(1.dp, c.pillThumbBorder)
            } else {
                null
            }

            Button(
                onClick = actions.onToggleStartPause,
                colors = ButtonDefaults.buttonColors(
                    containerColor = primaryBg,
                    contentColor = primaryFg,
                ),
                border = primaryBorder,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = if (isPaused || !projectionActive) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = when {
                        !projectionActive -> "Start Capture"
                        isPaused -> "Resume"
                        else -> "Pause"
                    },
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                SecondaryPillButton("Select Region", Icons.Rounded.CropFree, onClick = actions.onSelectRegion)
                SecondaryPillButton("Auto-Detect", Icons.Rounded.AutoFixHigh, onClick = actions.onAutoDetect)
                SecondaryPillButton("Resync", Icons.Rounded.Refresh, onClick = actions.onResync)

                SecondaryPillButton(
                    label = if (autoclickArmed) "ARMED" else "Arm Autoclick",
                    icon = Icons.Rounded.TouchApp,
                    bg = if (autoclickArmed) c.destructive else c.surface,
                    fg = if (autoclickArmed) c.onPrimary else if (accessibilityEnabled) c.onBackground else c.mutedInk,
                    borderColor = if (autoclickArmed) c.destructive else c.outlineVariant,
                    onClick = actions.onToggleArm,
                )

                SecondaryPillButton(
                    label = if (overlayEnabled) "Overlay: ON" else "Overlay: OFF",
                    icon = Icons.Rounded.Layers,
                    bg = if (overlayEnabled) c.positiveSoft else c.surface,
                    fg = if (overlayEnabled) c.positive else c.onSurfaceVariant,
                    borderColor = if (overlayEnabled) c.positiveBorder else c.outlineVariant,
                    onClick = actions.onToggleOverlay,
                )

                SecondaryPillButton(
                    label = "Stop & Exit",
                    icon = Icons.Rounded.PowerSettingsNew,
                    bg = c.destructiveSoft,
                    fg = c.destructive,
                    borderColor = c.destructiveBorder,
                    onClick = actions.onStopAndExit,
                )
            }
        }
    }
}

@Composable
private fun SecondaryPillButton(
    label: String,
    icon: ImageVector,
    bg: Color = AppTheme.colors.surface,
    fg: Color = AppTheme.colors.onBackground,
    borderColor: Color = AppTheme.colors.outlineVariant,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        color = bg,
        shape = RoundedCornerShape(9.dp),
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(15.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontSize = 12.sp,
                    color = fg,
                ),
            )
        }
    }
}

@Composable
fun PlayAsSegmentedControl(
    selectedOrientation: BoardOrientation,
    resolvedOrientation: BoardOrientation,
    boardRegion: ScreenRect?,
    onSelectOrientation: (BoardOrientation) -> Unit,
    onFlip: () -> Unit,
) {
    val c = AppTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        SegmentedPillControl(
            options = listOf(
                BoardOrientation.AUTO to "Auto",
                BoardOrientation.WHITE_BOTTOM to "White",
                BoardOrientation.BLACK_BOTTOM to "Black",
            ),
            selected = selectedOrientation,
            onSelect = onSelectOrientation,
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (boardRegion != null) {
                TelemetryPill(
                    text = "${boardRegion.width}×${boardRegion.height}px",
                    fg = c.positive,
                    bg = c.positiveSoft,
                    border = c.positiveBorder,
                )
            } else {
                TelemetryPill(
                    text = "No Region",
                    fg = c.warning,
                    bg = c.warningSoft,
                    border = c.warningBorder,
                )
            }
            Surface(
                onClick = onFlip,
                color = c.surface,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, c.outlineVariant),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        Icons.Rounded.FlipCameraAndroid,
                        contentDescription = "Flip Preview",
                        tint = c.onBackground,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = if (resolvedOrientation == BoardOrientation.BLACK_BOTTOM) "Black" else "White",
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = c.onBackground,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun BoardVisualizationCard(
    fen: String?,
    bestMoveUci: String?,
    evalWhiteCp: Int?,
    mateWhite: Int?,
    orientation: BoardOrientation,
    onCopyFen: (String) -> Unit,
) {
    val c = AppTheme.colors
    val displayFen = fen?.takeIf { it.isNotBlank() }
        ?: "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

    HairlineGroupCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
                .height(256.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnimatedEvalBar(
                scoreWhiteCp = evalWhiteCp,
                mateWhite = mateWhite,
                orientation = orientation,
                modifier = Modifier.height(252.dp),
            )
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                MiniBoard(
                    fen = fen,
                    orientation = orientation,
                    bestMoveUci = bestMoveUci,
                    modifier = Modifier.size(252.dp),
                )
            }
        }

        HairlineDivider()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.pillTrack.copy(alpha = 0.65f))
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = displayFen,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 11.sp,
                    color = c.onSurfaceVariant,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Surface(
                onClick = { onCopyFen(displayFen) },
                color = c.pillThumb,
                shape = RoundedCornerShape(7.dp),
                border = BorderStroke(1.dp, c.pillThumbBorder),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        Icons.Rounded.ContentCopy,
                        contentDescription = "Copy FEN",
                        tint = c.onBackground,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "Copy FEN",
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = c.onBackground,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun MissingModelsBanner(
    isSlimFlavor: Boolean,
    missingFiles: List<String>,
    onImportReader: () -> Unit,
    onImportYolo: () -> Unit,
) {
    val c = AppTheme.colors
    Surface(
        color = c.warningSoft,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, c.warningBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (isSlimFlavor) {
                    "Slim Build: Import ONNX Models (${missingFiles.joinToString()})"
                } else {
                    "Models Not Ready: ${missingFiles.joinToString()}"
                },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = c.warning,
            )
            Text(
                text = "Select board_reader.onnx and chess_yolo.onnx via Android document picker to store them in app private backup-free storage.",
                style = MaterialTheme.typography.bodySmall,
                color = c.onBackground,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onImportReader,
                    border = BorderStroke(1.dp, c.warningBorder),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = null, tint = c.warning, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("board_reader.onnx", color = c.warning, fontSize = 11.5.sp)
                }
                OutlinedButton(
                    onClick = onImportYolo,
                    border = BorderStroke(1.dp, c.warningBorder),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = null, tint = c.warning, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("chess_yolo.onnx", color = c.warning, fontSize = 11.5.sp)
                }
            }
        }
    }
}

@Composable
private fun OnboardingCalloutBanner(
    permissions: PermissionReadiness,
    onOpenOnboarding: () -> Unit,
) {
    val c = AppTheme.colors
    val missing = buildList {
        if (!permissions.notificationsGranted) add("Notifications")
        if (!permissions.overlayGranted) add("Display Over Apps")
        if (!permissions.projectionActive) add("Screen Capture")
    }
    Surface(
        onClick = onOpenOnboarding,
        color = c.infoSoft,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, c.infoBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Setup needed: ${missing.joinToString(" · ")}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = c.info,
                )
                Text(
                    text = "Tap to open the 5-step permission & resilience wizard",
                    style = MaterialTheme.typography.bodySmall,
                    color = c.onSurfaceVariant,
                )
            }
            Icon(Icons.Rounded.GpsFixed, contentDescription = null, tint = c.info)
        }
    }
}

@Composable
private fun StatusAndThermalFooter(
    state: MainUiState,
    onOpenOnboarding: () -> Unit,
) {
    val c = AppTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.singleAppDetected) {
            Surface(
                onClick = onOpenOnboarding,
                color = c.destructiveSoft,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, c.destructiveBorder),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = c.destructive)
                    Text(
                        text = "Single-App Capture detected! Re-grant Screen Capture and select 'Entire screen' so board & HUD overlays stay visible.",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = c.destructive,
                    )
                }
            }
        }

        if (!state.thermalWarning.isNullOrBlank()) {
            Surface(
                color = c.warningSoft,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, c.warningBorder),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = c.warning)
                    Text(
                        text = state.thermalWarning,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = c.warning,
                    )
                }
            }
        }

        HairlineGroupCard(cornerRadius = 12.dp) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(c.positive),
                    )
                    Text(
                        text = state.telemetry.statusMessage.ifBlank { "Ready · Overlay mode active" },
                        style = MaterialTheme.typography.bodySmall,
                        color = c.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Thermal: ${state.telemetry.thermalStatus}",
                    style = MaterialTheme.typography.labelSmall,
                    color = c.mutedInk,
                )
            }
        }
    }
}

private fun sampleDashboardPreviewState(themeMode: AppThemeMode): MainUiState {
    val sampleFen = "r1bqkb1r/pppp1ppp/2n2n2/4p3/2B1P3/5N2/PPPP1PPP/RNBQK2R w KQkq - 4 4"
    val sampleLines = listOf(
        AnalysisLine(
            multipv = 1,
            move = "d2d3",
            pv = listOf("d2d3", "f8c5", "c2c3", "d7d6"),
            scoreWhiteCp = 42,
            depth = 18,
            nodes = 148_200L,
            nps = 264_000L,
            wdl = WdlStats(284, 592, 124),
        ),
        AnalysisLine(
            multipv = 2,
            move = "e1g1",
            pv = listOf("e1g1", "f8e7", "f1e1", "d7d6"),
            scoreWhiteCp = 31,
            depth = 17,
            nodes = 132_000L,
            nps = 255_000L,
        ),
        AnalysisLine(
            multipv = 3,
            move = "f3g5",
            pv = listOf("f3g5", "d7d5", "e4d5", "c6a5"),
            scoreWhiteCp = 18,
            depth = 17,
            nodes = 121_400L,
            nps = 248_000L,
        ),
    )
    return MainUiState(
        telemetry = TelemetrySnapshot(
            state = MachineState.SHOWING_OVERLAY,
            statusMessage = "Best move d3 (+0.42) · MultiPV 3 active",
            currentFen = sampleFen,
            lastBestMoveUci = "d2d3",
            evalText = "+0.42",
            evalWhiteCp = 42,
            multipvLines = sampleLines,
            wdl = WdlStats(284, 592, 124),
            visionBackend = "ONNX · XNNPACK",
            visionProvider = "XNNPACK",
            visionLatencyMs = 38f,
            confidence = 0.994f,
            fps = 2.0f,
            resolvedOrientation = BoardOrientation.WHITE_BOTTOM,
            engineRunning = true,
            thermalStatus = "NONE",
        ),
        config = ChessConfig(themeMode = themeMode),
        boardRegion = ScreenRect(54, 480, 972, 972),
        analysisResult = AnalysisResult(
            fen = sampleFen,
            lines = sampleLines,
            threatMove = "f8c5",
            elapsedMs = 420L,
        ),
        permissions = PermissionReadiness(
            notificationsGranted = true,
            overlayGranted = true,
            batteryUnrestricted = true,
            accessibilityEnabled = false,
            projectionActive = true,
        ),
        flagSecureMode = FlagSecureMode.PASS_THROUGH,
    )
}

@Preview(showBackground = true, backgroundColor = 0xFFF9F5D7, widthDp = 412, heightDp = 1040)
@Composable
fun DashboardPreview() {
    ChessAnalyzerTheme(themeMode = AppThemeMode.LIGHT) {
        DashboardScreen(
            state = sampleDashboardPreviewState(AppThemeMode.LIGHT),
            actions = DashboardActions(),
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF282828, widthDp = 412, heightDp = 1040)
@Composable
fun DashboardDarkPreview() {
    ChessAnalyzerTheme(themeMode = AppThemeMode.DARK) {
        DashboardScreen(
            state = sampleDashboardPreviewState(AppThemeMode.DARK),
            actions = DashboardActions(),
        )
    }
}
