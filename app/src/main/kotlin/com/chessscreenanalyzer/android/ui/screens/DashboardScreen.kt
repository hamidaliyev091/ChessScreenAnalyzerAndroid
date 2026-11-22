package com.chessscreenanalyzer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chessscreenanalyzer.android.core.model.AnalysisLine
import com.chessscreenanalyzer.android.core.model.AnalysisResult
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
import com.chessscreenanalyzer.android.ui.components.MiniBoard
import com.chessscreenanalyzer.android.ui.components.MultiPvCard
import com.chessscreenanalyzer.android.ui.components.PillTone
import com.chessscreenanalyzer.android.ui.components.StatusPillBadge
import com.chessscreenanalyzer.android.ui.components.pillToneForState
import com.chessscreenanalyzer.android.ui.state.MainUiState
import com.chessscreenanalyzer.android.ui.state.PermissionReadiness
import com.chessscreenanalyzer.android.ui.theme.MatteObsidianColors
import com.chessscreenanalyzer.android.ui.theme.MatteObsidianTheme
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
    val scroll = rememberScrollState()
    val t = state.telemetry
    val cfg = state.config

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MatteObsidianColors.VoidBg)
            .verticalScroll(scroll)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TopTelemetryBar(
            telemetry = t,
            flagSecureMode = state.flagSecureMode,
            projectionActive = state.permissions.projectionActive,
            onOpenSettings = actions.onOpenSettings,
            onOpenOnboarding = actions.onOpenOnboarding,
            onOpenLogs = actions.onOpenLogs,
            onSwatchPositioned = actions.onSwatchPositioned,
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

        QuickActionBar(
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
fun TopTelemetryBar(
    telemetry: TelemetrySnapshot,
    flagSecureMode: FlagSecureMode,
    projectionActive: Boolean,
    onOpenSettings: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onOpenLogs: () -> Unit,
    onSwatchPositioned: (LayoutCoordinates) -> Unit,
) {
    val isGameOver = telemetry.gameOverReason != GameOverReason.NONE
    val stateTone = if (isGameOver) {
        PillTone.NEUTRAL
    } else {
        pillToneForState(telemetry.state, telemetry.paused, telemetry.autoclickArmed)
    }
    val fpsStr = if (telemetry.fps > 0f) String.format(Locale.US, "%.1f fps", telemetry.fps) else "idle"
    val latStr = if (telemetry.visionLatencyMs > 0f) "${telemetry.visionLatencyMs.toInt()} ms" else "-- ms"
    val backendLabel = telemetry.visionBackend.ifBlank { "ONNX · XNNPACK" }

    Surface(
        color = MatteObsidianColors.CardSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Subtle #10B981 Activity probe anchor swatch for FLAG_SECURE runtime detection
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(MatteObsidianColors.Emerald)
                            .onGloballyPositioned(onSwatchPositioned),
                    )
                    Text(
                        text = "CHESS ANALYZER",
                        color = MatteObsidianColors.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        letterSpacing = 0.8.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    StatusPillBadge(
                        text = when {
                            isGameOver -> "GAME OVER"
                            telemetry.paused -> "PAUSED"
                            else -> when (telemetry.state) {
                                MachineState.SHOWING_OVERLAY -> "OVERLAY"
                                MachineState.WAITING_OPPONENT -> "WAITING"
                                MachineState.DETECTED_MOVE -> "MOVED"
                                MachineState.REGION_SELECT -> "REGION"
                                else -> telemetry.state.name
                            }
                        },
                        tone = stateTone,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    IconButton(onClick = onOpenLogs, modifier = Modifier.size(34.dp)) {
                        Icon(
                            Icons.Rounded.Terminal,
                            contentDescription = "Logs",
                            tint = MatteObsidianColors.TextSecondary,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    IconButton(onClick = onOpenOnboarding, modifier = Modifier.size(34.dp)) {
                        Icon(
                            Icons.Rounded.Security,
                            contentDescription = "Permissions Wizard",
                            tint = MatteObsidianColors.Sky,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    IconButton(onClick = onOpenSettings, modifier = Modifier.size(34.dp)) {
                        Icon(
                            Icons.Rounded.Settings,
                            contentDescription = "Settings",
                            tint = MatteObsidianColors.TextSecondary,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }

            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TelemetryChip("Stockfish 19 · arm64", MatteObsidianColors.Emerald)
                if (projectionActive) {
                    TelemetryChip("CAPTURE ON", MatteObsidianColors.Emerald)
                }
                TelemetryChip(backendLabel, MatteObsidianColors.Sky)
                TelemetryChip("$fpsStr · $latStr", MatteObsidianColors.TextSecondary)
                val clockAccent = when (telemetry.clockTurnState) {
                    ClockTurnState.MY_CLOCK_ACTIVE -> MatteObsidianColors.Emerald
                    ClockTurnState.OPPONENT_CLOCK_ACTIVE -> MatteObsidianColors.Amber
                    ClockTurnState.UNKNOWN -> MatteObsidianColors.TextSecondary
                }
                TelemetryChip(telemetry.clockLabel, clockAccent)
                if (flagSecureMode != FlagSecureMode.UNKNOWN) {
                    val secShort = when (flagSecureMode) {
                        FlagSecureMode.PASS_THROUGH -> "SECURE:OK"
                        FlagSecureMode.BLACKED_OUT -> "SECURE:BLK"
                        FlagSecureMode.SELF_CAPTURED -> "SECURE:SYNC"
                        FlagSecureMode.UNKNOWN -> ""
                    }
                    TelemetryChip(secShort, MatteObsidianColors.Violet)
                }
            }
        }
    }
}

@Composable
private fun TelemetryChip(text: String, accent: Color) {
    Surface(
        color = MatteObsidianColors.PillInput,
        shape = RoundedCornerShape(6.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
    ) {
        Text(
            text = text,
            color = accent,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuickActionBar(
    isPaused: Boolean,
    projectionActive: Boolean,
    autoclickArmed: Boolean,
    accessibilityEnabled: Boolean,
    overlayEnabled: Boolean,
    actions: DashboardActions,
) {
    Surface(
        color = MatteObsidianColors.CardSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
    ) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = actions.onToggleStartPause,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MatteObsidianColors.Emerald,
                    contentColor = Color(0xFF041C13),
                ),
                shape = RoundedCornerShape(9.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Icon(
                    imageVector = if (isPaused || !projectionActive) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = when {
                        !projectionActive -> "Start Capture"
                        isPaused -> "Resume"
                        else -> "Pause"
                    },
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                )
            }

            QuickChipButton("Select Region", Icons.Rounded.CropFree, onClick = actions.onSelectRegion)
            QuickChipButton("Auto-Detect", Icons.Rounded.AutoFixHigh, onClick = actions.onAutoDetect)
            QuickChipButton("Resync", Icons.Rounded.Refresh, onClick = actions.onResync)

            QuickChipButton(
                label = if (autoclickArmed) "ARMED" else "Arm Autoclick",
                icon = Icons.Rounded.TouchApp,
                highlighted = autoclickArmed,
                highlightBg = MatteObsidianColors.Crimson,
                highlightFg = Color.White,
                muted = !accessibilityEnabled && !autoclickArmed,
                onClick = actions.onToggleArm,
            )

            QuickChipButton(
                label = if (overlayEnabled) "Overlay: ON" else "Overlay: OFF",
                icon = Icons.Rounded.Layers,
                highlighted = overlayEnabled,
                highlightBg = MatteObsidianColors.EmeraldDeep,
                highlightFg = Color(0xFF34D399),
                onClick = actions.onToggleOverlay,
            )

            QuickChipButton(
                label = "Stop & Exit",
                icon = Icons.Rounded.PowerSettingsNew,
                highlighted = true,
                highlightBg = MatteObsidianColors.CrimsonDeep,
                highlightFg = Color(0xFFFDA4AF),
                onClick = actions.onStopAndExit,
            )
        }
    }
}

@Composable
private fun QuickChipButton(
    label: String,
    icon: ImageVector,
    highlighted: Boolean = false,
    highlightBg: Color = MatteObsidianColors.EmeraldDeep,
    highlightFg: Color = Color(0xFF34D399),
    muted: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        highlighted -> highlightBg
        else -> MatteObsidianColors.ElevatedCard
    }
    val fg = when {
        highlighted -> highlightFg
        muted -> MatteObsidianColors.TextMuted
        else -> MatteObsidianColors.TextPrimary
    }
    val border = when {
        highlighted -> highlightFg.copy(alpha = 0.7f)
        else -> MatteObsidianColors.SubtleBorder
    }

    Surface(
        onClick = onClick,
        color = bg,
        shape = RoundedCornerShape(9.dp),
        border = BorderStroke(1.dp, border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
            Text(label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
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
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Surface(
            color = Color(0xFF0D1118),
            shape = RoundedCornerShape(9.dp),
            border = BorderStroke(1.dp, MatteObsidianColors.PillInput),
        ) {
            Row(
                modifier = Modifier.padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                listOf(
                    BoardOrientation.AUTO to "Auto",
                    BoardOrientation.WHITE_BOTTOM to "White",
                    BoardOrientation.BLACK_BOTTOM to "Black",
                ).forEach { (orient, label) ->
                    val selected = selectedOrientation == orient
                    Surface(
                        modifier = Modifier.clickable { onSelectOrientation(orient) },
                        color = if (selected) MatteObsidianColors.EmeraldDeep else Color.Transparent,
                        shape = RoundedCornerShape(7.dp),
                        border = if (selected) BorderStroke(1.dp, MatteObsidianColors.Emerald) else null,
                    ) {
                        Text(
                            text = label,
                            color = if (selected) Color(0xFF34D399) else MatteObsidianColors.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (boardRegion != null) {
                TelemetryChip("${boardRegion.width}×${boardRegion.height}px", MatteObsidianColors.Emerald)
            } else {
                TelemetryChip("No Region", MatteObsidianColors.Amber)
            }
            Surface(
                onClick = onFlip,
                color = MatteObsidianColors.ElevatedCard,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        Icons.Rounded.FlipCameraAndroid,
                        contentDescription = "Flip Preview",
                        tint = MatteObsidianColors.TextPrimary,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = if (resolvedOrientation == BoardOrientation.BLACK_BOTTOM) "Black" else "White",
                        color = MatteObsidianColors.TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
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
    Surface(
        color = MatteObsidianColors.CardSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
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

            val displayFen = fen?.takeIf { it.isNotBlank() }
                ?: "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
            Surface(
                color = Color(0xFF0F131A),
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, MatteObsidianColors.PillInput),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = displayFen,
                        color = MatteObsidianColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        onClick = { onCopyFen(displayFen) },
                        color = MatteObsidianColors.ElevatedCard,
                        shape = RoundedCornerShape(6.dp),
                        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                Icons.Rounded.ContentCopy,
                                contentDescription = "Copy FEN",
                                tint = MatteObsidianColors.TextPrimary,
                                modifier = Modifier.size(12.dp),
                            )
                            Text("FEN", color = MatteObsidianColors.TextPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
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
    Surface(
        color = MatteObsidianColors.AmberDeep,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.Amber),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (isSlimFlavor) {
                    "Slim Build: Import ONNX Models (${missingFiles.joinToString()})"
                } else {
                    "Models Not Ready: ${missingFiles.joinToString()}"
                },
                color = Color(0xFFFCD34D),
                fontWeight = FontWeight.Bold,
                fontSize = 12.5.sp,
            )
            Text(
                text = "Select board_reader.onnx and chess_yolo.onnx via Android document picker to store them in app private backup-free storage.",
                color = MatteObsidianColors.TextPrimary,
                fontSize = 11.5.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onImportReader,
                    border = BorderStroke(1.dp, MatteObsidianColors.Amber),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = null, tint = Color(0xFFFCD34D), modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("board_reader.onnx", color = Color(0xFFFCD34D), fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = onImportYolo,
                    border = BorderStroke(1.dp, MatteObsidianColors.Amber),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = null, tint = Color(0xFFFCD34D), modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("chess_yolo.onnx", color = Color(0xFFFCD34D), fontSize = 11.sp)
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
    val missing = buildList {
        if (!permissions.notificationsGranted) add("Notifications")
        if (!permissions.overlayGranted) add("Display Over Apps")
        if (!permissions.projectionActive) add("Screen Capture")
    }
    Surface(
        onClick = onOpenOnboarding,
        color = MatteObsidianColors.SkyDeep,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.Sky.copy(alpha = 0.7f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Setup needed: ${missing.joinToString(" · ")}",
                    color = Color(0xFF7DD3FC),
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                )
                Text(
                    text = "Tap to open the 5-step resilience & permission wizard",
                    color = MatteObsidianColors.TextSecondary,
                    fontSize = 11.sp,
                )
            }
            Icon(Icons.Rounded.GpsFixed, contentDescription = null, tint = MatteObsidianColors.Sky)
        }
    }
}

@Composable
private fun StatusAndThermalFooter(
    state: MainUiState,
    onOpenOnboarding: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.singleAppDetected) {
            Surface(
                onClick = onOpenOnboarding,
                color = MatteObsidianColors.CrimsonDeep,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MatteObsidianColors.Crimson),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = Color(0xFFFDA4AF))
                    Text(
                        text = "Single-App Capture detected! Re-grant Screen Capture and select 'Entire screen' so board & HUD overlays stay visible.",
                        color = Color(0xFFFDA4AF),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        if (!state.thermalWarning.isNullOrBlank()) {
            Surface(
                color = MatteObsidianColors.AmberDeep,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MatteObsidianColors.Amber),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = Color(0xFFFCD34D))
                    Text(
                        text = state.thermalWarning,
                        color = Color(0xFFFCD34D),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        Surface(
            color = MatteObsidianColors.CardSurface,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, MatteObsidianColors.PillInput),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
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
                            .background(MatteObsidianColors.Emerald),
                    )
                    Text(
                        text = state.telemetry.statusMessage.ifBlank { "Ready · Overlay mode active" },
                        color = MatteObsidianColors.TextSecondary,
                        fontSize = 11.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "Thermal: ${state.telemetry.thermalStatus}",
                    color = MatteObsidianColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D11, widthDp = 412, heightDp = 920)
@Composable
fun DashboardPreview() {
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
    val previewState = MainUiState(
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
        config = ChessConfig(),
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
    MatteObsidianTheme {
        DashboardScreen(
            state = previewState,
            actions = DashboardActions(),
        )
    }
}
