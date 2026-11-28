package io.kestrel.downloader

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class DownloadState {
    QUEUED, FETCHING, DOWNLOADING, MERGING, COMPLETE, ERROR, CANCELED
}

data class ProbeResult(
    val url: String,
    val title: String,
    val uploader: String?,
    val durationSec: Int,
    val maxHeight: Int,
    val approxBytes: Long,
    val isDirectFile: Boolean,
    val suggestedExt: String?
)

data class DownloadTask(
    val id: String = UUID.randomUUID().toString().take(10),
    val url: String,
    var title: String,
    val quality: String,       // "best", "4320", "2160", "1440", "1080", "720", "480", "360"
    val audioOnly: Boolean,
    val playlist: Boolean,
    val downloadDir: String,
    @Volatile var state: DownloadState = DownloadState.QUEUED,
    @Volatile var progress: Float = 0f,
    @Volatile var speedText: String = "",
    @Volatile var etaSeconds: Long = -1L,
    @Volatile var statusLine: String = "Starting…",
    @Volatile var outputPath: String? = null,
    @Volatile var errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

object StandaloneEngine {

    private val initDone = AtomicBoolean(false)
    @Volatile var initError: String? = null
        private set

    private val activeCancelFlags = ConcurrentHashMap<String, AtomicBoolean>()

    val defaultDownloadDir: String
        get() {
            val shared = File("/storage/emulated/0/Download/Kestrel")
            if (shared.parentFile?.exists() == true) {
                return shared.absolutePath
            }
            val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            return File(pub, "Kestrel").absolutePath
        }

    private val directFileExts = setOf(
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "apk", "iso", "img",
        "pdf", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "txt",
        "mp4", "mkv", "webm", "mov", "avi", "mp3", "m4a", "flac", "wav", "ogg", "opus",
        "jpg", "jpeg", "png", "webp", "gif", "torrent"
    )

    suspend fun ensureInitialized(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (initDone.get()) return@withContext true
        synchronized(this@StandaloneEngine) {
            if (initDone.get()) return@withContext true
            try {
                val appCtx = context.applicationContext
                YoutubeDL.getInstance().init(appCtx)
                FFmpeg.getInstance().init(appCtx)
                try {
                    Aria2c.getInstance().init(appCtx)
                } catch (_: Throwable) {
                    // Optional accelerator
                }
                initDone.set(true)
                initError = null
                true
            } catch (t: Throwable) {
                initError = t.message ?: t.javaClass.simpleName
                false
            }
        }
    }

    suspend fun updateExtractor(context: Context): String = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val status = YoutubeDL.getInstance().updateYoutubeDL(
            context.applicationContext,
            YoutubeDL.UpdateChannel.STABLE
        )
        when (status) {
            YoutubeDL.UpdateStatus.DONE -> "Updated yt-dlp to latest version!"
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp is already up to date."
            else -> "Update check finished."
        }
    }

    fun sanitizeFileName(raw: String, fallback: String = "Kestrel_Download"): String {
        val cleaned = raw
            .replace(Regex("""[<>:"/\\|?*\x00-\x1F]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('.')
        return if (cleaned.isEmpty()) fallback else cleaned.take(160).trim()
    }

    private fun looksLikeDirectFileUrl(url: String): Boolean {
        val lower = url.lowercase()
        val host = runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
        val mediaDomains = listOf(
            "youtube.com", "youtu.be", "instagram.com", "instagr.am", "ig.me",
            "tiktok.com", "facebook.com", "fb.watch", "fb.me", "x.com", "twitter.com",
            "reddit.com", "v.redd.it", "redd.it", "vimeo.com", "dailymotion.com",
            "twitch.tv", "soundcloud.com", "pinterest.com", "pin.it", "bilibili.com",
            "threads.net", "threads.com", "rumble.com", "odysee.com", "kick.com"
        )
        if (mediaDomains.any { host == it || host.endsWith(".$it") }) return false
        val path = runCatching { Uri.parse(url).path.orEmpty() }.getOrDefault("")
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in directFileExts && !lower.endsWith(".m3u8") && !lower.endsWith(".mpd")
    }

    suspend fun probeInfo(context: Context, url: String): ProbeResult = withContext(Dispatchers.IO) {
        // Fast HEAD check if URL looks like a direct static binary
        if (looksLikeDirectFileUrl(url)) {
            runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    instanceFollowRedirects = true
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("User-Agent", MOBILE_UA)
                }
                val ctype = conn.contentType?.lowercase().orEmpty()
                val finalUrl = conn.url.toString()
                if (!ctype.contains("text/html") && looksLikeDirectFileUrl(finalUrl)) {
                    val disp = conn.getHeaderField("Content-Disposition")
                    val nameFromDisp = parseDispositionFilename(disp)
                    val pathTail = URLDecoder.decode(
                        finalUrl.substringAfterLast('/').substringBefore('?'),
                        "UTF-8"
                    )
                    val rawName = nameFromDisp ?: pathTail.ifBlank { "Direct_File" }
                    val baseTitle = rawName.substringBeforeLast('.', rawName)
                    val ext = rawName.substringAfterLast('.', "").ifBlank { null }
                    val len = conn.contentLengthLong.coerceAtLeast(0L)
                    conn.disconnect()
                    return@withContext ProbeResult(
                        url = finalUrl,
                        title = sanitizeFileName(baseTitle),
                        uploader = Uri.parse(finalUrl).host,
                        durationSec = 0,
                        maxHeight = 0,
                        approxBytes = len,
                        isDirectFile = true,
                        suggestedExt = ext
                    )
                }
                conn.disconnect()
            }
        }

        // Media / social / webpage extraction via embedded yt-dlp (handles Instagram, YouTube 4K/8K, TikTok, etc.)
        ensureInitialized(context)
        val req = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--socket-timeout", "10")
        }
        val info = YoutubeDL.getInstance().getInfo(req)
        val rawTitle = info.fulltitle?.takeIf { it.isNotBlank() }
            ?: info.title?.takeIf { it.isNotBlank() }
            ?: guessTitleFromUrl(url)
        val maxH = info.formats
            ?.mapNotNull { it.height.takeIf { h -> h > 0 } }
            ?.maxOrNull()
            ?: info.height
        val bytes = when {
            info.fileSize > 0 -> info.fileSize
            info.fileSizeApproximate > 0 -> info.fileSizeApproximate
            else -> 0L
        }
        ProbeResult(
            url = url,
            title = sanitizeFileName(rawTitle),
            uploader = info.uploader?.takeIf { it.isNotBlank() },
            durationSec = info.duration,
            maxHeight = maxH,
            approxBytes = bytes,
            isDirectFile = false,
            suggestedExt = info.ext
        )
    }

    suspend fun runDownload(
        context: Context,
        task: DownloadTask,
        onUpdate: (DownloadTask) -> Unit
    ) = withContext(Dispatchers.IO) {
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlags[task.id] = cancelFlag

        try {
            val targetDir = File(task.downloadDir.ifBlank { defaultDownloadDir })
            if (!targetDir.exists()) targetDir.mkdirs()

            if (!task.audioOnly && !task.playlist && looksLikeDirectFileUrl(task.url)) {
                val handledDirect = tryDirectHttpDownload(context, task, targetDir, cancelFlag, onUpdate)
                if (handledDirect) return@withContext
            }

            // Use embedded yt-dlp + FFmpeg (+ Aria2c where safe) — NEVER saves HTML pages!
            if (!ensureInitialized(context)) {
                task.state = DownloadState.ERROR
                task.errorMessage = "Engine failed to initialize: ${initError ?: "unknown error"}"
                onUpdate(task)
                return@withContext
            }

            task.state = DownloadState.DOWNLOADING
            task.statusLine = "Preparing media streams…"
            onUpdate(task)

            val cleanCustom = sanitizeFileName(task.title, "")
            val hasGenericTitle = cleanCustom.isBlank() ||
                cleanCustom.equals("instagram media", ignoreCase = true) ||
                cleanCustom.equals("video", ignoreCase = true) ||
                cleanCustom.startsWith("http", ignoreCase = true)

            val outTemplate = when {
                task.playlist -> "${targetDir.absolutePath}/%(playlist_title)s/%(playlist_index)03d - %(title).150B.%(ext)s"
                !hasGenericTitle -> "${targetDir.absolutePath}/$cleanCustom.%(ext)s"
                else -> "${targetDir.absolutePath}/%(title).170B [%(id)s].%(ext)s"
            }

            val req = YoutubeDLRequest(task.url).apply {
                addOption("--newline")
                addOption("--no-mtime")
                addOption("--windows-filenames")
                addOption("--trim-filenames", "180")
                addOption("--concurrent-fragments", "8")
                addOption("--retries", "5")
                addOption("--fragment-retries", "5")
                addOption("--socket-timeout", "15")
                addOption("-o", outTemplate)

                if (task.playlist) {
                    addOption("--yes-playlist")
                } else {
                    addOption("--no-playlist")
                }

                if (task.audioOnly) {
                    addOption("-f", "bestaudio/best")
                    addOption("--extract-audio")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "0")
                } else {
                    addOption("-f", "bestvideo*+bestaudio/best")
                    val sortSpec = if (task.quality != "best") {
                        "res:${task.quality},vext:mp4,aext:m4a"
                    } else {
                        "res,vext:mp4,aext:m4a"
                    }
                    addOption("-S", sortSpec)
                    addOption("--merge-output-format", "mp4/mkv")
                }
            }

            val speedRegex = Regex("""at\s+([\d.]+\s*[KMGT]?i?B/s)""", RegexOption.IGNORE_CASE)
            val destRegex = Regex("""(?:Destination:\s*|Merging formats into\s+"?)([^"\r\n]+)""")

            val response = YoutubeDL.getInstance().execute(
                req,
                task.id
            ) { progress, etaInSeconds, line ->
                if (progress >= 0f) {
                    task.progress = progress.coerceIn(0f, 100f)
                }
                if (etaInSeconds >= 0L) {
                    task.etaSeconds = etaInSeconds
                }
                if (!line.isNullOrBlank()) {
                    speedRegex.find(line)?.groupValues?.getOrNull(1)?.let { spd ->
                        task.speedText = spd
                    }
                    if (line.contains("[Merger]") || line.contains("[ExtractAudio]")) {
                        task.state = DownloadState.MERGING
                        task.statusLine = "Merging high-res streams with FFmpeg…"
                    } else if (line.contains("[download]")) {
                        task.state = DownloadState.DOWNLOADING
                        task.statusLine = "Downloading…"
                    }
                    destRegex.find(line)?.groupValues?.getOrNull(1)?.trim()?.trim('"')?.let { pathCandidate ->
                        val f = File(pathCandidate)
                        if (f.parentFile != null) {
                            task.outputPath = f.absolutePath
                            if (hasGenericTitle) {
                                task.title = f.nameWithoutExtension
                            }
                        }
                    }
                }
                onUpdate(task)
            }

            // Locate newest created file if outputPath wasn't captured or changed during merge
            val resolvedFile = resolveFinishedFile(targetDir, task.outputPath, task.createdAt)
            if (resolvedFile != null) {
                task.outputPath = resolvedFile.absolutePath
                task.title = resolvedFile.name
                scanFileForGallery(context, resolvedFile)
            } else if (response.out.isNotBlank()) {
                response.out.lineSequence().lastOrNull { it.isNotBlank() }?.let {
                    val f = File(it.trim())
                    if (f.exists()) {
                        task.outputPath = f.absolutePath
                        task.title = f.name
                        scanFileForGallery(context, f)
                    }
                }
            }

            task.progress = 100f
            task.speedText = ""
            task.etaSeconds = 0
            task.state = DownloadState.COMPLETE
            task.statusLine = "Saved to ${targetDir.absolutePath}"
            onUpdate(task)
        } catch (_: YoutubeDL.CanceledException) {
            task.state = DownloadState.CANCELED
            task.speedText = ""
            task.statusLine = "Canceled"
            onUpdate(task)
        } catch (t: Throwable) {
            if (cancelFlag.get()) {
                task.state = DownloadState.CANCELED
                task.statusLine = "Canceled"
            } else {
                task.state = DownloadState.ERROR
                val cleanErr = (t.message ?: "Download failed")
                    .lineSequence()
                    .firstOrNull { it.contains("ERROR:", ignoreCase = true) }
                    ?.substringAfter("ERROR:")
                    ?.trim()
                    ?: (t.message?.take(220) ?: "Download failed")
                task.errorMessage = cleanErr
                task.statusLine = "Failed"
            }
            task.speedText = ""
            onUpdate(task)
        } finally {
            activeCancelFlags.remove(task.id)
        }
    }

    fun cancelDownload(taskId: String) {
        activeCancelFlags[taskId]?.set(true)
        runCatching {
            YoutubeDL.getInstance().destroyProcessById(taskId)
        }
    }

    private fun tryDirectHttpDownload(
        context: Context,
        task: DownloadTask,
        targetDir: File,
        cancelFlag: AtomicBoolean,
        onUpdate: (DownloadTask) -> Unit
    ): Boolean {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(task.url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10000
                readTimeout = 20000
                setRequestProperty("User-Agent", MOBILE_UA)
            }
            val code = conn.responseCode
            if (code >= 400) return false
            val ctype = conn.contentType?.lowercase().orEmpty()
            // Crucial: If server returns HTML (like an Instagram login/share page), NEVER save index.html!
            // Return false so yt-dlp extracts the real video instead.
            if (ctype.contains("text/html") || ctype.contains("application/xhtml")) {
                return false
            }

            val dispName = parseDispositionFilename(conn.getHeaderField("Content-Disposition"))
            val urlTail = URLDecoder.decode(
                conn.url.path.substringAfterLast('/').substringBefore('?'),
                "UTF-8"
            )
            val extFromUrl = (dispName ?: urlTail).substringAfterLast('.', "")
            val baseName = sanitizeFileName(
                task.title.ifBlank { dispName ?: urlTail.ifBlank { "download" } }
            )
            val finalName = if (baseName.contains('.') || extFromUrl.isBlank()) {
                baseName
            } else {
                "$baseName.$extFromUrl"
            }

            val outFile = uniqueFile(targetDir, finalName)
            val total = conn.contentLengthLong

            conn.inputStream.use { input ->
                val headBuf = ByteArray(512)
                val firstRead = input.read(headBuf)
                if (firstRead <= 0) return false
                val headSample = String(headBuf, 0, firstRead, Charsets.UTF_8).trimStart().lowercase()
                if (headSample.startsWith("<!doctype html") || headSample.startsWith("<html")) {
                    // Sniffed HTML body despite non-HTML header — hand off to yt-dlp!
                    return false
                }

                task.state = DownloadState.DOWNLOADING
                task.title = outFile.name
                onUpdate(task)

                FileOutputStream(outFile).use { out ->
                    out.write(headBuf, 0, firstRead)
                    var downloaded = firstRead.toLong()
                    val buf = ByteArray(64 * 1024)
                    var lastTick = System.currentTimeMillis()
                    var bytesAtTick = downloaded

                    while (true) {
                        if (cancelFlag.get()) {
                            outFile.delete()
                            task.state = DownloadState.CANCELED
                            onUpdate(task)
                            return true
                        }
                        val n = input.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= 350) {
                            val bps = ((downloaded - bytesAtTick) * 1000L) / (now - lastTick).coerceAtLeast(1L)
                            task.speedText = "${formatBytes(bps)}/s"
                            if (total > 0) {
                                task.progress = ((downloaded * 100f) / total).coerceIn(0f, 100f)
                                if (bps > 0) task.etaSeconds = (total - downloaded) / bps
                            }
                            lastTick = now
                            bytesAtTick = downloaded
                            onUpdate(task)
                        }
                    }
                }
            }

            task.outputPath = outFile.absolutePath
            task.title = outFile.name
            task.progress = 100f
            task.speedText = ""
            task.etaSeconds = 0
            task.state = DownloadState.COMPLETE
            task.statusLine = "Saved to ${outFile.parent}"
            scanFileForGallery(context, outFile)
            onUpdate(task)
            return true
        } catch (_: Throwable) {
            return false
        } finally {
            conn?.disconnect()
        }
    }

    private fun resolveFinishedFile(dir: File, hintedPath: String?, sinceMs: Long): File? {
        if (!hintedPath.isNullOrBlank()) {
            val exact = File(hintedPath)
            if (exact.exists() && exact.isFile) return exact
            // When FFmpeg merges video+audio into .mp4/.mkv, check sibling extensions
            val stem = exact.nameWithoutExtension
                .replace(Regex("""\.f\d+$"""), "")
            val parent = exact.parentFile ?: dir
            parent.listFiles()?.firstOrNull {
                it.isFile &&
                    !it.name.endsWith(".part") &&
                    !it.name.endsWith(".ytdl") &&
                    it.name.startsWith(stem)
            }?.let { return it }
        }
        return dir.walkTopDown()
            .maxDepth(2)
            .filter {
                it.isFile &&
                    !it.name.endsWith(".part") &&
                    !it.name.endsWith(".ytdl") &&
                    !it.name.endsWith(".temp") &&
                    it.lastModified() >= sinceMs - 3000L
            }
            .maxByOrNull { it.lastModified() }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val stem = candidate.nameWithoutExtension
        val ext = candidate.extension
        var idx = 1
        while (candidate.exists()) {
            val nextName = if (ext.isNotEmpty()) "$stem ($idx).$ext" else "$stem ($idx)"
            candidate = File(dir, nextName)
            idx++
        }
        return candidate
    }

    private fun scanFileForGallery(context: Context, file: File) {
        runCatching {
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(file.absolutePath),
                null,
                null
            )
        }
    }

    private fun parseDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        Regex("""filename\*\s*=\s*(?:UTF-8''|utf-8'')([^;\r\n]+)""").find(header)?.let {
            return URLDecoder.decode(it.groupValues[1].trim().trim('"'), "UTF-8")
        }
        Regex("""filename\s*=\s*"([^"]+)"""").find(header)?.let {
            return URLDecoder.decode(it.groupValues[1].trim(), "UTF-8")
        }
        Regex("""filename\s*=\s*([^;\s]+)""").find(header)?.let {
            return URLDecoder.decode(it.groupValues[1].trim().trim('"'), "UTF-8")
        }
        return null
    }

    fun guessTitleFromUrl(url: String): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return "Download"
        val host = uri.host?.removePrefix("www.").orEmpty()
        val tail = uri.lastPathSegment?.takeIf {
            it.isNotBlank() && it.lowercase() !in setOf("reel", "reels", "p", "share", "watch", "index.html")
        }
        return when {
            !tail.isNullOrBlank() && host.isNotBlank() -> "$host — $tail"
            host.isNotBlank() -> "$host media"
            else -> "Media download"
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var v = bytes.toDouble()
        var idx = 0
        while (v >= 1024.0 && idx < units.lastIndex) {
            v /= 1024.0
            idx++
        }
        return if (idx == 0) "${v.toInt()} B" else String.format("%.1f %s", v, units[idx])
    }

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
}
