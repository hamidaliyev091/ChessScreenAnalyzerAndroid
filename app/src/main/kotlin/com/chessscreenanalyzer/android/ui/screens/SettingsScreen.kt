package com.chessscreenanalyzer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chessscreenanalyzer.android.core.model.AppMode
import com.chessscreenanalyzer.android.core.model.AppThemeMode
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.GestureStyle
import com.chessscreenanalyzer.android.core.model.PromotionProfile
import com.chessscreenanalyzer.android.core.model.SpeedProfile
import com.chessscreenanalyzer.android.ui.components.HairlineDivider
import com.chessscreenanalyzer.android.ui.components.HairlineGroupCard
import com.chessscreenanalyzer.android.ui.components.SegmentedPillControl
import com.chessscreenanalyzer.android.ui.state.MainUiState
import com.chessscreenanalyzer.android.ui.state.SettingsTab
import com.chessscreenanalyzer.android.ui.theme.AppTheme
import com.chessscreenanalyzer.android.ui.theme.ChessAnalyzerTheme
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
    val c = AppTheme.colors
    val scroll = rememberScrollState()
    val cfg = state.config
    val maxCores = state.maxEngineCores.coerceAtLeast(1)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.background)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                IconButton(
                    onClick = actions.onBack,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = c.onBackground,
                    )
                }
                Spacer(Modifier.width(4.dp))
                Column {
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.headlineSmall,
                        color = c.onBackground,
                    )
                    Text(
                        text = "Configure appearance, engine speed, and overlay behavior.",
                        style = MaterialTheme.typography.bodySmall,
                        color = c.onSurfaceVariant,
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SettingsSection("Appearance") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp),
                        ) {
                            Text(
                                text = "Theme",
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                color = c.onBackground,
                            )
                            Text(
                                text = if (c.isDark) "Gruvbox Material Dark" else "Gruvbox Material Light (Strong)",
                                style = MaterialTheme.typography.bodySmall,
                                color = c.onSurfaceVariant,
                            )
                        }
                        SegmentedPillControl(
                            options = listOf(
                                AppThemeMode.SYSTEM to "System",
                                AppThemeMode.LIGHT to "Light",
                                AppThemeMode.DARK to "Dark",
                            ),
                            selected = cfg.themeMode,
                            onSelect = { mode -> actions.onUpdateConfig { it.copy(themeMode = mode) } },
                        )
                    }
                }

                HairlineDivider()

                PaletteTokensRow()
            }

            SettingsSection("Engine & Speed") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Speed Profile",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = c.onBackground,
                    )
                    Text(
                        text = "Auto-Clock adapts below 20s and 10s; Normal holds configured depth; Fast uses scramble pacing.",
                        style = MaterialTheme.typography.bodySmall,
                        color = c.onSurfaceVariant,
                    )
                    SegmentedPillControl(
                        options = listOf(
                            SpeedProfile.AUTO_CLOCK to "Auto-Clock",
                            SpeedProfile.NORMAL to "Normal",
                            SpeedProfile.FAST to "Fast",
                        ),
                        selected = cfg.speedProfile,
                        onSelect = { p -> actions.onUpdateConfig { it.copy(speedProfile = p) } },
                        equalWidth = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                HairlineDivider()

                SwitchSettingRow(
                    title = "Adaptive Clock & Turn Guard",
                    subtitle = "Scale movetime from live clocks and prevent false turn-flip premoves",
                    checked = cfg.adaptiveClockEnabled,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(adaptiveClockEnabled = checked) } },
                )

                HairlineDivider()

                InlineSegmentedRow(
                    title = "MultiPV Lines",
                    subtitle = "Top candidate lines computed by Stockfish",
                    options = listOf(1 to "1", 2 to "2", 3 to "3"),
                    selected = cfg.multipv.coerceIn(1, 3),
                    onSelect = { v -> actions.onUpdateConfig { it.copy(multipv = v) } },
                )

                HairlineDivider()

                SwitchSettingRow(
                    title = "Show WDL Probabilities",
                    subtitle = "Win / Draw / Loss bars from UCI_ShowWDL",
                    checked = cfg.showWdl,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(showWdl = checked) } },
                )

                HairlineDivider()

                IntSliderSetting(
                    label = "CPU Threads (1..$maxCores)",
                    value = cfg.threads.coerceIn(1, maxCores),
                    range = 1..maxCores,
                    valueSuffix = if (cfg.threads == 1) " thread" else " threads",
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(threads = v) } },
                )

                HairlineDivider()

                IntSliderSetting(
                    label = "Hash Table",
                    value = cfg.hashMb.coerceIn(16, 512),
                    range = 16..512,
                    stepSize = 16,
                    valueSuffix = " MB",
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(hashMb = v) } },
                )

                HairlineDivider()

                IntSliderSetting(
                    label = "Search Depth (0 = time only)",
                    value = cfg.analysisDepth.coerceIn(0, 30),
                    range = 0..30,
                    valueSuffix = if (cfg.analysisDepth == 0) " (Time)" else " ply",
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(analysisDepth = v) } },
                )

                HairlineDivider()

                IntSliderSetting(
                    label = "Move Time Budget",
                    value = cfg.analysisTimeMs.toInt().coerceIn(200, 5000),
                    range = 200..5000,
                    stepSize = 100,
                    valueSuffix = " ms",
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(analysisTimeMs = v.toLong()) } },
                )

                HairlineDivider()

                IntSliderSetting(
                    label = "Skill Level",
                    value = cfg.skillLevel.coerceIn(0, 20),
                    range = 0..20,
                    valueSuffix = " / 20",
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(skillLevel = v) } },
                )
            }

            SettingsSection("Autoclick & Guard") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Operating Mode",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = c.onBackground,
                    )
                    SegmentedPillControl(
                        options = listOf(
                            AppMode.OVERLAY to "Overlay Only",
                            AppMode.AUTOCLICK to "Autoclick",
                        ),
                        selected = cfg.mode,
                        onSelect = { m -> actions.onUpdateConfig { it.copy(mode = m) } },
                        equalWidth = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                HairlineDivider()

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Gesture Style",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = c.onBackground,
                    )
                    SegmentedPillControl(
                        options = listOf(
                            GestureStyle.TAP_TAP to "Tap-Tap",
                            GestureStyle.DRAG to "Curved Drag",
                        ),
                        selected = cfg.gestureStyle,
                        onSelect = { g -> actions.onUpdateConfig { it.copy(gestureStyle = g) } },
                        equalWidth = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                HairlineDivider()

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Promotion Site",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = c.onBackground,
                    )
                    SegmentedPillControl(
                        options = listOf(
                            PromotionProfile.AUTO to "Auto",
                            PromotionProfile.LICHESS to "Lichess",
                            PromotionProfile.CHESSCOM to "Chess.com",
                        ),
                        selected = cfg.promotionProfile,
                        onSelect = { p -> actions.onUpdateConfig { it.copy(promotionProfile = p) } },
                        equalWidth = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                HairlineDivider()

                SwitchSettingRow(
                    title = "App Auto-Queen Enabled",
                    subtitle = "Skip blind promotion slot taps when target chess app auto-promotes",
                    checked = cfg.autoQueen,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(autoQueen = checked) } },
                )

                HairlineDivider()

                SwitchSettingRow(
                    title = "Require Explicit Arm",
                    subtitle = "Safety interlock requiring pressing Arm before automated gestures run",
                    checked = cfg.requireArm,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(requireArm = checked) } },
                )

                HairlineDivider()

                IntSliderSetting(
                    label = "Timing Jitter",
                    value = cfg.jitterMs.coerceIn(0, 250),
                    range = 0..250,
                    stepSize = 10,
                    valueSuffix = " ms",
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(jitterMs = v) } },
                )

                HairlineDivider()

                IntSliderSetting(
                    label = "Pixel Jitter",
                    value = cfg.pixelJitter.coerceIn(0, 16),
                    range = 0..16,
                    valueSuffix = " px",
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(pixelJitter = v) } },
                )

                HairlineDivider()

                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
                    Button(
                        onClick = actions.onEmergencyStop,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = c.destructive,
                            contentColor = c.onPrimary,
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.Dangerous, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Emergency Stop & Disarm",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            }

            SettingsSection("Vision") {
                FloatSliderSetting(
                    label = "Capture Rate (FPS)",
                    value = cfg.fps.coerceIn(0.5f, 10.0f),
                    range = 0.5f..10.0f,
                    format = { String.format(Locale.US, "%.1f fps", it) },
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(fps = (v * 2f).roundToInt() / 2f) } },
                )

                HairlineDivider()

                IntSliderSetting(
                    label = "Stability Frames",
                    value = cfg.stabilityFrames.coerceIn(1, 6),
                    range = 1..6,
                    valueSuffix = " frames",
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(stabilityFrames = v) } },
                )

                HairlineDivider()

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

                HairlineDivider()

                SwitchSettingRow(
                    title = "Debug Vision Diagnostics",
                    subtitle = "Log confidence & tracker transitions to the runtime console",
                    checked = cfg.debugSnapshots,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(debugSnapshots = checked) } },
                )
            }

            SettingsSection("Overlay") {
                SwitchSettingRow(
                    title = "Overlay Enabled",
                    subtitle = "Draw non-touchable arrows and draggable HUD over chess apps",
                    checked = cfg.overlayEnabled,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(overlayEnabled = checked) } },
                )

                HairlineDivider()

                InlineSegmentedRow(
                    title = "Top Moves Shown",
                    subtitle = "Maximum candidate move arrows drawn at once",
                    options = listOf(1 to "1", 2 to "2", 3 to "3"),
                    selected = cfg.showTopMoves.coerceIn(1, 3),
                    onSelect = { v -> actions.onUpdateConfig { it.copy(showTopMoves = v) } },
                )

                HairlineDivider()

                IntSliderSetting(
                    label = "Arrow Opacity",
                    value = cfg.arrowOpacity.coerceIn(40, 255),
                    range = 40..255,
                    stepSize = 5,
                    valueSuffix = " / 255",
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(arrowOpacity = v) } },
                )

                HairlineDivider()

                FloatSliderSetting(
                    label = "Arrow Thickness",
                    value = cfg.arrowThicknessPx.coerceIn(2f, 16f),
                    range = 2f..16f,
                    format = { "${it.roundToInt()} px" },
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(arrowThicknessPx = v.roundToInt().toFloat()) } },
                )

                HairlineDivider()

                FloatSliderSetting(
                    label = "Dismiss Timeout",
                    value = cfg.dismissSeconds.coerceIn(0.5f, 15f),
                    range = 0.5f..15f,
                    format = { String.format(Locale.US, "%.1f s", it) },
                    onValueChange = { v -> actions.onUpdateConfig { it.copy(dismissSeconds = (v * 2f).roundToInt() / 2f) } },
                )

                HairlineDivider()

                SwitchSettingRow(
                    title = "Show Best-Move Arrows",
                    subtitle = "Tapered #1 / #2 / #3 shafts and curved Knight paths",
                    checked = cfg.showArrow,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(showArrow = checked) } },
                )

                HairlineDivider()

                SwitchSettingRow(
                    title = "Hollow Corner Brackets",
                    subtitle = "Subtle origin amber and destination olive square brackets",
                    checked = cfg.showHighlight,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(showHighlight = checked) } },
                )

                HairlineDivider()

                SwitchSettingRow(
                    title = "Show Eval Pill",
                    subtitle = "Floating score pill beside target square",
                    checked = cfg.showEval,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(showEval = checked) } },
                )

                HairlineDivider()

                SwitchSettingRow(
                    title = "Show Docked Eval Bar",
                    subtitle = "Parchment evaluation bar docked along the chessboard",
                    checked = cfg.showEvalBar,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(showEvalBar = checked) } },
                )

                HairlineDivider()

                SwitchSettingRow(
                    title = "Show Opponent Threat Arrow",
                    subtitle = "Dashed terracotta-crimson arrow for Stockfish's predicted reply",
                    checked = cfg.showThreat,
                    onCheckedChange = { checked -> actions.onUpdateConfig { it.copy(showThreat = checked) } },
                )
            }
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = AppTheme.colors.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        HairlineGroupCard {
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PaletteTokensRow() {
    val c = AppTheme.colors
    val tokens = if (c.isDark) {
        listOf(
            Triple("Canvas", c.background, "#282828"),
            Triple("Ink", c.onBackground, "#EBDBB2"),
            Triple("Accent", c.primary, "#E78A4E"),
        )
    } else {
        listOf(
            Triple("Canvas", c.background, "#F9F5D7"),
            Triple("Ink", c.onBackground, "#4F3829"),
            Triple("Accent", c.primary, "#C35E0A"),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Active Palette Tokens",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = c.onBackground,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            tokens.forEach { (role, swatch, hex) ->
                Surface(
                    color = c.pillThumb,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, c.pillThumbBorder),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(13.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(swatch)
                                .border(0.8.dp, c.outline, RoundedCornerShape(4.dp)),
                        )
                        Text(
                            text = "$role $hex",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                                color = c.onBackground,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> InlineSegmentedRow(
    title: String,
    subtitle: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    val c = AppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = c.onBackground,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
        }
        SegmentedPillControl(
            options = options,
            selected = selected,
            onSelect = onSelect,
        )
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
    val c = AppTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = c.onBackground,
            )
            Text(
                text = "$value$valueSuffix",
                style = MaterialTheme.typography.labelMedium,
                color = c.primary,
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
                thumbColor = c.primary,
                activeTrackColor = c.primary,
                inactiveTrackColor = c.pillTrackAlt,
                activeTickColor = c.onPrimary.copy(alpha = 0.6f),
                inactiveTickColor = c.outline,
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
    val c = AppTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = c.onBackground,
            )
            Text(
                text = format(value),
                style = MaterialTheme.typography.labelMedium,
                color = c.primary,
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = c.primary,
                activeTrackColor = c.primary,
                inactiveTrackColor = c.pillTrackAlt,
            ),
        )
    }
}

@Composable
private fun SwitchSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val c = AppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = c.onBackground,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = c.onPrimary,
                checkedTrackColor = c.primary,
                uncheckedThumbColor = c.onSurfaceVariant,
                uncheckedTrackColor = c.pillTrack,
                uncheckedBorderColor = c.outlineVariant,
            ),
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFFF9F5D7, widthDp = 412, heightDp = 1320)
@Composable
fun SettingsPreview() {
    ChessAnalyzerTheme(themeMode = AppThemeMode.LIGHT) {
        SettingsScreen(
            state = MainUiState(
                settingsTab = SettingsTab.ENGINE,
                config = ChessConfig(
                    threads = 2,
                    hashMb = 64,
                    analysisDepth = 16,
                    analysisTimeMs = 800L,
                    multipv = 3,
                    themeMode = AppThemeMode.LIGHT,
                ),
                maxEngineCores = 4,
            ),
            actions = SettingsActions(),
        )
    }
}
