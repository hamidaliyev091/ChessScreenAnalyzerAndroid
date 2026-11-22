package com.chessscreenanalyzer.android.service.autoclick

import android.content.ComponentName
import android.content.Context
import android.provider.Settings

enum class AccessibilityServiceState {
    DISABLED,
    ENABLED_WAITING_BIND,
    CONNECTED,
}

/**
 * Checks `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` using normalized component names
 * (matching both `pkg/pkg.ClassName` and `pkg/.ClassName` forms) so the UI distinguishes
 * "Disabled in Settings" from "Enabled in Settings (waiting for OS bind)".
 */
object AccessibilityStatusHelper {

    fun isComponentEnabledInSetting(
        enabledServicesValue: String?,
        packageName: String,
        serviceClassName: String,
    ): Boolean {
        if (enabledServicesValue.isNullOrBlank() || packageName.isBlank() || serviceClassName.isBlank()) {
            return false
        }
        val fqcn = if (serviceClassName.startsWith(".")) {
            packageName + serviceClassName
        } else {
            serviceClassName
        }
        val shortClass = if (fqcn.startsWith("$packageName.")) {
            fqcn.removePrefix(packageName)
        } else {
            fqcn
        }
        val expectedFull = "$packageName/$fqcn"
        val expectedShort = "$packageName/$shortClass"

        for (rawEntry in enabledServicesValue.split(':')) {
            val entry = rawEntry.trim()
            if (entry.isEmpty()) continue
            if (entry.equals(expectedFull, ignoreCase = true) ||
                entry.equals(expectedShort, ignoreCase = true)
            ) {
                return true
            }
            val parsed = runCatching { ComponentName.unflattenFromString(entry) }.getOrNull()
            if (parsed != null &&
                parsed.packageName.equals(packageName, ignoreCase = true) &&
                parsed.className.equals(fqcn, ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val enabledFlag = Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED,
            0,
        )
        if (enabledFlag == 0) return false
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        return isComponentEnabledInSetting(
            enabledServicesValue = enabledServices,
            packageName = context.packageName,
            serviceClassName = ChessAccessibilityService::class.java.name,
        )
    }

    fun getServiceState(context: Context): AccessibilityServiceState {
        if (AccessibilityBridge.isConnected.value) {
            return AccessibilityServiceState.CONNECTED
        }
        return if (isAccessibilityServiceEnabled(context)) {
            AccessibilityServiceState.ENABLED_WAITING_BIND
        } else {
            AccessibilityServiceState.DISABLED
        }
    }
}
