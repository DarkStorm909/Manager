package io.kestrel.downloader

import android.content.Context
import android.database.sqlite.SQLiteDatabase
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
    QUEUED, FETCHING, DOWNLOADING, MERGING, COMPLETE, ERROR, CANCELED
}

enum class TaskKind {
    MEDIA, DIRECT, TORRENT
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
    val audioBytes: Long = 0L
)

data class DownloadTask(
    val id: String = UUID.randomUUID().toString().take(10),
    val url: String,
    var title: String,
    val kind: TaskKind = TaskKind.MEDIA,
    val quality: String = "best",       // "best", "4320", "2160", "1440", "1080", "720", "480", "360"
    val audioOnly: Boolean = false,
    val playlist: Boolean = false,
    val container: String = "mp4",      // "mp4" or "mkv"
    val connections: Int = 8,
    val speedLimit: String = "0",
    val downloadDir: String,
    val localTorrentPath: String? = null,
    val refererUrl: String? = null,
    val customCookies: String? = null,
    val clipStart: String? = null,      // e.g. "00:30" or "01:12:00"
    val clipEnd: String? = null,        // e.g. "02:15"
    val embedSubtitles: Boolean = false,
    val thumbnailUrl: String? = null,
    @Volatile var state: DownloadState = DownloadState.QUEUED,
    @Volatile var progress: Float = 0f,
    @Volatile var speedText: String = "",
    @Volatile var speedBytesPerSec: Long = 0L,
    @Volatile var downloadedBytes: Long = 0L,
    @Volatile var totalBytes: Long = 0L,
    @Volatile var streamIndex: Int = 0,
    @Volatile var etaSeconds: Long = -1L,
    @Volatile var peersText: String = "",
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
    private val activeNativeProcs = ConcurrentHashMap<String, Process>()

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
        val channel = if (nightly) YoutubeDL.UpdateChannel.NIGHTLY else YoutubeDL.UpdateChannel.STABLE
        val status = YoutubeDL.getInstance().updateYoutubeDL(context.applicationContext, channel)
        when (status) {
            YoutubeDL.UpdateStatus.DONE -> "Updated yt-dlp (${if (nightly) "Nightly" else "Stable"}) to the newest release!"
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp is already on the newest version."
            else -> "Extractor update finished."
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

    fun classifyTarget(url: String, localTorrentPath: String? = null): TaskKind {
        if (!localTorrentPath.isNullOrBlank()) return TaskKind.TORRENT
        val trimmed = url.trim()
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

    fun saveNetscapeCookiesText(context: Context, content: String): Int {
        val lines = content.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        val out = StringBuilder("# Netscape HTTP Cookie File\n# Generated by Kestrel\n\n")
        for (line in lines) {
            if (line.count { it == '\t' } >= 6) {
                out.append(line).append("\n")
            }
        }
        cookiesFile(context).writeText(out.toString())
        return lines.count { it.count { ch -> ch == '\t' } >= 6 }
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

        // 2. Also merge CookieManager.getCookie() for major social domains
        val targetUrls = listOf(
            "https://www.instagram.com" to ".instagram.com",
            "https://i.instagram.com" to ".instagram.com",
            "https://www.youtube.com" to ".youtube.com",
            "https://www.tiktok.com" to ".tiktok.com",
            "https://x.com" to ".x.com",
            "https://twitter.com" to ".twitter.com",
            "https://www.facebook.com" to ".facebook.com",
            "https://www.reddit.com" to ".reddit.com"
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
        val sb = StringBuilder("# Netscape HTTP Cookie File\n# Exported from Kestrel Social Login\n\n")
        entries.values.forEach { sb.append(it).append("\n") }
        cookiesFile(context).writeText(sb.toString())
        return entries.size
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

    suspend fun probeInfo(context: Context, url: String, localTorrentPath: String? = null): ProbeResult =
        withContext(Dispatchers.IO) {
            val kind = classifyTarget(url, localTorrentPath)

            if (kind == TaskKind.TORRENT) {
                val title = if (!localTorrentPath.isNullOrBlank()) {
                    File(localTorrentPath).nameWithoutExtension
                } else {
                    Regex("""[?&]dn=([^&]+)""").find(url)?.groupValues?.getOrNull(1)?.let {
                        URLDecoder.decode(it.replace("+", " "), "UTF-8")
                    } ?: "Torrent Download"
                }
                return@withContext ProbeResult(
                    url = url,
                    title = sanitizeFileName(title),
                    uploader = "BitTorrent / DHT (Aria2c)",
                    durationSec = 0,
                    maxHeight = 0,
                    approxBytes = 0L,
                    kind = TaskKind.TORRENT,
                    suggestedExt = null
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
                            uploader = "Direct Multi-Connection (${Uri.parse(finalUrl).host.orEmpty()})",
                            durationSec = 0,
                            maxHeight = 0,
                            approxBytes = len,
                            kind = TaskKind.DIRECT,
                            suggestedExt = ext
                        )
                    }
                    conn.disconnect()
                }
            }

            // Media extraction via yt-dlp (with saved cookies if present) + anonymous Instagram fallback!
            ensureInitialized(context)
            runCatching {
                val req = YoutubeDLRequest(url).apply {
                    addOption("--no-playlist")
                    addOption("--socket-timeout", "10")
                    applySavedCookiesIfAvailable(context, this)
                }
                val info = YoutubeDL.getInstance().getInfo(req)
                val rawTitle = info.fulltitle?.takeIf { it.isNotBlank() }
                    ?: info.title?.takeIf { it.isNotBlank() }
                    ?: guessTitleFromUrl(url)
                val fmts = info.formats.orEmpty()
                val maxH = fmts.mapNotNull { it.height.takeIf { h -> h > 0 } }.maxOrNull() ?: info.height

                // Compute true combined Video + Audio stream sizes for each quality tier so multi-part
                // DASH downloads immediately know the full combined total size before Part 1 even starts!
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
                    return if (hasAudioIncluded) vSz else (vSz + bestAudioBytes)
                }

                val qMap = mutableMapOf<String, Long>()
                val bestCombined = combinedSizeForCap(99999)
                if (bestCombined > 0L) qMap["best"] = bestCombined
                for (q in listOf(4320, 2160, 1440, 1080, 720, 480, 360)) {
                    val cSz = combinedSizeForCap(q)
                    if (cSz > 0L) qMap[q.toString()] = cSz
                }

                val bytes = when {
                    bestCombined > 0L -> bestCombined
                    info.fileSize > 0 -> info.fileSize
                    info.fileSizeApproximate > 0 -> info.fileSizeApproximate
                    else -> 0L
                }
                return@withContext ProbeResult(
                    url = url,
                    title = sanitizeFileName(rawTitle),
                    uploader = info.uploader?.takeIf { it.isNotBlank() },
                    durationSec = info.duration,
                    maxHeight = maxH,
                    approxBytes = bytes,
                    kind = TaskKind.MEDIA,
                    suggestedExt = info.ext,
                    thumbnailUrl = info.thumbnail?.takeIf { it.startsWith("http") },
                    qualityBytesMap = qMap,
                    audioBytes = bestAudioBytes
                )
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
                        suggestedExt = "mp4"
                    )
                }
            }

            throw IllegalStateException("Could not pre-fetch metadata")
        }

    // =========================================================================
    // Unified Download Runner (Media 8K/4K + Direct Multi-Conn + BitTorrent!)
    // =========================================================================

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

            if (!ensureInitialized(context)) {
                task.state = DownloadState.ERROR
                task.errorMessage = "Engine failed to initialize: ${initError ?: "unknown error"}"
                onUpdate(task)
                return@withContext
            }

            // 1. Standalone BitTorrent / Magnet / .torrent via native bundled libaria2c.so!
            if (task.kind == TaskKind.TORRENT) {
                runAria2NativeDownload(context, task, targetDir, isTorrent = true, cancelFlag = cancelFlag, onUpdate = onUpdate)
                return@withContext
            }

            // 2. Direct Multi-Connection File Download via Aria2c (with HTML guard so webpages go to yt-dlp!)
            if (task.kind == TaskKind.DIRECT && !task.audioOnly && !task.playlist) {
                val isHtmlPage = checkIfUrlReturnsHtml(task.url)
                if (!isHtmlPage) {
                    val ok = runAria2NativeDownload(context, task, targetDir, isTorrent = false, cancelFlag = cancelFlag, onUpdate = onUpdate)
                    if (ok) return@withContext
                    // Fallback to direct HTTP stream if aria2c binary declined
                    val directOk = tryDirectHttpDownload(context, task, targetDir, cancelFlag, onUpdate)
                    if (directOk) return@withContext
                }
            }

            // 3. Media / Social Video Download via yt-dlp + FFmpeg
            val ytSuccess = runYtDlpMediaDownload(context, task, targetDir, cancelFlag, onUpdate)
            if (!ytSuccess && !cancelFlag.get() && isInstagramUrl(task.url)) {
                // Automatic Instagram Anonymous GraphQL / Embed fallback when yt-dlp hits login/rate-limit!
                task.statusLine = "Trying Kestrel Instagram direct resolver…"
                onUpdate(task)
                val ig = resolveInstagramAnonymously(task.url)
                if (ig != null) {
                    val fallbackTask = task.copy(
                        url = ig.videoUrl,
                        title = if (isGenericTitle(task.title)) ig.title else task.title
                    )
                    if (tryDirectHttpDownload(context, fallbackTask, targetDir, cancelFlag) { sub ->
                            task.progress = sub.progress
                            task.speedText = sub.speedText
                            task.etaSeconds = sub.etaSeconds
                            task.state = sub.state
                            task.outputPath = sub.outputPath
                            task.title = sub.title
                            onUpdate(task)
                        }
                    ) {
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
                    task.errorMessage =
                        "Instagram requires login for this Reel on your IP. Tap 'Connect Instagram' on this card (or in Settings ⚙) once — then every Reel downloads effortlessly!"
                    onUpdate(task)
                }
            }
        } finally {
            activeCancelFlags.remove(task.id)
            activeNativeProcs.remove(task.id)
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
            "--auto-file-renaming=true",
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

        if (isTorrent) {
            cmd.addAll(
                listOf(
                    "--enable-dht=true",
                    "--bt-enable-lpd=true",
                    "--enable-peer-exchange=true",
                    "--bt-save-metadata=true",
                    "--follow-torrent=true",
                    "--seed-time=0",
                    "--bt-max-peers=80",
                    "--bt-tracker=$PUBLIC_BT_TRACKERS"
                )
            )
            if (!task.localTorrentPath.isNullOrBlank()) {
                cmd.add(task.localTorrentPath)
            } else {
                cmd.add(task.url)
            }
        } else {
            val conns = task.connections.coerceIn(1, 16)
            cmd.addAll(
                listOf(
                    "--split=$conns",
                    "--max-connection-per-server=$conns",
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
            cmd.add(task.url)
        }

        task.state = DownloadState.DOWNLOADING
        task.statusLine = if (isTorrent) "Connecting to BitTorrent peers & DHT…" else "Downloading (${task.connections}× parallel connections)…"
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

        // Read char-by-char splitting on BOTH '\r' and '\n' so aria2c carriage-return progress
        // updates fire immediately instead of blocking until a newline!
        InputStreamReader(proc.inputStream).use { reader ->
            val sb = StringBuilder(256)
            fun processAriaLine(rawLine: String) {
                val ln = rawLine.trim()
                if (ln.isEmpty()) return

                sizePairRe.find(ln)?.let { m ->
                    val dlB = parseSizeToBytes(m.groupValues[1])
                    val totB = parseSizeToBytes(m.groupValues[2])
                    if (dlB >= 0L) task.downloadedBytes = dlB
                    if (totB > 0L) task.totalBytes = totB
                }
                pctRe.find(ln)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let {
                    task.progress = it.coerceIn(0f, 100f)
                }
                if (task.totalBytes > 0L && task.downloadedBytes > 0L && task.progress <= 0f) {
                    task.progress = ((task.downloadedBytes * 100.0) / task.totalBytes).toFloat().coerceIn(0f, 99.9f)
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
                    if (f.exists() && !f.name.endsWith(".torrent")) {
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
                if (cancelFlag.get()) {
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
                // Guard: if a direct link secretly saved HTML, delete it and let yt-dlp handle it!
                if (!isTorrent && looksLikeHtmlFile(resolved)) {
                    resolved.delete()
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

    private fun runYtDlpMediaDownload(
        context: Context,
        task: DownloadTask,
        targetDir: File,
        cancelFlag: AtomicBoolean,
        onUpdate: (DownloadTask) -> Unit
    ): Boolean {
        return try {
            task.state = DownloadState.DOWNLOADING
            task.statusLine = "Preparing media streams…"
            onUpdate(task)

            val cleanCustom = sanitizeFileName(task.title, "")
            val generic = isGenericTitle(cleanCustom)

            val outTemplate = when {
                task.playlist -> "${targetDir.absolutePath}/%(playlist_title)s/%(playlist_index)03d - %(title).150B.%(ext)s"
                !generic -> "${targetDir.absolutePath}/$cleanCustom.%(ext)s"
                else -> "${targetDir.absolutePath}/%(title).170B [%(id)s].%(ext)s"
            }

            val req = YoutubeDLRequest(task.url).apply {
                addOption("--newline")
                addOption("--progress")
                addOption("--no-quiet")
                addOption("--no-mtime")
                addOption("--windows-filenames")
                addOption("--trim-filenames", "180")
                addOption("--concurrent-fragments", task.connections.coerceIn(1, 16).toString())
                addOption("--retries", "5")
                addOption("--fragment-retries", "5")
                addOption("--socket-timeout", "15")
                addOption("-o", outTemplate)
                // Machine-readable live telemetry line alongside standard [download] progress lines!
                addOption(
                    "--progress-template",
                    "download:__KPROG__|%(progress.downloaded_bytes)s|%(progress.total_bytes)s|%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s"
                )

                applySavedCookiesIfAvailable(context, this)
                if (!task.refererUrl.isNullOrBlank()) {
                    addOption("--referer", task.refererUrl)
                }
                if (!task.customCookies.isNullOrBlank()) {
                    addOption("--add-header", "Cookie:${task.customCookies}")
                }

                val spd = task.speedLimit.trim()
                if (spd.isNotEmpty() && spd != "0") {
                    addOption("--limit-rate", spd)
                }

                if (task.playlist) {
                    addOption("--yes-playlist")
                } else {
                    addOption("--no-playlist")
                }

                // Optional Clip Trimmer (e.g. 01:15 to 02:45) using bundled FFmpeg
                if (!task.clipStart.isNullOrBlank() || !task.clipEnd.isNullOrBlank()) {
                    val startVal = task.clipStart?.trim()?.takeIf { it.isNotEmpty() } ?: "0"
                    val endVal = task.clipEnd?.trim()?.takeIf { it.isNotEmpty() } ?: "inf"
                    addOption("--download-sections", "*$startVal-$endVal")
                    addOption("--force-keyframes-at-cuts")
                }

                // Optional Subtitle / Caption Embedding
                if (task.embedSubtitles && !task.audioOnly) {
                    addOption("--embed-subs")
                    addOption("--sub-langs", "en.*,all,-live_chat")
                }

                if (task.audioOnly) {
                    addOption("-f", "bestaudio/best")
                    addOption("--extract-audio")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "0")
                } else {
                    addOption("-f", "bestvideo*+bestaudio/best")
                    val sortSpec = buildList {
                        if (task.quality != "best") add("res:${task.quality}") else add("res")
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
            // accumulate cleanly instead of resetting to the small audio piece size!
            var completedPartsBytes = 0L
            var currentPartTotal = 0L
            var currentPartDone = 0L
            var knownFullTotal = task.totalBytes
            var lastSpeedSampleMs = System.currentTimeMillis()
            var lastSpeedSampleBytes = 0L

            val response = YoutubeDL.getInstance().execute(
                req,
                task.id,
                true
            ) { progress, etaInSeconds, line ->
                if (etaInSeconds >= 0L) {
                    task.etaSeconds = etaInSeconds
                }
                var parsedLinePct = -1f

                if (!line.isNullOrBlank()) {
                    // 1) Parse exact numeric telemetry from --progress-template:
                    //    __KPROG__|downloaded_bytes|total_bytes|total_bytes_estimate|speed|eta
                    if (line.contains("__KPROG__|")) {
                        val payload = line.substringAfter("__KPROG__|").trim()
                        val parts = payload.split('|')
                        val dlB = parts.getOrNull(0)?.toDoubleOrNull()?.toLong() ?: -1L
                        val totB = parts.getOrNull(1)?.toDoubleOrNull()?.toLong()
                            ?: parts.getOrNull(2)?.toDoubleOrNull()?.toLong()
                            ?: -1L
                        val spdF = parts.getOrNull(3)?.toDoubleOrNull() ?: -1.0
                        val etaS = parts.getOrNull(4)?.toDoubleOrNull()?.toLong() ?: -1L

                        // Detect rollover to next stream part (e.g. Video finished -> Audio starts at small dlB)
                        if (dlB >= 0L && currentPartDone > 1_048_576L && dlB < currentPartDone / 4) {
                            completedPartsBytes += currentPartTotal.coerceAtLeast(currentPartDone)
                            currentPartTotal = 0L
                            currentPartDone = 0L
                            task.streamIndex += 1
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
                            task.downloadedBytes = combinedDone
                            if (task.totalBytes > 0L && combinedDone > task.totalBytes) {
                                task.totalBytes = combinedDone
                            }
                            if (task.totalBytes > 0L) {
                                parsedLinePct = ((combinedDone * 100.0) / task.totalBytes)
                                    .toFloat()
                                    .coerceIn(0f, 99.9f)
                            } else if (currentPartTotal > 0L) {
                                parsedLinePct = ((currentPartDone * 100.0) / currentPartTotal)
                                    .toFloat()
                                    .coerceIn(0f, 99.9f)
                            }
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
                            "Downloading Stream Part ${task.streamIndex}…"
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

                    if (line.contains("[Merger]") || line.contains("[ExtractAudio]")) {
                        task.state = DownloadState.MERGING
                        task.speedBytesPerSec = 0L
                        task.speedText = ""
                        if (task.totalBytes > 0L && task.downloadedBytes < task.totalBytes) {
                            task.downloadedBytes = task.totalBytes
                        }
                        task.progress = 99.5f
                        task.statusLine = "Merging Video + Audio streams with FFmpeg…"
                    } else if (line.contains("[download]")) {
                        task.state = DownloadState.DOWNLOADING
                        task.statusLine = if (task.streamIndex > 1) "Downloading Stream Part ${task.streamIndex}…" else "Downloading…"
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

                val effectivePct = if (progress >= 0f) progress.coerceIn(0f, 100f) else parsedLinePct
                if (effectivePct >= 0f && task.state != DownloadState.MERGING) {
                    if (!line.orEmpty().contains("__KPROG__|") && currentPartTotal > 0L) {
                        currentPartDone = ((currentPartTotal * effectivePct) / 100.0).toLong()
                        val combinedDone = completedPartsBytes + currentPartDone
                        if (combinedDone > 0L) {
                            task.downloadedBytes = combinedDone
                        }
                    }
                    if (task.totalBytes > 0L && task.downloadedBytes > 0L) {
                        task.progress = ((task.downloadedBytes * 100.0) / task.totalBytes)
                            .toFloat()
                            .coerceIn(0f, 99.9f)
                    } else {
                        task.progress = effectivePct.coerceIn(0f, 99.9f)
                    }
                }
                onUpdate(task)
            }

            val resolvedFile = resolveFinishedFile(targetDir, task.outputPath, task.createdAt)
            if (resolvedFile != null) {
                task.outputPath = resolvedFile.absolutePath
                task.title = resolvedFile.name
                task.totalBytes = resolvedFile.length().coerceAtLeast(task.totalBytes)
                task.downloadedBytes = task.totalBytes
                scanFileForGallery(context, resolvedFile)
            } else if (response.out.isNotBlank()) {
                response.out.lineSequence().lastOrNull { it.isNotBlank() }?.let {
                    val f = File(it.trim())
                    if (f.exists()) {
                        task.outputPath = f.absolutePath
                        task.title = f.name
                        task.totalBytes = f.length().coerceAtLeast(task.totalBytes)
                        task.downloadedBytes = task.totalBytes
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
            task.state = DownloadState.CANCELED
            task.speedText = ""
            task.statusLine = "Canceled"
            onUpdate(task)
            false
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
                    ?: (t.message?.take(240) ?: "Download failed")
                task.errorMessage = cleanErr
                task.statusLine = "Failed"
            }
            task.speedText = ""
            onUpdate(task)
            false
        }
    }

    private fun applySavedCookiesIfAvailable(context: Context, req: YoutubeDLRequest) {
        val cf = cookiesFile(context)
        if (cf.exists() && cf.length() > 20L) {
            req.addOption("--cookies", cf.absolutePath)
            req.addOption("--add-header", "User-Agent:$MOBILE_UA")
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

    fun cancelDownload(taskId: String) {
        activeCancelFlags[taskId]?.set(true)
        activeNativeProcs.remove(taskId)?.let { runCatching { it.destroy() } }
        runCatching { YoutubeDL.getInstance().destroyProcessById(taskId) }
    }

    fun cancelAllActive() {
        activeCancelFlags.keys.toList().forEach { cancelDownload(it) }
    }

    private fun checkIfUrlReturnsHtml(url: String): Boolean {
        return runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("User-Agent", MOBILE_UA)
            }
            val ctype = conn.contentType?.lowercase().orEmpty()
            conn.disconnect()
            ctype.contains("text/html") || ctype.contains("application/xhtml")
        }.getOrDefault(false)
    }

    private fun looksLikeHtmlFile(file: File): Boolean {
        if (!file.exists() || !file.isFile) return false
        return runCatching {
            val buf = ByteArray(512)
            val n = file.inputStream().use { it.read(buf) }
            if (n <= 0) return@runCatching false
            val s = String(buf, 0, n, Charsets.UTF_8).trimStart().lowercase()
            s.startsWith("<!doctype html") || s.startsWith("<html")
        }.getOrDefault(false)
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
                readTimeout = 25000
                setRequestProperty("User-Agent", MOBILE_UA)
                if (!task.refererUrl.isNullOrBlank()) {
                    setRequestProperty("Referer", task.refererUrl)
                }
                if (!task.customCookies.isNullOrBlank()) {
                    setRequestProperty("Cookie", task.customCookies)
                }
            }
            val code = conn.responseCode
            if (code >= 400) return false
            val ctype = conn.contentType?.lowercase().orEmpty()
            if (ctype.contains("text/html") || ctype.contains("application/xhtml")) {
                return false
            }

            val dispName = parseDispositionFilename(conn.getHeaderField("Content-Disposition"))
            val urlTail = URLDecoder.decode(
                conn.url.path.substringAfterLast('/').substringBefore('?'),
                "UTF-8"
            )
            val extFromUrl = (dispName ?: urlTail).substringAfterLast('.', "").ifBlank { "mp4" }
            val baseName = sanitizeFileName(
                task.title.takeIf { !isGenericTitle(it) } ?: dispName ?: urlTail.ifBlank { "download" }
            )
            val finalName = if (baseName.contains('.')) baseName else "$baseName.$extFromUrl"

            val outFile = uniqueFile(targetDir, finalName)
            val total = conn.contentLengthLong
            if (total > 0L) task.totalBytes = total

            conn.inputStream.use { input ->
                val headBuf = ByteArray(512)
                val firstRead = input.read(headBuf)
                if (firstRead <= 0) return false
                val headSample = String(headBuf, 0, firstRead, Charsets.UTF_8).trimStart().lowercase()
                if (headSample.startsWith("<!doctype html") || headSample.startsWith("<html")) {
                    return false
                }

                task.state = DownloadState.DOWNLOADING
                task.title = outFile.name
                onUpdate(task)

                FileOutputStream(outFile).use { out ->
                    out.write(headBuf, 0, firstRead)
                    var downloaded = firstRead.toLong()
                    task.downloadedBytes = downloaded
                    val buf = ByteArray(64 * 1024)
                    var lastTick = System.currentTimeMillis()
                    var bytesAtTick = downloaded

                    while (true) {
                        if (cancelFlag.get()) {
                            outFile.delete()
                            task.state = DownloadState.CANCELED
                            task.speedBytesPerSec = 0L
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

            task.outputPath = outFile.absolutePath
            task.title = outFile.name
            task.totalBytes = outFile.length().coerceAtLeast(task.totalBytes)
            task.downloadedBytes = task.totalBytes
            task.progress = 100f
            task.speedText = ""
            task.speedBytesPerSec = 0L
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
                    it.lastModified() >= sinceMs - 4000L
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

    /**
     * Checks GitHub Releases for a newer Kestrel Android APK and returns its download URL + release notes!
     */
    suspend fun checkLatestReleaseApk(): Pair<String, String>? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL("https://api.github.com/repos/DarkStorm909/Kestrel/releases/tags/latest-android")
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
            if (apkUrl.isNotBlank()) apkUrl to notes else null
        }.getOrNull()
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
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
    private const val PUBLIC_BT_TRACKERS =
        "udp://tracker.opentrackr.org:1337/announce,udp://open.stealth.si:80/announce,udp://tracker.torrent.eu.org:451/announce,udp://exodus.desync.com:6969/announce,http://tracker.openbittorrent.com:80/announce"
}
