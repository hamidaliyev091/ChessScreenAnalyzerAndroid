package com.chessscreenanalyzer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chessscreenanalyzer.android.ui.state.LogFilter
import com.chessscreenanalyzer.android.ui.theme.MatteObsidianColors
import com.chessscreenanalyzer.android.ui.theme.MatteObsidianTheme

@Composable
fun LogConsoleSheet(
    logs: List<String>,
    selectedFilter: LogFilter,
    onSelectFilter: (LogFilter) -> Unit,
    onExportLogs: (String) -> Unit,
    onClearLogs: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val filtered = remember(logs, selectedFilter) {
        when (selectedFilter) {
            LogFilter.ALL -> logs
            LogFilter.INFO -> logs.filter { it.contains("[INFO]") || (!it.contains("[WARN]") && !it.contains("[ERROR]")) }
            LogFilter.WARN -> logs.filter { it.contains("[WARN]") }
            LogFilter.ERROR -> logs.filter { it.contains("[ERROR]") }
            LogFilter.ENGINE -> logs.filter {
                it.contains("Stockfish", ignoreCase = true) ||
                    it.contains("Engine", ignoreCase = true) ||
                    it.contains("Best move", ignoreCase = true)
            }
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MatteObsidianColors.CardSurface,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 12.dp, bottomEnd = 12.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "RUNTIME CONSOLE (${filtered.size})",
                    color = MatteObsidianColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    letterSpacing = 0.8.sp,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Surface(
                        onClick = { onExportLogs(filtered.joinToString("\n")) },
                        color = MatteObsidianColors.ElevatedCard,
                        shape = RoundedCornerShape(7.dp),
                        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.IosShare, contentDescription = null, tint = MatteObsidianColors.Sky, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Export", color = MatteObsidianColors.Sky, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    IconButton(onClick = onClearLogs, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = "Clear logs", tint = MatteObsidianColors.TextSecondary, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = MatteObsidianColors.TextSecondary, modifier = Modifier.size(18.dp))
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LogFilter.entries.forEach { filter ->
                    val active = filter == selectedFilter
                    Surface(
                        modifier = Modifier.clickable { onSelectFilter(filter) },
                        color = if (active) MatteObsidianColors.SkyDeep else MatteObsidianColors.ElevatedCard,
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(
                            1.dp,
                            if (active) MatteObsidianColors.Sky else MatteObsidianColors.SubtleBorder,
                        ),
                    ) {
                        Text(
                            text = filter.label,
                            color = if (active) Color(0xFF7DD3FC) else MatteObsidianColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            Surface(
                color = MatteObsidianColors.VoidBg,
                shape = RoundedCornerShape(9.dp),
                border = BorderStroke(1.dp, MatteObsidianColors.PillInput),
            ) {
                if (filtered.isEmpty()) {
                    Text(
                        text = "No matching log entries.",
                        color = MatteObsidianColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 380.dp)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        items(filtered) { line ->
                            val color = when {
                                line.contains("[ERROR]") -> MatteObsidianColors.Crimson
                                line.contains("[WARN]") -> MatteObsidianColors.Amber
                                line.contains("Best move", ignoreCase = true) -> MatteObsidianColors.Emerald
                                else -> MatteObsidianColors.TextSecondary
                            }
                            Text(
                                text = line,
                                color = color,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                lineHeight = 14.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D11, widthDp = 412, heightDp = 460)
@Composable
fun LogConsolePreview() {
    val sampleLogs = listOf(
        "09:10:01.112 [INFO] AnalysisStateMachine initialized (mode=overlay, orient=WHITE_BOTTOM)",
        "09:10:01.420 [INFO] Stockfish 19 · arm64 ready (2 threads, 64MB hash, UCI_ShowWDL=true)",
        "09:10:02.018 [INFO] ONNX board_reader loaded via XNNPACK (41 ms)",
        "09:10:04.225 [WARN] FLAG_SECURE probe returned SELF_CAPTURED; using SurfaceControl zero-strobing hide",
        "09:10:05.810 [INFO] Best move d2d3 (+0.42) depth=18 nps=264000",
        "09:10:08.004 [ERROR] Single-app capture detected: re-select Entire Screen to keep HUD visible",
    )
    MatteObsidianTheme {
        LogConsoleSheet(
            logs = sampleLogs,
            selectedFilter = LogFilter.ALL,
            onSelectFilter = {},
            onExportLogs = {},
            onClearLogs = {},
            onDismiss = {},
            modifier = Modifier
                .background(MatteObsidianColors.VoidBg)
                .padding(8.dp),
        )
    }
}
