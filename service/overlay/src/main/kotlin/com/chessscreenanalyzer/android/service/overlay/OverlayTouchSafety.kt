package com.chessscreenanalyzer.android.service.overlay

import android.content.Context
import android.hardware.input.InputManager
import android.os.Build
import android.view.WindowManager
import kotlin.math.abs

/**
 * Enforces Android 12+ (API 31+) `BLOCK_UNTRUSTED_TOUCHES` opacity limits on pass-through
 * (`FLAG_NOT_TOUCHABLE`) `TYPE_APPLICATION_OVERLAY` windows so `InputDispatcher` never drops
 * underlying screen touches or displays the untrusted-touch warning toast.
 */
object OverlayTouchSafety {
    const val DEFAULT_MAX_OPACITY: Float = 0.80f
    const val SAFETY_MARGIN: Float = 0.02f
    const val DEFAULT_PASSTHROUGH_ALPHA: Float = 0.78f
    const val MIN_PASSTHROUGH_ALPHA: Float = 0.10f

    fun readMaximumObscuringOpacityForTouch(context: Context): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return DEFAULT_MAX_OPACITY
        }
        val reported = runCatching {
            context.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch
        }.getOrNull()
        return if (reported == null || reported.isNaN() || reported <= 0f) {
            DEFAULT_MAX_OPACITY
        } else {
            reported
        }
    }

    fun clampPassthroughAlpha(
        maxSystemOpacity: Float,
        requestedAlpha: Float = DEFAULT_PASSTHROUGH_ALPHA,
    ): Float {
        val effectiveMax = if (maxSystemOpacity.isNaN() || maxSystemOpacity <= 0f) {
            DEFAULT_MAX_OPACITY
        } else {
            maxSystemOpacity
        }
        val safeCeiling = (effectiveMax - SAFETY_MARGIN)
            .coerceIn(MIN_PASSTHROUGH_ALPHA, DEFAULT_PASSTHROUGH_ALPHA)
        val effectiveRequest = if (requestedAlpha.isNaN()) {
            DEFAULT_PASSTHROUGH_ALPHA
        } else {
            requestedAlpha
        }
        return effectiveRequest.coerceIn(MIN_PASSTHROUGH_ALPHA, safeCeiling)
    }

    fun safePassthroughAlpha(
        context: Context,
        requestedAlpha: Float = DEFAULT_PASSTHROUGH_ALPHA,
    ): Float {
        return clampPassthroughAlpha(
            maxSystemOpacity = readMaximumObscuringOpacityForTouch(context),
            requestedAlpha = requestedAlpha,
        )
    }

    fun enforceIfPassthrough(
        context: Context,
        params: WindowManager.LayoutParams,
        requestedAlpha: Float = DEFAULT_PASSTHROUGH_ALPHA,
    ): Boolean {
        if (params.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
            return false
        }
        val isPassthrough = (params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
        if (!isPassthrough) return false
        val safeAlpha = safePassthroughAlpha(context, requestedAlpha)
        val changed = abs(params.alpha - safeAlpha) > 0.0001f
        params.alpha = safeAlpha
        return changed
    }
}
