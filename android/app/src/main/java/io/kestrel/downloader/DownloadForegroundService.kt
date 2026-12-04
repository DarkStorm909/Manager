package io.kestrel.downloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * Keeps Kestrel's standalone yt-dlp / FFmpeg / Aria2c BitTorrent & 8K downloads alive in the
 * background when the screen is locked, another app is open, OR Kestrel is swiped away from
 * Recents (`android:stopWithTask="false"` + process-wide `DownloadQueueManager`).
 */
class DownloadForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var isInForeground: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        ensureFinishChannel()
        acquireBackgroundLocks()
    }

    private fun acquireBackgroundLocks() {
        runCatching {
            if (wakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kestrel::DownloadWakeLock").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L) // up to 6 hours safety cap
                }
            }
        }
        runCatching {
            if (wifiLock?.isHeld != true) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val lockType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(lockType, "Kestrel::DownloadWifiLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DownloadQueueManager.ensureLoaded(applicationContext)

        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                ensureForegroundSafe("Pausing downloads…", "Saving progress…", -1)
                DownloadQueueManager.pauseAll(applicationContext)
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_RESUME_ALL -> {
                ensureForegroundSafe("Resuming downloads…", "Starting queue…", -1)
                DownloadQueueManager.resumeAll(applicationContext)
                return START_STICKY
            }
            ACTION_CANCEL_ALL -> {
                ensureForegroundSafe("Canceling downloads…", "Stopping active tasks…", -1)
                DownloadQueueManager.cancelAll(applicationContext)
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                // CRITICAL: If startForegroundService(UPDATE) was followed within milliseconds by
                // stop(), Android 12–15 throws ForegroundServiceDidNotStartInTimeException and kills
                // the entire app process UNLESS startForeground() was entered before stopSelf()!
                if (!isInForeground) {
                    ensureForegroundSafe("Kestrel", "Downloads paused", 0)
                }
                stopSelfCleanly()
                return START_NOT_STICKY
            }
        }

        // If all downloads already paused/finished by the time ACTION_UPDATE arrived, satisfy
        // Android's startForeground() contract cleanly and immediately stop!
        if (!DownloadQueueManager.hasActiveDownloads()) {
            if (!isInForeground) {
                ensureForegroundSafe("Kestrel", "Downloads paused", 0)
            }
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        acquireBackgroundLocks()

        if (intent == null) {
            DownloadQueueManager.pumpQueue(applicationContext)
            if (!DownloadQueueManager.hasActiveDownloads()) {
                ensureForegroundSafe("Kestrel", "Idle", 0)
                stopSelfCleanly()
                return START_NOT_STICKY
            }
        }

        val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            ?: DownloadQueueManager.buildNotificationSnapshot().first
        val subtitle = intent?.getStringExtra(EXTRA_SUBTITLE)
            ?: DownloadQueueManager.buildNotificationSnapshot().second
        val progress = intent?.getIntExtra(EXTRA_PROGRESS, -1)
            ?: DownloadQueueManager.buildNotificationSnapshot().third

        ensureForegroundSafe(title, subtitle, progress)
        return START_STICKY
    }

    private fun ensureForegroundSafe(title: String, subtitle: String, progress: Int) {
        val notif = buildProgressNotification(title, subtitle, progress)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            isInForeground = true
        }
    }

    /**
     * Crucial: when the user swipes Kestrel away from Recents instead of closing downloads,
     * keep the Foreground Service, WakeLock, WifiLock, and background workers running smoothly!
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (DownloadQueueManager.hasActiveDownloads()) {
            acquireBackgroundLocks()
            val (title, sub, prog) = DownloadQueueManager.buildNotificationSnapshot()
            update(applicationContext, title, sub, prog)
        } else {
            stopSelfCleanly()
        }
    }

    private fun releaseBackgroundLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    private fun stopSelfCleanly() {
        releaseBackgroundLocks()
        isInForeground = false
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        runCatching { stopSelf() }
    }

    override fun onDestroy() {
        releaseBackgroundLocks()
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
                description = "Live download percentage, speed, ETA, and background controls"
                setShowBadge(false)
            }
            mgr.createNotificationChannel(ch)
        }
    }

    private fun ensureFinishChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                FINISH_CHANNEL_ID,
                "Kestrel Completed Downloads",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Alerts when background downloads finish or need attention"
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
        val pctLabel = if (!indeterminate) "${progress.coerceIn(0, 100)}% · Kestrel" else "Kestrel Background Engine"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSubText(pctLabel)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentPi)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            .addAction(android.R.drawable.ic_media_pause, "Pause All", pausePi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel All", cancelPi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "kestrel_downloads"
        private const val FINISH_CHANNEL_ID = "kestrel_downloads_done"
        private const val NOTIF_ID = 8777
        const val ACTION_UPDATE = "io.kestrel.downloader.ACTION_UPDATE"
        const val ACTION_STOP = "io.kestrel.downloader.ACTION_STOP"
        const val ACTION_PAUSE_ALL = "io.kestrel.downloader.ACTION_PAUSE_ALL"
        const val ACTION_RESUME_ALL = "io.kestrel.downloader.ACTION_RESUME_ALL"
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

        fun notifyFinished(context: Context, taskTitle: String, savedInfo: String, isError: Boolean = false) {
            runCatching {
                val appCtx = context.applicationContext
                val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(
                        FINISH_CHANNEL_ID,
                        "Kestrel Completed Downloads",
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                    mgr.createNotificationChannel(ch)
                }
                val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
                val contentPi = PendingIntent.getActivity(appCtx, 9, openIntent, piFlags)

                val notif = NotificationCompat.Builder(appCtx, FINISH_CHANNEL_ID)
                    .setSmallIcon(if (isError) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
                    .setContentTitle(if (isError) "Download Failed: $taskTitle" else "Download Complete")
                    .setContentText(if (isError) savedInfo else "$taskTitle - $savedInfo")
                    .setAutoCancel(true)
                    .setContentIntent(contentPi)
                    .build()
                mgr.notify((System.currentTimeMillis() % 10000).toInt() + 9000, notif)
            }
        }

        fun stop(context: Context) {
            runCatching {
                val appCtx = context.applicationContext
                val intent = Intent(appCtx, DownloadForegroundService::class.java)
                appCtx.stopService(intent)
            }
        }
    }
}
