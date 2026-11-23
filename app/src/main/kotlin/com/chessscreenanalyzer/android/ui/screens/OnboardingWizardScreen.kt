package com.chessscreenanalyzer.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.ScreenShare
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chessscreenanalyzer.android.core.model.AppThemeMode
import com.chessscreenanalyzer.android.core.model.OemFamily
import com.chessscreenanalyzer.android.platform.OemGuidanceProvider
import com.chessscreenanalyzer.android.platform.OemGuidanceSpec
import com.chessscreenanalyzer.android.ui.components.HairlineDivider
import com.chessscreenanalyzer.android.ui.components.HairlineGroupCard
import com.chessscreenanalyzer.android.ui.components.PillTone
import com.chessscreenanalyzer.android.ui.components.SegmentedPillControl
import com.chessscreenanalyzer.android.ui.components.StatusPillBadge
import com.chessscreenanalyzer.android.ui.state.MainUiState
import com.chessscreenanalyzer.android.ui.state.PermissionReadiness
import com.chessscreenanalyzer.android.ui.theme.AppTheme
import com.chessscreenanalyzer.android.ui.theme.ChessAnalyzerTheme

data class OnboardingActions(
    val onRequestNotifications: () -> Unit = {},
    val onOpenOverlaySettings: () -> Unit = {},
    val onRequestBatteryExemption: () -> Unit = {},
    val onOpenAccessibilitySettings: () -> Unit = {},
    val onOpenAppInfoSettings: () -> Unit = {},
    val onRequestScreenCapture: () -> Unit = {},
    val onSelectOemPreview: (OemFamily) -> Unit = {},
    val onBack: () -> Unit = {},
)

@Composable
fun OnboardingWizardScreen(
    state: MainUiState,
    actions: OnboardingActions,
    modifier: Modifier = Modifier,
    previewSecondaryOem: OemGuidanceSpec? = null,
) {
    val c = AppTheme.colors
    val scroll = rememberScrollState()
    val perms = state.permissions
    val guidance = OemGuidanceProvider.guidanceFor(state.previewOemFamily)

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
                Text(
                    text = "Setup & Resilience",
                    style = MaterialTheme.typography.headlineSmall,
                    color = c.onBackground,
                )
            }
            StatusPillBadge(
                text = if (perms.coreOverlayReady) "Ready" else "5-Step Guide",
                tone = if (perms.coreOverlayReady) PillTone.POSITIVE else PillTone.INFO,
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OemGuidanceSelectorRow(
                detectedFamily = state.oemGuidance.family,
                selectedFamily = state.previewOemFamily,
                onSelect = actions.onSelectOemPreview,
            )

            OemGuidanceCard(
                spec = guidance,
                detectedFamily = state.oemGuidance.family,
            )

            if (previewSecondaryOem != null) {
                OemGuidanceCard(
                    spec = previewSecondaryOem,
                    detectedFamily = state.oemGuidance.family,
                )
            }

            WizardStepCard(
                step = 1,
                title = "Notifications (Foreground Service)",
                description = "Required on Android 13+ for the persistent MediaProjection service status notification with instant Pause & Stop actions.",
                icon = Icons.Rounded.NotificationsActive,
                granted = perms.notificationsGranted,
                optional = false,
                actionLabel = if (perms.notificationsGranted) "Connected" else "Grant",
                onAction = actions.onRequestNotifications,
            )

            WizardStepCard(
                step = 2,
                title = "Display Over Other Apps",
                description = "Draws non-touchable MultiPV arrows, corner brackets, and the draggable HUD pill. An automated FLAG_SECURE probe detects whether your OS excludes overlays from capture or uses zero-strobing SurfaceControl sync.",
                icon = Icons.Rounded.Layers,
                granted = perms.overlayGranted,
                optional = false,
                actionLabel = if (perms.overlayGranted) "Connected" else "Grant",
                onAction = actions.onOpenOverlaySettings,
            )

            WizardStepCard(
                step = 3,
                title = "Battery Optimization Exemption",
                description = guidance.batteryOptimizationTip,
                icon = Icons.Rounded.BatteryChargingFull,
                granted = perms.batteryUnrestricted,
                optional = false,
                actionLabel = if (perms.batteryUnrestricted) "Unrestricted" else "Set Unrestricted",
                extraTip = guidance.backgroundResilienceTip,
                onAction = actions.onRequestBatteryExemption,
            )

            val a11yActionLabel = when {
                perms.accessibilityEnabled -> "Connected"
                perms.accessibilityEnabledInSettings -> "Enabled (binding…)"
                else -> "Open Accessibility"
            }
            val a11yDesc = if (!perms.accessibilityEnabled && perms.accessibilityEnabledInSettings) {
                "Enabled in Android Settings — waiting for OS bind. Overlay Mode works 100% WITHOUT Accessibility permission."
            } else {
                "Overlay Mode works 100% WITHOUT Accessibility permission. Enable only if you want automated move tapping & promotion slot picking (zero UI tree reading)."
            }
            WizardStepCard(
                step = 4,
                title = "Autoclick Accessibility (Optional)",
                description = a11yDesc,
                icon = Icons.Rounded.AccessibilityNew,
                granted = perms.accessibilityEnabled,
                bindingPending = !perms.accessibilityEnabled && perms.accessibilityEnabledInSettings,
                optional = true,
                actionLabel = a11yActionLabel,
                extraTip = guidance.restrictedSettingsTip,
                secondaryActionLabel = "App Info (⋮)",
                onSecondaryAction = actions.onOpenAppInfoSettings,
                onAction = actions.onOpenAccessibilitySettings,
            )

            if (state.oemGuidance.family == OemFamily.SAMSUNG ||
                state.previewOemFamily == OemFamily.SAMSUNG
            ) {
                SamsungOneUiSetupCard()
            }

            ColorOsAccessibilitySurvivalCard()

            WizardStepCard(
                step = 5,
                title = "MediaProjection Screen Capture",
                description = guidance.overlayAndGestureTip,
                icon = Icons.Rounded.ScreenShare,
                granted = perms.projectionActive,
                optional = false,
                actionLabel = if (perms.projectionActive) "Connected" else "Start Entire Screen Capture",
                onAction = actions.onRequestScreenCapture,
            )
        }
    }
}

@Composable
private fun OemGuidanceSelectorRow(
    detectedFamily: OemFamily,
    selectedFamily: OemFamily,
    onSelect: (OemFamily) -> Unit,
) {
    SegmentedPillControl(
        options = listOf(
            OemFamily.AOSP to "AOSP",
            OemFamily.SAMSUNG to "One UI",
            OemFamily.XIAOMI to "HyperOS",
            OemFamily.COLOR_OS to "ColorOS",
        ).map { (family, label) ->
            family to if (family == detectedFamily) "$label ·" else label
        },
        selected = selectedFamily,
        onSelect = onSelect,
        equalWidth = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun OemGuidanceCard(
    spec: OemGuidanceSpec,
    detectedFamily: OemFamily,
    modifier: Modifier = Modifier,
) {
    val c = AppTheme.colors
    val isDetected = spec.family == detectedFamily
    HairlineGroupCard(modifier = modifier) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = spec.skinName,
                    style = MaterialTheme.typography.titleMedium,
                    color = c.onBackground,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                )
                StatusPillBadge(
                    text = if (isDetected) "Detected" else "Reference",
                    tone = if (isDetected) PillTone.ACCENT else PillTone.NEUTRAL,
                    showDot = isDetected,
                )
            }
            Text(
                text = "• ${spec.batteryOptimizationTip}",
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
            Text(
                text = "• ${spec.restrictedSettingsTip}",
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun WizardStepCard(
    step: Int,
    title: String,
    description: String,
    icon: ImageVector,
    granted: Boolean,
    optional: Boolean,
    actionLabel: String,
    bindingPending: Boolean = false,
    extraTip: String? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: () -> Unit = {},
    onAction: () -> Unit,
) {
    val c = AppTheme.colors
    val tone = when {
        granted -> PillTone.POSITIVE
        bindingPending -> PillTone.WARNING
        optional -> PillTone.NEUTRAL
        else -> PillTone.WARNING
    }
    val statusText = when {
        granted -> "Connected"
        bindingPending -> "Binding…"
        optional -> "Optional"
        else -> "Action Needed"
    }

    Surface(
        color = c.surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(
            1.dp,
            if (granted) c.positiveBorder else c.outlineVariant,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = if (granted) Icons.Rounded.CheckCircle else icon,
                        contentDescription = null,
                        tint = if (granted) c.positive else c.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "$step. $title",
                        style = MaterialTheme.typography.titleMedium,
                        fontSize = 14.sp,
                        color = c.onBackground,
                    )
                }
                Spacer(Modifier.width(8.dp))
                StatusPillBadge(text = statusText, tone = tone)
            }

            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )

            if (!extraTip.isNullOrBlank()) {
                Surface(
                    color = c.pillTrack,
                    shape = RoundedCornerShape(9.dp),
                    border = BorderStroke(1.dp, c.outlineVariant),
                ) {
                    Text(
                        text = extraTip,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                        color = c.onSurfaceVariant,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val (btnBg, btnFg, btnBorder) = when {
                    granted -> Triple(c.positiveSoft, c.positive, BorderStroke(1.dp, c.positiveBorder))
                    bindingPending -> Triple(c.warningSoft, c.warning, BorderStroke(1.dp, c.warningBorder))
                    else -> Triple(c.primary, c.onPrimary, null)
                }
                Button(
                    onClick = onAction,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = btnBg,
                        contentColor = btnFg,
                    ),
                    border = btnBorder,
                    shape = RoundedCornerShape(9.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
                if (!secondaryActionLabel.isNullOrBlank()) {
                    OutlinedButton(
                        onClick = onSecondaryAction,
                        border = BorderStroke(1.dp, c.outlineVariant),
                        shape = RoundedCornerShape(9.dp),
                    ) {
                        Text(
                            text = secondaryActionLabel,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                            color = c.onBackground,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorOsAccessibilitySurvivalCard() {
    val c = AppTheme.colors
    HairlineGroupCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "ColorOS / OEM Accessibility Survival",
                style = MaterialTheme.typography.titleMedium,
                fontSize = 14.sp,
                color = c.onBackground,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
            )
            StatusPillBadge(
                text = "Keep Alive",
                tone = PillTone.WARNING,
                showDot = false,
            )
        }
        HairlineDivider()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "• If ColorOS/OxygenOS shows \"Abnormal device control\" or \"Turn off Accessibility\", open Phone Manager → Block suspicious app activities and disable or whitelist the app, then tap Keep it on on any one-time prompt.",
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
            Text(
                text = "• Always close the app using in-app Stop & Exit or HUD ✕ — avoid Android Force Stop, which resets Accessibility permissions.",
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SamsungOneUiSetupCard() {
    val c = AppTheme.colors
    HairlineGroupCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Samsung One UI Restricted Settings & ADB",
                style = MaterialTheme.typography.titleMedium,
                fontSize = 14.sp,
                color = c.onBackground,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
            )
            StatusPillBadge(
                text = "One UI",
                tone = PillTone.WARNING,
                showDot = false,
            )
        }
        HairlineDivider()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "• Before sideloading an APK on Samsung One UI, disable Settings → Security and privacy → Auto Blocker (or install via adb install).",
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
            Text(
                text = "• If Accessibility → Installed apps is greyed out (Restricted Settings), open App Info → ⋮ (top right) → Allow restricted settings first, or reinstall cleanly via adb install.",
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
            Text(
                text = "• Set App Info → Battery → Unrestricted and keep updates in-place (adb install -r, never Force Stop or uninstall) so Accessibility stays active.",
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFFF9F5D7, widthDp = 412, heightDp = 2150)
@Composable
fun OnboardingPreview() {
    val aosp = OemGuidanceProvider.guidanceFor(OemFamily.AOSP)
    val colorOs = OemGuidanceProvider.guidanceFor(OemFamily.COLOR_OS)
    ChessAnalyzerTheme(themeMode = AppThemeMode.LIGHT) {
        OnboardingWizardScreen(
            state = MainUiState(
                oemGuidance = aosp,
                previewOemFamily = OemFamily.AOSP,
                permissions = PermissionReadiness(
                    notificationsGranted = true,
                    overlayGranted = true,
                    batteryUnrestricted = false,
                    accessibilityEnabled = false,
                    projectionActive = false,
                ),
            ),
            actions = OnboardingActions(),
            previewSecondaryOem = colorOs,
        )
    }
}
