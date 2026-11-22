package com.chessscreenanalyzer.android.service.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.chessscreenanalyzer.android.core.controller.AnalysisStateMachine
import com.chessscreenanalyzer.android.core.controller.OverlayController

/**
 * Shared registry bridging [CaptureForegroundService] with the app-scoped [ScreenCapturePipeline]
 * and [AnalysisStateMachine] without cyclic module dependencies.
 */
object CaptureServiceRegistry {
    @Volatile
    var pipeline: ScreenCapturePipeline? = null

    @Volatile
    var stateMachine: AnalysisStateMachine? = null

    @Volatile
    var overlayController: OverlayController? = null

    @Volatile
    var notificationSmallIconRes: Int = android.R.drawable.ic_menu_camera

    @Volatile
    var contentLaunchIntentFactory: ((Context) -> PendingIntent?)? = null

    fun getOrCreatePipeline(context: Context): ScreenCapturePipeline {
        val existing = pipeline
        if (existing != null) {
            existing.attachStateMachine(stateMachine)
            existing.attachOverlayController(overlayController)
            return existing
        }
        return synchronized(this) {
            pipeline ?: ScreenCapturePipeline(context.applicationContext).also {
                it.attachStateMachine(stateMachine)
                it.attachOverlayController(overlayController)
                pipeline = it
            }
        }
    }
}

/**
 * Android foreground service (`foregroundServiceType="mediaProjection"`, `START_NOT_STICKY`)
 * holding the active MediaProjection token and exposing persistent Pause/Resume & Emergency Stop actions.
 *
 * CRITICAL INVARIANT: Calls `startForeground(NOTIF_ID, notif, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)`
 * unconditionally in `onStartCommand` **before** `mediaProjectionManager.getMediaProjection()`.
 */
class CaptureForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): CaptureForegroundService = this@CaptureForegroundService
    }

    private val binder = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()

        val stateMachine = CaptureServiceRegistry.stateMachine
        val isPaused = stateMachine?.telemetry?.value?.paused == true
        // Must ALWAYS invoke startForeground BEFORE getMediaProjection or stopSelf!
        startForeground(
            NOTIFICATION_ID,
            buildNotification(isPaused = isPaused),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )

        when (intent?.action) {
            ACTION_TOGGLE_PAUSE -> {
                stateMachine?.togglePause()
                val nextPaused = !(isPaused)
                updateNotification(isPaused = nextPaused)
            }

            ACTION_EMERGENCY_STOP -> {
                stateMachine?.emergencyAbort()
                CaptureServiceRegistry.pipeline?.stopCapture(notifyStateMachine = false)
                stopSelfCleanly()
            }

            ACTION_STOP_CAPTURE -> {
                CaptureServiceRegistry.pipeline?.stopCapture(notifyStateMachine = false)
                stopSelfCleanly()
            }

            ACTION_START_CAPTURE, null -> {
                val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    ?: Activity.RESULT_CANCELED
                val data = intent?.let {
                    IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java)
                }

                if (resultCode != Activity.RESULT_OK || data == null) {
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }

                val mgr = getSystemService(MediaProjectionManager::class.java)
                val projection = runCatching {
                    mgr?.getMediaProjection(resultCode, data)
                }.getOrNull()

                if (projection == null) {
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }

                val pipeline = CaptureServiceRegistry.getOrCreatePipeline(this)
                pipeline.startProjection(projection) {
                    stopSelfCleanly()
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        CaptureServiceRegistry.pipeline?.stopCapture(notifyStateMachine = false)
        super.onDestroy()
    }

    fun updateNotification(isPaused: Boolean) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(isPaused = isPaused))
    }

    internal fun buildNotification(isPaused: Boolean): Notification {
        val toggleActionIntent = PendingIntent.getService(
            this,
            REQ_TOGGLE_PAUSE,
            Intent(this, CaptureForegroundService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopActionIntent = PendingIntent.getService(
            this,
            REQ_EMERGENCY_STOP,
            Intent(this, CaptureForegroundService::class.java).setAction(ACTION_EMERGENCY_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val pauseLabel = if (isPaused) "Resume" else "Pause"
        val statusText = if (isPaused) "Analysis paused" else "Analyzing chess screen"

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(CaptureServiceRegistry.notificationSmallIconRes)
            .setContentTitle("Chess Screen Analyzer")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, pauseLabel, toggleActionIntent)
            .addAction(0, "Emergency Stop", stopActionIntent)

        CaptureServiceRegistry.contentLaunchIntentFactory?.invoke(this)?.let { launchPi ->
            builder.setContentIntent(launchPi)
        }

        return builder.build()
    }

    private fun stopSelfCleanly() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Screen Capture & Analysis",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps live chess board screen capture running safely."
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "chess_analyzer_capture"
        const val NOTIFICATION_ID = 4101

        const val ACTION_START_CAPTURE = "com.chessscreenanalyzer.android.action.START_CAPTURE"
        const val ACTION_STOP_CAPTURE = "com.chessscreenanalyzer.android.action.STOP_CAPTURE"
        const val ACTION_TOGGLE_PAUSE = "com.chessscreenanalyzer.android.action.TOGGLE_PAUSE"
        const val ACTION_EMERGENCY_STOP = "com.chessscreenanalyzer.android.action.EMERGENCY_STOP"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val REQ_TOGGLE_PAUSE = 101
        private const val REQ_EMERGENCY_STOP = 102

        fun createStartIntent(
            context: Context,
            resultCode: Int,
            data: Intent,
        ): Intent = Intent(context, CaptureForegroundService::class.java).apply {
            action = ACTION_START_CAPTURE
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, data)
        }

        fun createStopIntent(context: Context): Intent =
            Intent(context, CaptureForegroundService::class.java).setAction(ACTION_STOP_CAPTURE)

        fun createTogglePauseIntent(context: Context): Intent =
            Intent(context, CaptureForegroundService::class.java).setAction(ACTION_TOGGLE_PAUSE)

        fun createEmergencyStopIntent(context: Context): Intent =
            Intent(context, CaptureForegroundService::class.java).setAction(ACTION_EMERGENCY_STOP)
    }
}
