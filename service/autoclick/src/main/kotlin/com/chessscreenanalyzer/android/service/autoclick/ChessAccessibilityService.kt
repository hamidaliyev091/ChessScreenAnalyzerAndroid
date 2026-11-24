package com.chessscreenanalyzer.android.service.autoclick

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.chessscreenanalyzer.android.core.model.PromotionProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

/**
 * Process-local bridge exposing [ChessAccessibilityService] connection state,
 * foreground package tracking, inferred chess app promotion profile, and
 * gesture dispatch without leaking UI trees.
 */
object AccessibilityBridge {
    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _foregroundPackage = MutableStateFlow<String?>(null)
    val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

    private val _inferredAppProfile = MutableStateFlow<PromotionProfile?>(null)
    val inferredAppProfile: StateFlow<PromotionProfile?> = _inferredAppProfile.asStateFlow()

    private val appSwitchCallbacks = CopyOnWriteArrayList<(String?) -> Unit>()
    private val beforeDetachListeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    private var activeService: ChessAccessibilityService? = null

    private val browserPrefixes = listOf(
        "com.android.chrome",
        "com.chrome.",
        "com.brave.browser",
        "org.mozilla.",
        "com.sec.android.app.sbrowser",
        "com.opera.",
        "com.microsoft.emmx",
        "com.vivaldi.browser",
        "com.duckduckgo.mobile.android",
        "com.kiwibrowser.browser",
        "com.heytap.browser",
        "com.coloros.browser",
        "com.oplus.browser",
    )

    fun activeOverlayWindowManager(): WindowManager? = runCatching {
        activeService?.getSystemService(WindowManager::class.java)
    }.getOrNull()

    fun addBeforeDetachListener(listener: () -> Unit): AutoCloseable {
        beforeDetachListeners.add(listener)
        return AutoCloseable { beforeDetachListeners.remove(listener) }
    }

    internal fun attach(service: ChessAccessibilityService) {
        activeService = service
        _isConnected.value = true
        runCatching {
            android.util.Log.i("ChessScreenAnalyzer", "ChessAccessibilityService connected (trusted overlay active)")
        }
    }

    internal fun detach(service: ChessAccessibilityService) {
        if (activeService === service) {
            for (listener in beforeDetachListeners) {
                runCatching { listener() }
            }
            activeService = null
            _isConnected.value = false
            runCatching {
                android.util.Log.i("ChessScreenAnalyzer", "ChessAccessibilityService disconnected")
            }
        }
    }

    /**
     * Register a listener invoked whenever the user leaves the active chess app
     * (or switches between distinct chess apps). Returns an [AutoCloseable] handle to unregister.
     */
    fun notifyAppSwitch(onLeaveChessApp: (String?) -> Unit): AutoCloseable {
        appSwitchCallbacks.add(onLeaveChessApp)
        return AutoCloseable { appSwitchCallbacks.remove(onLeaveChessApp) }
    }

    fun inferProfile(packageName: String?): PromotionProfile? {
        val pkg = packageName?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            pkg.startsWith("org.lichess.mobileapp") || pkg.contains("lichess") -> PromotionProfile.LICHESS
            pkg == "com.chess" || pkg.startsWith("com.chess.") -> PromotionProfile.CHESSCOM
            else -> null
        }
    }

    fun isChessAppPackage(packageName: String?): Boolean = inferProfile(packageName) != null

    fun isBrowserPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return false
        return browserPrefixes.any { prefix ->
            pkg == prefix || pkg.startsWith(prefix)
        }
    }

    fun isTransientSystemPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return true
        return pkg == "android" ||
            pkg == "com.android.systemui" ||
            pkg == "com.oplus.uxdesign" ||
            pkg == "com.oplus.screenshot" ||
            pkg == "com.coloros.screenshot" ||
            pkg == "com.oneplus.screenshot" ||
            pkg == "com.miui.screenshot" ||
            pkg == "com.samsung.android.app.smartcapture" ||
            pkg == "com.google.android.markup" ||
            pkg.contains("screenshot") ||
            pkg.contains(".inputmethod.") ||
            pkg.contains("honeyboard")
    }

    /**
     * Update foreground package tracking from `TYPE_WINDOW_STATE_CHANGED` and notify
     * registered app-switch listeners if the user navigated away from a chess surface.
     */
    fun onForegroundPackageChanged(packageName: String?, ownPackageName: String? = null) {
        val cleanPkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (isTransientSystemPackage(cleanPkg)) return
        val prev = _foregroundPackage.value
        val prevWasChess = isChessAppPackage(prev)
        val prevWasBrowser = isBrowserPackage(prev)
        val newIsChess = isChessAppPackage(cleanPkg)
        val newIsBrowser = isBrowserPackage(cleanPkg)
        val newIsOwn = !ownPackageName.isNullOrBlank() &&
            cleanPkg.equals(ownPackageName, ignoreCase = true)

        _foregroundPackage.value = cleanPkg
        _inferredAppProfile.value = inferProfile(cleanPkg)

        val leftChessSurface = when {
            newIsChess -> prevWasChess && !prev.equals(cleanPkg, ignoreCase = true)
            newIsBrowser -> prevWasChess
            newIsOwn -> prevWasChess || prevWasBrowser
            else -> prev == null || !prev.equals(cleanPkg, ignoreCase = true)
        }

        if (leftChessSurface) {
            for (cb in appSwitchCallbacks) {
                cb(cleanPkg)
            }
        }
    }

    suspend fun dispatchGestureSuspend(
        path1: GestureStrokeSpec,
        path2: GestureStrokeSpec? = null,
    ): Boolean {
        val service = activeService
        if (service == null) {
            runCatching {
                android.util.Log.w("ChessScreenAnalyzer", "dispatchGesture skipped: ChessAccessibilityService not connected")
            }
            return false
        }
        return service.dispatchGestureSuspend(path1, path2)
    }

    internal fun resetForTests() {
        activeService = null
        _isConnected.value = false
        _foregroundPackage.value = null
        _inferredAppProfile.value = null
        appSwitchCallbacks.clear()
        beforeDetachListeners.clear()
    }
}

/**
 * Minimal-privilege [AccessibilityService] performing touch gesture dispatch only.
 * Window content inspection (`canRetrieveWindowContent`) is strictly disabled.
 */
class ChessAccessibilityService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())

    internal var gestureDispatchOverride:
        ((GestureDescription, GestureResultCallback, Handler?) -> Boolean)? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return
        }
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        AccessibilityBridge.onForegroundPackageChanged(pkg, ownPackageName = packageName)
    }

    override fun onInterrupt() {
        // No continuous feedback stream to interrupt.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        AccessibilityBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AccessibilityBridge.detach(this)
        super.onDestroy()
    }

    fun notifyAppSwitch(onLeaveChessApp: (String?) -> Unit): AutoCloseable =
        AccessibilityBridge.notifyAppSwitch(onLeaveChessApp)

    /**
     * Dispatch a one- or two-stroke gesture and suspend until Android invokes
     * [GestureResultCallback.onCompleted] or [GestureResultCallback.onCancelled].
     */
    suspend fun dispatchGestureSuspend(
        path1: GestureStrokeSpec,
        path2: GestureStrokeSpec? = null,
    ): Boolean {
        val summary = if (path2 != null) {
            "${formatStroke(path1)}, ${formatStroke(path2)}"
        } else {
            formatStroke(path1)
        }
        val gesture = try {
            GestureDescription.Builder().apply {
                addStroke(path1.toStrokeDescription())
                if (path2 != null) {
                    addStroke(path2.toStrokeDescription())
                }
            }.build()
        } catch (e: IllegalArgumentException) {
            runCatching {
                android.util.Log.w("ChessScreenAnalyzer", "dispatchGesture invalid stroke ($summary): ${e.message}")
            }
            return false
        }

        return suspendCancellableCoroutine { cont ->
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    runCatching {
                        android.util.Log.d("ChessScreenAnalyzer", "dispatchGesture onCompleted ($summary)")
                    }
                    if (cont.isActive) {
                        cont.resume(true)
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    runCatching {
                        android.util.Log.w("ChessScreenAnalyzer", "dispatchGesture onCancelled ($summary)")
                    }
                    if (cont.isActive) {
                        cont.resume(false)
                    }
                }
            }

            val dispatchRunnable = Runnable {
                if (cont.isActive) {
                    runCatching {
                        android.util.Log.d("ChessScreenAnalyzer", "dispatchGesture sending ($summary)")
                    }
                    val dispatched = try {
                        val invoker = gestureDispatchOverride
                        if (invoker != null) {
                            invoker(gesture, callback, mainHandler)
                        } else {
                            dispatchGesture(gesture, callback, mainHandler)
                        }
                    } catch (t: Throwable) {
                        runCatching {
                            android.util.Log.w("ChessScreenAnalyzer", "dispatchGesture threw ($summary): ${t.message}")
                        }
                        false
                    }
                    if (!dispatched && cont.isActive) {
                        runCatching {
                            android.util.Log.w("ChessScreenAnalyzer", "dispatchGesture rejected by OS ($summary)")
                        }
                        cont.resume(false)
                    }
                }
            }
            cont.invokeOnCancellation {
                mainHandler.removeCallbacks(dispatchRunnable)
            }

            if (Looper.myLooper() == Looper.getMainLooper()) {
                dispatchRunnable.run()
            } else if (!mainHandler.post(dispatchRunnable) && cont.isActive) {
                cont.resume(false)
            }
        }
    }

    private fun formatStroke(spec: GestureStrokeSpec): String =
        "(${spec.startX.toInt()},${spec.startY.toInt()})->(${spec.endX.toInt()},${spec.endY.toInt()})/${spec.durationMs}ms"
}
