package com.chessscreenanalyzer.android.service.autoclick

import android.accessibilityservice.GestureDescription
import android.graphics.Path

/**
 * Pure Kotlin specification of an Android accessibility touch stroke.
 * Converts cleanly into [GestureDescription.StrokeDescription] on device while
 * staying inspectable in pure JVM / Robolectric unit tests.
 */
data class GestureStrokeSpec(
    val startX: Float,
    val startY: Float,
    val endX: Float = startX,
    val endY: Float = startY,
    val controlX: Float? = null,
    val controlY: Float? = null,
    val startTimeMs: Long = 0L,
    val durationMs: Long = DEFAULT_TAP_DURATION_MS,
) {
    val isTap: Boolean
        get() = controlX == null && controlY == null && startX == endX && startY == endY

    val isCurvedDrag: Boolean
        get() = controlX != null && controlY != null

    /**
     * Build a single-contour [Path] with non-negative bounds matching [GestureDescription.StrokeDescription] constraints.
     */
    fun toPath(): Path = Path().apply {
        val sx = startX.coerceAtLeast(0f)
        val sy = startY.coerceAtLeast(0f)
        val ex = endX.coerceAtLeast(0f)
        val ey = endY.coerceAtLeast(0f)
        moveTo(sx, sy)
        if (controlX != null && controlY != null) {
            quadTo(controlX.coerceAtLeast(0f), controlY.coerceAtLeast(0f), ex, ey)
        } else {
            lineTo(ex, ey)
        }
    }

    fun toStrokeDescription(): GestureDescription.StrokeDescription =
        GestureDescription.StrokeDescription(
            toPath(),
            startTimeMs.coerceAtLeast(0L),
            durationMs.coerceAtLeast(1L),
        )

    companion object {
        const val DEFAULT_TAP_DURATION_MS: Long = 50L
    }
}

/** Injectable gesture dispatch abstraction backed by [ChessAccessibilityService] in production. */
fun interface GestureDispatcher {
    suspend fun dispatch(path1: GestureStrokeSpec, path2: GestureStrokeSpec?): Boolean
}

suspend fun GestureDispatcher.dispatch(path1: GestureStrokeSpec): Boolean = dispatch(path1, null)
