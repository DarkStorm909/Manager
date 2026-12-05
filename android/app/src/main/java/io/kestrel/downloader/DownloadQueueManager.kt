package io.kestrel.downloader

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide Background Download Engine & Queue Supervisor.
 *
 * Lives completely independently of `MainActivity` so swiping the app from Android Recents,
 * locking the phone screen, switching apps, or rotating the device NEVER cancels or freezes
 * active yt-dlp, Aria2c, BitTorrent, or HTTP downloads!
 */
object DownloadQueueManager {

    private const val PREFS = "kestrel_android"
    private const val KEY_MAX_CONCURRENT = "max_concurrent_downloads"
    private const val TASKS_FILENAME = "kestrel_tasks_history.json"

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var scheduledWake: Runnable? = null
    private val loadedOnce = AtomicBoolean(false)

    val tasks = CopyOnWriteArrayList<DownloadTask>()
    private val runningWorkerIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val pendingPauses = Collections.synchronizedSet(mutableSetOf<String>())
    private val uiListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    @Volatile private var lastNotifMs: Long = 0L
    @Volatile private var lastPersistMs: Long = 0L
    @Volatile private var lastUiDispatchMs: Long = 0L

    fun registerUiListener(listener: (force: Boolean) -> Unit) {
        if (!uiListeners.contains(listener)) {
            uiListeners.add(listener)
        }
    }

    fun unregisterUiListener(listener: (force: Boolean) -> Unit) {
        uiListeners.remove(listener)
    }

    private fun notifyUi(force: Boolean) {
        if (uiListeners.isEmpty()) return
        val now = System.currentTimeMillis()
        if (!force && now - lastUiDispatchMs < 200L) return
        lastUiDispatchMs = now
        mainHandler.post {
            for (l in uiListeners) {
                runCatching { l(force) }
            }
        }
    }

    fun hasActiveDownloads(): Boolean {
        if (runningWorkerIds.isNotEmpty()) return true
        return tasks.any {
            it.state in setOf(
                DownloadState.QUEUED,
                DownloadState.FETCHING,
                DownloadState.DOWNLOADING,
                DownloadState.MERGING
            )
        }
    }

    fun isWorkerRunning(taskId: String): Boolean = runningWorkerIds.contains(taskId)

    fun ensureLoaded(context: Context) {
        if (!loadedOnce.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        runCatching {
            val f = File(appCtx.filesDir, TASKS_FILENAME)
            if (!f.exists()) return
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                var savedState = runCatching { DownloadState.valueOf(o.optString("state")) }
                    .getOrDefault(DownloadState.COMPLETE)
                if (savedState in setOf(DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING)) {
                    // If the OS killed the process earlier mid-flight, mark as PAUSED with exact resume bytes preserved
                    savedState = DownloadState.PAUSED
                }
                val outPath = o.optString("outputPath").takeIf { it.isNotBlank() }
                // Reconcile actual file on disk if it already completed
                if (savedState == DownloadState.COMPLETE && outPath != null) {
                    val diskFile = File(outPath)
                    if (!diskFile.exists()) {
                        // Keep history entry, outputPath may have been moved/deleted by user
                    }
                }
                val mirrors = mutableListOf<String>()
                o.optJSONArray("mirrorUrls")?.let { ma ->
                    for (j in 0 until ma.length()) ma.optString(j).takeIf { it.isNotBlank() }?.let { mirrors.add(it) }
                }
                val trackers = mutableListOf<String>()
                o.optJSONArray("extraTrackers")?.let { ta ->
                    for (j in 0 until ta.length()) ta.optString(j).takeIf { it.isNotBlank() }?.let { trackers.add(it) }
                }
                val dlBytes = o.optLong("downloadedBytes", 0L)
                val totBytes = o.optLong("totalBytes", 0L)
                val rawPct = o.optDouble("progress", if (savedState == DownloadState.COMPLETE) 100.0 else 0.0).toFloat()
                val reconciledPct = when {
                    savedState == DownloadState.COMPLETE -> 100f
                    totBytes > 0L && dlBytes > 0L -> ((dlBytes * 100.0) / totBytes).toFloat().coerceIn(rawPct, 99.9f)
                    else -> rawPct.coerceIn(0f, 100f)
                }
                tasks.add(
                    DownloadTask(
                        id = o.optString("id", "hist_$i"),
                        url = o.optString("url"),
                        title = o.optString("title", "Saved Download"),
                        kind = runCatching { TaskKind.valueOf(o.optString("kind")) }.getOrDefault(TaskKind.MEDIA),
                        quality = o.optString("quality", "best"),
                        audioOnly = o.optBoolean("audioOnly", false),
                        videoOnly = o.optBoolean("videoOnly", false),
                        audioFormat = o.optString("audioFormat", prefs.getString("audio_format", "mp3") ?: "mp3"),
                        container = o.optString("container", prefs.getString("default_container", "mp4") ?: "mp4"),
                        connections = o.optInt("connections", prefs.getInt("parallel_connections", 8)).coerceIn(1, 32),
                        speedLimit = o.optString("speedLimit", prefs.getString("speed_limit", "0") ?: "0"),
                        proxyUrl = o.optString("proxyUrl", prefs.getString("proxy_url", "") ?: ""),
                        btMaxPeers = o.optInt("btMaxPeers", prefs.getInt("bt_max_peers", 120)).coerceIn(20, 400),
                        btSeedMinutes = o.optInt("btSeedMinutes", prefs.getInt("bt_seed_minutes", 0)).coerceIn(0, 1440),
                        sponsorBlock = o.optBoolean("sponsorBlock", prefs.getBoolean("sponsorblock_skip", false)),
                        embedMetadata = o.optBoolean("embedMetadata", prefs.getBoolean("embed_metadata", true)),
                        retriesCount = o.optInt("retriesCount", prefs.getInt("retries_count", 10)).coerceIn(1, 30),
                        socketTimeoutSec = o.optInt("socketTimeoutSec", prefs.getInt("socket_timeout_sec", 20)).coerceIn(5, 60),
                        downloadDir = o.optString("downloadDir", StandaloneEngine.defaultDownloadDir),
                        localTorrentPath = o.optString("localTorrentPath").takeIf { it.isNotBlank() },
                        mirrorUrls = mirrors,
                        extraTrackers = trackers,
                        refererUrl = o.optString("refererUrl").takeIf { it.isNotBlank() },
                        customCookies = o.optString("customCookies").takeIf { it.isNotBlank() },
                        clipStart = o.optString("clipStart").takeIf { it.isNotBlank() },
                        clipEnd = o.optString("clipEnd").takeIf { it.isNotBlank() },
                        embedSubtitles = o.optBoolean("embedSubtitles", false),
                        splitChapters = o.optBoolean("splitChapters", false),
                        saveThumbnailFile = o.optBoolean("saveThumbnailFile", false),
                        preferCodec = o.optString("preferCodec", "auto"),
                        liveFromStart = o.optBoolean("liveFromStart", false),
                        playlist = o.optBoolean("playlist", false),
                        playlistItemsSpec = o.optString("playlistItemsSpec").takeIf { it.isNotBlank() },
                        selectTorrentFileIndices = o.optString("selectTorrentFileIndices").takeIf { it.isNotBlank() },
                        customHeaders = o.optString("customHeaders").takeIf { it.isNotBlank() },
                        thumbnailUrl = o.optString("thumbnailUrl").takeIf { it.isNotBlank() },
                        priority = o.optInt("priority", 0),
                        scheduledAfterMs = o.optLong("scheduledAfterMs", 0L),
                        state = savedState,
                        progress = reconciledPct,
                        totalBytes = totBytes,
                        reportedVideoHeight = o.optInt("reportedVideoHeight", 0).coerceIn(0, 16384),
                        downloadedBytes = dlBytes,
                        statusLine = if (savedState == DownloadState.PAUSED) "Paused - Tap Resume to continue" else "Saved",
                        outputPath = outPath,
                        errorMessage = o.optString("errorMessage").takeIf { it.isNotBlank() },
                        availability = runCatching { AvailabilityStatus.valueOf(o.optString("availability")) }
                            .getOrDefault(AvailabilityStatus.AVAILABLE),
                        availabilityDetail = o.optString("availabilityDetail", ""),
                        resumeCapability = runCatching { ResumeCapability.valueOf(o.optString("resumeCapability")) }
                            .getOrDefault(ResumeCapability.SUPPORTED),
                        resumeDetail = o.optString("resumeDetail", "")
                    )
                )
            }
        }
    }

    fun persistTasks(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            val arr = JSONArray()
            tasks.take(80).forEach { t ->
                val persistedState = when (t.state) {
                    DownloadState.QUEUED, DownloadState.COMPLETE, DownloadState.ERROR, DownloadState.CANCELED, DownloadState.PAUSED -> t.state.name
                    else -> DownloadState.PAUSED.name // Interrupted active downloads safely recover as PAUSED!
                }
                val obj = JSONObject().apply {
                    put("id", t.id)
                    put("url", t.url)
                    put("title", t.title)
                    put("kind", t.kind.name)
                    put("quality", t.quality)
                    put("reportedVideoHeight", t.reportedVideoHeight)
                    put("audioOnly", t.audioOnly)
                    put("videoOnly", t.videoOnly)
                    put("audioFormat", t.audioFormat)
                    put("container", t.container)
                    put("connections", t.connections)
                    put("speedLimit", t.speedLimit)
                    put("proxyUrl", t.proxyUrl ?: "")
                    put("btMaxPeers", t.btMaxPeers)
                    put("btSeedMinutes", t.btSeedMinutes)
                    put("sponsorBlock", t.sponsorBlock)
                    put("embedMetadata", t.embedMetadata)
                    put("retriesCount", t.retriesCount)
                    put("socketTimeoutSec", t.socketTimeoutSec)
                    put("downloadDir", t.downloadDir)
                    put("localTorrentPath", t.localTorrentPath ?: "")
                    put("refererUrl", t.refererUrl ?: "")
                    put("customCookies", t.customCookies ?: "")
                    put("clipStart", t.clipStart ?: "")
                    put("clipEnd", t.clipEnd ?: "")
                    put("embedSubtitles", t.embedSubtitles)
                    put("splitChapters", t.splitChapters)
                    put("saveThumbnailFile", t.saveThumbnailFile)
                    put("preferCodec", t.preferCodec)
                    put("liveFromStart", t.liveFromStart)
                    put("playlist", t.playlist)
                    put("playlistItemsSpec", t.playlistItemsSpec ?: "")
                    put("selectTorrentFileIndices", t.selectTorrentFileIndices ?: "")
                    put("customHeaders", t.customHeaders ?: "")
                    put("priority", t.priority)
                    put("scheduledAfterMs", t.scheduledAfterMs)
                    put("mirrorUrls", JSONArray(t.mirrorUrls))
                    put("extraTrackers", JSONArray(t.extraTrackers))
                    put("state", persistedState)
                    put("progress", if (t.state == DownloadState.COMPLETE) 100.0 else t.progress.toDouble())
                    put("totalBytes", t.totalBytes)
                    put("downloadedBytes", t.downloadedBytes)
                    put("outputPath", t.outputPath ?: "")
                    put("thumbnailUrl", t.thumbnailUrl ?: "")
                    put("errorMessage", t.errorMessage ?: "")
                    put("availability", t.availability.name)
                    put("availabilityDetail", t.availabilityDetail)
                    put("resumeCapability", t.resumeCapability.name)
                    put("resumeDetail", t.resumeDetail)
                }
                arr.put(obj)
            }
            val tmp = File(appCtx.filesDir, "$TASKS_FILENAME.tmp")
            val dest = File(appCtx.filesDir, TASKS_FILENAME)
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(dest)) {
                dest.writeText(arr.toString())
                tmp.delete()
            }
        }
    }

    fun enqueue(context: Context, task: DownloadTask, autoPump: Boolean = true) {
        val appCtx = context.applicationContext
        ensureLoaded(appCtx)
        tasks.add(0, task)
        persistTasks(appCtx)
        notifyUi(force = true)
        if (autoPump) {
            pumpQueue(appCtx)
        }
    }

    fun pauseTask(context: Context, task: DownloadTask) {
        val appCtx = context.applicationContext
        if (task.state !in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING)) return
        task.state = DownloadState.PAUSED
        task.speedBytesPerSec = 0L
        task.speedText = ""
        task.etaSeconds = -1L
        task.statusLine = "Paused - Tap Resume to continue"
        // Set the stop flag before scheduling process termination to avoid worker races.
        pendingPauses.add(task.id)
        StandaloneEngine.signalPause(task.id)
        notifyUi(force = true)
        bgScope.launch {
            try { StandaloneEngine.pauseDownload(task.id) } finally { pendingPauses.remove(task.id) }
            persistTasks(appCtx)
            syncForegroundNotification(appCtx)
            pumpQueue(appCtx)
        }
    }

    fun resumeTask(context: Context, task: DownloadTask) {
        val appCtx = context.applicationContext
        if (task.state !in setOf(DownloadState.PAUSED, DownloadState.ERROR)) return
        if (isWorkerRunning(task.id) || pendingPauses.contains(task.id)) {
            task.statusLine = "Still pausing; try Resume again in a moment"
            notifyUi(force = true)
            return
        }
        task.errorMessage = null
        task.state = DownloadState.QUEUED
        task.statusLine = if (task.downloadedBytes > 0L) {
            "Resuming from ${StandaloneEngine.formatBytes(task.downloadedBytes)}…"
        } else {
            "Waiting in queue…"
        }
        persistTasks(appCtx)
        notifyUi(force = true)
        pumpQueue(appCtx)
    }

    fun cancelTask(context: Context, task: DownloadTask) {
        val appCtx = context.applicationContext
        if (task.state == DownloadState.PAUSED || task.state == DownloadState.QUEUED) {
            task.state = DownloadState.CANCELED
            task.speedBytesPerSec = 0L
            task.speedText = ""
            task.etaSeconds = -1L
            task.statusLine = "Canceled"
            notifyUi(force = true)
            bgScope.launch {
                StandaloneEngine.cancelDownload(task.id)
                persistTasks(appCtx)
                syncForegroundNotification(appCtx)
            }
        } else {
            bgScope.launch {
                StandaloneEngine.cancelDownload(task.id)
            }
        }
    }

    fun pauseAll(context: Context) {
        val appCtx = context.applicationContext
        val pausedIds = mutableListOf<String>()
        tasks.filter {
            it.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING)
        }.forEach { t ->
            t.state = DownloadState.PAUSED
            t.speedBytesPerSec = 0L
            t.speedText = ""
            t.etaSeconds = -1L
            t.statusLine = "Paused - Tap Resume to continue"
            pausedIds.add(t.id)
            pendingPauses.add(t.id)
            StandaloneEngine.signalPause(t.id)
        }
        notifyUi(force = true)
        bgScope.launch {
            pausedIds.forEach { id ->
                try { StandaloneEngine.pauseDownload(id) } finally { pendingPauses.remove(id) }
            }
            persistTasks(appCtx)
            syncForegroundNotification(appCtx)
        }
    }

    fun resumeAll(context: Context) {
        val appCtx = context.applicationContext
        tasks.filter { it.state == DownloadState.PAUSED && !isWorkerRunning(it.id) && !pendingPauses.contains(it.id) }.forEach { t ->
            t.errorMessage = null
            t.state = DownloadState.QUEUED
            t.statusLine = if (t.downloadedBytes > 0L) {
                "Resuming from ${StandaloneEngine.formatBytes(t.downloadedBytes)}…"
            } else {
                "Waiting in queue…"
            }
        }
        persistTasks(appCtx)
        notifyUi(force = true)
        pumpQueue(appCtx)
    }

    fun cancelAll(context: Context) {
        val appCtx = context.applicationContext
        tasks.filter {
            it.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.PAUSED, DownloadState.MERGING)
        }.forEach { t ->
            t.state = DownloadState.CANCELED
            t.speedBytesPerSec = 0L
            t.speedText = ""
            t.etaSeconds = -1L
            t.statusLine = "Canceled"
            StandaloneEngine.cancelDownload(t.id)
        }
        StandaloneEngine.cancelAllActive()
        persistTasks(appCtx)
        notifyUi(force = true)
        syncForegroundNotification(appCtx)
    }

    fun moveTaskToTopPriority(context: Context, task: DownloadTask) {
        val appCtx = context.applicationContext
        task.priority = 1
        task.scheduledAfterMs = 0L // Start right away if it was scheduled
        val idx = tasks.indexOf(task)
        if (idx > 0) {
            tasks.remove(task)
            tasks.add(0, task)
        }
        persistTasks(appCtx)
        notifyUi(force = true)
        pumpQueue(appCtx)
    }

    fun pumpQueue(context: Context) {
        val appCtx = context.applicationContext
        ensureLoaded(appCtx)
        val maxConc = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_MAX_CONCURRENT, 3)
            .coerceIn(1, 6)
        val now = System.currentTimeMillis()
        var earliestWakeDelayMs = Long.MAX_VALUE

        synchronized(runningWorkerIds) {
            tasks.filter { it.state == DownloadState.QUEUED && it.scheduledAfterMs > now }.forEach { sched ->
                val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(sched.scheduledAfterMs))
                sched.statusLine = "Scheduled for $fmt (Off-Peak Queue)"
                val rem = sched.scheduledAfterMs - now
                if (rem < earliestWakeDelayMs) earliestWakeDelayMs = rem
            }
            while (runningWorkerIds.size < maxConc) {
                val next = tasks
                    .filter {
                        it.state == DownloadState.QUEUED &&
                            !runningWorkerIds.contains(it.id) &&
                            it.scheduledAfterMs <= now
                    }
                    .maxByOrNull { it.priority }
                    ?: break
                runningWorkerIds.add(next.id)
                launchWorker(appCtx, next)
            }
        }
        synchronized(mainHandler) {
            scheduledWake?.let { mainHandler.removeCallbacks(it) }
            scheduledWake = null
            if (earliestWakeDelayMs < Long.MAX_VALUE) {
                val wake = Runnable { pumpQueue(appCtx) }
                scheduledWake = wake
                mainHandler.postDelayed(wake, earliestWakeDelayMs.coerceIn(1_000L, 60_000L))
            }
        }
        syncForegroundNotification(appCtx)
    }

    private fun launchWorker(appCtx: Context, task: DownloadTask) {
        syncForegroundNotification(appCtx)
        bgScope.launch {
            try {
                // Enforce VPN Kill-Switch Guard if user enabled "Require VPN / Tunnel"
                if (VpnProxyManager.isRequireVpnEnabled(appCtx) && !VpnProxyManager.isProtectedNow(appCtx)) {
                    task.state = DownloadState.PAUSED
                    task.speedBytesPerSec = 0L
                    task.speedText = ""
                    task.etaSeconds = -1L
                    task.statusLine = "VPN Guard: Connect VPN or Tunnel to resume"
                    persistTasks(appCtx)
                    notifyUi(force = true)
                    syncForegroundNotification(appCtx)
                    return@launch
                }

                // Automatically sync active Kestrel Tunnel proxy to queued tasks when enabled
                val activeTunnelProxy = VpnProxyManager.resolveEffectiveProxyUrl(appCtx)
                if (activeTunnelProxy.isNotBlank() && task.proxyUrl.isNullOrBlank()) {
                    task.proxyUrl = activeTunnelProxy
                }

                StandaloneEngine.runDownload(appCtx, task) {
                    val now = System.currentTimeMillis()
                    val settled = task.state in setOf(
                        DownloadState.PAUSED,
                        DownloadState.COMPLETE,
                        DownloadState.ERROR,
                        DownloadState.CANCELED
                    )
                    notifyUi(force = settled)

                    // Periodically checkpoint active progress every 4s so even sudden battery loss preserves resume bytes
                    if (settled || now - lastPersistMs >= 4000L) {
                        lastPersistMs = now
                        persistTasks(appCtx)
                    }
                    if (settled || now - lastNotifMs >= 750L) {
                        lastNotifMs = now
                        syncForegroundNotification(appCtx)
                    }
                }

                // Emit a completion / error heads-up notification when app is in background
                if (task.state == DownloadState.COMPLETE) {
                    val szStr = if (task.totalBytes > 0L) StandaloneEngine.formatBytes(task.totalBytes) else "Saved"
                    DownloadForegroundService.notifyFinished(appCtx, task.title, szStr, isError = false)
                } else if (task.state == DownloadState.ERROR && uiListeners.isEmpty()) {
                    DownloadForegroundService.notifyFinished(
                        appCtx,
                        task.title,
                        task.errorMessage ?: "Tap to retry download",
                        isError = true
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A worker exception must not escape the background scope and terminate the app.
                // In particular, stopping a native process can close its output stream mid-read.
                if (task.state != DownloadState.PAUSED && task.state != DownloadState.CANCELED) {
                    task.state = DownloadState.ERROR
                    task.errorMessage = "Download stopped unexpectedly. Try again."
                    task.statusLine = "Failed"
                }
                android.util.Log.e("KestrelQueue", "Download worker stopped: ${e.javaClass.simpleName}")
            } finally {
                runningWorkerIds.remove(task.id)
                persistTasks(appCtx)
                notifyUi(force = true)
                syncForegroundNotification(appCtx)
                pumpQueue(appCtx)
            }
        }
    }

    fun buildNotificationSnapshot(): Triple<String, String, Int> {
        val active = tasks.filter {
            it.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING)
        }
        if (active.isEmpty()) {
            return Triple("Kestrel Idle", "", 0)
        }
        val sumSpeed = active.sumOf { it.speedBytesPerSec }
        val sumDone = active.sumOf { it.downloadedBytes }
        val sumTotal = active.sumOf { it.totalBytes }
        val allHaveTotals = active.all { it.totalBytes > 0L }

        val avgProgress: Int = when {
            active.all { it.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING) && it.progress <= 0f && it.downloadedBytes <= 0L } -> -1
            allHaveTotals && sumTotal > 0L -> ((sumDone * 100.0) / sumTotal).toInt().coerceIn(0, 100)
            else -> active.map { it.progress.coerceIn(0f, 100f) }.average().toInt().coerceIn(0, 100)
        }

        val title = if (active.size == 1) {
            val t = active.first()
            val pctStr = if (avgProgress >= 0) "${"%.1f".format(t.progress.coerceIn(0f, 100f))}% · " else ""
            "$pctStr${t.title}"
        } else {
            val pctStr = if (avgProgress >= 0) "$avgProgress% · " else ""
            "${pctStr}Downloading ${active.size} files"
        }

        val sizeText = when {
            sumTotal > 0L && sumDone > 0L -> "${StandaloneEngine.formatBytes(sumDone)} / ${StandaloneEngine.formatBytes(sumTotal)}"
            sumDone > 0L -> "${StandaloneEngine.formatBytes(sumDone)} downloaded"
            active.any { it.state == DownloadState.MERGING } -> "Merging streams with FFmpeg…"
            else -> "Connecting to stream…"
        }
        val spdText = if (sumSpeed > 0L) " | ${StandaloneEngine.formatBytes(sumSpeed)}/s" else ""
        return Triple(title, "$sizeText$spdText", avgProgress)
    }

    fun syncForegroundNotification(context: Context) {
        val appCtx = context.applicationContext
        if (!hasActiveDownloads()) {
            DownloadForegroundService.stop(appCtx)
            return
        }
        val (title, subtitle, progress) = buildNotificationSnapshot()
        DownloadForegroundService.update(appCtx, title, subtitle, progress)
    }
}
