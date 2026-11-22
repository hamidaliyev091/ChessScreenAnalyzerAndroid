package com.chessscreenanalyzer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Dangerous
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chessscreenanalyzer.android.core.model.AppMode
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.GestureStyle
import com.chessscreenanalyzer.android.core.model.PromotionProfile
import com.chessscreenanalyzer.android.core.model.SpeedProfile
import com.chessscreenanalyzer.android.ui.state.MainUiState
import com.chessscreenanalyzer.android.ui.state.SettingsTab
import com.chessscreenanalyzer.android.ui.theme.MatteObsidianColors
import com.chessscreenanalyzer.android.ui.theme.MatteObsidianTheme
import java.util.Locale
import kotlin.math.roundToInt

data class SettingsActions(
    val onSelectTab: (SettingsTab) -> Unit = {},
    val onUpdateConfig: ((ChessConfig) -> ChessConfig) -> Unit = {},
    val onEmergencyStop: () -> Unit = {},
    val onBack: () -> Unit = {},
)

@Composable
fun SettingsScreen(
    state: MainUiState,
    actions: SettingsActions,
    modifier: Modifier = Modifier,
) {
    val scroll = rememberScrollState()
    val cfg = state.config
    val maxCores = state.maxEngineCores.coerceAtLeast(1)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MatteObsidianColors.VoidBg)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = actions.onBack) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = MatteObsidianColors.TextPrimary,
                    )
                }
                Text(
                    text = "CONFIGURATION",
                    color = MatteObsidianColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    letterSpacing = 0.8.sp,
                )
            }
            Text(
                text = "Universal · Safe",
                color = MatteObsidianColors.Emerald,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }

        SettingsTabStrip(
            selected = state.settingsTab,
            onSelect = actions.onSelectTab,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (state.settingsTab) {
                SettingsTab.ENGINE -> {
                    SettingsGroupCard("STOCKFISH 19 ENGINE") {
                        IntSliderSetting(
                            label = "CPU Threads (1..$maxCores)",
                            value = cfg.threads.coerceIn(1, maxCores),
                            range = 1..maxCores,
                            valueSuffix = if (cfg.threads == 1) " thread" else " threads",
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(threads = v) } },
                        )
                        IntSliderSetting(
                            label = "Hash Table",
                            value = cfg.hashMb.coerceIn(16, 512),
                            range = 16..512,
                            stepSize = 16,
                            valueSuffix = " MB",
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(hashMb = v) } },
                        )
                        IntSliderSetting(
                            label = "Search Depth (0 = time only)",
                            value = cfg.analysisDepth.coerceIn(0, 30),
                            range = 0..30,
                            valueSuffix = if (cfg.analysisDepth == 0) " (Time)" else " ply",
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(analysisDepth = v) } },
                        )
                        IntSliderSetting(
                            label = "Move Time Budget",
                            value = cfg.analysisTimeMs.toInt().coerceIn(200, 5000),
                            range = 200..5000,
                            stepSize = 100,
                            valueSuffix = " ms",
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(analysisTimeMs = v.toLong()) } },
                        )
                        SegmentedOptionRow(
                            label = "MultiPV Lines",
                            options = listOf(1 to "1", 2 to "2", 3 to "3"),
                            selected = cfg.multipv.coerceIn(1, 3),
                            onSelect = { v -> actions.onUpdateConfig { it.copy(multipv = v) } },
                        )
                        IntSliderSetting(
                            label = "Skill Level",
                            value = cfg.skillLevel.coerceIn(0, 20),
                            range = 0..20,
                            valueSuffix = " / 20",
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(skillLevel = v) } },
                        )
                        SwitchSettingRow(
                            title = "Show WDL Probabilities",
                            subtitle = "Win / Draw / Loss permille bar from UCI_ShowWDL",
                            checked = cfg.showWdl,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(showWdl = c) } },
                        )
                        SwitchSettingRow(
                            title = "Adaptive Clock & Turn Guard",
                            subtitle = "Reads live game clocks to scale movetime and prevent false turn-flip premoves",
                            checked = cfg.adaptiveClockEnabled,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(adaptiveClockEnabled = c) } },
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            SegmentedOptionRow(
                                label = "Speed Profile",
                                options = listOf(
                                    SpeedProfile.AUTO_CLOCK to "Auto-Clock",
                                    SpeedProfile.NORMAL to "Normal",
                                    SpeedProfile.FAST to "Fast",
                                ),
                                selected = cfg.speedProfile,
                                onSelect = { p -> actions.onUpdateConfig { it.copy(speedProfile = p) } },
                            )
                            Text(
                                text = "Auto-Clock speeds up under <20s and <10s; Normal keeps standard precision timing; Fast uses scramble pacing.",
                                color = MatteObsidianColors.TextSecondary,
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                            )
                        }
                    }
                }

                SettingsTab.VISION -> {
                    SettingsGroupCard("NEURAL VISION & CAPTURE") {
                        FloatSliderSetting(
                            label = "Capture Rate (FPS)",
                            value = cfg.fps.coerceIn(0.5f, 10.0f),
                            range = 0.5f..10.0f,
                            format = { String.format(Locale.US, "%.1f fps", it) },
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(fps = (v * 2f).roundToInt() / 2f) } },
                        )
                        IntSliderSetting(
                            label = "Stability Frames",
                            value = cfg.stabilityFrames.coerceIn(1, 6),
                            range = 1..6,
                            valueSuffix = " frames",
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(stabilityFrames = v) } },
                        )
                        FloatSliderSetting(
                            label = "Confidence Threshold",
                            value = cfg.confidenceThreshold.coerceIn(0.25f, 0.95f),
                            range = 0.25f..0.95f,
                            format = { "${(it * 100).roundToInt()}%" },
                            onValueChange = { v ->
                                val rounded = (v * 20f).roundToInt() / 20f
                                actions.onUpdateConfig { it.copy(confidenceThreshold = rounded) }
                            },
                        )
                        SwitchSettingRow(
                            title = "Debug Vision Diagnostics",
                            subtitle = "Log confidence & tracker transitions for inspection",
                            checked = cfg.debugSnapshots,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(debugSnapshots = c) } },
                        )
                    }
                }

                SettingsTab.OVERLAY -> {
                    SettingsGroupCard("MATTE-OBSIDIAN OVERLAY") {
                        SwitchSettingRow(
                            title = "Overlay Enabled",
                            subtitle = "Draw non-touchable arrows & floating HUD over chess apps",
                            checked = cfg.overlayEnabled,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(overlayEnabled = c) } },
                        )
                        IntSliderSetting(
                            label = "Arrow Opacity",
                            value = cfg.arrowOpacity.coerceIn(40, 255),
                            range = 40..255,
                            stepSize = 5,
                            valueSuffix = " / 255",
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(arrowOpacity = v) } },
                        )
                        FloatSliderSetting(
                            label = "Arrow Thickness",
                            value = cfg.arrowThicknessPx.coerceIn(2f, 16f),
                            range = 2f..16f,
                            format = { "${it.roundToInt()} px" },
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(arrowThicknessPx = v.roundToInt().toFloat()) } },
                        )
                        SegmentedOptionRow(
                            label = "Top Moves Shown",
                            options = listOf(1 to "1", 2 to "2", 3 to "3"),
                            selected = cfg.showTopMoves.coerceIn(1, 3),
                            onSelect = { v -> actions.onUpdateConfig { it.copy(showTopMoves = v) } },
                        )
                        FloatSliderSetting(
                            label = "Dismiss Timeout",
                            value = cfg.dismissSeconds.coerceIn(0.5f, 15f),
                            range = 0.5f..15f,
                            format = { String.format(Locale.US, "%.1f s", it) },
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(dismissSeconds = (v * 2f).roundToInt() / 2f) } },
                        )
                        SwitchSettingRow(
                            title = "Show Best-Move Arrows",
                            subtitle = "Tapered #1/#2/#3 shafts & curved Knight jumps",
                            checked = cfg.showArrow,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(showArrow = c) } },
                        )
                        SwitchSettingRow(
                            title = "Hollow Square Corner Brackets",
                            subtitle = "Origin amber & target emerald brackets (>70% clear)",
                            checked = cfg.showHighlight,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(showHighlight = c) } },
                        )
                        SwitchSettingRow(
                            title = "Show Eval Pill",
                            subtitle = "Floating score pill beside target square",
                            checked = cfg.showEval,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(showEval = c) } },
                        )
                        SwitchSettingRow(
                            title = "Show Docked Eval Bar",
                            subtitle = "Frosted edge bar next to locked chessboard",
                            checked = cfg.showEvalBar,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(showEvalBar = c) } },
                        )
                        SwitchSettingRow(
                            title = "Show Opponent Threat Arrow",
                            subtitle = "Dashed crimson arrow for Stockfish predicted reply",
                            checked = cfg.showThreat,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(showThreat = c) } },
                        )
                    }
                }

                SettingsTab.AUTOCLICK -> {
                    SettingsGroupCard("AUTOCLICK & PROMOTION SAFETY") {
                        SegmentedOptionRow(
                            label = "Operating Mode",
                            options = listOf(
                                AppMode.OVERLAY to "Overlay Only",
                                AppMode.AUTOCLICK to "Autoclick",
                            ),
                            selected = cfg.mode,
                            onSelect = { m -> actions.onUpdateConfig { it.copy(mode = m) } },
                        )
                        SegmentedOptionRow(
                            label = "Gesture Style",
                            options = listOf(
                                GestureStyle.TAP_TAP to "Tap-Tap",
                                GestureStyle.DRAG to "Curved Drag",
                            ),
                            selected = cfg.gestureStyle,
                            onSelect = { g -> actions.onUpdateConfig { it.copy(gestureStyle = g) } },
                        )
                        SegmentedOptionRow(
                            label = "Promotion Site",
                            options = listOf(
                                PromotionProfile.AUTO to "Auto",
                                PromotionProfile.LICHESS to "Lichess",
                                PromotionProfile.CHESSCOM to "Chess.com",
                            ),
                            selected = cfg.promotionProfile,
                            onSelect = { p -> actions.onUpdateConfig { it.copy(promotionProfile = p) } },
                        )
                        SwitchSettingRow(
                            title = "App Auto-Queen Enabled",
                            subtitle = "Prevents blind slot taps when target chess app auto-promotes",
                            checked = cfg.autoQueen,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(autoQueen = c) } },
                        )
                        SwitchSettingRow(
                            title = "Require Explicit Arm",
                            subtitle = "Safety interlock: requires pressing Arm before every session",
                            checked = cfg.requireArm,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(requireArm = c) } },
                        )
                        SwitchSettingRow(
                            title = "Adaptive Clock & Turn Guard",
                            subtitle = "Blocks autoclick while opponent clock is running and speeds up in <20s scrambles",
                            checked = cfg.adaptiveClockEnabled,
                            onCheckedChange = { c -> actions.onUpdateConfig { it.copy(adaptiveClockEnabled = c) } },
                        )
                        IntSliderSetting(
                            label = "Timing Jitter",
                            value = cfg.jitterMs.coerceIn(0, 250),
                            range = 0..250,
                            stepSize = 10,
                            valueSuffix = " ms",
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(jitterMs = v) } },
                        )
                        IntSliderSetting(
                            label = "Pixel Jitter",
                            value = cfg.pixelJitter.coerceIn(0, 16),
                            range = 0..16,
                            valueSuffix = " px",
                            onValueChange = { v -> actions.onUpdateConfig { it.copy(pixelJitter = v) } },
                        )
                        Button(
                            onClick = actions.onEmergencyStop,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MatteObsidianColors.Crimson,
                                contentColor = Color.White,
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.Dangerous, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("EMERGENCY STOP & DISARM", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsTabStrip(
    selected: SettingsTab,
    onSelect: (SettingsTab) -> Unit,
) {
    Surface(
        color = Color(0xFF0D1118),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.PillInput),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SettingsTab.entries.forEach { tab ->
                val active = tab == selected
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onSelect(tab) },
                    color = if (active) MatteObsidianColors.EmeraldDeep else Color.Transparent,
                    shape = RoundedCornerShape(7.dp),
                    border = if (active) BorderStroke(1.dp, MatteObsidianColors.Emerald) else null,
                ) {
                    Text(
                        text = tab.title,
                        color = if (active) Color(0xFF34D399) else MatteObsidianColors.TextSecondary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                        maxLines = 1,
                        modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsGroupCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        color = MatteObsidianColors.CardSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                color = MatteObsidianColors.TextMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.9.sp,
            )
            content()
        }
    }
}

@Composable
private fun IntSliderSetting(
    label: String,
    value: Int,
    range: IntRange,
    stepSize: Int = 1,
    valueSuffix: String = "",
    onValueChange: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, color = MatteObsidianColors.TextPrimary, fontSize = 12.5.sp)
            Text(
                text = "$value$valueSuffix",
                color = MatteObsidianColors.Emerald,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
            )
        }
        val span = (range.last - range.first).coerceAtLeast(1)
        val steps = if (stepSize > 1) maxOf(0, span / stepSize - 1) else maxOf(0, span - 1)
        Slider(
            value = value.toFloat(),
            onValueChange = { raw ->
                val snapped = ((raw - range.first) / stepSize).roundToInt() * stepSize + range.first
                onValueChange(snapped.coerceIn(range.first, range.last))
            },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = steps,
            colors = SliderDefaults.colors(
                thumbColor = MatteObsidianColors.Emerald,
                activeTrackColor = MatteObsidianColors.Emerald,
                inactiveTrackColor = MatteObsidianColors.PillInput,
            ),
        )
    }
}

@Composable
private fun FloatSliderSetting(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    format: (Float) -> String,
    onValueChange: (Float) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, color = MatteObsidianColors.TextPrimary, fontSize = 12.5.sp)
            Text(
                text = format(value),
                color = MatteObsidianColors.Emerald,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = MatteObsidianColors.Emerald,
                activeTrackColor = MatteObsidianColors.Emerald,
                inactiveTrackColor = MatteObsidianColors.PillInput,
            ),
        )
    }
}

@Composable
private fun <T> SegmentedOptionRow(
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = MatteObsidianColors.TextPrimary, fontSize = 12.5.sp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            options.forEach { (item, title) ->
                val active = item == selected
                Surface(
                    onClick = { onSelect(item) },
                    modifier = Modifier.weight(1f),
                    color = if (active) MatteObsidianColors.EmeraldDeep else MatteObsidianColors.ElevatedCard,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(
                        1.dp,
                        if (active) MatteObsidianColors.Emerald else MatteObsidianColors.SubtleBorder,
                    ),
                ) {
                    Text(
                        text = title,
                        color = if (active) Color(0xFF34D399) else MatteObsidianColors.TextSecondary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 8.dp, horizontal = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SwitchSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = MatteObsidianColors.TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = MatteObsidianColors.TextSecondary, fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = MatteObsidianColors.Emerald,
                uncheckedThumbColor = MatteObsidianColors.TextSecondary,
                uncheckedTrackColor = MatteObsidianColors.PillInput,
                uncheckedBorderColor = MatteObsidianColors.SubtleBorder,
            ),
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D11, widthDp = 412, heightDp = 1020)
@Composable
fun SettingsPreview() {
    MatteObsidianTheme {
        SettingsScreen(
            state = MainUiState(
                settingsTab = SettingsTab.ENGINE,
                config = ChessConfig(threads = 2, hashMb = 64, analysisDepth = 16, analysisTimeMs = 800L, multipv = 3),
                maxEngineCores = 4,
            ),
            actions = SettingsActions(),
        )
    }
}
