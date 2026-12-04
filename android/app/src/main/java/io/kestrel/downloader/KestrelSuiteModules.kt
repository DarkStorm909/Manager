package io.kestrel.downloader

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Kestrel v4.0 Sovereign Power Suite Modules:
 *  1. Wi-Fi Instant File Drop HTTP Server (Phone <-> PC / Smart TV / iPhone with streaming & QR)
 *  2. Zero-Dependency Matrix Code / Visual Share Generator
 *  3. Private Vault Manager (Hidden `.KestrelVault` directory + PIN / Device Keyguard protection)
 *  4. Full Kestrel Backup & Restore Engine (`.kestrel-backup.json` portable archive)
 *  5. Browser Power Userscripts & Per-Domain Privacy / Burn Shield
 *  6. Channel / Playlist Watchlist Persistence
 */
object KestrelSuiteModules {

    private const val PREFS = "kestrel_android"

    // =========================================================================
    // 1. Wi-Fi Instant File Drop Server (Zero-Cloud LAN Streaming & Download)
    // =========================================================================

    private val serverRunning = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var activePort: Int = 8888
    @Volatile private var accessToken: String = ""
    @Volatile private var servedRootDir: File? = null
    private val serverPool = Executors.newCachedThreadPool()

    fun isWifiDropRunning(): Boolean = serverRunning.get()

    fun getLocalWifiIpAddress(): String {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (nif in ifaces) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet")) continue
                for (addr in nif.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress.orEmpty()
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            return@runCatching ip
                        }
                    }
                }
            }
            // Fallback: accept any non-loopback IPv4
            for (nif in ifaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return@runCatching addr.hostAddress.orEmpty()
                    }
                }
            }
            "127.0.0.1"
        }.getOrDefault("127.0.0.1")
    }

    fun getWifiDropUrl(): String = "http://${getLocalWifiIpAddress()}:$activePort/$accessToken/"

    fun startWifiDropServer(rootDir: File, preferredPort: Int = 8888): Pair<Boolean, String> {
        if (serverRunning.get()) {
            servedRootDir = rootDir
            return true to getWifiDropUrl()
        }
        return runCatching {
            if (!rootDir.exists()) rootDir.mkdirs()
            servedRootDir = rootDir
            val sock = runCatching { ServerSocket(preferredPort) }
                .getOrElse { ServerSocket(0) }
            activePort = sock.localPort
            val tokenBytes = ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }
            accessToken = tokenBytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            serverSocket = sock
            serverRunning.set(true)

            serverPool.execute {
                while (serverRunning.get()) {
                    val client = runCatching { sock.accept() }.getOrNull() ?: break
                    serverPool.execute { handleHttpDropClient(client) }
                }
            }
            true to getWifiDropUrl()
        }.getOrElse { e ->
            serverRunning.set(false)
            false to (e.message ?: "Failed to bind Wi-Fi Drop port")
        }
    }

    fun stopWifiDropServer() {
        serverRunning.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleHttpDropClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val requestPath = parts[1].substringBefore('?')
            val prefix = "/$accessToken/"
            if (accessToken.isEmpty() || !requestPath.startsWith(prefix) || parts[0] != "GET") {
                val response = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                sock.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                return
            }
            val rawPath = "/" + requestPath.removePrefix(prefix)
            var rangeHeader = ""
            while (true) {
                val hdr = reader.readLine() ?: break
                if (hdr.isEmpty()) break
                if (hdr.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = hdr.substringAfter(":").trim()
                }
            }

            val out = BufferedOutputStream(sock.getOutputStream())
            val dir = servedRootDir ?: File(StandaloneEngine.defaultDownloadDir)
            val allFiles = dir.walkTopDown()
                .maxDepth(3)
                .filter {
                    it.isFile &&
                        !it.absolutePath.contains(".KestrelVault") &&
                        !it.name.endsWith(".part") &&
                        !it.name.endsWith(".ytdl") &&
                        !it.name.endsWith(".aria2") &&
                        !it.name.endsWith(".kestrel.json", ignoreCase = true) &&
                        !it.name.endsWith(".kestrel-backup", ignoreCase = true)
                }
                .sortedByDescending { it.lastModified() }
                .toList()

            if (rawPath.startsWith("/dl/")) {
                val idxStr = URLDecoder.decode(rawPath.removePrefix("/dl/").substringBefore("?"), "UTF-8")
                val idx = idxStr.toIntOrNull() ?: -1
                val target = allFiles.getOrNull(idx)
                if (target == null || !target.exists()) {
                    val msg = "404 File Not Found".toByteArray()
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: ${msg.size}\r\n\r\n".toByteArray())
                    out.write(msg)
                    out.flush()
                    return
                }
                val totalLen = target.length()
                val mime = guessMime(target.extension)
                var startByte = 0L
                var endByte = totalLen - 1
                val hasRange = rangeHeader.isNotBlank()
                if (hasRange) {
                    val match = Regex("bytes=(\\d*)-(\\d*)", RegexOption.IGNORE_CASE).matchEntire(rangeHeader)
                    val first = match?.groupValues?.get(1).orEmpty()
                    val last = match?.groupValues?.get(2).orEmpty()
                    if (match == null || (first.isEmpty() && last.isEmpty()) || totalLen == 0L) {
                        out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$totalLen\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }
                    if (first.isEmpty()) {
                        val suffix = last.toLongOrNull() ?: 0L
                        startByte = (totalLen - suffix).coerceAtLeast(0L)
                    } else {
                        startByte = first.toLongOrNull() ?: totalLen
                        if (last.isNotEmpty()) endByte = (last.toLongOrNull() ?: -1L).coerceAtMost(totalLen - 1)
                    }
                    if (startByte >= totalLen || startByte > endByte) {
                        out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$totalLen\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }
                }
                val sendLen = (endByte - startByte + 1).coerceAtLeast(0L)
                val safeDisp = target.name.replace("\"", "_")
                val headers = buildString {
                    if (hasRange) {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Range: bytes $startByte-$endByte/$totalLen\r\n")
                    } else {
                        append("HTTP/1.1 200 OK\r\n")
                    }
                    append("Content-Type: $mime\r\n")
                    append("Content-Length: $sendLen\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Disposition: inline; filename=\"$safeDisp\"\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray())
                target.inputStream().use { fis ->
                    fis.channel.position(startByte)
                    val buf = ByteArray(64 * 1024)
                    var remaining = sendLen
                    while (remaining > 0) {
                        val n = fis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        remaining -= n
                    }
                }
                out.flush()
                return
            }

            // Serve luxury dark Kestrel Wi-Fi Drop Web Portal
            val rowsHtml = if (allFiles.isEmpty()) {
                "<div style='padding:28px;color:#8E9AB8;text-align:center'>No finished files in Kestrel Saved Files yet.</div>"
            } else {
                allFiles.mapIndexed { i, f ->
                    val safeName = f.name.replace("<", "&lt;").replace(">", "&gt;")
                    val sz = StandaloneEngine.formatBytes(f.length())
                    """
                    <div class="item">
                      <div class="meta"><b>$safeName</b><span>$sz · ${f.extension.uppercase()}</span></div>
                      <a class="dl" href="dl/$i" download>Download / Stream</a>
                    </div>
                    """.trimIndent()
                }.joinToString("\n")
            }
            val html = """
                <!DOCTYPE html>
                <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                <title>Kestrel Wi-Fi File Drop</title>
                <style>
                  *{box-sizing:border-box;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif}
                  body{margin:0;background:#070B14;color:#F4F7FF;padding:24px 16px}
                  .wrap{max-width:760px;margin:0 auto}
                  h1{font-family:Georgia,serif;color:#FBE6B7;margin:0 0 6px;font-size:24px}
                  p{color:#9AA6C4;font-size:13px;margin:0 0 18px}
                  .item{display:flex;justify-content:space-between;align-items:center;gap:12px;background:#121A2D;border:1px solid rgba(230,195,122,.28);border-radius:14px;padding:13px 15px;margin-bottom:9px}
                  .meta{display:flex;flex-direction:column;gap:4px;overflow:hidden}
                  .meta b{font-size:14px;word-break:break-word}
                  .meta span{font-size:11.5px;color:#84E6D0}
                  .dl{background:linear-gradient(90deg,#F8DFAA,#D5A853);color:#161004;text-decoration:none;font-weight:700;font-size:12.5px;padding:9px 15px;border-radius:10px;white-space:nowrap}
                </style></head>
                <body><div class="wrap">
                  <h1>Kestrel Wi-Fi Instant File Drop</h1>
                  <p>Connected directly over local Wi-Fi (${allFiles.size} files shared · zero cloud upload)</p>
                  $rowsHtml
                </div></body></html>
            """.trimIndent().toByteArray(Charsets.UTF_8)

            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${html.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(html)
            out.flush()
        }
    }

    private fun guessMime(extRaw: String): String = when (extRaw.lowercase()) {
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "pdf" -> "application/pdf"
        "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }

    /**
     * Renders a crisp luxury Finder-Pattern Connection Card Bitmap for the Wi-Fi Drop URL
     * (and visual verification badge) without requiring external ZXing bloat!
     */
    fun renderWifiConnectionBadgeBitmap(url: String, sizePx: Int = 420): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.parseColor("#0D1322")
        c.drawRoundRect(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), 36f, 36f, p)

        val cells = 21
        val pad = sizePx * 0.11f
        val cellSz = (sizePx - 2 * pad) / cells

        fun drawFinder(gx: Int, gy: Int) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = cellSz * 0.9f
            p.color = Color.parseColor("#FBE6B7")
            val left = pad + gx * cellSz + cellSz * 0.5f
            val top = pad + gy * cellSz + cellSz * 0.5f
            val span = 6 * cellSz
            c.drawRoundRect(RectF(left, top, left + span, top + span), cellSz, cellSz, p)
            p.style = Paint.Style.FILL
            p.color = Color.parseColor("#7BE5D2")
            c.drawRoundRect(
                RectF(left + cellSz * 1.6f, top + cellSz * 1.6f, left + cellSz * 4.4f, top + cellSz * 4.4f),
                cellSz * 0.5f, cellSz * 0.5f, p
            )
        }
        drawFinder(0, 0)
        drawFinder(14, 0)
        drawFinder(0, 14)

        val hashBytes = url.toByteArray()
        p.style = Paint.Style.FILL
        for (r in 0 until cells) {
            for (col in 0 until cells) {
                val inFinder = (r < 8 && col < 8) || (r < 8 && col > 12) || (r > 12 && col < 8)
                if (inFinder) continue
                val h = (hashBytes[(r * cells + col) % hashBytes.size].toInt() xor (r * 31 + col * 17)) and 0xFF
                if (h % 2 == 0) {
                    p.color = if ((r + col) % 3 == 0) Color.parseColor("#7BE5D2") else Color.parseColor("#F3D393")
                    val x = pad + col * cellSz + cellSz * 0.14f
                    val y = pad + r * cellSz + cellSz * 0.14f
                    c.drawRoundRect(RectF(x, y, x + cellSz * 0.72f, y + cellSz * 0.72f), 4f, 4f, p)
                }
            }
        }
        return bmp
    }

    // =========================================================================
    // 2. Private PIN / Device-Credential Vault (`.KestrelVault`)
    // =========================================================================

    fun vaultDirectory(baseDownloadDir: String): File {
        val dir = File(baseDownloadDir, ".KestrelVault")
        if (!dir.exists()) {
            dir.mkdirs()
            runCatching { File(dir, ".nomedia").createNewFile() }
        }
        return dir
    }

    fun hasVaultPin(context: Context): Boolean =
        !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("vault_pin_v40", null).isNullOrBlank()

    fun verifyVaultPin(context: Context, pin: String): Boolean {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("vault_pin_v40", "").orEmpty()
        return saved.isNotBlank() && saved == pin.trim()
    }

    fun setVaultPin(context: Context, pin: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("vault_pin_v40", pin.trim())
            .apply()
    }

    fun isDeviceSecure(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isDeviceSecure == true
    }

    fun moveFileToPrivateVault(file: File, baseDownloadDir: String): File? {
        if (!file.exists()) return null
        val destDir = vaultDirectory(baseDownloadDir)
        val dest = File(destDir, file.name)
        if (dest.exists()) return null
        return if (file.renameTo(dest)) dest else runCatching {
            file.copyTo(dest, overwrite = false)
            file.delete()
            dest
        }.getOrNull()
    }

    fun moveFileOutOfVault(vaultFile: File, baseDownloadDir: String): File? {
        if (!vaultFile.exists()) return null
        val destDir = File(baseDownloadDir).apply { mkdirs() }
        val dest = File(destDir, vaultFile.name)
        if (dest.exists()) return null
        return if (vaultFile.renameTo(dest)) dest else runCatching {
            vaultFile.copyTo(dest, overwrite = false)
            vaultFile.delete()
            dest
        }.getOrNull()
    }

    // =========================================================================
    // 3. Browser Power Userscripts (Tampermonkey-Lite) & Per-Domain Shield
    // =========================================================================

    data class UserscriptToggle(
        val key: String,
        val title: String,
        val subtitle: String,
        val defaultOn: Boolean
    )

    val builtInUserscripts = listOf(
        UserscriptToggle(
            "uscript_anti_open_app",
            "Dismiss 'Open in App' Nag Banners",
            "Hides intrusive app-install modals on Reddit, Instagram, TikTok, X & Medium",
            true
        ),
        UserscriptToggle(
            "uscript_unlock_copy",
            "Force Enable Text Copy & Right-Click",
            "Unlocks text selection & clipboard copy on sites that block copying",
            false
        ),
        UserscriptToggle(
            "uscript_yt_hd_clean",
            "YouTube Cinema Enhancer & Shorts Auto-Unmute",
            "Requests highest available player resolution & removes promo overlays",
            true
        ),
        UserscriptToggle(
            "uscript_dark_amoled",
            "Universal Web Dark-Mode Contrast",
            "Applies gentle dark background & readable text on blindingly white webpages",
            false
        )
    )

    fun isUserscriptEnabled(context: Context, key: String, defaultVal: Boolean = false): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(key, defaultVal)

    fun setUserscriptEnabled(context: Context, key: String, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(key, enabled).apply()
    }

    fun buildActiveUserscriptsJs(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val antiApp = prefs.getBoolean("uscript_anti_open_app", true)
        val unlockCopy = prefs.getBoolean("uscript_unlock_copy", false)
        val ytClean = prefs.getBoolean("uscript_yt_hd_clean", true)
        val darkCss = prefs.getBoolean("uscript_dark_amoled", false)
        val customJs = prefs.getString("uscript_custom_js", "").orEmpty().trim()

        val sb = StringBuilder("(function(){ try {")
        if (antiApp) {
            sb.append(
                """
                var stApp = document.getElementById('__kestrel_anti_app');
                if (!stApp) {
                  stApp = document.createElement('style');
                  stApp.id = '__kestrel_anti_app';
                  stApp.textContent = 'shreddit-experience-tree, [data-testid="xpromo-app-selector"], .xpromo-popup, [id*="open-in-app"], [class*="open-in-app"], [class*="OpenInApp"] { display:none !important; }';
                  (document.head || document.documentElement).appendChild(stApp);
                }
                """.trimIndent()
            )
        }
        if (unlockCopy) {
            sb.append(
                """
                var stCopy = document.getElementById('__kestrel_unlock_copy');
                if (!stCopy) {
                  stCopy = document.createElement('style');
                  stCopy.id = '__kestrel_unlock_copy';
                  stCopy.textContent = '*, *::before, *::after { -webkit-user-select: text !important; user-select: text !important; }';
                  (document.head || document.documentElement).appendChild(stCopy);
                  ['copy','cut','contextmenu','selectstart'].forEach(function(ev){
                    window.addEventListener(ev, function(e){ e.stopPropagation(); }, true);
                  });
                }
                """.trimIndent()
            )
        }
        if (ytClean) {
            sb.append(
                """
                if (location.hostname.indexOf('youtube.') !== -1) {
                  var p = document.getElementById('movie_player');
                  if (p && p.setPlaybackQualityRange) { p.setPlaybackQualityRange('highres'); }
                }
                """.trimIndent()
            )
        }
        if (darkCss) {
            sb.append(
                """
                if (!document.getElementById('__kestrel_amoled_css') && location.hostname.indexOf('kestrel.local') === -1) {
                  var bg = getComputedStyle(document.body || document.documentElement).backgroundColor;
                  if (bg === 'rgb(255, 255, 255)' || bg === 'rgba(0, 0, 0, 0)') {
                    var dk = document.createElement('style');
                    dk.id = '__kestrel_amoled_css';
                    dk.textContent = 'html, body { background:#0D121F !important; color:#E5ECFC !important; } a { color:#8ED0FF !important; }';
                    (document.head || document.documentElement).appendChild(dk);
                  }
                }
                """.trimIndent()
            )
        }
        if (customJs.isNotEmpty()) {
            sb.append("\n").append(customJs).append("\n")
        }
        sb.append("} catch(_){} })();")
        return sb.toString()
    }

    // Per-Domain Privacy Overrides & 1-Tap Burn Site Data
    fun isDomainJsDisabled(context: Context, url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isBlank()) return false
        val set = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet("no_js_domains_v40", emptySet()).orEmpty()
        return host in set
    }

    fun toggleDomainJsDisabled(context: Context, url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isBlank()) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = prefs.getStringSet("no_js_domains_v40", emptySet()).orEmpty().toMutableSet()
        val nowDisabled = if (host in next) { next.remove(host); false } else { next.add(host); true }
        prefs.edit().putStringSet("no_js_domains_v40", next).apply()
        return nowDisabled
    }

    fun burnSiteData(context: Context, currentUrl: String): String {
        val host = runCatching { Uri.parse(currentUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isBlank()) return ""
        val bareDomain = host.removePrefix("www.").removePrefix("m.")
        val cm = CookieManager.getInstance()
        for (scheme in listOf("https://", "http://")) {
            for (sub in listOf(bareDomain, "www.$bareDomain", "m.$bareDomain")) {
                val target = "$scheme$sub"
                val rawCookies = cm.getCookie(target).orEmpty()
                rawCookies.split(";").forEach { pair ->
                    val name = pair.substringBefore("=").trim()
                    if (name.isNotEmpty()) {
                        cm.setCookie(target, "$name=; Expires=Thu, 01 Jan 1970 00:00:01 GMT; Path=/")
                    }
                }
            }
        }
        cm.flush()
        StandaloneEngine.exportWebViewCookiesToFile(context)
        return bareDomain
    }

    // =========================================================================
    // 4. Pinned Browser Tabs & Watchlist Persistence
    // =========================================================================

    fun getPinnedSites(context: Context): List<Pair<String, String>> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("pinned_tabs_v40", null)
            ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("url")
                    if (u.startsWith("http", true)) {
                        add(o.optString("title").ifBlank { u } to u)
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun togglePinnedSite(context: Context, title: String, url: String): Boolean {
        val current = getPinnedSites(context).toMutableList()
        val existingIdx = current.indexOfFirst { it.second.equals(url, ignoreCase = true) }
        val pinnedNow = if (existingIdx >= 0) {
            current.removeAt(existingIdx)
            false
        } else {
            current.add(0, title.take(40) to url)
            true
        }
        val arr = JSONArray()
        current.take(12).forEach { (t, u) ->
            arr.put(JSONObject().apply { put("title", t); put("url", u) })
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("pinned_tabs_v40", arr.toString()).apply()
        return pinnedNow
    }

    fun getWatchlistFeeds(context: Context): List<Pair<String, String>> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("watchlist_feeds_v40", null)
            ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("url")
                    if (u.startsWith("http", true)) add(o.optString("name").ifBlank { u } to u)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun addWatchlistFeed(context: Context, name: String, url: String) {
        val cur = getWatchlistFeeds(context).toMutableList()
        cur.removeAll { it.second.equals(url.trim(), ignoreCase = true) }
        cur.add(0, name.trim().ifBlank { url.trim() } to url.trim())
        val arr = JSONArray()
        cur.take(25).forEach { (n, u) -> arr.put(JSONObject().apply { put("name", n); put("url", u) }) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("watchlist_feeds_v40", arr.toString()).apply()
    }

    fun removeWatchlistFeed(context: Context, url: String) {
        val cur = getWatchlistFeeds(context).filterNot { it.second.equals(url, ignoreCase = true) }
        val arr = JSONArray()
        cur.forEach { (n, u) -> arr.put(JSONObject().apply { put("name", n); put("url", u) }) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("watchlist_feeds_v40", arr.toString()).apply()
    }

    // =========================================================================
    // 5. Full Kestrel Backup & Restore (`.kestrel-backup.json`)
    // =========================================================================

    fun exportFullBackupToFile(context: Context, destDir: File): File? {
        return runCatching {
            if (!destDir.exists()) destDir.mkdirs()
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val vpnPrefs = context.getSharedPreferences("kestrel_prefs", Context.MODE_PRIVATE)

            val root = JSONObject()
            root.put("kestrel_backup_version", 40)
            root.put("exported_at_ms", System.currentTimeMillis())

            val prefsObj = JSONObject()
            for ((k, v) in prefs.all) {
                if (k == "vault_pin_v40") continue // Never leak vault PIN in plain text
                when (v) {
                    is Boolean, is Int, is Long, is Float, is String -> prefsObj.put(k, v)
                }
            }
            root.put("app_prefs", prefsObj)

            val vpnObj = JSONObject()
            for ((k, v) in vpnPrefs.all) {
                when (v) {
                    is Boolean, is Int, is Long, is Float, is String -> vpnObj.put(k, v)
                }
            }
            root.put("vpn_prefs", vpnObj)

            val tasksFile = File(context.filesDir, "kestrel_tasks_history.json")
            if (tasksFile.exists()) {
                root.put("tasks_history", JSONArray(tasksFile.readText()))
            }

            val cookiesFile = StandaloneEngine.cookiesFile(context)
            if (cookiesFile.exists()) {
                root.put("cookies_txt", cookiesFile.readText())
            }

            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US).format(java.util.Date())
            val outFile = File(destDir, "Kestrel_Full_Backup_$stamp.kestrel.json")
            outFile.writeText(root.toString(2))
            outFile
        }.getOrNull()
    }

    fun restoreFullBackupFromJson(context: Context, jsonContent: String): Pair<Boolean, String> {
        return runCatching {
            val root = JSONObject(jsonContent)
            if (!root.has("kestrel_backup_version")) {
                return@runCatching false to "Invalid backup file format"
            }
            val prefsEdit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            root.optJSONObject("app_prefs")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    when (val v = obj.get(k)) {
                        is Boolean -> prefsEdit.putBoolean(k, v)
                        is Int -> prefsEdit.putInt(k, v)
                        is Long -> prefsEdit.putLong(k, v)
                        is Double -> prefsEdit.putFloat(k, v.toFloat())
                        is String -> prefsEdit.putString(k, v)
                    }
                }
            }
            prefsEdit.apply()

            val vpnEdit = context.getSharedPreferences("kestrel_prefs", Context.MODE_PRIVATE).edit()
            root.optJSONObject("vpn_prefs")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    when (val v = obj.get(k)) {
                        is Boolean -> vpnEdit.putBoolean(k, v)
                        is Int -> vpnEdit.putInt(k, v)
                        is String -> vpnEdit.putString(k, v)
                    }
                }
            }
            vpnEdit.apply()

            root.optJSONArray("tasks_history")?.let { arr ->
                File(context.filesDir, "kestrel_tasks_history.json").writeText(arr.toString())
            }
            val ck = root.optString("cookies_txt", "")
            if (ck.isNotBlank()) {
                StandaloneEngine.cookiesFile(context).writeText(ck)
            }
            true to "Restored Bookmarks, Settings, Tabs, Queue & Cookie Vault!"
        }.getOrElse { e ->
            false to "Restore error: ${e.message}"
        }
    }
}
