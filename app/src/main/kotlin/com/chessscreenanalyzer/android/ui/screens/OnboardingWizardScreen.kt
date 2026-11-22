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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chessscreenanalyzer.android.core.model.OemFamily
import com.chessscreenanalyzer.android.platform.OemGuidanceProvider
import com.chessscreenanalyzer.android.platform.OemGuidanceSpec
import com.chessscreenanalyzer.android.ui.components.PillTone
import com.chessscreenanalyzer.android.ui.components.StatusPillBadge
import com.chessscreenanalyzer.android.ui.state.MainUiState
import com.chessscreenanalyzer.android.ui.state.PermissionReadiness
import com.chessscreenanalyzer.android.ui.theme.MatteObsidianColors
import com.chessscreenanalyzer.android.ui.theme.MatteObsidianTheme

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
    val scroll = rememberScrollState()
    val perms = state.permissions
    val guidance = OemGuidanceProvider.guidanceFor(state.previewOemFamily)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MatteObsidianColors.VoidBg)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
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
                    text = "SETUP & RESILIENCE",
                    color = MatteObsidianColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    letterSpacing = 0.8.sp,
                )
            }
            StatusPillBadge(
                text = if (perms.coreOverlayReady) "Ready" else "5-Step Guide",
                tone = if (perms.coreOverlayReady) PillTone.EMERALD else PillTone.SKY,
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(10.dp),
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
                actionLabel = if (perms.notificationsGranted) "Granted" else "Allow Notifications",
                onAction = actions.onRequestNotifications,
            )

            WizardStepCard(
                step = 2,
                title = "Display Over Other Apps",
                description = "Draws non-touchable MultiPV arrows, corner brackets, and the draggable HUD pill. An automated FLAG_SECURE probe detects whether your OS excludes overlays from capture or uses zero-strobing SurfaceControl sync.",
                icon = Icons.Rounded.Layers,
                granted = perms.overlayGranted,
                optional = false,
                actionLabel = if (perms.overlayGranted) "Granted" else "Open Overlay Settings",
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

            val a11yGranted = perms.accessibilityEnabled || perms.accessibilityEnabledInSettings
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
                granted = a11yGranted,
                optional = true,
                actionLabel = a11yActionLabel,
                extraTip = guidance.restrictedSettingsTip,
                secondaryActionLabel = "App Info (⋮)",
                onSecondaryAction = actions.onOpenAppInfoSettings,
                onAction = actions.onOpenAccessibilitySettings,
            )

            ColorOsAccessibilitySurvivalCard()

            WizardStepCard(
                step = 5,
                title = "MediaProjection Screen Capture",
                description = guidance.overlayAndGestureTip,
                icon = Icons.Rounded.ScreenShare,
                granted = perms.projectionActive,
                optional = false,
                actionLabel = if (perms.projectionActive) "Capture Active" else "Start Entire Screen Capture",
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
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(
            OemFamily.AOSP to "AOSP",
            OemFamily.SAMSUNG to "One UI",
            OemFamily.XIAOMI to "HyperOS",
            OemFamily.COLOR_OS to "ColorOS",
        ).forEach { (family, label) ->
            val selected = family == selectedFamily
            val detectedTag = if (family == detectedFamily) " *" else ""
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clickable { onSelect(family) },
                color = if (selected) MatteObsidianColors.SkyDeep else MatteObsidianColors.CardSurface,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(
                    1.dp,
                    if (selected) MatteObsidianColors.Sky else MatteObsidianColors.SubtleBorder,
                ),
            ) {
                Text(
                    text = "$label$detectedTag",
                    color = if (selected) Color(0xFF7DD3FC) else MatteObsidianColors.TextSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(vertical = 7.dp, horizontal = 6.dp),
                )
            }
        }
    }
}

@Composable
fun OemGuidanceCard(
    spec: OemGuidanceSpec,
    detectedFamily: OemFamily,
    modifier: Modifier = Modifier,
) {
    val isDetected = spec.family == detectedFamily
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MatteObsidianColors.CardSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            1.dp,
            if (isDetected) MatteObsidianColors.Sky else MatteObsidianColors.SubtleBorder,
        ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = spec.skinName,
                    color = MatteObsidianColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                )
                StatusPillBadge(
                    text = if (isDetected) "Detected" else "Reference",
                    tone = if (isDetected) PillTone.SKY else PillTone.NEUTRAL,
                    showDot = isDetected,
                )
            }
            Text(
                text = "• ${spec.batteryOptimizationTip}",
                color = MatteObsidianColors.TextSecondary,
                fontSize = 11.5.sp,
            )
            Text(
                text = "• ${spec.restrictedSettingsTip}",
                color = MatteObsidianColors.TextSecondary,
                fontSize = 11.5.sp,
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
    extraTip: String? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: () -> Unit = {},
    onAction: () -> Unit,
) {
    val tone = when {
        granted -> PillTone.EMERALD
        optional -> PillTone.NEUTRAL
        else -> PillTone.AMBER
    }
    val statusText = when {
        granted -> "Granted"
        optional -> "Optional"
        else -> "Action Needed"
    }

    Surface(
        color = MatteObsidianColors.CardSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            1.dp,
            if (granted) MatteObsidianColors.Emerald.copy(alpha = 0.55f) else MatteObsidianColors.SubtleBorder,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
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
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = if (granted) Icons.Rounded.CheckCircle else icon,
                        contentDescription = null,
                        tint = if (granted) MatteObsidianColors.Emerald else MatteObsidianColors.Sky,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "$step. $title",
                        color = MatteObsidianColors.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                    )
                }
                StatusPillBadge(text = statusText, tone = tone)
            }

            Text(
                text = description,
                color = MatteObsidianColors.TextSecondary,
                fontSize = 11.5.sp,
            )

            if (!extraTip.isNullOrBlank()) {
                Surface(
                    color = Color(0xFF0F131A),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, MatteObsidianColors.PillInput),
                ) {
                    Text(
                        text = extraTip,
                        color = MatteObsidianColors.TextSecondary,
                        fontFamily = FontFamily.Default,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onAction,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (granted) MatteObsidianColors.EmeraldDeep else MatteObsidianColors.Emerald,
                        contentColor = if (granted) Color(0xFF34D399) else Color(0xFF041C13),
                    ),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(actionLabel, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                if (!secondaryActionLabel.isNullOrBlank()) {
                    OutlinedButton(
                        onClick = onSecondaryAction,
                        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(secondaryActionLabel, color = MatteObsidianColors.TextPrimary, fontSize = 11.5.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorOsAccessibilitySurvivalCard() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MatteObsidianColors.CardSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MatteObsidianColors.SubtleBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "ColorOS / OEM Accessibility Survival",
                    color = MatteObsidianColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.5.sp,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                )
                StatusPillBadge(
                    text = "Keep Alive",
                    tone = PillTone.AMBER,
                    showDot = false,
                )
            }
            Text(
                text = "• If ColorOS/OxygenOS shows \"Abnormal device control\" or \"Turn off Accessibility\", open Phone Manager → Block suspicious app activities and disable or whitelist the app, then tap Keep it on on any one-time prompt.",
                color = MatteObsidianColors.TextSecondary,
                fontSize = 11.5.sp,
            )
            Text(
                text = "• Always close the app using in-app Stop & Exit or HUD ✕ — avoid Android Force Stop, which resets Accessibility permissions.",
                color = MatteObsidianColors.TextSecondary,
                fontSize = 11.5.sp,
            )
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D11, widthDp = 412, heightDp = 2150)
@Composable
fun OnboardingPreview() {
    val aosp = OemGuidanceProvider.guidanceFor(OemFamily.AOSP)
    val colorOs = OemGuidanceProvider.guidanceFor(OemFamily.COLOR_OS)
    MatteObsidianTheme {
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
