package com.chessscreenanalyzer.android.platform

import android.os.Build
import com.chessscreenanalyzer.android.core.model.OemFamily

data class OemGuidanceSpec(
    val family: OemFamily,
    val skinName: String,
    val batteryOptimizationTip: String,
    val backgroundResilienceTip: String,
    val restrictedSettingsTip: String,
    val overlayAndGestureTip: String,
)

/**
 * Surfaces optional, non-blocking OEM setup tips strictly from `Build.MANUFACTURER` / `Build.BRAND`
 * (never device model IDs or screen sizes). Defaults cleanly to Generic AOSP.
 */
object OemGuidanceProvider {

    fun detectOemFamily(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): OemFamily {
        val m = manufacturer.trim().lowercase()
        val b = brand.trim().lowercase()
        return when {
            m == "samsung" || b == "samsung" -> OemFamily.SAMSUNG
            m == "xiaomi" || b in setOf("xiaomi", "redmi", "poco") -> OemFamily.XIAOMI
            m in setOf("oppo", "oneplus", "realme") || b in setOf("oppo", "oneplus", "realme") ->
                OemFamily.COLOR_OS
            else -> OemFamily.AOSP
        }
    }

    fun currentGuidance(): OemGuidanceSpec = guidanceFor(detectOemFamily())

    fun guidanceFor(family: OemFamily): OemGuidanceSpec = when (family) {
        OemFamily.AOSP -> OemGuidanceSpec(
            family = OemFamily.AOSP,
            skinName = "Generic Android (AOSP)",
            batteryOptimizationTip =
                "Set Battery Usage to Unrestricted so Android preserves the MediaProjection and Stockfish foreground service during long games.",
            backgroundResilienceTip =
                "Keep the persistent capture notification active while playing; Android allows immediate pause or emergency stop from the notification shade.",
            restrictedSettingsTip =
                "Optional Autoclick Accessibility: on Android 13+, sideloaded APKs require App Info -> ⋮ -> Allow restricted settings (or install via session installer / ADB).",
            overlayAndGestureTip =
                "Select 'Entire screen' (not 'Single app') when starting screen capture so the floating HUD and board arrows remain visible over your chess app.",
        )

        OemFamily.SAMSUNG -> OemGuidanceSpec(
            family = OemFamily.SAMSUNG,
            skinName = "Samsung One UI",
            batteryOptimizationTip =
                "Open App Info -> Battery -> Unrestricted, and ensure this app is excluded from Sleeping / Deep Sleeping Apps in Device Care.",
            backgroundResilienceTip =
                "One UI may pause background engines after screen lock; locking the card in Recents and updating in-place without Force Stop keeps sessions and Accessibility intact.",
            restrictedSettingsTip =
                "Overlay Mode works 100% without Accessibility. If Autoclick Accessibility is greyed out after sideloading on One UI (Android 13-16), turn off Settings -> Security and privacy -> Auto Blocker (or install via adb install), then open App Info -> ⋮ (top right) -> Allow restricted settings.",
            overlayAndGestureTip =
                "Tap Start Entire screen capture (never Single app). If Samsung Edge Panels overlap the HUD pill, drag it to the opposite border or top margin; Tap-Tap mode avoids side edge gestures.",
        )

        OemFamily.XIAOMI -> OemGuidanceSpec(
            family = OemFamily.XIAOMI,
            skinName = "Xiaomi HyperOS / MIUI",
            batteryOptimizationTip =
                "Enable 'Autostart', set Battery Saver to 'No restrictions', and enable 'Display pop-up windows while running in the background' in App Info.",
            backgroundResilienceTip =
                "Pin the app in the Recent Apps switcher (pull down or long-press -> Lock) to prevent aggressive memory reclamation during long games.",
            restrictedSettingsTip =
                "HyperOS gates Accessibility on sideloaded APKs: check App Info -> ⋮ -> Allow restricted settings (or install via ADB/session installer).",
            overlayAndGestureTip =
                "Grant 'Display pop-up window' and 'Display over other apps', then choose 'Entire screen' on the MediaProjection prompt.",
        )

        OemFamily.COLOR_OS -> OemGuidanceSpec(
            family = OemFamily.COLOR_OS,
            skinName = "ColorOS / OxygenOS (OPPO · OnePlus · Realme)",
            batteryOptimizationTip =
                "Open App Info -> Battery usage -> enable 'Allow background activity' / 'Allow auto launch' so Athena does not terminate the capture service.",
            backgroundResilienceTip =
                "In Recent Apps, tap ⋮ on Chess Screen Analyzer -> Lock so background cleanup spares Stockfish and ONNX sessions while playing.",
            restrictedSettingsTip =
                "ColorOS 15/16 may hide 'Allow restricted settings' on direct APK installs. Overlay Mode works 100% without Accessibility; for Autoclick, install via ADB / session-based installer (SAI / Wireless Debugging) or check App Info -> ⋮.",
            overlayAndGestureTip =
                "On Android 14–16 MediaProjection, always pick 'Entire screen' rather than 'A single app'. Also disable edge-swipe interference by using Tap-Tap autoclick.",
        )
    }
}
