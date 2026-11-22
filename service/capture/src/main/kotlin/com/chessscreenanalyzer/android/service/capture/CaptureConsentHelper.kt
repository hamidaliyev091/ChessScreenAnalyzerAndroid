package com.chessscreenanalyzer.android.service.capture

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build

/**
 * Builds the system MediaProjection screen-capture consent [Intent].
 * Requests full default-display capture via `MediaProjectionConfig.createConfigForDefaultDisplay()`
 * on Android 14+ (API 34+) to discourage Single-App selection.
 */
object CaptureConsentHelper {
    fun createScreenCaptureIntent(context: Context): Intent {
        val mgr = context.getSystemService(MediaProjectionManager::class.java)
            ?: throw IllegalStateException("MediaProjectionManager unavailable")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val config = MediaProjectionConfig.createConfigForDefaultDisplay()
            mgr.createScreenCaptureIntent(config)
        } else {
            mgr.createScreenCaptureIntent()
        }
    }
}
