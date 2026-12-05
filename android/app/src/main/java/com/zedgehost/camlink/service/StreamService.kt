package com.zedgehost.camlink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.zedgehost.camlink.CamLinkEngine
import com.zedgehost.camlink.MainActivity
import com.zedgehost.camlink.R

/**
 * Foreground service: keeps the CamLink process (and therefore the camera
 * and the TCP server) alive while the app is in the background or the
 * screen is off. The camera is bound to [CamLinkEngine]'s lifecycle, not
 * the Activity's, so streaming continues after the user leaves the app.
 * Stopping the stream from the UI stops this service.
 */
class StreamService : LifecycleService() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            CamLinkEngine.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        CamLinkEngine.start(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        CamLinkEngine.stop()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val stopIntent = Intent(this, StreamService::class.java).apply { action = ACTION_STOP }.let {
            PendingIntent.getService(this, 1, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.stream_notification_title))
            .setContentText(getString(R.string.stream_notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "CamLink streaming",
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Shows while the phone camera is streaming to the PC" }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_START = "com.zedgehost.camlink.START_STREAM"
        const val ACTION_STOP = "com.zedgehost.camlink.STOP_STREAM"
        private const val CHANNEL_ID = "camlink_stream"
        private const val NOTIFICATION_ID = 1
    }
}
