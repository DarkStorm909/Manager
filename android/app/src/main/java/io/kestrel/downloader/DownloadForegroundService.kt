package io.kestrel.downloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * Keeps Kestrel's standalone yt-dlp / FFmpeg / Aria2c BitTorrent & 8K downloads alive in the
 * background when the screen is locked or another app is open, while showing a live Android
 * notification with combined total downloaded / total file size, live speed, and Cancel!
 */
class DownloadForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kestrel::DownloadWakeLock").apply {
                setReferenceCounted(false)
                acquire(3 * 60 * 60 * 1000L) // up to 3 hours safety cap
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                StandaloneEngine.pauseAllActive()
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_CANCEL_ALL -> {
                StandaloneEngine.cancelAllActive()
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
        }

        val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "Kestrel Downloading…"
        val subtitle = intent?.getStringExtra(EXTRA_SUBTITLE).orEmpty()
        val progress = intent?.getIntExtra(EXTRA_PROGRESS, -1) ?: -1

        val notif = buildProgressNotification(title, subtitle, progress)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }
        return START_STICKY
    }

    private fun stopSelfCleanly() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onDestroy() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Kestrel Active Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live download speed, total size, and progress for Kestrel"
                setShowBadge(false)
            }
            mgr.createNotificationChannel(ch)
        }
    }

    private fun buildProgressNotification(title: String, subtitle: String, progress: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val contentPi = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val pauseIntent = Intent(this, DownloadForegroundService::class.java).apply {
            action = ACTION_PAUSE_ALL
        }
        val pausePi = PendingIntent.getService(this, 2, pauseIntent, piFlags)

        val cancelIntent = Intent(this, DownloadForegroundService::class.java).apply {
            action = ACTION_CANCEL_ALL
        }
        val cancelPi = PendingIntent.getService(this, 1, cancelIntent, piFlags)

        val indeterminate = progress < 0
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSubText("Kestrel")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            .addAction(android.R.drawable.ic_media_pause, "Pause All", pausePi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel All", cancelPi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "kestrel_downloads"
        private const val NOTIF_ID = 8777
        const val ACTION_UPDATE = "io.kestrel.downloader.ACTION_UPDATE"
        const val ACTION_STOP = "io.kestrel.downloader.ACTION_STOP"
        const val ACTION_PAUSE_ALL = "io.kestrel.downloader.ACTION_PAUSE_ALL"
        const val ACTION_CANCEL_ALL = "io.kestrel.downloader.ACTION_CANCEL_ALL"

        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_SUBTITLE = "extra_subtitle"
        private const val EXTRA_PROGRESS = "extra_progress"

        fun update(context: Context, title: String, subtitle: String, progress: Int) {
            runCatching {
                val appCtx = context.applicationContext
                val intent = Intent(appCtx, DownloadForegroundService::class.java).apply {
                    action = ACTION_UPDATE
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_SUBTITLE, subtitle)
                    putExtra(EXTRA_PROGRESS, progress)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching {
                val appCtx = context.applicationContext
                val intent = Intent(appCtx, DownloadForegroundService::class.java).apply {
                    action = ACTION_STOP
                }
                appCtx.startService(intent)
            }
        }
    }
}
