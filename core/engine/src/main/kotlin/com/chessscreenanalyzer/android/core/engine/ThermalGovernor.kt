package com.chessscreenanalyzer.android.core.engine

import android.content.Context
import android.os.PowerManager
import com.chessscreenanalyzer.android.core.model.ChessConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

/**
 * Platform thermal severity levels matching Android `PowerManager.THERMAL_STATUS_*`
 * integer codes (`0..6`) without referencing non-constant framework fields in JVM tests.
 */
enum class ThermalLevel(val androidCode: Int, val label: String) {
    NONE(0, "NONE"),
    LIGHT(1, "LIGHT"),
    MODERATE(2, "MODERATE"),
    SEVERE(3, "SEVERE"),
    CRITICAL(4, "CRITICAL"),
    EMERGENCY(5, "EMERGENCY"),
    SHUTDOWN(6, "SHUTDOWN"),
    ;

    val isSevereOrWorse: Boolean
        get() = androidCode >= SEVERE.androidCode

    val isCriticalOrWorse: Boolean
        get() = androidCode >= CRITICAL.androidCode

    companion object {
        fun fromAndroidCode(code: Int): ThermalLevel = when {
            code <= 0 -> NONE
            code == 1 -> LIGHT
            code == 2 -> MODERATE
            code == 3 -> SEVERE
            code == 4 -> CRITICAL
            code == 5 -> EMERGENCY
            else -> SHUTDOWN
        }
    }
}

/** Effective Stockfish search budget derived from user [ChessConfig], CPU cores, and device thermals. */
data class ThermalBudget(
    val level: ThermalLevel,
    val threads: Int,
    val analysisTimeMs: Long,
    val maxDepth: Int,
    val shouldPause: Boolean,
    val warning: String? = null,
    val availableCores: Int = 1,
)

/**
 * Governs Stockfish thread/time/depth budgets dynamically from runtime CPU topology and
 * Android `PowerManager` thermal callbacks (API 29+). Never hardcodes device names.
 */
class ThermalGovernor(
    private val context: Context? = null,
    private val availableCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
) {
    private val log = Logger.getLogger("ThermalGovernor")

    val defaultThreads: Int = defaultThreads(availableCores)
    val maxThreadsCap: Int = maxAllowedThreads(availableCores)

    private val _thermalLevel = MutableStateFlow(ThermalLevel.NONE)
    val thermalLevel: StateFlow<ThermalLevel> = _thermalLevel.asStateFlow()

    private val _lastWarning = MutableStateFlow<String?>(null)
    val lastWarning: StateFlow<String?> = _lastWarning.asStateFlow()

    private val started = AtomicBoolean(false)
    private var registeredPowerManager: PowerManager? = null
    private var registeredListener: PowerManager.OnThermalStatusChangedListener? = null

    /** Returns universal mobile defaults scaled to runtime CPU core count. */
    fun defaultConfig(base: ChessConfig = ChessConfig()): ChessConfig = base.copy(
        threads = defaultThreads,
        hashMb = DEFAULT_HASH_MB,
        analysisTimeMs = DEFAULT_ANALYSIS_TIME_MS,
        analysisDepth = DEFAULT_ANALYSIS_DEPTH,
    )

    /** Begins listening to `PowerManager.addThermalStatusListener` on Android API 29+. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        val appCtx = context?.applicationContext ?: context ?: return
        try {
            val pm = appCtx.getSystemService(PowerManager::class.java) ?: return
            updateThermalCode(pm.currentThermalStatus)
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                updateThermalCode(status)
            }
            pm.addThermalStatusListener(appCtx.mainExecutor, listener)
            registeredPowerManager = pm
            registeredListener = listener
        } catch (t: Throwable) {
            log.warning("Unable to register PowerManager thermal listener: ${t.message}")
        }
    }

    /** Stops listening to platform thermal callbacks. */
    fun stop() {
        if (!started.compareAndSet(true, false)) return
        val pm = registeredPowerManager
        val listener = registeredListener
        registeredPowerManager = null
        registeredListener = null
        if (pm != null && listener != null) {
            try {
                pm.removeThermalStatusListener(listener)
            } catch (t: Throwable) {
                log.warning("Unable to remove PowerManager thermal listener: ${t.message}")
            }
        }
    }

    fun updateThermalCode(statusCode: Int) {
        updateThermalLevel(ThermalLevel.fromAndroidCode(statusCode))
    }

    fun updateThermalLevel(level: ThermalLevel) {
        _thermalLevel.value = level
        _lastWarning.value = warningFor(level, defaultThreads, DEFAULT_ANALYSIS_TIME_MS, DEFAULT_ANALYSIS_DEPTH)
    }

    /** Computes the active search budget for [config] under [level] (defaults to live status). */
    fun budgetFor(
        config: ChessConfig,
        level: ThermalLevel = _thermalLevel.value,
    ): ThermalBudget {
        val safeCores = availableCores.coerceAtLeast(1)
        val cap = maxAllowedThreads(safeCores)
        val cfgThreads = config.threads.coerceIn(1, cap)
        val cfgTimeMs = if (config.analysisTimeMs > 0L) config.analysisTimeMs else DEFAULT_ANALYSIS_TIME_MS
        val cfgDepth = config.analysisDepth.coerceAtLeast(0)

        return when (level) {
            ThermalLevel.NONE, ThermalLevel.LIGHT -> ThermalBudget(
                level = level,
                threads = cfgThreads,
                analysisTimeMs = cfgTimeMs,
                maxDepth = cfgDepth,
                shouldPause = false,
                warning = null,
                availableCores = safeCores,
            )

            ThermalLevel.MODERATE -> {
                val effThreads = minOf(2, cfgThreads).coerceAtLeast(1)
                val effTime = minOf(cfgTimeMs, MODERATE_TIME_CAP_MS)
                ThermalBudget(
                    level = level,
                    threads = effThreads,
                    analysisTimeMs = effTime,
                    maxDepth = cfgDepth,
                    shouldPause = false,
                    warning = "Thermal moderate: threads capped at $effThreads, budget ${effTime}ms",
                    availableCores = safeCores,
                )
            }

            ThermalLevel.SEVERE -> {
                val effTime = minOf(cfgTimeMs, SEVERE_TIME_CAP_MS)
                val effDepth = if (cfgDepth > 0) minOf(cfgDepth, SEVERE_DEPTH_CAP) else SEVERE_DEPTH_CAP
                ThermalBudget(
                    level = level,
                    threads = 1,
                    analysisTimeMs = effTime,
                    maxDepth = effDepth,
                    shouldPause = false,
                    warning = "Thermal severe: throttled to 1 thread, depth<=$effDepth, ${effTime}ms",
                    availableCores = safeCores,
                )
            }

            ThermalLevel.CRITICAL, ThermalLevel.EMERGENCY, ThermalLevel.SHUTDOWN -> {
                val effTime = minOf(cfgTimeMs, SEVERE_TIME_CAP_MS)
                val effDepth = if (cfgDepth > 0) minOf(cfgDepth, SEVERE_DEPTH_CAP) else SEVERE_DEPTH_CAP
                ThermalBudget(
                    level = level,
                    threads = 1,
                    analysisTimeMs = effTime,
                    maxDepth = effDepth,
                    shouldPause = true,
                    warning = "Thermal ${level.label.lowercase()}: pausing/throttling engine to cool device",
                    availableCores = safeCores,
                )
            }
        }
    }

    private fun warningFor(
        level: ThermalLevel,
        threads: Int,
        timeMs: Long,
        depth: Int,
    ): String? = when (level) {
        ThermalLevel.NONE, ThermalLevel.LIGHT -> null
        ThermalLevel.MODERATE -> "Thermal moderate: threads capped at ${minOf(2, threads)}, budget ${minOf(timeMs, MODERATE_TIME_CAP_MS)}ms"
        ThermalLevel.SEVERE -> "Thermal severe: throttled to 1 thread, depth<=${minOf(depth, SEVERE_DEPTH_CAP)}, ${minOf(timeMs, SEVERE_TIME_CAP_MS)}ms"
        ThermalLevel.CRITICAL, ThermalLevel.EMERGENCY, ThermalLevel.SHUTDOWN ->
            "Thermal ${level.label.lowercase()}: pausing/throttling engine to cool device"
    }

    companion object {
        const val DEFAULT_HASH_MB = 64
        const val DEFAULT_ANALYSIS_TIME_MS = 800L
        const val DEFAULT_ANALYSIS_DEPTH = 16
        const val MODERATE_TIME_CAP_MS = 600L
        const val SEVERE_TIME_CAP_MS = 400L
        const val SEVERE_DEPTH_CAP = 12

        fun defaultThreads(cores: Int = Runtime.getRuntime().availableProcessors()): Int {
            val safeCores = cores.coerceAtLeast(1)
            return minOf(2, maxOf(1, safeCores / 4))
        }

        fun maxAllowedThreads(cores: Int = Runtime.getRuntime().availableProcessors()): Int {
            val safeCores = cores.coerceAtLeast(1)
            return minOf(4, maxOf(2, safeCores / 2))
        }
    }
}
