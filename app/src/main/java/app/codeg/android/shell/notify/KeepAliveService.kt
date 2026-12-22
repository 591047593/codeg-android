package app.codeg.android.shell.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import app.codeg.android.MainActivity
import app.codeg.android.R

/**
 * Lightweight foreground service that keeps the app process and its WebView
 * WebSocket session alive in the background so task notifications arrive
 * reliably without FCM. Uses a separate silent, low-importance channel.
 */
class KeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            getSharedPreferences(NotifyFeature.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(NotifyFeature.KEY_KEEP_ALIVE, false)
                .apply()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val label = intent?.getStringExtra(EXTRA_SERVER_LABEL).orEmpty()
        ensureChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(label),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        return START_STICKY
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.shell_notify_keepalive_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.shell_notify_keepalive_channel_description)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            },
        )
    }

    private fun buildNotification(serverLabel: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = Intent(this, KeepAliveService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = if (serverLabel.isNotBlank()) {
            getString(R.string.shell_notify_keepalive_title_server, serverLabel)
        } else {
            getString(R.string.shell_notify_keepalive_title)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_codeg)
            .setContentTitle(title)
            .setContentText(getString(R.string.shell_notify_keepalive_body))
            .setContentIntent(openPending)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.shell_notify_keepalive_stop), stopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "codeg_keep_alive"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "app.codeg.android.action.KEEP_ALIVE_START"
        const val ACTION_STOP = "app.codeg.android.action.KEEP_ALIVE_STOP"
        const val EXTRA_SERVER_LABEL = "app.codeg.android.extra.KEEP_ALIVE_SERVER_LABEL"

        fun start(context: Context, serverLabel: String) {
            val intent = Intent(context, KeepAliveService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_SERVER_LABEL, serverLabel)
            runCatching { context.startForegroundService(intent) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, KeepAliveService::class.java)) }
        }
    }
}
