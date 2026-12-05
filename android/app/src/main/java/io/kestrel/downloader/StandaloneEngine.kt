package io.kestrel.downloader

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class DownloadState {
    QUEUED, FETCHING, DOWNLOADING, PAUSED, MERGING, COMPLETE, ERROR, CANCELED
}

enum class TaskKind {
    MEDIA, DIRECT, TORRENT
}

enum class AvailabilityStatus {
    CHECKING,
    AVAILABLE,
    SWARM_READY,
    LOGIN_REQUIRED,
    UNAVAILABLE
}

enum class ResumeCapability {
    CHECKING,
    SUPPORTED,
    UNSUPPORTED
}

data class ProbeResult(
    val url: String,
    val title: String,
    val uploader: String?,
    val durationSec: Int,
    val maxHeight: Int,
    val approxBytes: Long,
    val kind: TaskKind,
    val suggestedExt: String?,
    val thumbnailUrl: String? = null,
    val qualityBytesMap: Map<String, Long> = emptyMap(),
    val videoOnlyBytesMap: Map<String, Long> = emptyMap(),
    val qualitySourceRanges: Map<String, SourceSizeRange> = emptyMap(),
    val videoOnlySourceRanges: Map<String, SourceSizeRange> = emptyMap(),
    val previewUrl: String? = null,
    val previewHeaders: Map<String, String> = emptyMap(),
    val videoOnlyHeights: List<Int> = emptyList(),
    val availableVideoHeights: List<Int> = emptyList(),
    val audioBytes: Long = 0L,
    val infoHash: String? = null,
    val trackerCount: Int = 0,
    val webSeedMirrors: List<String> = emptyList(),
    val availability: AvailabilityStatus = AvailabilityStatus.AVAILABLE,
    val availabilityDetail: String = "Available · Online",
    val resumeCapability: ResumeCapability = ResumeCapability.SUPPORTED,
    val resumeDetail: String = "Resume Supported"
)

data class DownloadTask(
    val id: String = UUID.randomUUID().toString().take(10),
    val url: String,
    var title: String,
    val kind: TaskKind = TaskKind.MEDIA,
    val quality: String = "best",       // "best", "4320", "2160", "1440", "1080", "720", "480", "360"
    val audioOnly: Boolean = false,
    val videoOnly: Boolean = false,
    val audioFormat: String = "mp3",    // "mp3", "m4a", "flac", "opus"
    val playlist: Boolean = false,
    val container: String = "mp4",      // "mp4" or "mkv"
    val connections: Int = 8,           // 1..32 parallel connections / fragments
    val speedLimit: String = "0",
    val downloadDir: String,
    val localTorrentPath: String? = null,
    val mirrorUrls: List<String> = emptyList(),
    val extraTrackers: List<String> = emptyList(),
    val refererUrl: String? = null,
    val customCookies: String? = null,
    var proxyUrl: String? = null,
    val btMaxPeers: Int = 120,
    val btSeedMinutes: Int = 0,
    val sponsorBlock: Boolean = false,
    val embedMetadata: Boolean = true,
    val retriesCount: Int = 8,
    val socketTimeoutSec: Int = 15,
    val clipStart: String? = null,      // e.g. "00:30" or "01:12:00"
    val clipEnd: String? = null,        // e.g. "02:15"
    val embedSubtitles: Boolean = false,
    val splitChapters: Boolean = false,
    val saveThumbnailFile: Boolean = false,
    val preferCodec: String = "auto",   // "auto", "h264", "hevc", "av1"
    val liveFromStart: Boolean = false,
    val playlistItemsSpec: String? = null, // e.g. "1-10" or "1,3,5"
    val selectTorrentFileIndices: String? = null, // e.g. "1,3,5-8" for aria2c --select-file
    val customHeaders: String? = null,  // e.g. "Authorization: Bearer ..."
    val thumbnailUrl: String? = null,
    @Volatile var priority: Int = 0,    // 1 = High Priority (front of queue), 0 = Normal, -1 = Low/Night
    @Volatile var scheduledAfterMs: Long = 0L, // >0 = Scheduled / Night Queue start epoch ms
    @Volatile var availability: AvailabilityStatus = AvailabilityStatus.CHECKING,
    @Volatile var availabilityDetail: String = "Checking availability…",
    @Volatile var resumeCapability: ResumeCapability = ResumeCapability.CHECKING,
    @Volatile var resumeDetail: String = "Checking resume support…",
    @Volatile var state: DownloadState = DownloadState.QUEUED,
    @Volatile var progress: Float = 0f,
    @Volatile var speedText: String = "",
    @Volatile var speedBytesPerSec: Long = 0L,
    @Volatile var downloadedBytes: Long = 0L,
    @Volatile var totalBytes: Long = 0L,
    @Volatile var streamIndex: Int = 0,
    // Extractor-reported stream height, not independently verified output resolution.
    @Volatile var reportedVideoHeight: Int = 0,
    @Volatile var etaSeconds: Long = -1L,
    @Volatile var peersText: String = "",
    @Volatile var statusLine: String = "Starting…",
    @Volatile var outputPath: String? = null,
    @Volatile var errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    @Volatile var actualHeight: Int = 0  // Real vertical resolution of the finished file (0 = unknown/audio)
)

object StandaloneEngine {

    private val initDone = AtomicBoolean(false)
    private val autoNightlyChecked = AtomicBoolean(false)
    @Volatile var initError: String? = null
        private set

    private val activeCancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val activePauseFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val activeNativeProcs = ConcurrentHashMap<String, Process>()
    private val activeYtDlpIds = ConcurrentHashMap.newKeySet<String>()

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
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "apk", "iso", "img", "bin",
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
                runCatching { Aria2c.getInstance().init(appCtx) }
                initDone.set(true)
                initError = null
                true
            } catch (t: Throwable) {
                initError = t.message ?: t.javaClass.simpleName
                false
            }
        }
    }

    suspend fun updateExtractor(context: Context, nightly: Boolean = true): String = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val appCtx = context.applicationContext
        val channel = if (nightly) YoutubeDL.UpdateChannel.NIGHTLY else YoutubeDL.UpdateChannel.STABLE
        val status = YoutubeDL.getInstance().updateYoutubeDL(appCtx, channel)
        appCtx.getSharedPreferences("kestrel_prefs", Context.MODE_PRIVATE)
            .edit()
            .putLong("last_ytdlp_update_ms", System.currentTimeMillis())
            .apply()
        when (status) {
            YoutubeDL.UpdateStatus.DONE -> "Updated yt-dlp (${if (nightly) "Nightly" else "Stable"}) to the newest release!"
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp is already on the newest version."
            else -> "Extractor update finished."
        }
    }

    /**
     * Automatically keeps the embedded yt-dlp extractor fresh in the background (once every 18h)
     * so YouTube / YouTube Shorts / Instagram Reels signature changes work out-of-the-box!
     */
    suspend fun autoUpdateExtractorIfStale(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (!autoNightlyChecked.compareAndSet(false, true)) return@withContext false
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("kestrel_prefs", Context.MODE_PRIVATE)
        val lastMs = prefs.getLong("last_ytdlp_update_ms", 0L)
        val now = System.currentTimeMillis()
        if (now - lastMs < 18L * 3600L * 1000L) return@withContext false
        runCatching {
            ensureInitialized(appCtx)
            val status = YoutubeDL.getInstance().updateYoutubeDL(appCtx, YoutubeDL.UpdateChannel.NIGHTLY)
            prefs.edit().putLong("last_ytdlp_update_ms", now).apply()
            status == YoutubeDL.UpdateStatus.DONE
        }.getOrDefault(false)
    }

    fun isYouTubeUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
        return host == "youtube.com" ||
            host.endsWith(".youtube.com") ||
            host == "youtu.be" ||
            host.endsWith(".youtu.be") ||
            host == "youtube-nocookie.com" ||
            host.endsWith(".youtube-nocookie.com")
    }

    /**
     * Canonicalizes YouTube & YouTube Shorts URLs (`m.youtube.com/shorts/ID`, `youtube.com/shorts/ID?si=...`,
     * `youtu.be/ID`, `youtube.com/live/ID`) and strips tracking parameters (`si=`, `feature=share`, `pp=`)
     * so yt-dlp extracts every Short and video cleanly!
     */
    fun canonicalizeYouTubeUrl(rawUrl: String): String {
        if (!isYouTubeUrl(rawUrl)) return rawUrl
        return runCatching {
            val uri = Uri.parse(rawUrl)
            val host = uri.host?.lowercase().orEmpty()
            val segs = uri.pathSegments.orEmpty()
            var videoId: String? = null
            when {
                host == "youtu.be" || host.endsWith(".youtu.be") -> {
                    videoId = segs.firstOrNull()?.takeIf { it.length >= 6 }
                }
                segs.size >= 2 && segs[0].equals("shorts", ignoreCase = true) -> {
                    videoId = segs[1].takeIf { it.length >= 6 }
                }
                segs.size >= 2 && segs[0].equals("live", ignoreCase = true) -> {
                    videoId = segs[1].takeIf { it.length >= 6 }
                }
                segs.size >= 2 && segs[0].equals("embed", ignoreCase = true) -> {
                    videoId = segs[1].takeIf { it.length >= 6 }
                }
                else -> {
                    videoId = uri.getQueryParameter("v")?.takeIf { it.length >= 6 }
                }
            }
            val listId = uri.getQueryParameter("list")
            if (!videoId.isNullOrBlank()) {
                if (!listId.isNullOrBlank() && segs.firstOrNull()?.equals("shorts", true) != true) {
                    "https://www.youtube.com/watch?v=$videoId&list=$listId"
                } else {
                    "https://www.youtube.com/watch?v=$videoId"
                }
            } else {
                rawUrl
            }
        }.getOrDefault(rawUrl)
    }

    fun sanitizeFileName(raw: String, fallback: String = "Kestrel_Download"): String {
        val cleaned = raw
            .replace(Regex("""[<>:"/\\|?*\x00-\x1F]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('.')
        return if (cleaned.isEmpty()) fallback else cleaned.take(160).trim()
    }

    fun normalizeMagnetOrUrl(raw: String): String {
        val trimmed = raw.trim()
        // Support bare 40-char hex SHA-1 BitTorrent InfoHash (or 32-char Base32 InfoHash) pasted directly!
        if (Regex("""^[0-9a-fA-F]{40}$""").matches(trimmed)) {
            return "magnet:?xt=urn:btih:${trimmed.lowercase()}"
        }
        if (Regex("""^[A-Z2-7]{32}$""", RegexOption.IGNORE_CASE).matches(trimmed) && !trimmed.contains('.')) {
            return "magnet:?xt=urn:btih:${trimmed.uppercase()}"
        }
        // Automatically unwrap common HTML viewer URLs into true raw binary/photo URLs!
        // 1. GitHub blob viewer -> raw.githubusercontent.com
        val ghBlob = Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/(.+)$""", RegexOption.IGNORE_CASE).find(trimmed)
        if (ghBlob != null) {
            return "https://raw.githubusercontent.com/${ghBlob.groupValues[1]}/${ghBlob.groupValues[2]}/${ghBlob.groupValues[3]}"
        }
        // 2. Dropbox dl=0 viewer -> dl=1 direct file stream
        if (trimmed.contains("dropbox.com/", ignoreCase = true) && trimmed.contains("dl=0")) {
            return trimmed.replace("dl=0", "dl=1")
        }
        // 3. Google Drive /file/d/<ID>/view -> direct download URL
        val gDrive = Regex("""^https?://drive\.google\.com/file/d/([A-Za-z0-9_-]+)/view.*$""", RegexOption.IGNORE_CASE).find(trimmed)
        if (gDrive != null) {
            return "https://drive.google.com/uc?export=download&id=${gDrive.groupValues[1]}"
        }
        return trimmed
    }

    data class MagnetMetadata(
        val displayName: String,
        val infoHash: String?,
        val trackers: List<String>,
        val webSeeds: List<String>,
        val exactBytes: Long
    )

    fun parseMagnetMetadata(magnetUri: String): MagnetMetadata {
        val norm = normalizeMagnetOrUrl(magnetUri)
        val query = norm.substringAfter("?", "")
        var dn = ""
        var btih: String? = null
        var xl = 0L
        val trackers = mutableListOf<String>()
        val webSeeds = mutableListOf<String>()

        for (param in query.split("&")) {
            val eq = param.indexOf('=')
            if (eq <= 0) continue
            val k = param.substring(0, eq).lowercase()
            val vRaw = param.substring(eq + 1)
            val v = runCatching { URLDecoder.decode(vRaw.replace("+", "%2B"), "UTF-8") }
                .getOrDefault(vRaw)
                .trim()
            if (v.isEmpty()) continue
            when {
                k == "dn" && dn.isEmpty() -> dn = URLDecoder.decode(vRaw.replace("+", " "), "UTF-8").trim()
                (k == "xt" || k.startsWith("xt.")) && v.contains("urn:btih:", ignoreCase = true) -> {
                    btih = v.substringAfter("urn:btih:", "").substringBefore('&').trim()
                }
                k == "xl" -> xl = v.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                k == "tr" || k.startsWith("tr.") -> if (v !in trackers) trackers.add(v)
                k == "ws" || k == "as" || k.startsWith("ws.") || k.startsWith("as.") -> {
                    if (v.startsWith("http", ignoreCase = true) && v !in webSeeds) webSeeds.add(v)
                }
            }
        }
        val title = when {
            dn.isNotBlank() -> sanitizeFileName(dn)
            !btih.isNullOrBlank() -> "Magnet_${btih.take(12)}"
            else -> "Magnet_Torrent"
        }
        return MagnetMetadata(title, btih, trackers, webSeeds, xl)
    }

    fun classifyTarget(url: String, localTorrentPath: String? = null): TaskKind {
        if (!localTorrentPath.isNullOrBlank()) return TaskKind.TORRENT
        val trimmed = normalizeMagnetOrUrl(url)
        if (trimmed.startsWith("magnet:?", ignoreCase = true)) return TaskKind.TORRENT
        val path = runCatching { Uri.parse(trimmed).path.orEmpty() }.getOrDefault("")
        if (path.endsWith(".torrent", ignoreCase = true)) return TaskKind.TORRENT
        if (looksLikeDirectFileUrl(trimmed)) return TaskKind.DIRECT
        return TaskKind.MEDIA
    }

    fun isInstagramUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
        return host == "instagram.com" ||
            host.endsWith(".instagram.com") ||
            host == "instagr.am" ||
            host == "ig.me" ||
            host == "ddinstagram.com" ||
            host == "kkinstagram.com"
    }

    private fun looksLikeDirectFileUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.startsWith("magnet:?")) return false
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
        return ext in directFileExts && ext != "torrent" && !lower.endsWith(".m3u8") && !lower.endsWith(".mpd")
    }

    // =========================================================================
    // Cookie Management (Solves Instagram / YouTube / X login-gated downloads)
    // =========================================================================

    fun cookiesFile(context: Context): File =
        File(context.applicationContext.noBackupFilesDir, "kestrel_cookies.txt")

    fun hasSavedCookies(context: Context, domainKeyword: String? = null): Boolean {
        val f = cookiesFile(context)
        if (!f.exists() || f.length() < 20L) return false
        if (domainKeyword == null) return true
        return runCatching {
            f.readText().contains(domainKeyword, ignoreCase = true)
        }.getOrDefault(false)
    }

    fun clearSavedCookies(context: Context) {
        runCatching { cookiesFile(context).delete() }
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
    }

    /**
     * Clears cookies ONLY for a specific domain (e.g. instagram.com) and re-exports cookies.txt.
     */
    fun clearDomainCookies(context: Context, domain: String, targetUrls: List<String>) {
        val cm = CookieManager.getInstance()
        for (u in targetUrls) {
            val raw = runCatching { cm.getCookie(u) }.getOrNull() ?: continue
            for (pair in raw.split(";")) {
                val name = pair.substringBefore('=').trim()
                if (name.isNotEmpty()) {
                    cm.setCookie(u, "$name=; Max-Age=0; Path=/")
                    cm.setCookie(u, "$name=; Max-Age=0; Domain=.$domain; Path=/")
                }
            }
        }
        cm.flush()
        val cf = cookiesFile(context)
        if (cf.exists()) {
            runCatching {
                val kept = cf.readLines().filterNot { line ->
                    !line.startsWith("#") && line.contains(domain, ignoreCase = true)
                }
                cf.writeText(kept.joinToString("\n") + "\n")
            }
        }
    }

    data class PlatformAccountStatus(
        val id: String,
        val title: String,
        val icon: String,
        val loginUrl: String,
        val homeUrl: String,
        val domain: String,
        val targetUrls: List<String>,
        val connected: Boolean,
        val detail: String
    )

    fun getDetailedAccountStatuses(context: Context): List<PlatformAccountStatus> {
        val cf = cookiesFile(context)
        val rawFile = if (cf.exists()) runCatching { cf.readText().lowercase() }.getOrDefault("") else ""
        val cm = CookieManager.getInstance()

        fun hasKey(domain: String, url: String, keys: List<String>): Boolean {
            val webCookie = runCatching { cm.getCookie(url).orEmpty() }.getOrDefault("")
            return keys.any { k ->
                Regex("""(^|;\s*)${Regex.escape(k)}=""", RegexOption.IGNORE_CASE).containsMatchIn(webCookie) ||
                    (rawFile.contains(domain) && rawFile.contains("\t${k.lowercase()}\t"))
            }
        }

        val googleOk = hasKey("google.com", "https://accounts.google.com", listOf("SID", "HSID", "__Secure-1PSID")) ||
            hasKey("youtube.com", "https://www.youtube.com", listOf("SAPISID", "__Secure-3PSID"))
        val igOk = hasKey("instagram.com", "https://www.instagram.com", listOf("sessionid", "ds_user_id"))
        val fbOk = hasKey("facebook.com", "https://www.facebook.com", listOf("c_user", "xs"))
        val xOk = hasKey("x.com", "https://x.com", listOf("auth_token", "twid")) ||
            hasKey("twitter.com", "https://twitter.com", listOf("auth_token", "twid"))
        val ttOk = hasKey("tiktok.com", "https://www.tiktok.com", listOf("sessionid", "sid_tt", "uid_tt"))
        val rdOk = hasKey("reddit.com", "https://www.reddit.com", listOf("reddit_session", "token_v2"))
        val ghOk = hasKey("github.com", "https://github.com", listOf("user_session", "logged_in"))

        return listOf(
            PlatformAccountStatus(
                id = "google",
                title = "Google · YouTube · Drive",
                icon = "google",
                loginUrl = "https://accounts.google.com/ServiceLogin?hl=en&continue=https://m.youtube.com",
                homeUrl = "https://m.youtube.com",
                domain = "google.com",
                targetUrls = listOf("https://accounts.google.com", "https://www.google.com", "https://www.youtube.com", "https://m.youtube.com", "https://drive.google.com"),
                connected = googleOk,
                detail = if (googleOk) "Signed in · Unlocks YouTube, Drive & 'Continue with Google'" else "Not signed in · Tap Connect to sign in once"
            ),
            PlatformAccountStatus(
                id = "instagram",
                title = "Instagram & Threads",
                icon = "instagram",
                loginUrl = "https://www.instagram.com/accounts/login/",
                homeUrl = "https://www.instagram.com/",
                domain = "instagram.com",
                targetUrls = listOf("https://www.instagram.com", "https://i.instagram.com", "https://www.threads.net"),
                connected = igOk,
                detail = if (igOk) "Signed in · Reels, Stories & Private Posts unlocked" else "Independent login required by Meta · Tap Connect (or Login via Facebook)"
            ),
            PlatformAccountStatus(
                id = "facebook",
                title = "Facebook / Meta",
                icon = "facebook",
                loginUrl = "https://m.facebook.com/login/",
                homeUrl = "https://m.facebook.com/",
                domain = "facebook.com",
                targetUrls = listOf("https://www.facebook.com", "https://m.facebook.com"),
                connected = fbOk,
                detail = if (fbOk) "Signed in · Enables 1-tap 'Continue with Facebook' on Instagram" else "Not signed in · Tap Connect"
            ),
            PlatformAccountStatus(
                id = "x",
                title = "X / Twitter",
                icon = "x",
                loginUrl = "https://x.com/i/flow/login",
                homeUrl = "https://x.com/home",
                domain = "x.com",
                targetUrls = listOf("https://x.com", "https://twitter.com"),
                connected = xOk,
                detail = if (xOk) "Signed in · HD/1080p & age-gated X videos unlocked" else "Not signed in · Tap 'Continue with Google' inside login"
            ),
            PlatformAccountStatus(
                id = "tiktok",
                title = "TikTok",
                icon = "tiktok",
                loginUrl = "https://www.tiktok.com/login",
                homeUrl = "https://www.tiktok.com/",
                domain = "tiktok.com",
                targetUrls = listOf("https://www.tiktok.com"),
                connected = ttOk,
                detail = if (ttOk) "Signed in · TikTok feed & HD downloads synced" else "Not signed in · Supports 'Continue with Google'"
            ),
            PlatformAccountStatus(
                id = "reddit",
                title = "Reddit",
                icon = "reddit",
                loginUrl = "https://www.reddit.com/login/",
                homeUrl = "https://www.reddit.com/",
                domain = "reddit.com",
                targetUrls = listOf("https://www.reddit.com"),
                connected = rdOk,
                detail = if (rdOk) "Signed in · NSFW & gated subreddits unlocked" else "Not signed in · Supports 'Continue with Google'"
            ),
            PlatformAccountStatus(
                id = "github",
                title = "GitHub",
                icon = "github",
                loginUrl = "https://github.com/login",
                homeUrl = "https://github.com/",
                domain = "github.com",
                targetUrls = listOf("https://github.com"),
                connected = ghOk,
                detail = if (ghOk) "Signed in · Private release assets unlocked" else "Not signed in"
            )
        )
    }

    /**
     * Imports Netscape cookies.txt BOTH onto disk for yt-dlp/Aria2c AND injects every cookie
     * directly into Android's WebView CookieManager so Kestrel Browser is logged in immediately!
     */
    fun saveNetscapeCookiesText(context: Context, content: String): Int {
        val lines = content.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        val out = StringBuilder("# Netscape HTTP Cookie File\n# Generated by Kestrel\n\n")
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        var count = 0
        for (line in lines) {
            val parts = line.split('\t')
            if (parts.size >= 7) {
                out.append(line).append("\n")
                count++
                runCatching {
                    val rawDom = parts[0].removePrefix("#HttpOnly_").trim()
                    val cleanHost = rawDom.trimStart('.')
                    val path = parts[2].ifBlank { "/" }
                    val secure = parts[3].equals("TRUE", ignoreCase = true)
                    val name = parts[5].trim()
                    val value = parts[6].trim()
                    if (cleanHost.isNotEmpty() && name.isNotEmpty()) {
                        val scheme = if (secure) "https" else "http"
                        val cookieHeader = buildString {
                            append("$name=$value; Domain=.$cleanHost; Path=$path")
                            if (secure) append("; Secure")
                        }
                        cm.setCookie("$scheme://$cleanHost", cookieHeader)
                        cm.setCookie("$scheme://www.$cleanHost", cookieHeader)
                    }
                }
            }
        }
        cm.flush()
        cookiesFile(context).writeText(out.toString())
        return count
    }

    /**
     * Export WebView login cookies (including HttpOnly sessionid cookies from Chromium's
     * SQLite Cookie store + CookieManager fallback) into Netscape cookies.txt for yt-dlp!
     */
    fun exportWebViewCookiesToFile(context: Context): Int {
        CookieManager.getInstance().flush()
        val entries = LinkedHashMap<String, String>()
        val exp = (System.currentTimeMillis() / 1000L) + 86400L * 180L

        // 1. Read Chromium WebView SQLite cookie DB directly so HttpOnly cookies (like Instagram sessionid) are captured
        val dbCandidates = listOf(
            File(context.applicationInfo.dataDir, "app_webview/Default/Cookies"),
            File(context.applicationInfo.dataDir, "app_webview/Cookies")
        )
        for (dbFile in dbCandidates) {
            if (!dbFile.exists()) continue
            runCatching {
                SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.query(
                        "cookies",
                        arrayOf("host_key", "path", "is_secure", "expires_utc", "name", "value"),
                        null, null, null, null, null
                    ).use { c ->
                        while (c.moveToNext()) {
                            val hostKey = c.getString(0) ?: continue
                            val path = c.getString(1)?.ifBlank { "/" } ?: "/"
                            val secure = c.getInt(2) == 1
                            val name = c.getString(4) ?: continue
                            val value = c.getString(5) ?: continue
                            if (value.isBlank()) continue
                            val domain = if (hostKey.startsWith(".")) hostKey else ".$hostKey"
                            val line = "$domain\tTRUE\t$path\t${if (secure) "TRUE" else "FALSE"}\t$exp\t$name\t$value"
                            entries["$domain|$name"] = line
                        }
                    }
                }
            }
        }

        // 2. Also merge CookieManager.getCookie() across Google SSO + all major social/cloud/video apps!
        val targetUrls = listOf(
            "https://accounts.google.com" to ".google.com",
            "https://www.google.com" to ".google.com",
            "https://www.youtube.com" to ".youtube.com",
            "https://m.youtube.com" to ".youtube.com",
            "https://music.youtube.com" to ".youtube.com",
            "https://drive.google.com" to ".google.com",
            "https://www.instagram.com" to ".instagram.com",
            "https://i.instagram.com" to ".instagram.com",
            "https://www.threads.net" to ".threads.net",
            "https://www.facebook.com" to ".facebook.com",
            "https://m.facebook.com" to ".facebook.com",
            "https://www.tiktok.com" to ".tiktok.com",
            "https://x.com" to ".x.com",
            "https://twitter.com" to ".twitter.com",
            "https://www.reddit.com" to ".reddit.com",
            "https://www.twitch.tv" to ".twitch.tv",
            "https://vimeo.com" to ".vimeo.com",
            "https://www.dailymotion.com" to ".dailymotion.com",
            "https://soundcloud.com" to ".soundcloud.com",
            "https://www.pinterest.com" to ".pinterest.com",
            "https://www.linkedin.com" to ".linkedin.com",
            "https://github.com" to ".github.com"
        )
        for ((siteUrl, domain) in targetUrls) {
            val raw = CookieManager.getInstance().getCookie(siteUrl) ?: continue
            for (pair in raw.split(";")) {
                val trimmed = pair.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val name = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                if (name.isNotEmpty() && value.isNotEmpty()) {
                    entries["$domain|$name"] = "$domain\tTRUE\t/\tTRUE\t$exp\t$name\t$value"
                }
            }
        }

        if (entries.isEmpty()) return 0
        val sb = StringBuilder("# Netscape HTTP Cookie File\n# Exported from Kestrel Unified Sign-In\n\n")
        entries.values.forEach { sb.append(it).append("\n") }
        cookiesFile(context).writeText(sb.toString())
        return entries.size
    }

    /**
     * Returns which major ecosystems/apps are currently authenticated via Kestrel's
     * Unified Sign-In cookie vault (e.g., Google + YouTube + Drive, Meta + Instagram + Facebook + Threads, X, TikTok, Reddit, GitHub).
     */
    fun getConnectedAppsSummary(context: Context): List<String> {
        val cf = cookiesFile(context)
        val rawFile = if (cf.exists()) runCatching { cf.readText().lowercase() }.getOrDefault("") else ""
        val cm = CookieManager.getInstance()

        fun hasDomainCookie(domain: String, url: String, requiredKeyHint: String? = null): Boolean {
            val webCookie = runCatching { cm.getCookie(url).orEmpty() }.getOrDefault("")
            if (requiredKeyHint != null) {
                return webCookie.contains(requiredKeyHint, ignoreCase = true) ||
                    (rawFile.contains(domain) && rawFile.contains(requiredKeyHint.lowercase()))
            }
            return webCookie.contains("=") || rawFile.contains(domain)
        }

        val connected = mutableListOf<String>()
        if (hasDomainCookie("google.com", "https://accounts.google.com", "SID") ||
            hasDomainCookie("youtube.com", "https://www.youtube.com", "SAPISID")
        ) {
            connected.add("Google · YouTube · Drive")
        }
        if (hasDomainCookie("instagram.com", "https://www.instagram.com", "sessionid")) {
            connected.add("Instagram · Threads")
        }
        if (hasDomainCookie("facebook.com", "https://www.facebook.com", "c_user")) {
            connected.add("Facebook")
        }
        if (hasDomainCookie("x.com", "https://x.com", "auth_token") ||
            hasDomainCookie("twitter.com", "https://twitter.com", "auth_token")
        ) {
            connected.add("X / Twitter")
        }
        if (hasDomainCookie("tiktok.com", "https://www.tiktok.com", "sessionid")) {
            connected.add("TikTok")
        }
        if (hasDomainCookie("reddit.com", "https://www.reddit.com", "reddit_session")) {
            connected.add("Reddit")
        }
        if (hasDomainCookie("github.com", "https://github.com", "user_session")) {
            connected.add("GitHub")
        }
        return connected
    }

    // =========================================================================
    // Anonymous Instagram GraphQL + Embed Fallback Resolver (No Login Required!)
    // =========================================================================

    data class IgResolvedMedia(
        val videoUrl: String,
        val title: String,
        val author: String?,
        val height: Int
    )

    private fun extractInstagramShortcode(url: String): String? {
        val m = Regex("""instagram\.com/(?:[^/?#]+/)?(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(url)
        return m?.groupValues?.getOrNull(1)
    }

    private fun shortcodeToMediaId(shortcode: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val clean = if (shortcode.length > 28) shortcode.dropLast(28) else shortcode
        var id = BigInteger.ZERO
        val base = BigInteger.valueOf(64L)
        for (ch in clean) {
            val idx = alphabet.indexOf(ch)
            if (idx < 0) return null
            id = id.multiply(base).add(BigInteger.valueOf(idx.toLong()))
        }
        return if (id == BigInteger.ZERO) null else id.toString()
    }

    /**
     * Resolves public Instagram Reels & video posts anonymously without login using:
     *  1) Instagram homepage anonymous csrftoken + X-FB-LSD token -> /api/graphql (shortcode & media_id queries)
     *  2) Instagram /embed/captioned/ JSON/escaped video_url extraction
     *  3) Instant proxy JSON fallback (ddinstagram / vxinstagram GraphQL mirror)
     */
    private fun resolveInstagramAnonymously(url: String): IgResolvedMedia? {
        val shortcode = extractInstagramShortcode(url) ?: return null

        // Strategy 1: Official Instagram anonymous /api/graphql with fresh csrftoken + lsd
        runCatching {
            val homeConn = (URL("https://www.instagram.com/reel/$shortcode/").openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", DESKTOP_UA)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }
            val cookies = homeConn.headerFields["Set-Cookie"].orEmpty()
            var csrf = ""
            val cookiePairs = mutableListOf<String>()
            for (c in cookies) {
                val kv = c.substringBefore(';')
                cookiePairs.add(kv)
                if (kv.startsWith("csrftoken=")) csrf = kv.substringAfter('=')
            }
            val html = homeConn.inputStream.bufferedReader().use { it.readText() }
            homeConn.disconnect()

            // Check if the HTML itself already contains video_versions JSON!
            extractVideoFromIgHtml(html, shortcode)?.let { return it }

            val lsd = Regex("""\["LSD",\[\],\{"token":"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                ?: Regex(""""lsd":\{"token":"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                ?: ""

            if (lsd.isNotEmpty()) {
                val queries = buildList {
                    add(
                        Triple(
                            "27128499623469141",
                            "PolarisPostActionLoadPostQueryQuery",
                            """{"shortcode":"$shortcode","__relay_internal__pv__PolarisAIGMMediaWebLabelEnabledrelayprovider":false}"""
                        )
                    )
                    shortcodeToMediaId(shortcode)?.let { mid ->
                        add(
                            Triple(
                                "27130156389949648",
                                "PolarisLoggedOutDesktopWWWPostRootContentQuery",
                                """{"media_id":"$mid"}"""
                            )
                        )
                    }
                    add(
                        Triple(
                            "8845758582119845",
                            "PolarisPostActionLoadPostQueryQuery",
                            """{"shortcode":"$shortcode"}"""
                        )
                    )
                }

                for ((docId, friendly, varsJson) in queries) {
                    runCatching {
                        val form = "lsd=${URLEncoder.encode(lsd, "UTF-8")}" +
                            "&fb_api_caller_class=RelayModern" +
                            "&fb_api_req_friendly_name=$friendly" +
                            "&server_timestamps=true" +
                            "&doc_id=$docId" +
                            "&variables=${URLEncoder.encode(varsJson, "UTF-8")}"

                        val gql = (URL("https://www.instagram.com/api/graphql").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 8000
                            readTimeout = 8000
                            setRequestProperty("User-Agent", DESKTOP_UA)
                            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                            setRequestProperty("Origin", "https://www.instagram.com")
                            setRequestProperty("Referer", "https://www.instagram.com/reel/$shortcode/")
                            setRequestProperty("X-IG-App-ID", "936619743392459")
                            setRequestProperty("X-ASBD-ID", "359341")
                            setRequestProperty("X-FB-LSD", lsd)
                            setRequestProperty("X-FB-Friendly-Name", friendly)
                            setRequestProperty("X-Requested-With", "XMLHttpRequest")
                            if (csrf.isNotEmpty()) setRequestProperty("X-CSRFToken", csrf)
                            if (cookiePairs.isNotEmpty()) setRequestProperty("Cookie", cookiePairs.joinToString("; "))
                        }
                        gql.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
                        if (gql.responseCode in 200..299) {
                            val body = gql.inputStream.bufferedReader().use { it.readText() }
                            parseIgGraphqlResponse(body, shortcode)?.let {
                                gql.disconnect()
                                return it
                            }
                        }
                        gql.disconnect()
                    }
                }
            }
        }

        // Strategy 2: Instagram /embed/captioned/ endpoint
        runCatching {
            val emb = (URL("https://www.instagram.com/p/$shortcode/embed/captioned/").openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", DESKTOP_UA)
            }
            if (emb.responseCode in 200..299) {
                val html = emb.inputStream.bufferedReader().use { it.readText() }
                emb.disconnect()
                extractVideoFromIgHtml(html, shortcode)?.let { return it }
            } else {
                emb.disconnect()
            }
        }

        return null
    }

    private fun parseIgGraphqlResponse(jsonText: String, shortcode: String): IgResolvedMedia? {
        val root = JSONObject(jsonText)
        val data = root.optJSONObject("data") ?: return null
        val item = data.optJSONObject("xdt_api__v1__media__shortcode__web_info")
            ?.optJSONArray("items")?.optJSONObject(0)
            ?: data.optJSONObject("xig_polaris_media")?.optJSONObject("if_not_gated_logged_out")
            ?: data.optJSONObject("xdt_shortcode_media")
            ?: return null

        // Check video_versions or video_url or carousel
        var targetItem = item
        if (targetItem.optJSONArray("video_versions") == null && targetItem.optString("video_url").isEmpty()) {
            val carousel = targetItem.optJSONArray("carousel_media")
            if (carousel != null) {
                for (i in 0 until carousel.length()) {
                    val sub = carousel.optJSONObject(i) ?: continue
                    if (sub.optJSONArray("video_versions") != null || sub.optString("video_url").isNotEmpty()) {
                        targetItem = sub
                        break
                    }
                }
            }
        }

        var bestUrl = targetItem.optString("video_url", "")
        var bestHeight = 0
        val versions = targetItem.optJSONArray("video_versions")
        if (versions != null && versions.length() > 0) {
            for (i in 0 until versions.length()) {
                val v = versions.optJSONObject(i) ?: continue
                val h = v.optInt("height", 0)
                val u = v.optString("url", "")
                if (u.isNotEmpty() && (bestUrl.isEmpty() || h > bestHeight)) {
                    bestUrl = u
                    bestHeight = h
                }
            }
        }
        if (bestUrl.isEmpty()) return null
        val author = item.optJSONObject("user")?.optString("username")
            ?: item.optJSONObject("owner")?.optString("username")
        val caption = item.optJSONObject("caption")?.optString("text")
            ?.lineSequence()?.firstOrNull()?.take(90)
        val cleanTitle = when {
            !caption.isNullOrBlank() && !author.isNullOrBlank() -> sanitizeFileName("$author - $caption")
            !author.isNullOrBlank() -> sanitizeFileName("Instagram @$author - $shortcode")
            else -> "Instagram_Reel_$shortcode"
        }
        return IgResolvedMedia(bestUrl, cleanTitle, author, bestHeight.takeIf { it > 0 } ?: 1080)
    }

    private fun extractVideoFromIgHtml(html: String, shortcode: String): IgResolvedMedia? {
        val rawMatch = Regex(""""video_url"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""\\\"video_url\\\"\s*:\s*\\\"([^"\\]+)\\\"""").find(html)?.groupValues?.getOrNull(1)
        if (rawMatch.isNullOrBlank()) return null
        val unescaped = rawMatch
            .replace("\\u0026", "&")
            .replace("\\/", "/")
            .replace("&amp;", "&")
        if (!unescaped.startsWith("http")) return null
        val user = Regex(""""username"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
        val title = if (!user.isNullOrBlank()) "Instagram @$user - $shortcode" else "Instagram_Reel_$shortcode"
        return IgResolvedMedia(unescaped, sanitizeFileName(title), user, 1080)
    }

    // =========================================================================
    // Probe Info (Metadata, Title, Height, File Size)
    // =========================================================================

    suspend fun probeInfo(context: Context, rawInputUrl: String, localTorrentPath: String? = null): ProbeResult =
        withContext(Dispatchers.IO) {
            val url = normalizeMagnetOrUrl(rawInputUrl)
            val kind = classifyTarget(url, localTorrentPath)

            if (kind == TaskKind.TORRENT) {
                if (!localTorrentPath.isNullOrBlank()) {
                    val title = File(localTorrentPath).nameWithoutExtension
                    return@withContext ProbeResult(
                        url = url,
                        title = sanitizeFileName(title),
                        uploader = "BitTorrent / DHT + 25 Public Trackers",
                        durationSec = 0,
                        maxHeight = 0,
                        approxBytes = 0L,
                        kind = TaskKind.TORRENT,
                        suggestedExt = null,
                        trackerCount = 25,
                        availability = AvailabilityStatus.SWARM_READY,
                        availabilityDetail = "Torrent Swarm Ready (DHT + 25 Trackers)",
                        resumeCapability = ResumeCapability.SUPPORTED,
                        resumeDetail = "Resume Supported (Piece Checkpointing)"
                    )
                }
                val mag = parseMagnetMetadata(url)
                val hashTag = mag.infoHash?.take(10)?.let { "Hash $it…" } ?: "BitTorrent / DHT"
                val trSummary = "${mag.trackers.size + 25} Trackers" +
                    if (mag.webSeeds.isNotEmpty()) " + ${mag.webSeeds.size} Mirror Seeds" else ""
                return@withContext ProbeResult(
                    url = url,
                    title = mag.displayName,
                    uploader = "$hashTag · $trSummary",
                    durationSec = 0,
                    maxHeight = 0,
                    approxBytes = mag.exactBytes,
                    kind = TaskKind.TORRENT,
                    suggestedExt = null,
                    infoHash = mag.infoHash,
                    trackerCount = mag.trackers.size + 25,
                    webSeedMirrors = mag.webSeeds,
                    availability = AvailabilityStatus.SWARM_READY,
                    availabilityDetail = "Magnet Swarm Ready (${mag.trackers.size + 25} Trackers)",
                    resumeCapability = ResumeCapability.SUPPORTED,
                    resumeDetail = "Resume Supported (BitTorrent Pieces)"
                )
            }

            if (kind == TaskKind.DIRECT) {
                runCatching {
                    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "HEAD"
                        instanceFollowRedirects = true
                        connectTimeout = 5000
                        readTimeout = 5000
                        setRequestProperty("User-Agent", MOBILE_UA)
                    }
                    val code = conn.responseCode
                    if (code >= 400 && code != 405 && code != 403) {
                        conn.disconnect()
                        return@withContext ProbeResult(
                            url = url,
                            title = guessTitleFromUrl(url),
                            uploader = Uri.parse(url).host,
                            durationSec = 0,
                            maxHeight = 0,
                            approxBytes = 0L,
                            kind = TaskKind.DIRECT,
                            suggestedExt = null,
                            availability = AvailabilityStatus.UNAVAILABLE,
                            availabilityDetail = "Unavailable (HTTP $code)",
                            resumeCapability = ResumeCapability.UNSUPPORTED,
                            resumeDetail = "Resume Unavailable"
                        )
                    }
                    val ctype = conn.contentType?.lowercase().orEmpty()
                    val finalUrl = conn.url.toString()
                    val acceptRanges = conn.getHeaderField("Accept-Ranges")?.lowercase().orEmpty()
                    conn.disconnect()

                    // Verify byte-range resume support accurately (even if server omits Accept-Ranges on HEAD)
                    var rangeSupported = acceptRanges.contains("bytes")
                    if (!rangeSupported && !acceptRanges.contains("none")) {
                        runCatching {
                            val rConn = (URL(finalUrl).openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                instanceFollowRedirects = true
                                connectTimeout = 4000
                                readTimeout = 4000
                                setRequestProperty("User-Agent", MOBILE_UA)
                                setRequestProperty("Range", "bytes=0-0")
                            }
                            if (rConn.responseCode == 206 || rConn.getHeaderField("Content-Range") != null) {
                                rangeSupported = true
                            }
                            rConn.disconnect()
                        }
                    }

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
                        return@withContext ProbeResult(
                            url = finalUrl,
                            title = sanitizeFileName(baseTitle),
                            uploader = "Direct Multi-Connection (${Uri.parse(finalUrl).host.orEmpty()})",
                            durationSec = 0,
                            maxHeight = 0,
                            approxBytes = len,
                            kind = TaskKind.DIRECT,
                            suggestedExt = ext,
                            availability = AvailabilityStatus.AVAILABLE,
                            availabilityDetail = "Available (HTTP ${if (code in 200..299) code else 200} Online)",
                            resumeCapability = if (rangeSupported) ResumeCapability.SUPPORTED else ResumeCapability.UNSUPPORTED,
                            resumeDetail = if (rangeSupported) "Resume Supported (Byte-Range)" else "No Resume (Single-Stream Server)"
                        )
                    }
                }
            }

            // Media extraction via yt-dlp (with YouTube / Shorts multi-client resilience + Instagram fallback)!
            ensureInitialized(context)
            val probeUrl = if (isYouTubeUrl(url)) canonicalizeYouTubeUrl(url) else url
            var ytErrorMsg = ""
            // Probe each YouTube client separately and keep the result with the
            // highest available resolution. The old order put android_vr first
            // and stopped at the first success - but android_vr now only ever
            // returns 360p (format 18) without a PO token, so every video
            // appeared to max out at 360p even when other clients offer 1080p+.
            val probeStrategies = if (isYouTubeUrl(probeUrl)) {
                listOf("yt_ios_web", "yt_cookies_web", "yt_visionos_android", "yt_android_last")
            } else {
                listOf("default")
            }
            var bestProbe: ProbeResult? = null
            for (strategy in probeStrategies) {
                val result = runCatching {
                    val req = YoutubeDLRequest(probeUrl).apply {
                        addOption("--no-playlist")
                        addOption("--socket-timeout", "12")
                        addOption("--no-check-certificates")
                        when (strategy) {
                            "yt_ios_web" -> {
                                addOption("--extractor-args", "youtube:player_client=ios,web,mweb")
                            }
                            "yt_cookies_web" -> {
                                applySavedCookiesIfAvailable(context, this, targetUrl = probeUrl)
                                addOption("--extractor-args", "youtube:player_client=web,mweb,ios")
                            }
                            "yt_visionos_android" -> {
                                addOption("--extractor-args", "youtube:player_client=visionos,android,web_embedded")
                            }
                            "yt_android_last" -> {
                                applySavedCookiesIfAvailable(context, this, targetUrl = probeUrl)
                                addOption("--extractor-args", "youtube:player_client=tv,android_vr")
                            }
                            else -> {
                                applySavedCookiesIfAvailable(context, this, targetUrl = probeUrl)
                            }
                        }
                        val activeProxy = VpnProxyManager.resolveEffectiveProxyUrl(context)
                        if (activeProxy.isNotBlank()) {
                            addOption("--proxy", activeProxy)
                        }
                    }
                    val info = YoutubeDL.getInstance().getInfo(req)
                    val rawTitle = info.fulltitle?.takeIf { it.isNotBlank() }
                        ?: info.title?.takeIf { it.isNotBlank() }
                        ?: guessTitleFromUrl(url)
                    val fmts = info.formats.orEmpty()
                    val heights = fmts.filter { it.vcodec != null && it.vcodec != "none" }
                        .mapNotNull { it.height.takeIf { h -> h > 0 } }.distinct().sortedDescending()
                    val maxH = heights.firstOrNull() ?: info.height

                    // Rough full-length estimates from extractor metadata. The selected format,
                    // muxing, conversion and trimming may produce a different final size.
                    val bestAudioBytes = fmts
                        .filter { (it.vcodec == null || it.vcodec == "none") && it.acodec != null && it.acodec != "none" }
                        .maxOfOrNull { f -> if (f.fileSize > 0) f.fileSize else f.fileSizeApproximate }
                        ?.coerceAtLeast(0L) ?: 0L

                    fun combinedSizeForCap(capHeight: Int): Long {
                        val vFormats = fmts.filter { it.vcodec != null && it.vcodec != "none" && it.height in 1..capHeight }
                        val topH = vFormats.maxOfOrNull { it.height } ?: 0
                        val candidates = if (topH > 0) vFormats.filter { it.height == topH } else vFormats
                        val bestV = candidates.maxByOrNull { f -> if (f.fileSize > 0) f.fileSize else f.fileSizeApproximate }
                            ?: return 0L
                        val vSz = if (bestV.fileSize > 0) bestV.fileSize else bestV.fileSizeApproximate
                        if (vSz <= 0L) return 0L
                        val hasAudioIncluded = bestV.acodec != null && bestV.acodec != "none"
                        return if (hasAudioIncluded) vSz else if (bestAudioBytes > 0L) vSz + bestAudioBytes else 0L
                    }

                    val qMap = mutableMapOf<String, Long>()
                    val bestCombined = combinedSizeForCap(99999)
                    if (bestCombined > 0L) qMap["best"] = bestCombined
                    for (q in listOf(8640, 4320, 2160, 1440, 1080, 720, 480, 360)) {
                        if (q in heights) {
                            val cSz = combinedSizeForCap(q)
                            if (cSz > 0L) qMap[q.toString()] = cSz
                        }
                    }

                    val videoOnlyFormats = fmts.filter { it.vcodec != null && it.vcodec != "none" && it.acodec == "none" && it.height > 0 }
                    val videoOnlyHeights = videoOnlyFormats.map { it.height }.distinct().sortedDescending()
                    val videoOnlyMap = mutableMapOf<String, Long>()
                    for (height in videoOnlyHeights) {
                        val size = videoOnlyFormats.filter { it.height == height }
                            .maxOfOrNull { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate } ?: 0L
                        if (size > 0) videoOnlyMap[height.toString()] = size
                    }
                    videoOnlyHeights.firstOrNull()?.let { height ->
                        videoOnlyMap[height.toString()]?.let { videoOnlyMap["best"] = it }
                    }

                    fun sourceSize(f: com.yausername.youtubedl_android.mapper.VideoFormat): SourceSize? = when {
                        f.fileSize > 0 -> SourceSize(f.fileSize, false)
                        f.fileSizeApproximate > 0 -> SourceSize(f.fileSizeApproximate, true)
                        else -> null
                    }
                    val audioFormats = fmts.filter { it.vcodec == "none" && it.acodec != null && it.acodec != "none" }
                    fun sourceRanges(videos: List<com.yausername.youtubedl_android.mapper.VideoFormat>, videoOnly: Boolean): Map<String, SourceSizeRange> {
                        val ranges = mutableMapOf<String, SourceSizeRange>()
                        for (height in videos.map { it.height }.filter { it > 0 }.distinct()) {
                            val sizes = mutableListOf<SourceSize?>()
                            videos.filter { it.height == height }.forEach { video ->
                                val v = sourceSize(video)
                                if (videoOnly || (video.acodec != null && video.acodec != "none")) {
                                    sizes.add(v)
                                } else if (audioFormats.isEmpty()) {
                                    sizes.add(null)
                                } else {
                                    audioFormats.forEach { audio ->
                                        val a = sourceSize(audio)
                                        sizes.add(if (v != null && a != null && v.bytes <= Long.MAX_VALUE - a.bytes)
                                            SourceSize(v.bytes + a.bytes, v.approximate || a.approximate) else null)
                                    }
                                }
                            }
                            VideoQuality.sourceSizeRange(sizes)?.let { ranges[height.toString()] = it }
                        }
                        videos.map { it.height }.filter { it > 0 }.maxOrNull()?.let { height ->
                            ranges[height.toString()]?.let { ranges["best"] = it }
                        }
                        return ranges
                    }
                    val videoFormats = fmts.filter { it.vcodec != null && it.vcodec != "none" && it.height > 0 }
                    // Only use a progressive audio+video MP4 with no sensitive headers for preview.
                    // Adaptive streams and authenticated formats are not safe to guess at here.
                    val preview = fmts.filter { f ->
                        f.vcodec != null && f.vcodec != "none" && f.acodec != null && f.acodec != "none" &&
                            f.ext.equals("mp4", true) && f.manifestUrl.isNullOrBlank() &&
                            (f.url?.startsWith("https://", true) == true || f.url?.startsWith("http://", true) == true) &&
                            f.httpHeaders.orEmpty().keys.none { it.equals("cookie", true) || it.equals("authorization", true) }
                    }.minByOrNull { if (it.height > 0) it.height else Int.MAX_VALUE }
                    val bytes = when {
                        bestCombined > 0L -> bestCombined
                        info.fileSize > 0 -> info.fileSize
                        info.fileSizeApproximate > 0 -> info.fileSizeApproximate
                        else -> 0L
                    }
                    return@withContext ProbeResult(
                        url = probeUrl,
                        title = sanitizeFileName(rawTitle),
                        uploader = info.uploader?.takeIf { it.isNotBlank() },
                        durationSec = info.duration,
                        maxHeight = maxH,
                        approxBytes = bytes,
                        kind = TaskKind.MEDIA,
                        suggestedExt = info.ext,
                        thumbnailUrl = info.thumbnail?.takeIf { it.startsWith("http") },
                        qualityBytesMap = qMap,
                        videoOnlyBytesMap = videoOnlyMap,
                        qualitySourceRanges = sourceRanges(videoFormats, false),
                        videoOnlySourceRanges = sourceRanges(videoOnlyFormats, true),
                        previewUrl = preview?.url,
                        previewHeaders = preview?.httpHeaders.orEmpty().filterKeys { it.equals("user-agent", true) || it.equals("referer", true) },
                        videoOnlyHeights = videoOnlyHeights,
                        availableVideoHeights = heights,
                        audioBytes = bestAudioBytes,
                        availability = AvailabilityStatus.AVAILABLE,
                        availabilityDetail = if (maxH > 0) "Available · Up to ${maxH}p Online" else "Available · Stream Ready",
                        resumeCapability = ResumeCapability.SUPPORTED,
                        resumeDetail = "Resume Supported (Chunk / Fragment Continue)"
                    )
                }.onFailure { err ->
                    ytErrorMsg = err.message.orEmpty()
                    Unit
                }.getOrNull()
                if (result != null && (bestProbe == null || result.maxHeight > bestProbe.maxHeight)) {
                    bestProbe = result
                }
                // 4K+ from any profile is good enough - don't burn time probing the rest.
                if ((bestProbe?.maxHeight ?: 0) >= 2160) break
            }
            bestProbe?.let { return@withContext it }
            }

            // If yt-dlp hit an Instagram rate-limit/login wall during probe, try our anonymous GraphQL resolver!
            if (isInstagramUrl(url)) {
                resolveInstagramAnonymously(url)?.let { ig ->
                    return@withContext ProbeResult(
                        url = url,
                        title = ig.title,
                        uploader = ig.author?.let { "@$it" } ?: "Instagram",
                        durationSec = 0,
                        maxHeight = ig.height,
                        approxBytes = 0L,
                        kind = TaskKind.MEDIA,
                        suggestedExt = "mp4",
                        availability = AvailabilityStatus.AVAILABLE,
                        availabilityDetail = "Available · Instagram Direct Stream",
                        resumeCapability = ResumeCapability.SUPPORTED,
                        resumeDetail = "Resume Supported"
                    )
                }
            }

            val lowerErr = ytErrorMsg.lowercase()
            if (lowerErr.contains("login required") || lowerErr.contains("sign in") ||
                lowerErr.contains("age") || lowerErr.contains("cookies") || lowerErr.contains("members-only")
            ) {
                return@withContext ProbeResult(
                    url = url,
                    title = guessTitleFromUrl(url),
                    uploader = Uri.parse(url).host,
                    durationSec = 0,
                    maxHeight = 0,
                    approxBytes = 0L,
                    kind = kind,
                    suggestedExt = null,
                    availability = AvailabilityStatus.LOGIN_REQUIRED,
                    availabilityDetail = "Sign-In Required - Tap 1-Sign-In",
                    resumeCapability = ResumeCapability.SUPPORTED,
                    resumeDetail = "Resume Supported after Sign-In"
                )
            }
            if (lowerErr.contains("private video") || lowerErr.contains("video unavailable") ||
                lowerErr.contains("404") || lowerErr.contains("removed") || lowerErr.contains("does not exist")
            ) {
                return@withContext ProbeResult(
                    url = url,
                    title = guessTitleFromUrl(url),
                    uploader = Uri.parse(url).host,
                    durationSec = 0,
                    maxHeight = 0,
                    approxBytes = 0L,
                    kind = kind,
                    suggestedExt = null,
                    availability = AvailabilityStatus.UNAVAILABLE,
                    availabilityDetail = "Unavailable (Removed / Private / 404)",
                    resumeCapability = ResumeCapability.UNSUPPORTED,
                    resumeDetail = "Resume Unavailable"
                )
            }

            throw IllegalStateException("Could not pre-fetch metadata")
        }

    // =========================================================================
    // Unified Download Runner (Media 8K/4K + Direct Multi-Conn + BitTorrent!)
    // =========================================================================

    private fun resolveCategorySubfolder(context: Context, baseDir: File, task: DownloadTask): File {
        val prefs = context.applicationContext.getSharedPreferences("kestrel_android", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("smart_subfolders_enabled", false)) return baseDir
        // Avoid double-nesting if task.downloadDir already points inside one of our subfolders
        val leaf = baseDir.name.lowercase()
        if (leaf in setOf("videos", "music", "torrents", "apks", "archives", "images", "documents")) {
            return baseDir
        }
        val ext = Uri.parse(task.url).lastPathSegment?.substringAfterLast('.', "")?.lowercase().orEmpty()
        val sub = when {
            task.kind == TaskKind.TORRENT -> "Torrents"
            task.audioOnly || ext in setOf("mp3", "m4a", "flac", "wav", "ogg", "opus", "aac") -> "Music"
            ext in setOf("apk", "xapk", "apks") -> "APKs"
            ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "iso", "img") -> "Archives"
            ext in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "avif", "svg") -> "Images"
            ext in setOf("pdf", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv") -> "Documents"
            task.kind == TaskKind.MEDIA || ext in setOf("mp4", "mkv", "webm", "mov", "avi") -> "Videos"
            else -> ""
        }
        return if (sub.isNotEmpty()) File(baseDir, sub) else baseDir
    }

    suspend fun runDownload(
        context: Context,
        task: DownloadTask,
        onUpdate: (DownloadTask) -> Unit
    ) = withContext(Dispatchers.IO) {
        val cancelFlag = AtomicBoolean(false)
        val pauseFlag = AtomicBoolean(false)
        activeCancelFlags[task.id] = cancelFlag
        activePauseFlags[task.id] = pauseFlag

        try {
            val rawBaseDir = File(task.downloadDir.ifBlank { defaultDownloadDir })
            val targetDir = resolveCategorySubfolder(context, rawBaseDir, task)
            if (!targetDir.exists()) targetDir.mkdirs()

            if (!ensureInitialized(context)) {
                task.state = DownloadState.ERROR
                task.errorMessage = "Engine failed to initialize: ${initError ?: "unknown error"}"
                onUpdate(task)
                return@withContext
            }

            // Ensure live Availability & Resume Support badges are populated even for Quick-Added tasks!
            if (task.availability == AvailabilityStatus.CHECKING || task.resumeCapability == ResumeCapability.CHECKING) {
                populateQuickAvailability(task)
                onUpdate(task)
            }

            // 1. Standalone BitTorrent / Magnet / .torrent via native bundled libaria2c.so!
            if (task.kind == TaskKind.TORRENT) {
                runAria2NativeDownload(
                    context,
                    task,
                    targetDir,
                    isTorrent = true,
                    cancelFlag = cancelFlag,
                    pauseFlag = pauseFlag,
                    onUpdate = onUpdate
                )
                return@withContext
            }

            // 2. Direct Multi-Connection File Download via Aria2c (with HTML guard so webpages go to yt-dlp!)
            if (task.kind == TaskKind.DIRECT && !task.audioOnly && !task.playlist) {
                val effectiveCookies = task.customCookies ?: runCatching {
                    CookieManager.getInstance().getCookie(task.url)
                }.getOrNull()
                if (effectiveCookies != null && task.customCookies.isNullOrBlank()) {
                    // Propagate live WebView cookies so CDN/photo/archive links don't return an HTML login page!
                    val enriched = task.copy(customCookies = effectiveCookies)
                    val isHtmlPage = checkIfUrlReturnsHtml(enriched.url, enriched.refererUrl, effectiveCookies)
                    if (!isHtmlPage) {
                        val ok = runAria2NativeDownload(
                            context,
                            enriched,
                            targetDir,
                            isTorrent = false,
                            cancelFlag = cancelFlag,
                            pauseFlag = pauseFlag,
                            onUpdate = { sub ->
                                task.progress = sub.progress
                                task.downloadedBytes = sub.downloadedBytes
                                task.totalBytes = sub.totalBytes
                                task.speedBytesPerSec = sub.speedBytesPerSec
                                task.speedText = sub.speedText
                                task.etaSeconds = sub.etaSeconds
                                task.peersText = sub.peersText
                                task.state = sub.state
                                task.statusLine = sub.statusLine
                                task.outputPath = sub.outputPath
                                task.title = sub.title
                                task.errorMessage = sub.errorMessage
                                onUpdate(task)
                            }
                        )
                        if (ok || pauseFlag.get() || cancelFlag.get()) return@withContext
                        val directOk = tryDirectHttpDownload(context, enriched, targetDir, cancelFlag, pauseFlag) { sub ->
                            task.progress = sub.progress
                            task.downloadedBytes = sub.downloadedBytes
                            task.totalBytes = sub.totalBytes
                            task.speedBytesPerSec = sub.speedBytesPerSec
                            task.speedText = sub.speedText
                            task.etaSeconds = sub.etaSeconds
                            task.state = sub.state
                            task.statusLine = sub.statusLine
                            task.outputPath = sub.outputPath
                            task.title = sub.title
                            onUpdate(task)
                        }
                        if (directOk || pauseFlag.get() || cancelFlag.get()) return@withContext
                    }
                } else {
                    val isHtmlPage = checkIfUrlReturnsHtml(task.url, task.refererUrl, task.customCookies)
                    if (!isHtmlPage) {
                        val ok = runAria2NativeDownload(
                            context,
                            task,
                            targetDir,
                            isTorrent = false,
                            cancelFlag = cancelFlag,
                            pauseFlag = pauseFlag,
                            onUpdate = onUpdate
                        )
                        if (ok || pauseFlag.get() || cancelFlag.get()) return@withContext
                        // Fallback to direct HTTP stream if aria2c binary declined
                        val directOk = tryDirectHttpDownload(context, task, targetDir, cancelFlag, pauseFlag, onUpdate)
                        if (directOk || pauseFlag.get() || cancelFlag.get()) return@withContext
                    }
                }
                // If direct URL returned an HTML wrapper page (e.g. photo viewer / file-sharing landing page),
                // try extracting the actual embedded media/image/file URL from the HTML before yt-dlp!
                val embeddedMediaUrl = resolveEmbeddedDirectMediaFromHtml(task.url, task.refererUrl, effectiveCookies)
                if (!embeddedMediaUrl.isNullOrBlank() && embeddedMediaUrl != task.url) {
                    val mediaSubTask = task.copy(
                        url = embeddedMediaUrl,
                        refererUrl = task.refererUrl ?: task.url,
                        customCookies = if (runCatching { URL(embeddedMediaUrl).host.equals(URL(task.url).host, ignoreCase = true) }.getOrDefault(false)) {
                            effectiveCookies
                        } else {
                            runCatching { CookieManager.getInstance().getCookie(embeddedMediaUrl) }.getOrNull()
                        }
                    )
                    if (tryDirectHttpDownload(context, mediaSubTask, targetDir, cancelFlag, pauseFlag) { sub ->
                            task.progress = sub.progress
                            task.downloadedBytes = sub.downloadedBytes
                            task.totalBytes = sub.totalBytes
                            task.speedBytesPerSec = sub.speedBytesPerSec
                            task.speedText = sub.speedText
                            task.etaSeconds = sub.etaSeconds
                            task.state = sub.state
                            task.statusLine = sub.statusLine
                            task.outputPath = sub.outputPath
                            task.title = sub.title
                            onUpdate(task)
                        }
                    ) {
                        return@withContext
                    }
                }
            }

            // 3. Media / Social Video Download via yt-dlp + FFmpeg (with automatic YouTube / Shorts self-healing!)
            var ytSuccess = false
            if (isYouTubeUrl(task.url) && !task.audioOnly) {
                // Quality-aware multi-profile loop: a profile can "succeed" yet only
                // deliver 360p (e.g. android_vr without a PO token), so success alone
                // is not enough - keep trying the next profile until the finished
                // file actually reaches the requested resolution. The best file so
                // far is kept aside (renamed) so yt-dlp doesn't skip the retry as
                // "already downloaded"; inferior attempts are deleted.
                val requestedCap = task.quality.toIntOrNull() ?: 1080 // "best" -> accept 1080p+
                val profiles = listOf("yt_primary", "yt_cookies_web", "yt_ios_tv")
                val originalTitle = task.title
                var bestFile: File? = null
                var bestHeight = 0
                for ((index, profile) in profiles.withIndex()) {
                    if (index > 0) {
                        task.title = originalTitle
                        task.errorMessage = null
                        if (index == profiles.lastIndex) {
                            task.statusLine = "Auto-updating yt-dlp Nightly extractor & retrying YouTube…"
                            onUpdate(task)
                            runCatching { updateExtractor(context, nightly = true) }
                            if (pauseFlag.get() || cancelFlag.get()) return@withContext
                        } else {
                            task.statusLine = "That profile only gave ${bestHeight}p - trying another extractor for ${task.quality}…"
                            onUpdate(task)
                        }
                        val currentBest = bestFile
                        if (currentBest != null) {
                            val aside = File(targetDir, currentBest.name + ".keep${bestHeight}p")
                            var moved = false
                            if (currentBest.renameTo(aside)) {
                                moved = true
                            } else if (runCatching { currentBest.copyTo(aside, overwrite = true).exists() }.getOrDefault(false)) {
                                currentBest.delete()
                                moved = true
                            }
                            if (moved) bestFile = aside
                        }
                    }
                    // Reset so a "success" that resolves no file leaves actualHeight at 0
                    // (unknown) rather than carrying a stale height from a prior attempt.
                    task.actualHeight = 0
                    val ok = runYtDlpMediaDownload(
                        context,
                        task,
                        targetDir,
                        cancelFlag,
                        pauseFlag,
                        onUpdate,
                        ytClientProfile = profile
                    )
                    if (pauseFlag.get() || cancelFlag.get()) return@withContext
                    if (!ok) {
                        task.errorMessage = null
                        continue
                    }
                    ytSuccess = true
                    val h = task.actualHeight
                    val f = task.outputPath?.let { File(it) }
                    // Unknown height (h <= 0, retriever failed): keep this file as
                    // best rather than deleting a possibly-good download.
                    if (f != null && f.exists() && (h <= 0 || h > bestHeight)) {
                        bestFile?.let { existing ->
                            if (existing.absolutePath != f.absolutePath) {
                                runCatching { existing.delete() }
                            }
                        }
                        bestFile = f
                        if (h > 0) bestHeight = h
                    } else if (f != null && f.exists()) {
                        bestFile?.let { existing ->
                            if (f.absolutePath != existing.absolutePath) {
                                runCatching { f.delete() }
                            }
                        }
                    }
                    // Unknown height (retriever failed): accept rather than loop blindly.
                    if (h <= 0 || bestHeight >= requestedCap) break
                    // Reset for the next attempt; the best file so far stays on disk (aside).
                    task.outputPath = null
                    task.downloadedBytes = 0L
                    task.totalBytes = 0L
                    task.progress = 0f
                    task.streamIndex = 0
                    task.state = DownloadState.DOWNLOADING
                }
                if (ytSuccess && bestFile != null) {
                    val bf = bestFile
                    val suffix = ".keep${bestHeight}p"
                    val restored = if (bf.name.endsWith(suffix)) {
                        File(bf.parentFile, bf.name.removeSuffix(suffix))
                    } else {
                        bf
                    }
                    if (restored.absolutePath != bf.absolutePath && !restored.exists()) {
                        runCatching { bf.renameTo(restored) }
                    }
                    val finalFile = if (restored.exists()) restored else bf
                    task.outputPath = finalFile.absolutePath
                    task.title = finalFile.name
                    task.actualHeight = bestHeight
                    task.totalBytes = finalFile.length().coerceAtLeast(task.totalBytes)
                    task.downloadedBytes = task.totalBytes
                    task.progress = 100f
                    task.speedText = ""
                    task.etaSeconds = -1L
                    task.errorMessage = null
                    task.state = DownloadState.COMPLETE
                    task.statusLine = if (bestHeight > 0) {
                        "Saved · ${bestHeight}p to ${targetDir.absolutePath}"
                    } else {
                        "Saved to ${targetDir.absolutePath}"
                    }
                    onUpdate(task)
                }

            if (!ytSuccess && isInstagramUrl(task.url) && (task.audioOnly || (!task.videoOnly && task.quality == "best"))) {
                // Automatic Instagram Anonymous GraphQL / Embed fallback when yt-dlp hits login/rate-limit!
                task.reportedVideoHeight = 0 // The direct resolver does not report stream progress metadata.
                task.statusLine = "Trying Kestrel Instagram direct resolver…"
                onUpdate(task)
                val ig = resolveInstagramAnonymously(task.url)
                if (ig != null) {
                    val fallbackTask = task.copy(
                        url = ig.videoUrl,
                        title = if (isGenericTitle(task.title)) ig.title else task.title
                    )
                    if (tryDirectHttpDownload(context, fallbackTask, targetDir, cancelFlag, pauseFlag) { sub ->
                            task.progress = sub.progress
                            task.downloadedBytes = sub.downloadedBytes
                            task.totalBytes = sub.totalBytes
                            task.speedBytesPerSec = sub.speedBytesPerSec
                            task.speedText = sub.speedText
                            task.etaSeconds = sub.etaSeconds
                            task.state = sub.state
                            task.outputPath = sub.outputPath
                            task.title = sub.title
                            task.resumeCapability = sub.resumeCapability
                            task.resumeDetail = sub.resumeDetail
                            onUpdate(task)
                        }
                    ) {
                        if (pauseFlag.get() || cancelFlag.get()) return@withContext
                        if (task.audioOnly && !task.outputPath.isNullOrBlank()) {
                            extractMp3WithBundledFfmpeg(context, task, targetDir, onUpdate)
                        }
                        task.errorMessage = null
                        task.state = DownloadState.COMPLETE
                        task.progress = 100f
                        task.statusLine = "Saved to ${targetDir.absolutePath}"
                        onUpdate(task)
                        return@withContext
                    }
                }
                // Give a friendly, actionable message pointing straight to the 1-tap Instagram Login button!
                if (task.errorMessage?.contains("login required", ignoreCase = true) == true ||
                    task.errorMessage?.contains("rate-limit", ignoreCase = true) == true ||
                    task.errorMessage?.contains("not available", ignoreCase = true) == true
                ) {
                    task.availability = AvailabilityStatus.LOGIN_REQUIRED
                    task.availabilityDetail = "Sign-In Required - Tap 1-Sign-In"
                    task.errorMessage =
                        "Instagram requires login for this Reel on your IP. Tap 'Connect Instagram' on this card (or in Settings) once — then every Reel downloads effortlessly!"
                    onUpdate(task)
                }
            }
            if (!ytSuccess && !task.audioOnly && VideoQuality.requestedHeight(task.quality) != null &&
                !pauseFlag.get() && !cancelFlag.get()) {
                val reason = task.errorMessage.orEmpty()
                task.errorMessage = "Requested ${task.quality}p could not be downloaded. " +
                    "No lower quality was downloaded automatically. Try another quality or check sign-in/network. " + reason
                task.state = DownloadState.ERROR
                task.statusLine = "Requested quality unavailable or download failed"
                onUpdate(task)
            }
        } finally {
            activeCancelFlags.remove(task.id)
            activePauseFlags.remove(task.id)
            activeNativeProcs.remove(task.id)
        }
    }

    private fun populateQuickAvailability(task: DownloadTask) {
        when (task.kind) {
            TaskKind.TORRENT -> {
                task.availability = AvailabilityStatus.SWARM_READY
                task.availabilityDetail = "Swarm Ready (DHT + Trackers)"
                task.resumeCapability = ResumeCapability.SUPPORTED
                task.resumeDetail = "Resume Supported (.aria2 Pieces)"
            }
            TaskKind.DIRECT -> {
                runCatching {
                    val conn = (URL(task.url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "HEAD"
                        instanceFollowRedirects = true
                        connectTimeout = 4000
                        readTimeout = 4000
                        setRequestProperty("User-Agent", MOBILE_UA)
                    }
                    val code = conn.responseCode
                    val accept = conn.getHeaderField("Accept-Ranges")?.lowercase().orEmpty()
                    val finalUrl = conn.url.toString()
                    conn.disconnect()
                    if (code >= 400 && code != 405 && code != 403) {
                        task.availability = AvailabilityStatus.UNAVAILABLE
                        task.availabilityDetail = "Unavailable (HTTP $code)"
                        task.resumeCapability = ResumeCapability.UNSUPPORTED
                        task.resumeDetail = "Resume Unavailable"
                        return
                    }
                    var rangeOk = accept.contains("bytes")
                    if (!rangeOk && !accept.contains("none")) {
                        runCatching {
                            val rc = (URL(finalUrl).openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                instanceFollowRedirects = true
                                connectTimeout = 3500
                                readTimeout = 3500
                                setRequestProperty("User-Agent", MOBILE_UA)
                                setRequestProperty("Range", "bytes=0-0")
                            }
                            if (rc.responseCode == 206 || rc.getHeaderField("Content-Range") != null) rangeOk = true
                            rc.disconnect()
                        }
                    }
                    task.availability = AvailabilityStatus.AVAILABLE
                    task.availabilityDetail = "Available Online"
                    task.resumeCapability = if (rangeOk) ResumeCapability.SUPPORTED else ResumeCapability.UNSUPPORTED
                    task.resumeDetail = if (rangeOk) "Resume Supported (Byte-Range)" else "No Resume Support"
                }.onFailure {
                    task.availability = AvailabilityStatus.AVAILABLE
                    task.availabilityDetail = "Checking Stream…"
                }
            }
            TaskKind.MEDIA -> {
                task.availability = AvailabilityStatus.AVAILABLE
                task.availabilityDetail = "Available · Media Stream"
                task.resumeCapability = ResumeCapability.SUPPORTED
                task.resumeDetail = "Resume Supported (Fragment Continue)"
            }
        }
    }

    /**
     * Executes bundled `libaria2c.so` directly as a native child process for full
     * BitTorrent (`magnet:?` + `.torrent` DHT/peer exchange) AND 16-connection HTTP downloads!
     */
    private fun runAria2NativeDownload(
        context: Context,
        task: DownloadTask,
        targetDir: File,
        isTorrent: Boolean,
        cancelFlag: AtomicBoolean,
        pauseFlag: AtomicBoolean,
        onUpdate: (DownloadTask) -> Unit
    ): Boolean {
        val appCtx = context.applicationContext
        val binDir = File(appCtx.applicationInfo.nativeLibraryDir)
        val ariaBin = File(binDir, "libaria2c.so")
        if (!ariaBin.exists()) return false

        val baseDir = File(appCtx.noBackupFilesDir, YoutubeDL.baseName)
        val packagesDir = File(baseDir, "packages")
        val pythonLib = File(packagesDir, "python/usr/lib").absolutePath
        val ffmpegLib = File(packagesDir, "ffmpeg/usr/lib").absolutePath
        val ariaLib = File(packagesDir, "aria2c/usr/lib").absolutePath
        val caCert = File(packagesDir, "python/usr/etc/tls/cert.pem")

        val cmd = mutableListOf(
            ariaBin.absolutePath,
            "--dir=${targetDir.absolutePath}",
            "--continue=true",
            "--file-allocation=none",
            "--allow-overwrite=true",
            "--auto-file-renaming=false",
            "--summary-interval=1",
            "--console-log-level=warn",
            "--user-agent=$MOBILE_UA"
        )
        if (caCert.exists()) {
            cmd.add("--ca-certificate=${caCert.absolutePath}")
        } else {
            cmd.add("--check-certificate=false")
        }
        val spd = task.speedLimit.trim()
        if (spd.isNotEmpty() && spd != "0") {
            cmd.add("--max-overall-download-limit=$spd")
        }
        val taskPrx = task.proxyUrl?.trim().orEmpty()
        val verifiedAriaPrx = if (taskPrx.isNotEmpty() && VpnProxyManager.probeProxyEndpoint(taskPrx, 900).first) {
            taskPrx
        } else {
            VpnProxyManager.resolveEffectiveProxyUrl(context)
        }
        // aria2c --all-proxy supports http:// or https:// proxies (SOCKS5 is handled by system VPN or yt-dlp)
        if (verifiedAriaPrx.startsWith("http://", true) || verifiedAriaPrx.startsWith("https://", true)) {
            cmd.add("--all-proxy=$verifiedAriaPrx")
        }
        cmd.add("--disk-cache=32M")
        cmd.add("--max-tries=${task.retriesCount.coerceIn(1, 30)}")
        cmd.add("--connect-timeout=${task.socketTimeoutSec.coerceIn(5, 60)}")
        cmd.add("--timeout=${task.socketTimeoutSec.coerceIn(5, 60)}")

        if (isTorrent) {
            val normTarget = normalizeMagnetOrUrl(task.url)
            val combinedTrackers = buildList {
                addAll(PUBLIC_BT_TRACKERS.split(",").filter { it.isNotBlank() })
                task.extraTrackers.map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
            }.distinct().joinToString(",")

            cmd.addAll(
                listOf(
                    "--enable-dht=true",
                    "--enable-dht6=true",
                    "--bt-enable-lpd=true",
                    "--enable-peer-exchange=true",
                    "--bt-save-metadata=true",
                    "--bt-load-saved-metadata=true",
                    "--follow-torrent=true",
                    "--seed-time=${task.btSeedMinutes.coerceIn(0, 1440)}",
                    "--bt-max-peers=${task.btMaxPeers.coerceIn(20, 400)}",
                    "--bt-request-peer-speed-limit=2M",
                    "--bt-tracker=$combinedTrackers"
                )
            )
            val selFiles = task.selectTorrentFileIndices?.trim().orEmpty()
            if (selFiles.isNotEmpty()) {
                cmd.add("--select-file=$selFiles")
            }
            // Combine Magnet WebSeeds (ws=/as=) + any user-supplied HTTP/FTP Mirror URLs so Aria2c
            // pulls from HTTP mirrors AND BitTorrent peers simultaneously!
            val webSeeds = buildList {
                if (normTarget.startsWith("magnet:?", ignoreCase = true)) {
                    addAll(parseMagnetMetadata(normTarget).webSeeds)
                }
                task.mirrorUrls.map { it.trim() }
                    .filter { it.startsWith("http://", true) || it.startsWith("https://", true) || it.startsWith("ftp://", true) }
                    .forEach { add(it) }
            }.distinct()

            if (!task.localTorrentPath.isNullOrBlank()) {
                cmd.add(task.localTorrentPath)
                webSeeds.forEach { cmd.add(it) }
            } else {
                // Inject extra HTTP mirror URLs as &ws= WebSeeds on the magnet URI so aria2c swarms them together!
                val enrichedMagnet = if (webSeeds.isNotEmpty() && normTarget.startsWith("magnet:?", true)) {
                    val existingWs = parseMagnetMetadata(normTarget).webSeeds.toSet()
                    val extraWs = webSeeds.filter { it !in existingWs }
                        .joinToString("") { "&ws=${URLEncoder.encode(it, "UTF-8")}" }
                    "$normTarget$extraWs"
                } else {
                    normTarget
                }
                cmd.add(enrichedMagnet)
            }
        } else {
            val cleanMirrors = task.mirrorUrls
                .map { it.trim() }
                .filter { it.startsWith("http://", true) || it.startsWith("https://", true) || it.startsWith("ftp://", true) }
                .filter { !it.equals(task.url.trim(), ignoreCase = true) }
                .distinct()
            val conns = task.connections.coerceIn(1, 32)
            val perServer = conns.coerceIn(1, 16) // aria2c caps max-connection-per-server at 16, split up to 32+
            val totalSplits = (conns + cleanMirrors.size * 4).coerceIn(1, 32)
            cmd.addAll(
                listOf(
                    "--split=$totalSplits",
                    "--max-connection-per-server=$perServer",
                    "--min-split-size=1M"
                )
            )
            val customClean = sanitizeFileName(task.title, "")
            if (customClean.isNotBlank() && !isGenericTitle(customClean)) {
                val urlExt = Uri.parse(task.url).lastPathSegment?.substringAfterLast('.', "").orEmpty()
                val outName = if (customClean.contains('.') || urlExt.isBlank()) customClean else "$customClean.$urlExt"
                cmd.add("--out=$outName")
            }
            if (!task.refererUrl.isNullOrBlank()) {
                cmd.add("--referer=${task.refererUrl}")
            }
            if (!task.customCookies.isNullOrBlank()) {
                cmd.add("--header=Cookie: ${task.customCookies}")
            }
            if (!task.customHeaders.isNullOrBlank()) {
                task.customHeaders.lineSequence()
                    .map { it.trim() }
                    .filter { it.contains(":") }
                    .forEach { hdr -> cmd.add("--header=$hdr") }
            }
            // Passing primary URL + all Mirror URLs to a single aria2c invocation tells aria2c
            // to swarm chunks across ALL mirrors simultaneously with automatic dead-mirror failover!
            cmd.add(task.url.trim())
            cleanMirrors.forEach { cmd.add(it) }
        }

        val mirrorCount = task.mirrorUrls.count { it.isNotBlank() }
        task.state = DownloadState.DOWNLOADING
        task.statusLine = when {
            isTorrent && mirrorCount > 0 -> "Connecting to BitTorrent DHT + $mirrorCount WebSeed mirror(s)…"
            isTorrent -> "Connecting to BitTorrent peers & 25 DHT trackers…"
            mirrorCount > 0 -> "Downloading across ${1 + mirrorCount} mirrors (${task.connections}× parallel)…"
            else -> "Downloading (${task.connections}× parallel connections)…"
        }
        onUpdate(task)

        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment().apply {
            this["LD_LIBRARY_PATH"] = "$ariaLib:$pythonLib:$ffmpegLib:${binDir.absolutePath}"
            this["HOME"] = targetDir.absolutePath
            this["TMPDIR"] = appCtx.cacheDir.absolutePath
        }

        val proc = try {
            pb.start()
        } catch (_: Throwable) {
            return false
        }
        activeNativeProcs[task.id] = proc

        // Parse aria2c live summary lines: [#abc 12MiB/45MiB(26%) CN:8 SD:4 DL:5.2MiB ETA:6s]
        val sizePairRe = Regex("""([\d.]+[KMGT]?i?B)/([\d.]+[KMGT]?i?B)\s*\((\d+(?:\.\d+)?)%\)""")
        val pctRe = Regex("""\((\d+(?:\.\d+)?)%\)""")
        val dlRe = Regex("""DL:\s*([0-9.]+[KMGT]?i?B)(?:/s)?""", RegexOption.IGNORE_CASE)
        val etaRe = Regex("""ETA:([0-9hms]+)""")
        val cnRe = Regex("""CN:(\d+)""")
        val sdRe = Regex("""SD:(\d+)""")
        val fileRe = Regex("""Download complete:\s*(.+)""")
        val lastErrors = ArrayDeque<String>(6)

        var sawTorrentPayload = false

        // Read char-by-char splitting on BOTH '\r' and '\n' so aria2c carriage-return progress
        // updates fire immediately instead of blocking until a newline!
        InputStreamReader(proc.inputStream).use { reader ->
            val sb = StringBuilder(256)
            fun processAriaLine(rawLine: String) {
                val ln = rawLine.trim()
                if (ln.isEmpty()) return

                val isMetadataOnlyLine = isTorrent && ln.contains("METADATA", ignoreCase = true)
                if (isMetadataOnlyLine && !sawTorrentPayload) {
                    task.statusLine = "Fetching magnet metadata from DHT peers…"
                    onUpdate(task)
                    return
                }

                sizePairRe.find(ln)?.let { m ->
                    val dlB = parseSizeToBytes(m.groupValues[1])
                    val totB = parseSizeToBytes(m.groupValues[2])
                    if (isTorrent && totB in 1L..524_288L && !sawTorrentPayload && task.totalBytes > 524_288L) {
                        // Ignore tiny .torrent metadata piece so percentage doesn't jump to 100% prematurely
                        return
                    }
                    if (totB > 524_288L || !isTorrent) sawTorrentPayload = true
                    if (dlB >= 0L) task.downloadedBytes = dlB
                    if (totB > 0L) task.totalBytes = totB
                    if (totB > 0L && dlB >= 0L) {
                        val exactPct = ((dlB * 100.0) / totB).toFloat().coerceIn(0f, 99.9f)
                        task.progress = exactPct
                    }
                }
                if (task.totalBytes <= 0L) {
                    pctRe.find(ln)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let {
                        task.progress = it.coerceIn(0f, 99.9f)
                    }
                }
                dlRe.find(ln)?.groupValues?.getOrNull(1)?.let { spdToken ->
                    val spdB = parseSizeToBytes(spdToken)
                    task.speedBytesPerSec = spdB
                    task.speedText = if (spdB > 0L) "${formatBytes(spdB)}/s" else "$spdToken/s"
                }
                cnRe.find(ln)?.groupValues?.getOrNull(1)?.let { cn ->
                    val sd = sdRe.find(ln)?.groupValues?.getOrNull(1)
                    task.peersText = if (sd != null) "$cn peers ($sd seeds)" else "${cn}× parts"
                }
                etaRe.find(ln)?.groupValues?.getOrNull(1)?.let { rawEta ->
                    task.etaSeconds = parseAriaEta(rawEta)
                }
                fileRe.find(ln)?.groupValues?.getOrNull(1)?.trim()?.let { p ->
                    val f = File(p)
                    if (f.exists() && !f.name.endsWith(".torrent") && !f.name.contains("[METADATA]", true)) {
                        sawTorrentPayload = true
                        task.outputPath = f.absolutePath
                        task.title = f.name
                    }
                }
                if (ln.contains("error", ignoreCase = true) || ln.contains("Exception", ignoreCase = true)) {
                    if (lastErrors.size >= 5) lastErrors.removeFirst()
                    lastErrors.addLast(ln)
                }
                onUpdate(task)
            }

            val buf = CharArray(512)
            while (true) {
                if (pauseFlag.get() || cancelFlag.get()) {
                    proc.destroy()
                    break
                }
                val n = reader.read(buf)
                if (n < 0) {
                    if (sb.isNotEmpty()) processAriaLine(sb.toString())
                    break
                }
                for (i in 0 until n) {
                    val ch = buf[i]
                    if (ch == '\r' || ch == '\n') {
                        if (sb.isNotEmpty()) {
                            processAriaLine(sb.toString())
                            sb.setLength(0)
                        }
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }

        val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
        if (pauseFlag.get()) {
            task.state = DownloadState.PAUSED
            task.speedText = ""
            task.speedBytesPerSec = 0L
            task.etaSeconds = -1L
            task.statusLine = "Paused - Tap Resume to continue"
            onUpdate(task)
            return true
        }
        if (cancelFlag.get()) {
            task.state = DownloadState.CANCELED
            task.speedText = ""
            task.speedBytesPerSec = 0L
            task.statusLine = "Canceled"
            onUpdate(task)
            return true
        }

        if (exitCode == 0) {
            val resolved = resolveFinishedFile(targetDir, task.outputPath, task.createdAt)
            if (resolved != null) {
                // Guard: if a direct link secretly saved HTML (and user didn't request an .html file),
                // delete both the fake file + any .aria2 control file and fall through to HTML-unwrapper / yt-dlp!
                if (!isTorrent && looksLikeHtmlFile(resolved)) {
                    File("${resolved.absolutePath}.aria2").delete()
                    resolved.delete()
                    task.outputPath = null
                    task.downloadedBytes = 0L
                    task.progress = 0f
                    return false
                }
                task.outputPath = resolved.absolutePath
                task.title = resolved.name
                task.totalBytes = resolved.length().coerceAtLeast(task.totalBytes)
                task.downloadedBytes = task.totalBytes
                scanFileForGallery(context, resolved)
            }
            task.progress = 100f
            task.speedText = ""
            task.speedBytesPerSec = 0L
            task.etaSeconds = 0
            task.state = DownloadState.COMPLETE
            task.statusLine = "Saved to ${targetDir.absolutePath}"
            onUpdate(task)
            return true
        }

        if (isTorrent) {
            task.state = DownloadState.ERROR
            task.speedText = ""
            task.errorMessage = lastErrors.lastOrNull() ?: "Torrent download failed (exit $exitCode)"
            onUpdate(task)
            return true
        }
        return false
    }

    /** Real vertical resolution of a downloaded video file (0 = unknown / audio-only). */
    private fun probeVideoHeight(file: File): Int {
        if (!file.exists() || file.length() == 0L) return 0
        val retriever = MediaMetadataRetriever()
        return runCatching {
            retriever.setDataSource(file.absolutePath)
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            // Portrait phone videos store width>height with a 90/270 rotation tag.
            if (rotation == 90 || rotation == 270) maxOf(h, w) else h
        }.getOrDefault(0).also {
            runCatching { retriever.release() }
        }
    }

    private fun runYtDlpMediaDownload(
        context: Context,
        task: DownloadTask,
        targetDir: File,
        cancelFlag: AtomicBoolean,
        pauseFlag: AtomicBoolean,
        onUpdate: (DownloadTask) -> Unit,
        ytClientProfile: String = "default"
    ): Boolean {
        return try {
            task.reportedVideoHeight = 0
            task.state = DownloadState.DOWNLOADING
            task.statusLine = if (task.downloadedBytes > 0L) "Resuming media stream…" else "Preparing media streams…"
            onUpdate(task)

            val isYt = isYouTubeUrl(task.url)
            val effectiveTargetUrl = if (isYt) canonicalizeYouTubeUrl(task.url) else task.url

            val cleanCustom = sanitizeFileName(task.title, "")
            val generic = isGenericTitle(cleanCustom)

            val outTemplate = when {
                task.playlist -> "${targetDir.absolutePath}/%(playlist_title)s/%(playlist_index)03d - %(title).150B.%(ext)s"
                !generic -> "${targetDir.absolutePath}/$cleanCustom.%(ext)s"
                else -> "${targetDir.absolutePath}/%(title).170B [%(id)s].%(ext)s"
            }

            val req = YoutubeDLRequest(effectiveTargetUrl).apply {
                addOption("--newline")
                addOption("--progress")
                addOption("--no-quiet")
                addOption("--continue")
                addOption("--part")
                addOption("--no-mtime")
                addOption("--no-check-certificates")
                addOption("--windows-filenames")
                addOption("--trim-filenames", "180")
                addOption("--http-chunk-size", "10M")
                addOption("--buffer-size", "64K")
                addOption("--concurrent-fragments", task.connections.coerceIn(1, 32).toString())
                addOption("--retries", task.retriesCount.coerceIn(1, 30).toString())
                addOption("--fragment-retries", task.retriesCount.coerceIn(1, 30).toString())
                addOption("--socket-timeout", task.socketTimeoutSec.coerceIn(5, 60).toString())
                addOption("-o", outTemplate)
                // Machine-readable live telemetry line alongside standard [download] progress lines!
                // Include fragment_index / fragment_count so HLS (.m3u8) & DASH chunked streams report exact percentage!
                addOption(
                    "--progress-template",
                    "download:__KPROG__|%(progress._percent_str)s|%(progress.downloaded_bytes)s|%(progress.total_bytes)s|%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s|%(progress.fragment_index)s|%(progress.fragment_count)s|%(info.height)s|%(info.vcodec)s|%(info.id)s"
                )

                when {
                    isYt && ytClientProfile == "yt_primary" -> {
                        // Primary profile: iOS/Web/VisionOS first. android_vr used to
                        // lead this list to dodge PO-token issues, but YouTube now
                        // only serves 360p (format 18) to android_vr without one,
                        // so it must not come first any more.
                        addOption("--extractor-args", "youtube:player_client=ios,web,mweb,visionos")
                    }
                    isYt && ytClientProfile == "yt_cookies_web" -> {
                        // Secondary profile: Web + MWeb with saved Google/YouTube cookies (unlocks age-gated / members videos)
                        applySavedCookiesIfAvailable(context, this, targetUrl = effectiveTargetUrl)
                        addOption("--extractor-args", "youtube:player_client=web,mweb,ios")
                    }
                    isYt && ytClientProfile == "yt_ios_tv" -> {
                        // Last-resort profile (after nightly extractor update):
                        // VisionOS/Android/Web-embedded, with TV/android_vr only at the end.
                        addOption("--extractor-args", "youtube:player_client=visionos,android,web_embedded,tv,android_vr")
                    }
                    else -> {
                        applySavedCookiesIfAvailable(context, this, targetUrl = effectiveTargetUrl)
                        if (!task.refererUrl.isNullOrBlank()) {
                            addOption("--referer", task.refererUrl)
                        }
                        if (!task.customCookies.isNullOrBlank()) {
                            addOption("--add-header", "Cookie:${task.customCookies}")
                        }
                    }
                }
                if (!task.customHeaders.isNullOrBlank()) {
                    task.customHeaders.lineSequence()
                        .map { it.trim() }
                        .filter { it.contains(":") }
                        .forEach { hdr -> addOption("--add-header", hdr) }
                }
                val taskProxy = task.proxyUrl?.trim().orEmpty()
                val verifiedProxy = if (taskProxy.isNotEmpty() && VpnProxyManager.probeProxyEndpoint(taskProxy, 900).first) {
                    taskProxy
                } else {
                    VpnProxyManager.resolveEffectiveProxyUrl(context)
                }
                if (verifiedProxy.isNotEmpty()) {
                    addOption("--proxy", verifiedProxy)
                }

                val spd = task.speedLimit.trim()
                if (spd.isNotEmpty() && spd != "0") {
                    addOption("--limit-rate", spd)
                }

                if (task.playlist || !task.playlistItemsSpec.isNullOrBlank()) {
                    addOption("--yes-playlist")
                    if (!task.playlistItemsSpec.isNullOrBlank()) {
                        addOption("--playlist-items", task.playlistItemsSpec.trim())
                    }
                } else {
                    addOption("--no-playlist")
                }

                if (task.liveFromStart) {
                    addOption("--live-from-start")
                }
                if (task.splitChapters) {
                    addOption("--split-chapters")
                }
                if (task.saveThumbnailFile) {
                    addOption("--write-thumbnail")
                    addOption("--convert-thumbnails", "jpg")
                }

                // Optional SponsorBlock Sponsor-Segment Removal & Metadata/Thumbnail Embedding
                if (task.sponsorBlock) {
                    addOption("--sponsorblock-remove", "sponsor,selfpromo")
                }
                if (task.embedMetadata) {
                    addOption("--embed-metadata")
                    addOption("--embed-chapters")
                    if (task.audioOnly) {
                        addOption("--embed-thumbnail")
                    }
                }

                // Optional Clip Trimmer (e.g. 01:15 to 02:45) using bundled FFmpeg
                if (!task.clipStart.isNullOrBlank() || !task.clipEnd.isNullOrBlank()) {
                    val startVal = task.clipStart?.trim()?.takeIf { it.isNotEmpty() } ?: "0"
                    val endVal = task.clipEnd?.trim()?.takeIf { it.isNotEmpty() } ?: "inf"
                    addOption("--download-sections", "*$startVal-$endVal")
                    addOption("--force-keyframes-at-cuts")
                }

                // Optional Subtitle / Caption Embedding (Auto-Subs + Manual Subs)
                if (task.embedSubtitles && !task.audioOnly) {
                    addOption("--embed-subs")
                    addOption("--write-auto-subs")
                    addOption("--sub-langs", "en.*,all,-live_chat")
                }

                if (task.audioOnly) {
                    val af = task.audioFormat.lowercase().takeIf { it in setOf("mp3", "m4a", "flac", "opus", "wav") } ?: "mp3"
                    addOption("-f", "bestaudio/best")
                    addOption("--extract-audio")
                    addOption("--audio-format", af)
                    addOption("--audio-quality", "0")
                } else {
                    addOption("-f", VideoQuality.formatSelector(task.quality, task.videoOnly))
                    val sortSpec = buildList {
                        if (task.quality != "best") add("res:${task.quality}") else add("res")
                        when (task.preferCodec.lowercase()) {
                            "h264" -> add("vcodec:h264")
                            "hevc" -> add("vcodec:h265")
                            "av1" -> add("vcodec:av01")
                        }
                        if (task.container == "mp4") {
                            add("vext:mp4")
                            add("aext:m4a")
                        }
                    }.joinToString(",")
                    addOption("-S", sortSpec)
                    addOption("--merge-output-format", if (task.container == "mkv") "mkv" else "mp4/mkv")
                }
            }

            val speedRegex = Regex("""at\s+([\d.]+\s*[KMGT]?i?B)/s""", RegexOption.IGNORE_CASE)
            val sizeOfRegex = Regex("""of\s+~?\s*([\d.]+\s*[KMGT]?i?B)""", RegexOption.IGNORE_CASE)
            val pctLineRegex = Regex("""\[download\]\s+(\d+(?:\.\d+)?)%""")
            val destRegex = Regex("""(?:Destination:\s*|Merging formats into\s+"?)([^"\r\n]+)""")

            // Track multi-part DASH streams (Part 1 = Video, Part 2 = Audio) so total & downloaded bytes
            // and percentage accumulate monotonically instead of jumping 0 -> 100% -> 0% or freezing at 0%!
            var completedPartsBytes = 0L
            var currentPartTotal = 0L
            var currentPartDone = 0L
            var currentPartPct = 0f
            var knownFullTotal = task.totalBytes
            val expectsDualStream = !task.audioOnly && !task.videoOnly && !task.playlist
            var highWaterProgress = if (task.progress in 0f..99.5f) task.progress else 0f
            var lastSpeedSampleMs = System.currentTimeMillis()
            var lastSpeedSampleBytes = 0L

            fun computeMonotonicMediaProgress(rawPartPct: Float): Float {
                val cleanPartPct = rawPartPct.coerceIn(0f, 100f)
                // Case 1: Combined totalBytes is reliably known (and bigger than just Part 1 when dual stream)
                if (task.totalBytes > 0L && task.downloadedBytes > 0L &&
                    (!expectsDualStream || task.streamIndex > 1 || knownFullTotal > 0L)
                ) {
                    val bytePct = ((task.downloadedBytes * 100.0) / task.totalBytes).toFloat().coerceIn(0f, 99.4f)
                    if (bytePct > highWaterProgress) highWaterProgress = bytePct
                    return highWaterProgress
                }
                // Case 2: Dual-stream DASH where totalBytes of Audio isn't known yet during Part 1 (Video ~88%, Audio ~11%)
                val weighted = if (expectsDualStream) {
                    when {
                        task.streamIndex <= 1 -> cleanPartPct * 0.88f
                        else -> 88f + (cleanPartPct * 0.114f)
                    }
                } else {
                    cleanPartPct * 0.994f
                }
                if (weighted > highWaterProgress) {
                    highWaterProgress = weighted.coerceIn(0f, 99.4f)
                }
                return highWaterProgress
            }

            var currentVideoId: String? = null
            activeYtDlpIds.add(task.id)
            val response = try {
                YoutubeDL.getInstance().execute(
                    req,
                    task.id,
                    true
                ) { progress, etaInSeconds, line ->
                    if (pauseFlag.get() || cancelFlag.get()) {
                        return@execute
                    }
                    if (etaInSeconds >= 0L) {
                        task.etaSeconds = etaInSeconds
                    }
                var parsedLinePct = -1f

                if (!line.isNullOrBlank()) {
                    // 1) Parse exact numeric telemetry from --progress-template:
                    //    __KPROG__|_percent_str|downloaded_bytes|total_bytes|total_bytes_estimate|speed|eta|frag_idx|frag_cnt
                    if (line.contains("__KPROG__|")) {
                        val payload = line.substringAfter("__KPROG__|").trim()
                        val parts = payload.split('|')
                        val pctStrVal = parts.getOrNull(0)?.replace("%", "")?.trim()?.toFloatOrNull() ?: -1f
                        val dlB = parts.getOrNull(1)?.toDoubleOrNull()?.toLong() ?: -1L
                        val totExact = parts.getOrNull(2)?.toDoubleOrNull()?.toLong() ?: -1L
                        val totEst = parts.getOrNull(3)?.toDoubleOrNull()?.toLong() ?: -1L
                        val totB = if (totExact > 0L) totExact else totEst
                        val spdF = parts.getOrNull(4)?.toDoubleOrNull() ?: -1.0
                        val etaS = parts.getOrNull(5)?.toDoubleOrNull()?.toLong() ?: -1L
                        val fragIdx = parts.getOrNull(6)?.toDoubleOrNull()?.toLong() ?: -1L
                        val fragCnt = parts.getOrNull(7)?.toDoubleOrNull()?.toLong() ?: -1L
                        val itemId = parts.getOrNull(10)?.trim()?.takeIf { it.isNotEmpty() && it != "NA" }
                        if (itemId != null && currentVideoId != itemId) {
                            currentVideoId = itemId
                            task.reportedVideoHeight = 0
                        }
                        val codec = parts.getOrNull(9)?.trim()
                        if (!task.audioOnly && !codec.equals("none", ignoreCase = true)) {
                            task.reportedVideoHeight = VideoQuality.reportedVideoHeight(parts.getOrNull(8), codec) ?: 0
                        }

                        // Detect rollover to next stream part (e.g. Video finished -> Audio starts at small dlB)
                        if (dlB >= 0L && currentPartDone > 1_048_576L && dlB < currentPartDone / 4) {
                            completedPartsBytes += currentPartTotal.coerceAtLeast(currentPartDone)
                            currentPartTotal = 0L
                            currentPartDone = 0L
                            currentPartPct = 0f
                            if (task.streamIndex < 2) task.streamIndex = 2 else task.streamIndex += 1
                        }

                        if (totB > 0L) {
                            currentPartTotal = totB
                            val combined = completedPartsBytes + currentPartTotal
                            if (combined > task.totalBytes) {
                                task.totalBytes = combined
                            } else if (knownFullTotal > 0L && task.totalBytes < knownFullTotal) {
                                task.totalBytes = knownFullTotal
                            }
                        }

                        if (dlB >= 0L) {
                            currentPartDone = dlB
                            val combinedDone = completedPartsBytes + currentPartDone
                            if (combinedDone >= task.downloadedBytes || task.streamIndex <= 1) {
                                task.downloadedBytes = combinedDone
                            }
                            if (task.totalBytes > 0L && task.downloadedBytes > task.totalBytes) {
                                task.totalBytes = task.downloadedBytes
                            }
                        }

                        // Compute current stream part percentage from exact bytes, _percent_str, or HLS fragments!
                        val candidatePartPct = when {
                            currentPartTotal > 0L && currentPartDone >= 0L ->
                                ((currentPartDone * 100.0) / currentPartTotal).toFloat().coerceIn(0f, 100f)
                            pctStrVal in 0f..100f -> pctStrVal
                            fragCnt > 0L && fragIdx >= 0L ->
                                ((fragIdx * 100.0) / fragCnt).toFloat().coerceIn(0f, 100f)
                            else -> -1f
                        }
                        if (candidatePartPct >= 0f) {
                            currentPartPct = candidatePartPct
                            parsedLinePct = candidatePartPct
                        }
                        if (fragCnt > 0L && fragIdx >= 0L && totB <= 0L) {
                            task.peersText = "Frag $fragIdx/$fragCnt"
                        }

                        if (spdF > 0.0) {
                            val spdLong = spdF.toLong()
                            task.speedBytesPerSec = spdLong
                            task.speedText = "${formatBytes(spdLong)}/s"
                        } else if (task.downloadedBytes > lastSpeedSampleBytes) {
                            val now = System.currentTimeMillis()
                            val dtMs = now - lastSpeedSampleMs
                            if (dtMs >= 450L) {
                                val computedSpd = ((task.downloadedBytes - lastSpeedSampleBytes) * 1000L) / dtMs
                                if (computedSpd > 0L) {
                                    task.speedBytesPerSec = computedSpd
                                    task.speedText = "${formatBytes(computedSpd)}/s"
                                }
                                lastSpeedSampleMs = now
                                lastSpeedSampleBytes = task.downloadedBytes
                            }
                        }

                        if (etaS >= 0L) {
                            task.etaSeconds = etaS
                        } else if (task.speedBytesPerSec > 0L && task.totalBytes > task.downloadedBytes) {
                            task.etaSeconds = (task.totalBytes - task.downloadedBytes) / task.speedBytesPerSec
                        }

                        task.state = DownloadState.DOWNLOADING
                        task.statusLine = if (task.streamIndex > 1) {
                            "Downloading Audio Stream (Part ${task.streamIndex})…"
                        } else {
                            "Downloading…"
                        }
                    }

                    // 2) Also parse standard [download] / [Merger] lines for Destination, stream parts & fallback
                    if (line.contains("[download] Destination:")) {
                        if (currentPartDone > 0L || currentPartTotal > 0L) {
                            completedPartsBytes += currentPartTotal.coerceAtLeast(currentPartDone)
                            currentPartTotal = 0L
                            currentPartDone = 0L
                            currentPartPct = 0f
                        }
                        task.streamIndex += 1
                    }

                    sizeOfRegex.find(line)?.groupValues?.getOrNull(1)?.let { szStr ->
                        val parsedPart = parseSizeToBytes(szStr)
                        if (parsedPart > 0L) {
                            currentPartTotal = parsedPart
                            val combined = completedPartsBytes + currentPartTotal
                            if (combined > task.totalBytes) {
                                task.totalBytes = combined
                            } else if (knownFullTotal > 0L && task.totalBytes < knownFullTotal) {
                                task.totalBytes = knownFullTotal
                            }
                        }
                    }

                    speedRegex.find(line)?.groupValues?.getOrNull(1)?.let { spdUnit ->
                        val cleanSpd = spdUnit.replace(" ", "")
                        val spdB = parseSizeToBytes(cleanSpd)
                        if (spdB > 0L) {
                            task.speedBytesPerSec = spdB
                            task.speedText = "${formatBytes(spdB)}/s"
                        }
                    }

                    pctLineRegex.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let { p ->
                        if (parsedLinePct < 0f) {
                            parsedLinePct = p.coerceIn(0f, 100f)
                        }
                    }

                    if (line.contains("[Merger]") || line.contains("[ExtractAudio]") || line.contains("[Fixup")) {
                        task.state = DownloadState.MERGING
                        task.speedBytesPerSec = 0L
                        task.speedText = ""
                        if (task.totalBytes > 0L && task.downloadedBytes < task.totalBytes) {
                            task.downloadedBytes = task.totalBytes
                        }
                        highWaterProgress = 99.5f
                        task.progress = 99.5f
                        task.statusLine = "Merging Video + Audio streams with FFmpeg…"
                    } else if (line.contains("[download]")) {
                        task.state = DownloadState.DOWNLOADING
                        task.statusLine = if (task.streamIndex > 1) "Downloading Audio Stream (Part ${task.streamIndex})…" else "Downloading…"
                    }

                    destRegex.find(line)?.groupValues?.getOrNull(1)?.trim()?.trim('"')?.let { pathCandidate ->
                        val f = File(pathCandidate)
                        if (f.parentFile != null) {
                            task.outputPath = f.absolutePath
                            if (generic && !f.nameWithoutExtension.matches(Regex(""".*\.[fa]\d+$"""))) {
                                task.title = f.nameWithoutExtension
                            }
                        }
                    }
                }

                // IMPORTANT: Prefer our exact parsedLinePct over youtubedl-android's `progress`, because
                // youtubedl-android returns 0f on every custom `--progress-template` line that lacks `%`!
                val effectivePartPct = when {
                    parsedLinePct >= 0f -> parsedLinePct
                    progress > 0f -> progress.coerceIn(0f, 100f)
                    progress == 0f && !line.orEmpty().contains("__KPROG__|") && line.orEmpty().contains("0.0%") -> 0f
                    else -> -1f
                }
                if (effectivePartPct >= 0f && task.state != DownloadState.MERGING) {
                    if (!line.orEmpty().contains("__KPROG__|") && currentPartTotal > 0L) {
                        currentPartDone = ((currentPartTotal * effectivePartPct) / 100.0).toLong()
                        val combinedDone = completedPartsBytes + currentPartDone
                        if (combinedDone > task.downloadedBytes) {
                            task.downloadedBytes = combinedDone
                        }
                    }
                    task.progress = computeMonotonicMediaProgress(effectivePartPct)
                }
                onUpdate(task)
            }
            } finally {
                activeYtDlpIds.remove(task.id)
            }

            val resolvedFile = resolveFinishedFile(targetDir, task.outputPath, task.createdAt)
            if (resolvedFile != null) {
                task.outputPath = resolvedFile.absolutePath
                task.title = resolvedFile.name
                task.totalBytes = resolvedFile.length().coerceAtLeast(task.totalBytes)
                task.downloadedBytes = task.totalBytes
                task.actualHeight = if (task.audioOnly) 0 else probeVideoHeight(resolvedFile)
                scanFileForGallery(context, resolvedFile)
            } else if (response.out.isNotBlank()) {
                response.out.lineSequence().lastOrNull { it.isNotBlank() }?.let {
                    val f = File(it.trim())
                    if (f.exists()) {
                        task.outputPath = f.absolutePath
                        task.title = f.name
                        task.totalBytes = f.length().coerceAtLeast(task.totalBytes)
                        task.downloadedBytes = task.totalBytes
                        task.actualHeight = if (task.audioOnly) 0 else probeVideoHeight(f)
                        scanFileForGallery(context, f)
                    }
                }
            }

            task.progress = 100f
            task.speedText = ""
            task.speedBytesPerSec = 0L
            task.etaSeconds = 0
            task.state = DownloadState.COMPLETE
            task.statusLine = "Saved to ${targetDir.absolutePath}"
            onUpdate(task)
            true
        } catch (_: YoutubeDL.CanceledException) {
            if (pauseFlag.get()) {
                task.state = DownloadState.PAUSED
                task.speedText = ""
                task.speedBytesPerSec = 0L
                task.etaSeconds = -1L
                task.statusLine = "Paused - Tap Resume to continue"
            } else {
                task.state = DownloadState.CANCELED
                task.speedText = ""
                task.speedBytesPerSec = 0L
                task.statusLine = "Canceled"
            }
            onUpdate(task)
            false
        } catch (t: Throwable) {
            if (pauseFlag.get()) {
                task.state = DownloadState.PAUSED
                task.etaSeconds = -1L
                task.statusLine = "Paused - Tap Resume to continue"
            } else if (cancelFlag.get()) {
                task.state = DownloadState.CANCELED
                task.statusLine = "Canceled"
            } else {
                task.state = DownloadState.ERROR
                val cleanErr = (t.message ?: "Download failed")
                    .lineSequence()
                    .firstOrNull { it.contains("ERROR:", ignoreCase = true) }
                    ?.substringAfter("ERROR:")
                    ?.trim()
                    ?: (t.message?.take(240) ?: "Download failed")
                task.errorMessage = cleanErr
                task.statusLine = "Failed"
            }
            task.speedText = ""
            task.speedBytesPerSec = 0L
            onUpdate(task)
            false
        }
    }

    private fun applySavedCookiesIfAvailable(context: Context, req: YoutubeDLRequest, targetUrl: String = "") {
        val cf = cookiesFile(context)
        if (cf.exists() && cf.length() > 20L) {
            req.addOption("--cookies", cf.absolutePath)
            // Do NOT force User-Agent header on YouTube — yt-dlp selects the exact client UA per player_client!
            if (!isYouTubeUrl(targetUrl)) {
                req.addOption("--add-header", "User-Agent:$MOBILE_UA")
            }
        }
    }

    private fun extractMp3WithBundledFfmpeg(
        context: Context,
        task: DownloadTask,
        targetDir: File,
        onUpdate: (DownloadTask) -> Unit
    ) {
        val src = File(task.outputPath ?: return)
        if (!src.exists()) return
        val appCtx = context.applicationContext
        val binDir = File(appCtx.applicationInfo.nativeLibraryDir)
        val ffmpegBin = File(binDir, "libffmpeg.so")
        if (!ffmpegBin.exists()) return
        val mp3Out = uniqueFile(targetDir, "${src.nameWithoutExtension}.mp3")
        task.state = DownloadState.MERGING
        task.statusLine = "Extracting MP3 audio…"
        onUpdate(task)

        val baseDir = File(appCtx.noBackupFilesDir, YoutubeDL.baseName)
        val ffmpegLib = File(baseDir, "packages/ffmpeg/usr/lib").absolutePath
        runCatching {
            val pb = ProcessBuilder(
                ffmpegBin.absolutePath, "-y", "-i", src.absolutePath,
                "-vn", "-acodec", "libmp3lame", "-q:a", "0", mp3Out.absolutePath
            )
            pb.environment()["LD_LIBRARY_PATH"] = "$ffmpegLib:${binDir.absolutePath}"
            val p = pb.start()
            if (p.waitFor() == 0 && mp3Out.exists() && mp3Out.length() > 0L) {
                src.delete()
                task.outputPath = mp3Out.absolutePath
                task.title = mp3Out.name
                scanFileForGallery(context, mp3Out)
            }
        }
    }

    fun pauseDownload(taskId: String) {
        activePauseFlags[taskId]?.set(true)
        activeNativeProcs.remove(taskId)?.let { proc ->
            runCatching { proc.destroy() }
        }
        if (activeYtDlpIds.remove(taskId) && initDone.get()) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(taskId) }
        }
    }

    fun pauseAllActive() {
        activePauseFlags.keys.toList().forEach { pauseDownload(it) }
    }

    fun cancelDownload(taskId: String) {
        activeCancelFlags[taskId]?.set(true)
        activeNativeProcs.remove(taskId)?.let { proc ->
            runCatching { proc.destroy() }
        }
        if (activeYtDlpIds.remove(taskId) && initDone.get()) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(taskId) }
        }
    }

    fun cancelAllActive() {
        activeCancelFlags.keys.toList().forEach { cancelDownload(it) }
    }

    private fun checkIfUrlReturnsHtml(
        url: String,
        refererUrl: String? = null,
        customCookies: String? = null
    ): Boolean {
        if (url.endsWith(".html", ignoreCase = true) || url.endsWith(".htm", ignoreCase = true)) {
            return false // User explicitly asked for an .html document
        }
        return runCatching {
            val headConn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("User-Agent", MOBILE_UA)
                if (!refererUrl.isNullOrBlank()) setRequestProperty("Referer", refererUrl)
                if (!customCookies.isNullOrBlank()) setRequestProperty("Cookie", customCookies)
            }
            val code = headConn.responseCode
            val ctype = headConn.contentType?.lowercase().orEmpty()
            headConn.disconnect()
            if (ctype.contains("text/html") || ctype.contains("application/xhtml")) {
                return@runCatching true
            }
            // If server rejected HEAD (403/405) or omitted Content-Type, inspect first 256 bytes via Range GET!
            if (code == 405 || code == 403 || ctype.isBlank()) {
                val getConn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 4000
                    readTimeout = 4000
                    setRequestProperty("User-Agent", MOBILE_UA)
                    setRequestProperty("Range", "bytes=0-255")
                    if (!refererUrl.isNullOrBlank()) setRequestProperty("Referer", refererUrl)
                    if (!customCookies.isNullOrBlank()) setRequestProperty("Cookie", customCookies)
                }
                val gType = getConn.contentType?.lowercase().orEmpty()
                if (gType.contains("text/html") || gType.contains("application/xhtml")) {
                    getConn.disconnect()
                    return@runCatching true
                }
                val sample = ByteArray(256)
                val n = runCatching { getConn.inputStream.use { it.read(sample) } }.getOrDefault(0)
                getConn.disconnect()
                if (n > 0) {
                    val head = String(sample, 0, n, Charsets.UTF_8).trimStart().lowercase()
                    if (head.startsWith("<!doctype html") || head.startsWith("<html") || head.startsWith("<!--") || head.contains("<head>")) {
                        return@runCatching true
                    }
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun looksLikeHtmlFile(file: File): Boolean = DownloadPayloadValidator.isInvalid(file)

    private fun tryDirectHttpDownload(
        context: Context,
        task: DownloadTask,
        targetDir: File,
        cancelFlag: AtomicBoolean,
        pauseFlag: AtomicBoolean,
        onUpdate: (DownloadTask) -> Unit
    ): Boolean {
        var conn: HttpURLConnection? = null
        try {
            // Determine partial file if resuming an earlier paused direct download
            val existingPart = task.outputPath?.let { p ->
                val f = File(p)
                when {
                    p.endsWith(".part") && f.exists() -> f
                    File("$p.part").exists() -> File("$p.part")
                    else -> null
                }
            }
            val resumeFrom = existingPart?.length()?.takeIf { it > 0L } ?: 0L

            conn = (URL(task.url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10000
                readTimeout = 25000
                setRequestProperty("User-Agent", MOBILE_UA)
                if (!task.refererUrl.isNullOrBlank()) {
                    setRequestProperty("Referer", task.refererUrl)
                }
                if (!task.customCookies.isNullOrBlank()) {
                    setRequestProperty("Cookie", task.customCookies)
                }
                if (resumeFrom > 0L) {
                    setRequestProperty("Range", "bytes=$resumeFrom-")
                }
            }
            val code = conn.responseCode
            if (code >= 400 && code != 416) return false
            val ctype = conn.contentType?.lowercase().orEmpty()
            if (ctype.contains("text/html") || ctype.contains("application/xhtml")) {
                return false
            }

            val acceptRanges = conn.getHeaderField("Accept-Ranges")?.lowercase().orEmpty()
            val isPartial206 = code == 206
            if (isPartial206 || acceptRanges.contains("bytes")) {
                task.resumeCapability = ResumeCapability.SUPPORTED
                task.resumeDetail = "Resume Supported (Byte-Range)"
            } else if (acceptRanges.contains("none") || (resumeFrom > 0L && code == 200)) {
                task.resumeCapability = ResumeCapability.UNSUPPORTED
                task.resumeDetail = "No Resume (Single-Stream Server)"
            }

            val dispName = parseDispositionFilename(conn.getHeaderField("Content-Disposition"))
            val urlTail = URLDecoder.decode(
                conn.url.path.substringAfterLast('/').substringBefore('?'),
                "UTF-8"
            )
            val extFromUrl = (dispName ?: urlTail).substringAfterLast('.', "").ifBlank { "mp4" }
            val baseName = sanitizeFileName(
                task.title.removeSuffix(".part").takeIf { !isGenericTitle(it) } ?: dispName ?: urlTail.ifBlank { "download" }
            )
            val finalName = if (baseName.contains('.')) baseName else "$baseName.$extFromUrl"

            val finalFile = if (existingPart != null) {
                File(existingPart.parentFile, existingPart.name.removeSuffix(".part"))
            } else {
                uniqueFile(targetDir, finalName)
            }
            val partFile = existingPart ?: File(finalFile.parentFile, "${finalFile.name}.part")
            task.outputPath = partFile.absolutePath

            val contentLen = conn.contentLengthLong
            val total = when {
                isPartial206 && contentLen > 0L -> resumeFrom + contentLen
                contentLen > 0L -> contentLen
                else -> task.totalBytes
            }
            if (total > 0L) task.totalBytes = total

            // Handle 416 Range Not Satisfiable (already fully downloaded in .part)
            if (code == 416 && existingPart != null && existingPart.exists() && existingPart.length() > 0L) {
                // A 416 alone does not prove the partial file is complete. The server must
                // report the exact representation length and it must match our local bytes.
                val remoteSize = Regex("""bytes\s+\*/(\d+)""", RegexOption.IGNORE_CASE)
                    .matchEntire(conn.getHeaderField("Content-Range")?.trim().orEmpty())
                    ?.groupValues?.get(1)?.toLongOrNull()
                if (remoteSize == null || remoteSize != existingPart.length() || looksLikeHtmlFile(existingPart)) {
                    return false
                }
                if (finalFile.exists() || !existingPart.renameTo(finalFile)) return false
                task.outputPath = finalFile.absolutePath
                task.title = finalFile.name
                task.totalBytes = finalFile.length()
                task.downloadedBytes = task.totalBytes
                task.progress = 100f
                task.speedText = ""
                task.speedBytesPerSec = 0L
                task.etaSeconds = 0
                task.state = DownloadState.COMPLETE
                task.statusLine = "Saved to ${finalFile.parent}"
                scanFileForGallery(context, finalFile)
                onUpdate(task)
                return true
            }

            val appendMode = isPartial206 && resumeFrom > 0L

            conn.inputStream.use { input ->
                val headBuf = ByteArray(512)
                val firstRead = input.read(headBuf)
                if (firstRead <= 0) return false
                if (!appendMode) {
                    val headSample = String(headBuf, 0, firstRead, Charsets.UTF_8).trimStart().lowercase()
                    if (headSample.startsWith("<!doctype html") || headSample.startsWith("<html")) {
                        return false
                    }
                }

                task.state = DownloadState.DOWNLOADING
                task.title = finalFile.name
                task.statusLine = if (appendMode) "Resumed from ${formatBytes(resumeFrom)}…" else "Downloading…"
                onUpdate(task)

                FileOutputStream(partFile, appendMode).use { out ->
                    out.write(headBuf, 0, firstRead)
                    var downloaded = (if (appendMode) resumeFrom else 0L) + firstRead.toLong()
                    task.downloadedBytes = downloaded
                    val buf = ByteArray(64 * 1024)
                    var lastTick = System.currentTimeMillis()
                    var bytesAtTick = downloaded

                    while (true) {
                        if (pauseFlag.get()) {
                            out.flush()
                            task.state = DownloadState.PAUSED
                            task.speedBytesPerSec = 0L
                            task.speedText = ""
                            task.etaSeconds = -1L
                            task.statusLine = "Paused at ${formatBytes(downloaded)} - Tap Resume"
                            onUpdate(task)
                            return true
                        }
                        if (cancelFlag.get()) {
                            partFile.delete()
                            task.state = DownloadState.CANCELED
                            task.speedBytesPerSec = 0L
                            task.speedText = ""
                            task.statusLine = "Canceled"
                            onUpdate(task)
                            return true
                        }
                        val n = input.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                        downloaded += n
                        task.downloadedBytes = downloaded
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= 300) {
                            val bps = ((downloaded - bytesAtTick) * 1000L) / (now - lastTick).coerceAtLeast(1L)
                            task.speedBytesPerSec = bps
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

            if (looksLikeHtmlFile(partFile)) {
                partFile.delete()
                return false
            }
            if (finalFile.exists()) finalFile.delete()
            val finalTarget = if (partFile.renameTo(finalFile)) finalFile else partFile
            task.outputPath = finalTarget.absolutePath
            task.title = finalTarget.name
            task.totalBytes = finalTarget.length().coerceAtLeast(task.totalBytes)
            task.downloadedBytes = task.totalBytes
            task.progress = 100f
            task.speedText = ""
            task.speedBytesPerSec = 0L
            task.etaSeconds = 0
            task.state = DownloadState.COMPLETE
            task.statusLine = "Saved to ${finalTarget.parent}"
            scanFileForGallery(context, finalTarget)
            onUpdate(task)
            return true
        } catch (_: Throwable) {
            if (pauseFlag.get()) {
                task.state = DownloadState.PAUSED
                task.speedBytesPerSec = 0L
                task.speedText = ""
                task.etaSeconds = -1L
                task.statusLine = "Paused - Tap Resume to continue"
                onUpdate(task)
                return true
            }
            return false
        } finally {
            conn?.disconnect()
        }
    }

    private fun isGenericTitle(title: String): Boolean {
        val clean = title.trim()
        if (clean.isEmpty()) return true
        if (clean.startsWith("http", ignoreCase = true)) return true
        if (clean.contains("instagram.com —", ignoreCase = true)) return true
        if (clean.contains("youtube.com —", ignoreCase = true)) return true
        if (clean.contains("tiktok.com —", ignoreCase = true)) return true
        if (clean.endsWith(" media", ignoreCase = true)) return true
        return clean.equals("video", ignoreCase = true) || clean.equals("download", ignoreCase = true)
    }

    private fun parseAriaEta(raw: String): Long {
        var sec = 0L
        Regex("""(\d+)h""").find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { sec += it * 3600 }
        Regex("""(\d+)m""").find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { sec += it * 60 }
        Regex("""(\d+)s""").find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { sec += it }
        return sec
    }

    private fun resolveFinishedFile(dir: File, hintedPath: String?, sinceMs: Long): File? {
        if (!hintedPath.isNullOrBlank()) {
            val exact = File(hintedPath)
            if (exact.exists() && exact.isFile && !exact.name.endsWith(".torrent")) return exact
            val stem = exact.nameWithoutExtension.replace(Regex("""\.f\d+$"""), "")
            val parent = exact.parentFile ?: dir
            parent.listFiles()?.firstOrNull {
                it.isFile &&
                    !it.name.endsWith(".part") &&
                    !it.name.endsWith(".ytdl") &&
                    !it.name.endsWith(".aria2") &&
                    !it.name.endsWith(".torrent") &&
                    !it.name.contains(Regex("""\.keep\d+p""")) &&
                    it.name.startsWith(stem)
            }?.let { return it }
        }
        return dir.walkTopDown()
            .maxDepth(3)
            .filter {
                it.isFile &&
                    !it.name.endsWith(".part") &&
                    !it.name.endsWith(".ytdl") &&
                    !it.name.endsWith(".aria2") &&
                    !it.name.endsWith(".torrent") &&
                    !it.name.endsWith(".temp") &&
                    !it.name.contains(Regex("""\.keep\d+p""")) &&
                    it.lastModified() >= sinceMs - 15_000L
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
        if (url.startsWith("magnet:?", ignoreCase = true)) {
            val dn = Regex("""[?&]dn=([^&]+)""").find(url)?.groupValues?.getOrNull(1)
            return if (dn != null) sanitizeFileName(URLDecoder.decode(dn.replace("+", " "), "UTF-8")) else "Magnet Torrent"
        }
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

    fun parseSizeToBytes(raw: String): Long {
        val m = Regex("""([\d.]+)\s*([KMGT]?)i?B""", RegexOption.IGNORE_CASE).find(raw.trim()) ?: return 0L
        val num = m.groupValues[1].toDoubleOrNull() ?: return 0L
        val mult = when (m.groupValues[2].uppercase()) {
            "K" -> 1024.0
            "M" -> 1024.0 * 1024.0
            "G" -> 1024.0 * 1024.0 * 1024.0
            "T" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            else -> 1.0
        }
        return (num * mult).toLong()
    }

    data class ReleaseUpdateInfo(
        val apkUrl: String,
        val latestVersion: String,
        val isNewer: Boolean,
        val notes: String
    )

    fun compareSemanticVersions(a: String, b: String): Int {
        val partsA = Regex("""\d+""").findAll(a).mapNotNull { it.value.toIntOrNull() }.toList()
        val partsB = Regex("""\d+""").findAll(b).mapNotNull { it.value.toIntOrNull() }.toList()
        val maxLen = maxOf(partsA.size, partsB.size, 3)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    /**
     * Checks the public Kestrel-Releases repo for a newer APK, parses the published version
     * from the release title/notes, and compares it against the installed `installedVersion`.
     */
    suspend fun checkLatestReleaseApk(installedVersion: String = BuildConfig.VERSION_NAME): ReleaseUpdateInfo? = withContext(Dispatchers.IO) {
        runCatching {
            // The source repo is private; APKs are published publicly from
            // Kestrel-Releases. Using /releases/latest (rather than a fixed tag)
            // means the tag name can change without breaking update checks.
            val conn = (URL("https://api.github.com/repos/DarkStorm909/Kestrel-Releases/releases/latest")
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Kestrel-Android")
            }
            if (conn.responseCode >= 400) return@runCatching null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val json = JSONObject(body)
            val title = json.optString("name", "")
            val notes = json.optString("body", "")
            val assets = json.optJSONArray("assets") ?: return@runCatching null
            var apkUrl = ""
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                if (a.optString("name") == "Kestrel-Android.apk") {
                    apkUrl = a.optString("browser_download_url")
                    break
                }
            }
            if (apkUrl.isBlank()) return@runCatching null

            val combinedMeta = "$title\n$notes"
            val explicitVer = Regex("""Kestrel Release Version:\s*v?(\d+(?:\.\d+){1,2})""", RegexOption.IGNORE_CASE)
                .find(combinedMeta)?.groupValues?.getOrNull(1)
                ?: Regex("""\bv(\d+\.\d+(?:\.\d+)?)\b""", RegexOption.IGNORE_CASE)
                    .find(combinedMeta)?.groupValues?.getOrNull(1)
                ?: installedVersion

            val isNewer = compareSemanticVersions(explicitVer, installedVersion) > 0
            ReleaseUpdateInfo(
                apkUrl = apkUrl,
                latestVersion = explicitVer,
                isNewer = isNewer,
                notes = notes
            )
        }.getOrNull()
    }

    /**
     * Unwraps HTML wrapper / photo-viewer / file-host landing pages so Kestrel downloads the real
     * photo, video, or archive instead of accidentally saving an HTML webpage!
     */
    fun resolveEmbeddedDirectMediaFromHtml(
        pageUrl: String,
        refererUrl: String? = null,
        customCookies: String? = null
    ): String? {
        return runCatching {
            val conn = (URL(pageUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("User-Agent", MOBILE_UA)
                if (!refererUrl.isNullOrBlank()) setRequestProperty("Referer", refererUrl)
                if (!customCookies.isNullOrBlank()) setRequestProperty("Cookie", customCookies)
            }
            val ctype = conn.contentType?.lowercase().orEmpty()
            if (!ctype.contains("text/html") && !ctype.contains("application/xhtml")) {
                conn.disconnect()
                return@runCatching null
            }
            val html = conn.inputStream.bufferedReader().use { reader ->
                val chars = CharArray(220_000)
                var count = 0
                while (count < chars.size) {
                    val n = reader.read(chars, count, chars.size - count)
                    if (n <= 0) break
                    count += n
                }
                String(chars, 0, count)
            }
            conn.disconnect()

            fun resolveRel(raw: String): String {
                val clean = raw.replace("&amp;", "&").replace("\\/", "/").trim()
                return when {
                    clean.startsWith("http://", true) || clean.startsWith("https://", true) -> clean
                    clean.startsWith("//") -> "https:$clean"
                    else -> URL(URL(pageUrl), clean).toString()
                }
            }

            // 1. Check OpenGraph video / image / direct download meta tags
            val ogPatterns = listOf(
                Regex("""<meta[^>]+property=["']og:video(?::secure_url|:url)?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video(?::secure_url|:url)?["']""", RegexOption.IGNORE_CASE),
                Regex("""<a[^>]+id=["']downloadButton["'][^>]+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""href=["'](https?://[^"']+\.(?:zip|rar|7z|apk|iso|pdf|mp4|mkv|mp3|flac|png|jpe?g|webp)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE),
                Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:image["']""", RegexOption.IGNORE_CASE)
            )
            for (re in ogPatterns) {
                val m = re.find(html)?.groupValues?.getOrNull(1)
                if (!m.isNullOrBlank()) {
                    val candidate = resolveRel(m)
                    val parsed = runCatching { URL(candidate) }.getOrNull() ?: continue
                    if (parsed.protocol !in listOf("http", "https")) continue
                    val candidateCookies = if (parsed.host.equals(URL(pageUrl).host, ignoreCase = true)) customCookies else null
                    if (!checkIfUrlReturnsHtml(candidate, pageUrl, candidateCookies)) {
                        return@runCatching candidate
                    }
                }
            }
            null
        }.getOrNull()
    }

    data class TorrentEntryItem(
        val index: Int,
        val path: String,
        val sizeText: String
    )

    /**
     * Lists every file & index inside a local `.torrent` file (or remote `.torrent` URL) using
     * bundled native `libaria2c.so --show-files=true` so the user can cherry-pick exact files!
     */
    suspend fun listTorrentFiles(
        context: Context,
        localTorrentPath: String?,
        remoteTorrentUrl: String? = null
    ): List<TorrentEntryItem> = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val appCtx = context.applicationContext
        val binDir = File(appCtx.applicationInfo.nativeLibraryDir)
        val ariaBin = File(binDir, "libaria2c.so")
        if (!ariaBin.exists()) return@withContext emptyList()

        var tempDownloaded: File? = null
        val targetPath = when {
            !localTorrentPath.isNullOrBlank() && File(localTorrentPath).exists() -> localTorrentPath
            !remoteTorrentUrl.isNullOrBlank() && remoteTorrentUrl.startsWith("http", true) -> {
                runCatching {
                    val tmp = File(appCtx.cacheDir, "inspect_${System.currentTimeMillis()}.torrent")
                    (URL(remoteTorrentUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 6000
                        readTimeout = 6000
                        setRequestProperty("User-Agent", MOBILE_UA)
                    }.inputStream.use { inp -> tmp.outputStream().use { out -> inp.copyTo(out) } }
                    if (tmp.exists() && tmp.length() > 32L) {
                        tempDownloaded = tmp
                        tmp.absolutePath
                    } else null
                }.getOrNull()
            }
            else -> null
        } ?: return@withContext emptyList()

        val baseDir = File(appCtx.noBackupFilesDir, YoutubeDL.baseName)
        val ariaLib = File(baseDir, "packages/aria2c/usr/lib").absolutePath
        val outItems = mutableListOf<TorrentEntryItem>()
        try {
            val pb = ProcessBuilder(ariaBin.absolutePath, "--show-files=true", targetPath)
                .redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = "$ariaLib:${binDir.absolutePath}"
            val p = pb.start()
            val output = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            // aria2c --show-files format:
            //   idx|path/length
            //   ===+===========================================================================
            //     1|./Folder/Episode01.mkv
            //      | 412MiB (432,013,312)
            val idxLineRe = Regex("""^\s*(\d+)\|(.+)$""")
            val sizeLineRe = Regex("""^\s*\|\s*([^\r\n(]+)""")
            var pendingIdx = -1
            var pendingPath = ""
            for (line in output.lineSequence()) {
                val mIdx = idxLineRe.find(line)
                if (mIdx != null) {
                    if (pendingIdx > 0 && pendingPath.isNotBlank()) {
                        outItems.add(TorrentEntryItem(pendingIdx, pendingPath, ""))
                    }
                    pendingIdx = mIdx.groupValues[1].toIntOrNull() ?: -1
                    pendingPath = mIdx.groupValues[2].trim().removePrefix("./")
                    continue
                }
                if (pendingIdx > 0) {
                    val mSz = sizeLineRe.find(line)
                    if (mSz != null && !line.contains("---+---") && !line.contains("===+===")) {
                        val sz = mSz.groupValues[1].trim()
                        outItems.add(TorrentEntryItem(pendingIdx, pendingPath, sz))
                        pendingIdx = -1
                        pendingPath = ""
                    }
                }
            }
            if (pendingIdx > 0 && pendingPath.isNotBlank()) {
                outItems.add(TorrentEntryItem(pendingIdx, pendingPath, ""))
            }
        } catch (_: Throwable) {
        } finally {
            tempDownloaded?.delete()
        }
        outItems
    }

    /**
     * Built-in Offline FFmpeg Media Studio for Saved Files:
     *  - Convert any local Video/Audio to MP3, M4A, FLAC, or WAV
     *  - Compress Video for WhatsApp / Discord / Fast Share (720p CRF 28 H.264)
     *  - Trim local Video/Audio by start & end timestamp, or export an Animated GIF highlight!
     */
    suspend fun runLocalFfmpegTransform(
        context: Context,
        sourceFile: File,
        mode: String, // "mp3", "m4a", "flac", "wav", "compress_720p", "compress_480p", "trim_clip", "gif_clip"
        startSecText: String = "",
        endSecText: String = "",
        onStatus: (String) -> Unit
    ): Pair<Boolean, File?> = withContext(Dispatchers.IO) {
        if (!sourceFile.exists()) return@withContext false to null
        ensureInitialized(context)
        val appCtx = context.applicationContext
        val binDir = File(appCtx.applicationInfo.nativeLibraryDir)
        val ffmpegBin = File(binDir, "libffmpeg.so")
        if (!ffmpegBin.exists()) return@withContext false to null

        val parentDir = sourceFile.parentFile ?: File(defaultDownloadDir)
        val stem = sourceFile.nameWithoutExtension
        val outFile: File
        val args = mutableListOf(ffmpegBin.absolutePath, "-y")

        if (startSecText.isNotBlank()) {
            args.addAll(listOf("-ss", startSecText.trim()))
        }
        if (endSecText.isNotBlank()) {
            args.addAll(listOf("-to", endSecText.trim()))
        }
        args.addAll(listOf("-i", sourceFile.absolutePath))

        when (mode) {
            "mp3" -> {
                outFile = uniqueFile(parentDir, "${stem}_audio.mp3")
                onStatus("Converting to 320kbps MP3…")
                args.addAll(listOf("-vn", "-acodec", "libmp3lame", "-q:a", "0", outFile.absolutePath))
            }
            "m4a" -> {
                outFile = uniqueFile(parentDir, "${stem}_audio.m4a")
                onStatus("Extracting AAC M4A audio…")
                args.addAll(listOf("-vn", "-c:a", "aac", "-b:a", "192k", outFile.absolutePath))
            }
            "flac" -> {
                outFile = uniqueFile(parentDir, "${stem}_lossless.flac")
                onStatus("Converting to Lossless FLAC…")
                args.addAll(listOf("-vn", "-c:a", "flac", outFile.absolutePath))
            }
            "wav" -> {
                outFile = uniqueFile(parentDir, "${stem}_pcm.wav")
                onStatus("Converting to Uncompressed WAV…")
                args.addAll(listOf("-vn", "-c:a", "pcm_s16le", outFile.absolutePath))
            }
            "compress_720p" -> {
                outFile = uniqueFile(parentDir, "${stem}_720p_compact.mp4")
                onStatus("Compressing video to 720p compact MP4…")
                args.addAll(
                    listOf(
                        "-vf", "scale='min(1280,iw)':-2",
                        "-c:v", "libx264", "-preset", "veryfast", "-crf", "27",
                        "-c:a", "aac", "-b:a", "128k",
                        "-movflags", "+faststart",
                        outFile.absolutePath
                    )
                )
            }
            "compress_480p" -> {
                outFile = uniqueFile(parentDir, "${stem}_whatsapp_small.mp4")
                onStatus("Shrinking video for WhatsApp / Chat sharing…")
                args.addAll(
                    listOf(
                        "-vf", "scale='min(854,iw)':-2",
                        "-c:v", "libx264", "-preset", "veryfast", "-crf", "30",
                        "-c:a", "aac", "-b:a", "96k",
                        "-movflags", "+faststart",
                        outFile.absolutePath
                    )
                )
            }
            "gif_clip" -> {
                outFile = uniqueFile(parentDir, "${stem}_clip.gif")
                onStatus("Rendering smooth Animated GIF…")
                args.addAll(
                    listOf(
                        "-vf", "fps=12,scale='min(480,iw)':-1:flags=lanczos",
                        "-loop", "0",
                        outFile.absolutePath
                    )
                )
            }
            else -> { // "trim_clip"
                val ext = sourceFile.extension.ifBlank { "mp4" }
                outFile = uniqueFile(parentDir, "${stem}_trimmed.$ext")
                onStatus("Trimming clip segment…")
                args.addAll(listOf("-c", "copy", outFile.absolutePath))
            }
        }

        val baseDir = File(appCtx.noBackupFilesDir, YoutubeDL.baseName)
        val ffmpegLib = File(baseDir, "packages/ffmpeg/usr/lib").absolutePath
        return@withContext runCatching {
            val pb = ProcessBuilder(args).redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = "$ffmpegLib:${binDir.absolutePath}"
            val proc = pb.start()
            proc.inputStream.bufferedReader().use { it.readText() }
            val code = proc.waitFor()
            if (code == 0 && outFile.exists() && outFile.length() > 0L) {
                scanFileForGallery(context, outFile)
                true to outFile
            } else {
                outFile.delete()
                false to null
            }
        }.getOrElse {
            false to null
        }
    }

    data class WatchlistFeedItem(
        val title: String,
        val videoUrl: String,
        val uploader: String
    )

    /**
     * Fetches the latest uploads from a YouTube Channel, Playlist, or RSS/Media feed URL using
     * `yt-dlp --flat-playlist --dump-json --playlist-end 12` for Kestrel's Watchlist Sync!
     */
    suspend fun fetchWatchlistLatestItems(
        context: Context,
        channelOrPlaylistUrl: String,
        limit: Int = 10
    ): List<WatchlistFeedItem> = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val out = mutableListOf<WatchlistFeedItem>()
        runCatching {
            val req = YoutubeDLRequest(channelOrPlaylistUrl.trim()).apply {
                addOption("--flat-playlist")
                addOption("--dump-json")
                addOption("--playlist-end", limit.coerceIn(1, 25).toString())
                addOption("--socket-timeout", "12")
                addOption("--no-check-certificates")
                val activeProxy = VpnProxyManager.resolveEffectiveProxyUrl(context)
                if (activeProxy.isNotBlank()) addOption("--proxy", activeProxy)
            }
            val resp = YoutubeDL.getInstance().execute(req)
            resp.out.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (!trimmed.startsWith("{")) return@forEach
                val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return@forEach
                val rawUrl = obj.optString("url").ifBlank { obj.optString("webpage_url") }
                val id = obj.optString("id")
                val fullUrl = when {
                    rawUrl.startsWith("http", true) -> rawUrl
                    id.isNotBlank() && channelOrPlaylistUrl.contains("youtube", true) -> "https://www.youtube.com/watch?v=$id"
                    else -> ""
                }
                if (fullUrl.isNotBlank()) {
                    val title = obj.optString("title").ifBlank { guessTitleFromUrl(fullUrl) }
                    val up = obj.optString("uploader").ifBlank { obj.optString("channel") }
                    out.add(WatchlistFeedItem(title = title, videoUrl = fullUrl, uploader = up))
                }
            }
        }
        out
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

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
    private val PUBLIC_BT_TRACKERS = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "http://tracker.openbittorrent.com:80/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker.moeking.me:6969/announce",
        "udp://uploads.gamecoast.net:6969/announce",
        "udp://tracker1.bt.moack.co.kr:80/announce",
        "udp://tracker.tiny-vps.com:6969/announce",
        "udp://tracker.theoks.net:6969/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://p4p.arenabg.com:1337/announce",
        "udp://movies.zsw.ca:6969/announce",
        "https://tracker.tamersunion.org:443/announce",
        "https://tracker.gbitt.info:443/announce",
        "https://tracker.loligirl.cn:443/announce",
        "https://tracker.lilithraws.org:443/announce",
        "udp://retracker.lanta.me:2710/announce",
        "udp://bt1.archive.org:6969/announce",
        "udp://bt2.archive.org:6969/announce",
        "http://bt1.archive.org:6969/announce",
        "http://bt2.archive.org:6969/announce"
    ).joinToString(",")
}
