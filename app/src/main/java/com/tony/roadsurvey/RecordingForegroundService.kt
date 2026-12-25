package com.tony.roadsurvey

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps camera, GNSS, and high-rate IMU logging at foreground priority during
 * long drives so OxygenOS does not throttle sensors or kill background writes.
 */
class RecordingForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel()
        val notification = buildNotification(intent?.getStringExtra(EXTRA_SESSION_NAME) ?: "Active")
        val serviceType = buildServiceType(intent?.getBooleanExtra(EXTRA_WITH_MIC, false) == true)

        startForeground(NOTIFICATION_ID, notification, serviceType)
        acquireWakeLock()
        // Not sticky: if the process dies the recording is gone, and a restarted service would only pretend.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun buildServiceType(withMic: Boolean): Int {
        var types = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            val hasMic = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (withMic && hasMic) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            types = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        return types
    }

    private fun ensureChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Road Survey Recording",
                NotificationManager.IMPORTANCE_LOW
            )
            ch.description = "Active video, GNSS, and IMU survey logging"
            mgr.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(sessionName: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Road Survey Recording")
            .setContentText("Logging video + GNSS + IMU ($sessionName)")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RoadSurvey::RecordingLock").apply {
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "road_survey_recording"
        private const val NOTIFICATION_ID = 4201
        const val ACTION_START = "com.tony.roadsurvey.START"
        const val ACTION_STOP = "com.tony.roadsurvey.STOP"
        const val EXTRA_SESSION_NAME = "session_name"
        const val EXTRA_WITH_MIC = "with_mic"

        fun start(context: Context, sessionName: String, withMic: Boolean) {
            val i = Intent(context, RecordingForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SESSION_NAME, sessionName)
                putExtra(EXTRA_WITH_MIC, withMic)
            }
            ContextCompat.startForegroundService(context, i)
        }

        fun stop(context: Context) {
            val i = Intent(context, RecordingForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(i)
            } catch (_: IllegalStateException) { // not allowed from the background
                context.stopService(i)
            }
        }
    }
}
