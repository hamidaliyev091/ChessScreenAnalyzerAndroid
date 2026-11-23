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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chessscreenanalyzer.android.core.model.AppThemeMode
import com.chessscreenanalyzer.android.ui.state.LogFilter
import com.chessscreenanalyzer.android.ui.theme.AppTheme
import com.chessscreenanalyzer.android.ui.theme.ChessAnalyzerTheme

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
    val c = AppTheme.colors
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
        color = c.surface,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 12.dp, bottomEnd = 12.dp),
        border = BorderStroke(1.dp, c.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Runtime Console (${filtered.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = c.onBackground,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Surface(
                        onClick = { onExportLogs(filtered.joinToString("\n")) },
                        color = c.pillThumb,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, c.pillThumbBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.IosShare, contentDescription = null, tint = c.primary, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = "Export",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = c.primary,
                                ),
                            )
                        }
                    }
                    IconButton(onClick = onClearLogs, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Rounded.DeleteSweep,
                            contentDescription = "Clear logs",
                            tint = c.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "Close",
                            tint = c.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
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
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onSelectFilter(filter) },
                        color = if (active) c.primarySoft else c.pillTrack,
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(
                            1.dp,
                            if (active) c.primaryBorder else c.outlineVariant,
                        ),
                    ) {
                        Text(
                            text = filter.label,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (active) c.primary else c.onSurfaceVariant,
                            ),
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                        )
                    }
                }
            }

            Surface(
                color = c.logSurface,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, c.outlineVariant),
            ) {
                if (filtered.isEmpty()) {
                    Text(
                        text = "No matching log entries.",
                        style = MaterialTheme.typography.labelSmall.copy(color = c.mutedInk),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 380.dp)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(filtered) { line ->
                            val color = when {
                                line.contains("[ERROR]") -> c.destructive
                                line.contains("[WARN]") -> c.warning
                                line.contains("Best move", ignoreCase = true) -> c.positive
                                else -> c.onBackground
                            }
                            Text(
                                text = line,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = color,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFFF9F5D7, widthDp = 412, heightDp = 460)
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
    ChessAnalyzerTheme(themeMode = AppThemeMode.LIGHT) {
        LogConsoleSheet(
            logs = sampleLogs,
            selectedFilter = LogFilter.ALL,
            onSelectFilter = {},
            onExportLogs = {},
            onClearLogs = {},
            onDismiss = {},
            modifier = Modifier
                .background(AppTheme.colors.background)
                .padding(8.dp),
        )
    }
}
