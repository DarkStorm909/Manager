package io.kestrel.downloader

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.app.DownloadManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val tasks = CopyOnWriteArrayList<DownloadTask>()
    private var currentTab: Tab = Tab.DOWNLOADS

    private lateinit var standaloneView: LinearLayout
    private lateinit var headerBar: LinearLayout
    private lateinit var remoteContainer: FrameLayout
    private lateinit var webView: WebView

    private lateinit var urlInput: EditText
    private lateinit var engineBadge: TextView
    private lateinit var dirHintLabel: TextView
    private lateinit var tabDownloadsBtn: TextView
    private lateinit var tabBrowserBtn: TextView
    private lateinit var tabFilesBtn: TextView
    private lateinit var tabRemoteBtn: TextView

    private lateinit var browserPanel: LinearLayout
    private lateinit var browserWebView: WebView
    private lateinit var browserUrlBar: EditText
    private lateinit var browserProgress: ProgressBar
    private lateinit var grabberFloatingPill: LinearLayout
    private lateinit var grabberFloatingText: TextView

    private val detectedBrowserMedia = CopyOnWriteArrayList<GrabbedMediaItem>()
    @Volatile private var currentBrowserPageTitle: String = ""
    @Volatile private var currentBrowserPageUrl: String = ""

    private lateinit var heroCardView: LinearLayout
    private lateinit var liveMeterBar: LinearLayout
    private lateinit var liveMeterSpeedTv: TextView
    private lateinit var liveMeterTotalsTv: TextView
    private lateinit var clipboardBanner: LinearLayout
    private lateinit var clipboardBannerUrlTv: TextView
    private var lastPromptedClipboardUrl: String = ""

    private lateinit var downloadsScroll: ScrollView
    private lateinit var tasksListLayout: LinearLayout
    private lateinit var filesScroll: ScrollView
    private lateinit var filesListLayout: LinearLayout

    private val thumbCache = ConcurrentHashMap<String, android.graphics.Bitmap>()
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingRetryTask: DownloadTask? = null
    private var lastRenderMs: Long = 0L
    private var lastNotifMs: Long = 0L

    private enum class Tab { DOWNLOADS, BROWSER, FILES, REMOTE }

    data class GrabbedMediaItem(
        val url: String,
        val label: String,
        val formatBadge: String,
        val pageTitle: String,
        val pageUrl: String,
        val isPageExtractor: Boolean = false
    )

    private val qualityOptions = listOf(
        "best" to "Best (Max)",
        "4320" to "8K · 4320p",
        "2160" to "4K · 2160p",
        "1440" to "2K · 1440p",
        "1080" to "1080p FHD",
        "720" to "720p HD",
        "480" to "480p SD",
        "360" to "360p"
    )

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* handled gracefully */ }

    private val pickWebViewFileLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileUploadCallback ?: return@registerForActivityResult
        fileUploadCallback = null
        val uri = result.data?.data
        if (result.resultCode == RESULT_OK && uri != null) {
            callback.onReceiveValue(arrayOf(uri))
        } else {
            callback.onReceiveValue(null)
        }
    }

    // Native .torrent file picker for Standalone BitTorrent engine!
    private val pickTorrentLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val cachedTorrent = copyUriToCacheFile(uri, "picked_${System.currentTimeMillis()}.torrent")
        if (cachedTorrent == null) {
            Toast.makeText(this, "Could not read .torrent file", Toast.LENGTH_SHORT).show()
        } else {
            showDownloadConfirmSheet(cachedTorrent.name, localTorrentPath = cachedTorrent.absolutePath)
        }
    }

    // Native Netscape cookies.txt file importer!
    private val pickCookiesLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            val count = StandaloneEngine.saveNetscapeCookiesText(this, content)
            Toast.makeText(this, "Imported $count cookies into Kestrel!", Toast.LENGTH_LONG).show()
        }.onFailure {
            Toast.makeText(this, "Failed to import cookies.txt: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Proper edge-to-edge system bar inset handling so the top status bar clock/battery NEVER overlaps the logo!
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        requestRuntimePermissionsIfNeeded()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#07090F"))
        }

        standaloneView = buildStandaloneUi()
        remoteContainer = buildRemoteWebViewContainer()

        root.addView(standaloneView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(remoteContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)

        // Apply exact status bar & navigation bar safe-area padding dynamically
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            headerBar.setPadding(dp(20), sysBars.top + dp(14), dp(18), dp(12))
            tasksListLayout.setPadding(dp(16), dp(4), dp(16), sysBars.bottom + dp(28))
            filesListLayout.setPadding(dp(16), dp(4), dp(16), sysBars.bottom + dp(28))
            browserPanel.setPadding(0, 0, 0, sysBars.bottom)
            remoteContainer.setPadding(0, sysBars.top, 0, sysBars.bottom)
            insets
        }

        loadPersistedTasks()
        switchTab(Tab.DOWNLOADS)

        // Pre-warm embedded yt-dlp + FFmpeg + Aria2c engine
        uiScope.launch {
            val ok = StandaloneEngine.ensureInitialized(this@MainActivity)
            updateHeaderEngineBadge(ok)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab == Tab.BROWSER && ::browserWebView.isInitialized && browserWebView.canGoBack()) {
                    browserWebView.goBack()
                } else if (currentTab == Tab.REMOTE && webView.canGoBack()) {
                    webView.goBack()
                } else if (currentTab != Tab.DOWNLOADS) {
                    switchTab(Tab.DOWNLOADS)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        renderTasks(force = true)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        renderTasks(force = true)
        window.decorView.postDelayed({ checkClipboardForLinkBanner() }, 280L)
    }

    private fun updateHeaderEngineBadge(ok: Boolean = true) {
        val connected = StandaloneEngine.getConnectedAppsSummary(this)
        engineBadge.text = when {
            !ok -> "Engine warning · Tap ⚙"
            connected.isNotEmpty() -> "Connected (${connected.size}) · 8K · Magnet · Mirrors"
            else -> "All-in-One · 8K · Magnet · Mirrors · Browser"
        }
        engineBadge.setTextColor(Color.parseColor(if (ok) "#84E6D0" else "#F5C97A"))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            requestPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        // Check if user opened a .torrent file from Android Files / Chrome
        if (intent.action == Intent.ACTION_VIEW && intent.data != null) {
            val dataUri = intent.data!!
            val scheme = dataUri.scheme?.lowercase().orEmpty()
            if (scheme == "content" || scheme == "file") {
                val cached = copyUriToCacheFile(dataUri, "shared_${System.currentTimeMillis()}.torrent")
                if (cached != null) {
                    switchTab(Tab.DOWNLOADS)
                    showDownloadConfirmSheet(cached.name, localTorrentPath = cached.absolutePath)
                    return
                }
            }
        }

        val raw = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }?.trim().orEmpty()
        if (raw.isEmpty()) return

        val extracted = Regex("""(https?://\S+|magnet:\?\S+|\b[0-9a-fA-F]{40}\b)""", RegexOption.IGNORE_CASE)
            .find(raw)?.value ?: raw

        val normalized = StandaloneEngine.normalizeMagnetOrUrl(extracted)
        // Now ALL links — including magnet:? torrents, bare InfoHashes, direct files, Instagram, YouTube — run natively on-phone!
        switchTab(Tab.DOWNLOADS)
        urlInput.setText(normalized)
        showDownloadConfirmSheet(normalized)
    }

    private fun copyUriToCacheFile(uri: Uri, fallbackName: String): File? {
        return runCatching {
            val outFile = File(cacheDir, fallbackName)
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { out -> input.copyTo(out) }
            } ?: return null
            outFile
        }.getOrNull()
    }

    // =========================================================================
    // Ultra-Premium Native All-in-One UI
    // =========================================================================

    private fun buildStandaloneUi(): LinearLayout {
        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = verticalGradient("#0A0F1C", "#07090F")
        }

        // 1. Safe-Area Top Header Bar with new Kestrel Falcon Emblem
        headerBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(42), dp(18), dp(12)) // Dynamically updated by WindowInsets!
        }

        val logoCard = FrameLayout(this).apply {
            background = roundedRect("#101726", dp(14), "#3384E6D0")
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                marginEnd = dp(13)
            }
        }
        val logoImg = ImageView(this).apply {
            setImageResource(R.drawable.kestrel_logo)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
        }
        logoCard.addView(logoImg, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
            val p = dp(3)
            setMargins(p, p, p, p)
        })

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        val appTitle = TextView(this).apply {
            text = "Kestrel"
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.01f
            setTextColor(Color.parseColor("#F4F7FF"))
        }
        engineBadge = TextView(this).apply {
            text = "Starting built-in engines…"
            textSize = 11.5f
            setTextColor(Color.parseColor("#84E6D0"))
        }
        titleCol.addView(appTitle)
        titleCol.addView(engineBadge)

        val igQuickBtn = TextView(this).apply {
            text = "🔑"
            textSize = 15f
            gravity = Gravity.CENTER
            background = roundedRect("#131929", dp(12), "#26FFFFFF")
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { showSocialAccountsSheet() }
        }

        val aboutBtn = TextView(this).apply {
            text = "ℹ"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#84E6D0"))
            background = roundedRect("#131929", dp(12), "#26FFFFFF")
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { showAboutUsSheet() }
        }

        val settingsBtn = TextView(this).apply {
            text = "⚙"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#EEF0F7"))
            background = roundedRect("#131929", dp(12), "#26FFFFFF")
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener { showRichSettingsSheet() }
        }

        headerBar.addView(logoCard)
        headerBar.addView(titleCol)
        headerBar.addView(igQuickBtn)
        headerBar.addView(aboutBtn)
        headerBar.addView(settingsBtn)
        mainCol.addView(headerBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 2. Flagship Glass Hero Composer Card
        heroCardView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#141B2D", "#0E1320", dp(22), "#2E84E6D0")
            setPadding(dp(16), dp(16), dp(16), dp(15))
        }
        val heroCard = heroCardView
        val heroParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(12)
        }

        // Supported Engine Capability Badges inside Hero Card
        val capsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        capsRow.addView(miniCapBadge("🎬 8K Media", "#84E6D0", "#1A84E6D0"))
        capsRow.addView(miniCapBadge("⚡ Mirrors · 16×", "#7CC4F5", "#1A7CC4F5"))
        capsRow.addView(miniCapBadge("🧲 Magnet · DHT", "#B49AFF", "#1AB49AFF"))
        heroCard.addView(capsRow)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        urlInput = EditText(this).apply {
            hint = "Paste Video, Mirror, Magnet, or InfoHash…"
            setHintTextColor(Color.parseColor("#6D7690"))
            setTextColor(Color.parseColor("#F4F7FF"))
            textSize = 14.5f
            maxLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = roundedRect("#090C15", dp(14), "#24FFFFFF")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }

        val pasteBtn = TextView(this).apply {
            text = "Paste"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF0F7"))
            background = roundedRect("#1C2438", dp(13), "#2EFFFFFF")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener {
                val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val txt = clip.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()?.trim()
                if (!txt.isNullOrEmpty()) {
                    val found = Regex("""(https?://\S+|magnet:\?\S+|\b[0-9a-fA-F]{40}\b)""", RegexOption.IGNORE_CASE)
                        .find(txt)?.value ?: txt
                    val norm = StandaloneEngine.normalizeMagnetOrUrl(found)
                    urlInput.setText(norm)
                    urlInput.setSelection(norm.length)
                } else {
                    Toast.makeText(this@MainActivity, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                }
            }
        }

        inputRow.addView(urlInput)
        inputRow.addView(pasteBtn)
        heroCard.addView(inputRow)

        // Primary CTA + Batch + .Torrent File Picker Row
        val ctaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }

        val actionBtn = Button(this).apply {
            text = "Download · Options"
            isAllCaps = false
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(14))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                val raw = urlInput.text.toString().trim()
                if (raw.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Paste any video, file, mirror, or magnet link first", Toast.LENGTH_SHORT).show()
                } else {
                    showDownloadConfirmSheet(StandaloneEngine.normalizeMagnetOrUrl(raw))
                }
            }
        }

        val batchBtn = Button(this).apply {
            text = "📚 Batch"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#7CC4F5"))
            background = roundedRect("#121D2F", dp(14), "#4D7CC4F5")
            setPadding(dp(11), dp(12), dp(11), dp(12))
            minWidth = 0
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { showBatchDownloadSheet() }
        }

        val torrentBtn = Button(this).apply {
            text = "+ .Torrent"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#D6C6FF"))
            background = roundedRect("#1B1833", dp(14), "#4DB49AFF")
            setPadding(dp(11), dp(12), dp(11), dp(12))
            minWidth = 0
            minimumWidth = 0
            setOnClickListener {
                pickTorrentLauncher.launch("*/*")
            }
        }

        ctaRow.addView(actionBtn)
        ctaRow.addView(batchBtn)
        ctaRow.addView(torrentBtn)
        heroCard.addView(ctaRow)

        dirHintLabel = TextView(this).apply {
            text = "📁 ${getSavedDownloadDir()}"
            textSize = 11f
            setTextColor(Color.parseColor("#7D87A3"))
            setPadding(dp(2), dp(10), dp(2), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setOnClickListener { showRichSettingsSheet() }
        }
        heroCard.addView(dirHintLabel)

        // Auto-Clipboard Detection Banner (1-tap download when returning with a copied link!)
        clipboardBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = roundedRect("#112328", dp(12), "#4D84E6D0")
            setPadding(dp(12), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        clipboardBannerUrlTv = TextView(this).apply {
            text = ""
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#C7F7EC"))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        }
        val clipGrabBtn = TextView(this).apply {
            text = "⬇ Grab Link"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(9))
            setPadding(dp(11), dp(6), dp(11), dp(6))
            setOnClickListener {
                val u = lastPromptedClipboardUrl
                clipboardBanner.visibility = View.GONE
                if (u.isNotBlank()) showDownloadConfirmSheet(u)
            }
        }
        val clipDismissBtn = TextView(this).apply {
            text = "✕"
            textSize = 13f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener { clipboardBanner.visibility = View.GONE }
        }
        clipboardBanner.addView(clipboardBannerUrlTv)
        clipboardBanner.addView(clipGrabBtn)
        clipboardBanner.addView(clipDismissBtn)
        heroCard.addView(clipboardBanner)

        mainCol.addView(heroCard, heroParams)

        // Live Global Speed & Combined Total File Size Meter Bar!
        liveMeterBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = gradientCard("#11212B", "#0D1824", dp(15), "#4D84E6D0")
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val meterParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(10)
        }
        liveMeterSpeedTv = TextView(this).apply {
            text = "⬇ 0 B/s"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#9AF5E1"))
        }
        liveMeterTotalsTv = TextView(this).apply {
            text = ""
            textSize = 12f
            gravity = Gravity.END
            setTextColor(Color.parseColor("#D5DFF5"))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(10) }
        }
        liveMeterBar.addView(liveMeterSpeedTv)
        liveMeterBar.addView(liveMeterTotalsTv)
        mainCol.addView(liveMeterBar, meterParams)

        // 3. Segmented Navigation Bar (Queue | Browser (IDM) | Files | PC)
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedRect("#101522", dp(15), "#1FFFFFFF")
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val navParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(10)
        }

        tabDownloadsBtn = createNavTab("Queue") { switchTab(Tab.DOWNLOADS) }
        tabBrowserBtn = createNavTab("🌐 Browser") { switchTab(Tab.BROWSER) }
        tabFilesBtn = createNavTab("Files") { switchTab(Tab.FILES) }
        tabRemoteBtn = createNavTab("PC / LAN") { switchTab(Tab.REMOTE) }

        navRow.addView(tabDownloadsBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.9f))
        navRow.addView(tabBrowserBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.25f))
        navRow.addView(tabFilesBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.85f))
        navRow.addView(tabRemoteBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.0f))
        mainCol.addView(navRow, navParams)

        // 4. Content Lists & Built-in IDM Video Grabber Browser
        val bodyFrame = FrameLayout(this)

        tasksListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(28))
        }
        downloadsScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(tasksListLayout)
        }

        browserPanel = buildIdmGrabberBrowserPanel()

        filesListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(28))
        }
        filesScroll = ScrollView(this).apply {
            isFillViewport = true
            visibility = View.GONE
            addView(filesListLayout)
        }

        bodyFrame.addView(downloadsScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(browserPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(filesScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        mainCol.addView(bodyFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        return mainCol
    }

    private fun miniCapBadge(text: String, textHex: String, bgHex: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(textHex))
            background = roundedRect(bgHex, dp(999))
            setPadding(dp(9), dp(4), dp(9), dp(4))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
        }
    }

    private fun createNavTab(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(9), dp(8), dp(9))
            setOnClickListener { onClick() }
        }
    }

    private fun switchTab(tab: Tab) {
        currentTab = tab
        if (tab == Tab.REMOTE) {
            standaloneView.visibility = View.GONE
            remoteContainer.visibility = View.VISIBLE
            if (webView.url.isNullOrBlank()) {
                webView.loadUrl(getSavedServerUrl())
            }
            return
        }

        remoteContainer.visibility = View.GONE
        standaloneView.visibility = View.VISIBLE
        heroCardView.visibility = if (tab == Tab.BROWSER) View.GONE else View.VISIBLE

        downloadsScroll.visibility = if (tab == Tab.DOWNLOADS) View.VISIBLE else View.GONE
        browserPanel.visibility = if (tab == Tab.BROWSER) View.VISIBLE else View.GONE
        filesScroll.visibility = if (tab == Tab.FILES) View.VISIBLE else View.GONE

        styleNavTab(tabDownloadsBtn, tab == Tab.DOWNLOADS)
        styleNavTab(tabBrowserBtn, tab == Tab.BROWSER)
        styleNavTab(tabFilesBtn, tab == Tab.FILES)
        styleNavTab(tabRemoteBtn, false)

        if (tab == Tab.BROWSER) {
            if (browserWebView.url.isNullOrBlank()) {
                loadBrowserHomeStartPage()
            }
        } else if (tab == Tab.FILES) {
            renderSavedFiles()
        } else {
            renderTasks(force = true)
        }
    }

    private fun styleNavTab(view: TextView, active: Boolean) {
        if (active) {
            view.setTextColor(Color.parseColor("#061C18"))
            view.background = horizontalGradient("#9AF5E1", "#65D6F2", dp(11))
        } else {
            view.setTextColor(Color.parseColor("#949EB8"))
            view.background = null
        }
    }

    // =========================================================================
    // Confirmation Bottom Sheet (Media 8K/4K, Direct 16x, Magnet / .Torrent)
    // =========================================================================

    private fun showDownloadConfirmSheet(
        rawUrl: String,
        localTorrentPath: String? = null,
        suggestedTitle: String? = null,
        refererUrl: String? = null,
        customCookies: String? = null
    ) {
        val sheet = BottomSheetDialog(this)
        var detectedKind = StandaloneEngine.classifyTarget(rawUrl, localTorrentPath)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#141A2B", "#0C101B", dp(26), "#3384E6D0")
            setPadding(dp(20), dp(16), dp(20), dp(26))
        }

        root.addView(
            View(this).apply { background = roundedRect("#40FFFFFF", dp(99)) },
            LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        )

        val headerTitle = TextView(this).apply {
            text = when (detectedKind) {
                TaskKind.TORRENT -> "Confirm Torrent Download"
                TaskKind.DIRECT -> "Confirm Direct File Download"
                TaskKind.MEDIA -> "Confirm Media Download"
            }
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        }
        val probeStatus = TextView(this).apply {
            text = "Checking download availability & resume support…"
            textSize = 12.5f
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(headerTitle)
        root.addView(probeStatus)

        // Live Download Availability Status + Resume Support Status Badges!
        val statusBadgesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        val availabilityBadgeTv = TextView(this).apply {
            text = if (detectedKind == TaskKind.TORRENT) "🧲 Swarm Ready" else "⏳ Checking Availability…"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(if (detectedKind == TaskKind.TORRENT) "#D6C6FF" else "#9AA5C4"))
            background = roundedRect("#141C2E", dp(9), "#28FFFFFF")
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val resumeBadgeTv = TextView(this).apply {
            text = if (detectedKind == TaskKind.TORRENT) "🟢 Resume Supported" else "⏳ Checking Resume…"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(if (detectedKind == TaskKind.TORRENT) "#9AF5E1" else "#9AA5C4"))
            background = roundedRect("#141C2E", dp(9), "#28FFFFFF")
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        statusBadgesRow.addView(
            availabilityBadgeTv,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        )
        statusBadgesRow.addView(
            resumeBadgeTv,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        root.addView(statusBadgesRow)

        fun applyAvailabilityAndResumeUi(avail: AvailabilityStatus, availDetail: String, resCap: ResumeCapability, resDetail: String) {
            when (avail) {
                AvailabilityStatus.AVAILABLE -> {
                    availabilityBadgeTv.text = "🟢 ${availDetail.ifBlank { "Available Online" }}"
                    availabilityBadgeTv.setTextColor(Color.parseColor("#9AF5E1"))
                    availabilityBadgeTv.background = roundedRect("#102824", dp(9), "#4D84E6D0")
                }
                AvailabilityStatus.SWARM_READY -> {
                    availabilityBadgeTv.text = "🧲 ${availDetail.ifBlank { "Swarm Ready" }}"
                    availabilityBadgeTv.setTextColor(Color.parseColor("#D6C6FF"))
                    availabilityBadgeTv.background = roundedRect("#1D1633", dp(9), "#4DB49AFF")
                }
                AvailabilityStatus.LOGIN_REQUIRED -> {
                    availabilityBadgeTv.text = "🔑 ${availDetail.ifBlank { "Sign-In Needed" }}"
                    availabilityBadgeTv.setTextColor(Color.parseColor("#FFD580"))
                    availabilityBadgeTv.background = roundedRect("#2B2112", dp(9), "#4DFFD580")
                    availabilityBadgeTv.setOnClickListener {
                        sheet.dismiss()
                        showSocialAccountsSheet()
                    }
                }
                AvailabilityStatus.UNAVAILABLE -> {
                    availabilityBadgeTv.text = "🔴 ${availDetail.ifBlank { "Unavailable / Offline" }}"
                    availabilityBadgeTv.setTextColor(Color.parseColor("#F88BA0"))
                    availabilityBadgeTv.background = roundedRect("#2C141B", dp(9), "#4DF88BA0")
                }
                AvailabilityStatus.CHECKING -> {
                    availabilityBadgeTv.text = "⏳ Checking Availability…"
                    availabilityBadgeTv.setTextColor(Color.parseColor("#9AA5C4"))
                }
            }

            when (resCap) {
                ResumeCapability.SUPPORTED -> {
                    resumeBadgeTv.text = "🟢 ${resDetail.ifBlank { "Resume Supported" }}"
                    resumeBadgeTv.setTextColor(Color.parseColor("#84E6D0"))
                    resumeBadgeTv.background = roundedRect("#102824", dp(9), "#4D84E6D0")
                }
                ResumeCapability.UNSUPPORTED -> {
                    resumeBadgeTv.text = "🟠 ${resDetail.ifBlank { "No Resume Support" }}"
                    resumeBadgeTv.setTextColor(Color.parseColor("#FFBE76"))
                    resumeBadgeTv.background = roundedRect("#2B1F12", dp(9), "#4DFFBE76")
                }
                ResumeCapability.CHECKING -> {
                    resumeBadgeTv.text = "⏳ Checking Resume…"
                    resumeBadgeTv.setTextColor(Color.parseColor("#9AA5C4"))
                }
            }
        }

        // Optional Probed Video Thumbnail Preview!
        var probedThumbUrl: String? = null
        var probedApproxBytes: Long = 0L
        var probedQualityBytes: Map<String, Long> = emptyMap()
        var probedAudioBytes: Long = 0L
        var probedInfoRef: ProbeResult? = null
        val previewThumbView = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedRect("#090C15", dp(14), "#28FFFFFF")
            clipToOutline = true
        }
        root.addView(
            previewThumbView,
            LinearLayout.LayoutParams(MATCH_PARENT, dp(145)).apply { bottomMargin = dp(12) }
        )

        // Editable File Name
        root.addView(fieldLabel("Save File Name As"))
        val initialTitle = when {
            !suggestedTitle.isNullOrBlank() -> StandaloneEngine.sanitizeFileName(suggestedTitle)
            !localTorrentPath.isNullOrBlank() -> File(localTorrentPath).nameWithoutExtension
            else -> StandaloneEngine.guessTitleFromUrl(rawUrl)
        }
        val nameInput = styledInput(initialTitle, "File name…")
        var userEditedName = !suggestedTitle.isNullOrBlank()
        nameInput.setOnKeyListener { _, _, _ ->
            userEditedName = true
            false
        }
        root.addView(nameInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })

        // Download Mode Selector (Media Video | Audio MP3 | Direct File | Torrent)
        val mediaOptionsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (detectedKind == TaskKind.MEDIA) View.VISIBLE else View.GONE
        }

        var isAudioOnly = false
        var selectedQuality = getSavedDefaultQuality()
        lateinit var btnVideoMode: TextView
        lateinit var btnAudioMode: TextView
        lateinit var qualitySection: LinearLayout

        fun currentSelectedBytes(): Long {
            return when {
                detectedKind != TaskKind.MEDIA -> probedApproxBytes
                isAudioOnly -> if (probedAudioBytes > 0L) probedAudioBytes else probedApproxBytes
                else -> probedQualityBytes[selectedQuality]
                    ?: probedQualityBytes["best"]
                    ?: probedApproxBytes
            }
        }

        fun refreshProbeSummaryLabel() {
            val info = probedInfoRef ?: return
            val sz = currentSelectedBytes()
            val details = buildList {
                if (!info.uploader.isNullOrBlank()) add(info.uploader)
                if (info.maxHeight > 0 && !isAudioOnly) add("Up to ${info.maxHeight}p")
                if (sz > 0L) add("~${StandaloneEngine.formatBytes(sz)}")
                when (info.kind) {
                    TaskKind.TORRENT -> add("BitTorrent / DHT")
                    TaskKind.DIRECT -> add("Direct File")
                    TaskKind.MEDIA -> add(if (isAudioOnly) "MP3 Audio" else "Video + Audio")
                }
            }.joinToString(" · ")
            probeStatus.text = "✓ $details"
        }

        fun updateModeUi() {
            styleChoiceChip(btnVideoMode, !isAudioOnly)
            styleChoiceChip(btnAudioMode, isAudioOnly)
            qualitySection.visibility = if (isAudioOnly) View.GONE else View.VISIBLE
            refreshProbeSummaryLabel()
        }

        mediaOptionsContainer.addView(fieldLabel("Format Type"))
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnVideoMode = createChoiceChip("🎬  Video + Audio") {
            isAudioOnly = false
            updateModeUi()
        }
        btnAudioMode = createChoiceChip("🎵  Audio Only (MP3)") {
            isAudioOnly = true
            updateModeUi()
        }
        modeRow.addView(btnVideoMode, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        modeRow.addView(btnAudioMode, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        mediaOptionsContainer.addView(modeRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })

        // Quality Grid (Best, 8K, 4K, 2K, 1080p, 720p, 480p, 360p)
        qualitySection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        qualitySection.addView(fieldLabel("Video Quality"))
        val qualityChipViews = mutableMapOf<String, TextView>()

        fun refreshQualitySelection() {
            qualityChipViews.forEach { (code, view) -> styleChoiceChip(view, code == selectedQuality) }
            refreshProbeSummaryLabel()
        }

        for (rowIdx in 0 until 2) {
            val qRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val slice = qualityOptions.subList(rowIdx * 4, (rowIdx + 1) * 4)
            slice.forEachIndexed { idx, (qCode, qLabel) ->
                val chip = TextView(this).apply {
                    text = qLabel
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dp(5), dp(10), dp(5), dp(10))
                    setOnClickListener {
                        selectedQuality = qCode
                        saveDefaultQuality(qCode)
                        refreshQualitySelection()
                    }
                }
                qualityChipViews[qCode] = chip
                val lp = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    if (idx < slice.lastIndex) marginEnd = dp(6)
                }
                qRow.addView(chip, lp)
            }
            qualitySection.addView(qRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
        refreshQualitySelection()
        mediaOptionsContainer.addView(qualitySection)

        // Clip Trimmer (Start – End) & Embed Subtitles!
        var embedSubs = false
        var trimExpanded = false
        val extraRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(10)
            }
        }
        val trimBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        val trimStartInput = styledInput("", "Start (e.g. 00:30)").apply { setSingleLine(true) }
        val trimEndInput = styledInput("", "End (e.g. 02:15)").apply { setSingleLine(true) }
        trimBox.addView(trimStartInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        trimBox.addView(trimEndInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        lateinit var trimToggleChip: TextView
        lateinit var subsToggleChip: TextView
        trimToggleChip = createChoiceChip("✂ Trim Clip") {
            trimExpanded = !trimExpanded
            styleChoiceChip(trimToggleChip, trimExpanded)
            trimBox.visibility = if (trimExpanded) View.VISIBLE else View.GONE
        }
        subsToggleChip = createChoiceChip("💬 Embed Subtitles") {
            embedSubs = !embedSubs
            styleChoiceChip(subsToggleChip, embedSubs)
        }
        styleChoiceChip(trimToggleChip, false)
        styleChoiceChip(subsToggleChip, false)
        extraRow.addView(trimToggleChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        extraRow.addView(subsToggleChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.15f))
        mediaOptionsContainer.addView(extraRow)
        mediaOptionsContainer.addView(trimBox)

        updateModeUi()
        root.addView(mediaOptionsContainer)

        // Engine switcher pill when user pasted a URL (allows forcing Direct + Mirrors Aria2 vs Media yt-dlp)
        var forceDirectMode = (detectedKind == TaskKind.DIRECT)
        lateinit var mirrorsBoxWrapper: LinearLayout

        if (detectedKind != TaskKind.TORRENT) {
            val engineToggle = TextView(this).apply {
                text = if (forceDirectMode) {
                    "⚡ Engine: Direct + Mirrors (${getSavedConnections()}× Aria2c) — tap to switch to Video Extractor"
                } else {
                    "🎬 Engine: Smart Media Extractor (yt-dlp + FFmpeg) — tap to force Direct + Mirrors"
                }
                textSize = 11.5f
                setTextColor(Color.parseColor("#7CC4F5"))
                setPadding(0, dp(4), 0, dp(10))
                setOnClickListener {
                    forceDirectMode = !forceDirectMode
                    detectedKind = if (forceDirectMode) TaskKind.DIRECT else TaskKind.MEDIA
                    mediaOptionsContainer.visibility = if (forceDirectMode) View.GONE else View.VISIBLE
                    mirrorsBoxWrapper.visibility = if (forceDirectMode) View.VISIBLE else View.GONE
                    this.text = if (forceDirectMode) {
                        "⚡ Engine: Direct + Mirrors (${getSavedConnections()}× Aria2c) — tap to switch to Video Extractor"
                    } else {
                        "🎬 Engine: Smart Media Extractor (yt-dlp + FFmpeg) — tap to force Direct + Mirrors"
                    }
                }
            }
            root.addView(engineToggle)
        }

        // Mirror URLs & WebSeed Mirrors + Extra Trackers Section (for Direct & Magnet/Torrent!)
        var mirrorsExpanded = false
        val mirrorsInput = styledInput("", "Paste HTTP/FTP mirror URLs (one per line or comma-separated)…").apply {
            setSingleLine(false)
            maxLines = 4
        }
        val trackersInput = styledInput("", "Optional extra BitTorrent tracker URLs…").apply {
            setSingleLine(false)
            maxLines = 3
            visibility = if (detectedKind == TaskKind.TORRENT) View.VISIBLE else View.GONE
        }
        val mirrorsInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(
                TextView(this@MainActivity).apply {
                    text = if (detectedKind == TaskKind.TORRENT) {
                        "Aria2c swarms BitTorrent DHT peers + 25 trackers AND any HTTP WebSeed mirror links simultaneously!"
                    } else {
                        "Aria2c splits chunks across your primary link + all Mirror URLs simultaneously with automatic dead-mirror failover!"
                    }
                    textSize = 11f
                    setTextColor(Color.parseColor("#84E6D0"))
                    setPadding(0, dp(2), 0, dp(6))
                }
            )
            addView(mirrorsInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            addView(trackersInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        }
        lateinit var mirrorsToggleBtn: TextView
        mirrorsToggleBtn = createChoiceChip(
            if (detectedKind == TaskKind.TORRENT) "🌐 + Add WebSeed Mirrors / Extra Trackers" else "🌐 + Add Mirror URLs (Multi-Server Swarm)"
        ) {
            mirrorsExpanded = !mirrorsExpanded
            styleChoiceChip(mirrorsToggleBtn, mirrorsExpanded)
            mirrorsInner.visibility = if (mirrorsExpanded) View.VISIBLE else View.GONE
        }
        styleChoiceChip(mirrorsToggleBtn, false)

        mirrorsBoxWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (detectedKind == TaskKind.TORRENT || detectedKind == TaskKind.DIRECT) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
            addView(mirrorsToggleBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
            addView(mirrorsInner)
        }
        root.addView(mirrorsBoxWrapper)

        // Download Directory
        root.addView(fieldLabel("Download Directory"))
        val dirInput = styledInput(getSavedDownloadDir(), StandaloneEngine.defaultDownloadDir)
        root.addView(dirInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(18) })

        // Action Buttons
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cancelBtn = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            setTextColor(Color.parseColor("#A7ADC0"))
            background = roundedRect("#1B2133", dp(14))
            setOnClickListener { sheet.dismiss() }
        }
        val startBtn = Button(this).apply {
            text = "Start Download"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(14))
        }
        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        btnRow.addView(startBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 2f))
        root.addView(btnRow)

        sheet.setContentView(ScrollView(this).apply { addView(root) })

        val probeJob: Job = uiScope.launch {
            runCatching {
                StandaloneEngine.probeInfo(this@MainActivity, rawUrl, localTorrentPath)
            }.onSuccess { info ->
                if (!userEditedName && info.title.isNotBlank()) {
                    nameInput.setText(info.title)
                }
                probedInfoRef = info
                probedApproxBytes = info.approxBytes
                probedQualityBytes = info.qualityBytesMap
                probedAudioBytes = info.audioBytes
                probedThumbUrl = info.thumbnailUrl
                if (!info.thumbnailUrl.isNullOrBlank()) {
                    loadThumbnailInto(info.thumbnailUrl, previewThumbView, showWhenLoaded = true)
                }
                applyAvailabilityAndResumeUi(
                    info.availability,
                    info.availabilityDetail,
                    info.resumeCapability,
                    info.resumeDetail
                )
                refreshProbeSummaryLabel()
            }.onFailure {
                val isIgNoCookie = StandaloneEngine.isInstagramUrl(rawUrl) && !StandaloneEngine.hasSavedCookies(this@MainActivity, "instagram")
                val hint = if (isIgNoCookie) {
                    "Ready · Tip: tap 🔑 if Instagram asks for login"
                } else {
                    "Ready to download (filename resolves automatically)"
                }
                probeStatus.text = hint
                probeStatus.setTextColor(Color.parseColor("#A7ADC0"))
                applyAvailabilityAndResumeUi(
                    if (isIgNoCookie) AvailabilityStatus.LOGIN_REQUIRED else AvailabilityStatus.AVAILABLE,
                    if (isIgNoCookie) "Sign-In Recommended" else "Ready Online",
                    ResumeCapability.SUPPORTED,
                    "Resume Supported"
                )
            }
        }

        sheet.setOnDismissListener { probeJob.cancel() }

        startBtn.setOnClickListener {
            probeJob.cancel()
            val chosenDir = dirInput.text.toString().trim().ifBlank { StandaloneEngine.defaultDownloadDir }
            saveDownloadDir(chosenDir)
            dirHintLabel.text = "📁 $chosenDir"
            val chosenTitle = nameInput.text.toString().trim().ifBlank { initialTitle }
            val startTrim = if (trimExpanded) trimStartInput.text.toString().trim().takeIf { it.isNotEmpty() } else null
            val endTrim = if (trimExpanded) trimEndInput.text.toString().trim().takeIf { it.isNotEmpty() } else null
            val parsedMirrors = mirrorsInput.text.toString()
                .split('\n', ',', ' ')
                .map { it.trim() }
                .filter { it.startsWith("http://", true) || it.startsWith("https://", true) || it.startsWith("ftp://", true) }
                .distinct()
            val parsedTrackers = trackersInput.text.toString()
                .split('\n', ',', ' ')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            val selectedTotal = currentSelectedBytes()
            val pInfo = probedInfoRef
            urlInput.setText("")
            sheet.dismiss()
            enqueueStandaloneDownload(
                url = StandaloneEngine.normalizeMagnetOrUrl(rawUrl),
                title = chosenTitle,
                kind = detectedKind,
                quality = selectedQuality,
                audioOnly = isAudioOnly && detectedKind == TaskKind.MEDIA,
                downloadDir = chosenDir,
                localTorrentPath = localTorrentPath,
                mirrorUrls = parsedMirrors,
                extraTrackers = parsedTrackers,
                refererUrl = refererUrl,
                customCookies = customCookies,
                clipStart = startTrim,
                clipEnd = endTrim,
                embedSubtitles = embedSubs && detectedKind == TaskKind.MEDIA,
                thumbnailUrl = probedThumbUrl,
                initialTotalBytes = selectedTotal,
                initialAvailability = pInfo?.availability ?: AvailabilityStatus.CHECKING,
                initialAvailabilityDetail = pInfo?.availabilityDetail.orEmpty(),
                initialResumeCapability = pInfo?.resumeCapability ?: ResumeCapability.CHECKING,
                initialResumeDetail = pInfo?.resumeDetail.orEmpty()
            )
        }

        sheet.show()
    }

    /**
     * Multi-Link Batch Grabber Sheet: Paste 2–30 Video, Direct File, Mirror, or Magnet links
     * at once (one per line) and queue all of them in a single tap!
     */
    private fun showBatchDownloadSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#141A2B", "#0C101B", dp(26), "#3384E6D0")
            setPadding(dp(20), dp(16), dp(20), dp(26))
        }

        root.addView(
            View(this).apply { background = roundedRect("#40FFFFFF", dp(99)) },
            LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        )

        root.addView(TextView(this).apply {
            text = "📚 Batch Multi-Link Grabber"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        })
        root.addView(TextView(this).apply {
            text = "Paste multiple video links, direct file URLs, or magnet:? links (one per line) to queue them all at once"
            textSize = 12f
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(0, dp(4), 0, dp(12))
        })

        val batchInput = styledInput("", "https://...\nmagnet:?xt=urn:btih:...\nhttps://...").apply {
            setSingleLine(false)
            minLines = 5
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(batchInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })

        var batchAudioOnly = false
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        lateinit var bVidBtn: TextView
        lateinit var bAudBtn: TextView
        bVidBtn = createChoiceChip("🎬 Video (${getSavedDefaultQuality()})") {
            batchAudioOnly = false
            styleChoiceChip(bVidBtn, true)
            styleChoiceChip(bAudBtn, false)
        }
        bAudBtn = createChoiceChip("🎵 MP3 Audio Only") {
            batchAudioOnly = true
            styleChoiceChip(bVidBtn, false)
            styleChoiceChip(bAudBtn, true)
        }
        styleChoiceChip(bVidBtn, true)
        styleChoiceChip(bAudBtn, false)
        modeRow.addView(bVidBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        modeRow.addView(bAudBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(modeRow)

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pasteClipBtn = Button(this).apply {
            text = "Paste Clipboard"
            isAllCaps = false
            setTextColor(Color.parseColor("#EEF0F7"))
            background = roundedRect("#1B2133", dp(14))
            setOnClickListener {
                val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val txt = clip.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString().orEmpty()
                if (txt.isNotBlank()) batchInput.setText(txt.trim())
            }
        }
        val queueAllBtn = Button(this).apply {
            text = "Queue All Downloads"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(14))
            setOnClickListener {
                val links = batchInput.text.toString()
                    .lineSequence()
                    .map { StandaloneEngine.normalizeMagnetOrUrl(it.trim()) }
                    .filter { it.startsWith("http://", true) || it.startsWith("https://", true) || it.startsWith("magnet:?", true) }
                    .distinct()
                    .take(30)
                    .toList()
                if (links.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Paste at least one link or magnet URI", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val dir = getSavedDownloadDir()
                val defQ = getSavedDefaultQuality()
                sheet.dismiss()
                links.forEach { link ->
                    val k = StandaloneEngine.classifyTarget(link)
                    enqueueStandaloneDownload(
                        url = link,
                        title = StandaloneEngine.guessTitleFromUrl(link),
                        kind = k,
                        quality = defQ,
                        audioOnly = batchAudioOnly && k == TaskKind.MEDIA,
                        downloadDir = dir
                    )
                }
                Toast.makeText(this@MainActivity, "Queued ${links.size} downloads!", Toast.LENGTH_SHORT).show()
            }
        }
        btnRow.addView(pasteClipBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        btnRow.addView(queueAllBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.5f))
        root.addView(btnRow)

        sheet.setContentView(ScrollView(this).apply { addView(root) })
        sheet.show()
    }

    private fun enqueueStandaloneDownload(
        url: String,
        title: String,
        kind: TaskKind,
        quality: String,
        audioOnly: Boolean,
        downloadDir: String,
        localTorrentPath: String? = null,
        mirrorUrls: List<String> = emptyList(),
        extraTrackers: List<String> = emptyList(),
        refererUrl: String? = null,
        customCookies: String? = null,
        clipStart: String? = null,
        clipEnd: String? = null,
        embedSubtitles: Boolean = false,
        thumbnailUrl: String? = null,
        initialTotalBytes: Long = 0L,
        initialAvailability: AvailabilityStatus = AvailabilityStatus.CHECKING,
        initialAvailabilityDetail: String = "",
        initialResumeCapability: ResumeCapability = ResumeCapability.CHECKING,
        initialResumeDetail: String = ""
    ) {
        val normUrl = StandaloneEngine.normalizeMagnetOrUrl(url)
        val task = DownloadTask(
            url = normUrl,
            title = title,
            kind = kind,
            quality = quality,
            audioOnly = audioOnly,
            playlist = false,
            container = getSavedContainer(),
            connections = getSavedConnections(),
            speedLimit = getSavedSpeedLimit(),
            downloadDir = downloadDir,
            localTorrentPath = localTorrentPath,
            mirrorUrls = mirrorUrls,
            extraTrackers = extraTrackers,
            refererUrl = refererUrl,
            customCookies = customCookies,
            clipStart = clipStart,
            clipEnd = clipEnd,
            embedSubtitles = embedSubtitles,
            thumbnailUrl = thumbnailUrl,
            totalBytes = initialTotalBytes,
            availability = initialAvailability,
            availabilityDetail = initialAvailabilityDetail,
            resumeCapability = initialResumeCapability,
            resumeDetail = initialResumeDetail
        )
        tasks.add(0, task)
        persistTasks()
        switchTab(Tab.DOWNLOADS)
        renderTasks(force = true)
        launchDownloadTaskWorker(task)
    }

    private fun pauseDownloadTask(task: DownloadTask) {
        if (task.state !in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING)) return
        task.state = DownloadState.PAUSED
        task.speedBytesPerSec = 0L
        task.speedText = ""
        task.etaSeconds = -1L
        task.statusLine = "Paused · Tap ▶ Resume to continue"
        StandaloneEngine.pauseDownload(task.id)
        persistTasks()
        renderTasks(force = true)
        syncForegroundNotification()
    }

    private fun resumeDownloadTask(task: DownloadTask) {
        if (task.state != DownloadState.PAUSED) return
        task.errorMessage = null
        task.state = DownloadState.QUEUED
        task.statusLine = if (task.downloadedBytes > 0L) {
            "Resuming from ${StandaloneEngine.formatBytes(task.downloadedBytes)}…"
        } else {
            "Resuming…"
        }
        persistTasks()
        renderTasks(force = true)
        launchDownloadTaskWorker(task)
    }

    private fun launchDownloadTaskWorker(task: DownloadTask) {
        syncForegroundNotification()
        uiScope.launch {
            StandaloneEngine.runDownload(this@MainActivity, task) {
                val now = System.currentTimeMillis()
                val settled = task.state in setOf(
                    DownloadState.PAUSED,
                    DownloadState.COMPLETE,
                    DownloadState.ERROR,
                    DownloadState.CANCELED
                )
                if (now - lastRenderMs >= 250 || settled) {
                    lastRenderMs = now
                    runOnUiThread {
                        renderTasks(force = true)
                        if (settled) persistTasks()
                    }
                }
                if (now - lastNotifMs >= 750 || settled) {
                    lastNotifMs = now
                    runOnUiThread { syncForegroundNotification() }
                }
            }
        }
    }

    // =========================================================================
    // Rich Full-Featured Settings Bottom Sheet + Social Login WebView!
    // =========================================================================

    private fun showRichSettingsSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#141A2B", "#0B0E18", dp(26), "#3384E6D0")
            setPadding(dp(20), dp(16), dp(20), dp(28))
        }

        root.addView(
            View(this).apply { background = roundedRect("#40FFFFFF", dp(99)) },
            LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        )

        root.addView(TextView(this).apply {
            text = "Kestrel Settings"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        })
        root.addView(TextView(this).apply {
            text = "Configure storage, 8K/4K media defaults, parallel connections, torrents & social accounts"
            textSize = 12f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(0, dp(3), 0, dp(16))
        })

        // Section 1: Kestrel Unified Sign-In (Connect All Apps Once!)
        root.addView(sectionHeader("KESTREL UNIFIED SIGN-IN (CONNECT ALL APPS ONCE)"))
        val connectedApps = StandaloneEngine.getConnectedAppsSummary(this)
        val cookieStatus = StandaloneEngine.hasSavedCookies(this) || connectedApps.isNotEmpty()
        val socialCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect("#101625", dp(15), "#2684E6D0")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) }
        }
        socialCard.addView(TextView(this).apply {
            text = if (connectedApps.isNotEmpty()) {
                "✓ Connected via Kestrel Single Sign-On:\n${connectedApps.joinToString("  ·  ")}"
            } else if (cookieStatus) {
                "✓ Kestrel Unified Session Vault active across Built-in Browser, yt-dlp & Aria2c"
            } else {
                "Sign in ONCE inside Kestrel to automatically unlock Google, YouTube, Drive, Instagram, Facebook, Threads, X, TikTok & Reddit across the Built-in Browser AND all download engines!"
            }
            textSize = 12f
            setTextColor(Color.parseColor(if (cookieStatus) "#84E6D0" else "#B8C1DA"))
            setPadding(0, 0, 0, dp(10))
        })
        val socialBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val loginIgBtn = Button(this).apply {
            text = "🔑 Connect All Apps (1-Sign-In)"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#65D6F2", dp(11))
            setOnClickListener {
                sheet.dismiss()
                showSocialAccountsSheet()
            }
        }
        val importCookiesBtn = Button(this).apply {
            text = "Import cookies.txt"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.parseColor("#EEF0F7"))
            background = roundedRect("#1D253B", dp(11), "#28FFFFFF")
            setOnClickListener {
                sheet.dismiss()
                pickCookiesLauncher.launch("*/*")
            }
        }
        socialBtnRow.addView(loginIgBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.3f).apply { marginEnd = dp(8) })
        socialBtnRow.addView(importCookiesBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        socialCard.addView(socialBtnRow)
        if (cookieStatus) {
            socialCard.addView(TextView(this).apply {
                text = "Clear saved cookies"
                textSize = 11.5f
                setTextColor(Color.parseColor("#F88BA0"))
                setPadding(0, dp(10), 0, 0)
                setOnClickListener {
                    StandaloneEngine.clearSavedCookies(this@MainActivity)
                    updateHeaderEngineBadge(true)
                    Toast.makeText(this@MainActivity, "Cleared saved cookies", Toast.LENGTH_SHORT).show()
                    sheet.dismiss()
                }
            })
        }
        root.addView(socialCard)

        // Section 2: Storage
        root.addView(sectionHeader("STORAGE"))
        root.addView(fieldLabel("Default Download Directory"))
        val dirEdit = styledInput(getSavedDownloadDir(), StandaloneEngine.defaultDownloadDir)
        root.addView(dirEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })

        // Section 3: Media Quality & Container
        root.addView(sectionHeader("VIDEO & AUDIO DEFAULTS"))
        root.addView(fieldLabel("Preferred Container Format"))
        var chosenContainer = getSavedContainer()
        val contRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lateinit var mp4Chip: TextView
        lateinit var mkvChip: TextView
        fun updateContUi() {
            styleChoiceChip(mp4Chip, chosenContainer == "mp4")
            styleChoiceChip(mkvChip, chosenContainer == "mkv")
        }
        mp4Chip = createChoiceChip("MP4 (Universal)") { chosenContainer = "mp4"; updateContUi() }
        mkvChip = createChoiceChip("MKV (Lossless 8K/AV1)") { chosenContainer = "mkv"; updateContUi() }
        updateContUi()
        contRow.addView(mp4Chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        contRow.addView(mkvChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(contRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) })

        // Section 4: Performance & Parallel Connections
        root.addView(sectionHeader("ENGINE SPEED & PARALLEL CONNECTIONS"))
        root.addView(fieldLabel("Parallel Connections per Download (Aria2c & Fragments)"))
        var chosenConns = getSavedConnections()
        val connOptions = listOf(4, 8, 12, 16)
        val connViews = mutableMapOf<Int, TextView>()
        val connRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun updateConnUi() {
            connViews.forEach { (n, v) -> styleChoiceChip(v, n == chosenConns) }
        }
        connOptions.forEachIndexed { idx, n ->
            val chip = createChoiceChip("${n}×") { chosenConns = n; updateConnUi() }
            connViews[n] = chip
            connRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < connOptions.lastIndex) marginEnd = dp(6)
            })
        }
        updateConnUi()
        root.addView(connRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })

        root.addView(fieldLabel("Global Speed Limit (0 = Unlimited, e.g. 10M or 2M)"))
        val speedEdit = styledInput(getSavedSpeedLimit(), "0")
        root.addView(speedEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) })

        // Section 5: Built-in Extractor Maintenance & Optional PC Server
        root.addView(sectionHeader("EXTRACTOR UPDATES & PC / LAN SERVER"))
        val updateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
        }
        val btnNightly = Button(this).apply {
            text = "Update yt-dlp (Nightly — Best for IG/YT)"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#84E6D0"))
            background = roundedRect("#142628", dp(12), "#4D84E6D0")
            setOnClickListener {
                Toast.makeText(this@MainActivity, "Updating yt-dlp to latest Nightly…", Toast.LENGTH_SHORT).show()
                uiScope.launch {
                    val msg = runCatching { StandaloneEngine.updateExtractor(this@MainActivity, nightly = true) }
                        .getOrElse { "Update error: ${it.message}" }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
        updateRow.addView(btnNightly, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(updateRow)

        val btnAppUpdate = Button(this).apply {
            text = "⬆ Check for Kestrel App Update (GitHub Release)"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#7CC4F5"))
            background = roundedRect("#132036", dp(12), "#4D7CC4F5")
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
            setOnClickListener {
                Toast.makeText(this@MainActivity, "Checking GitHub Releases for Kestrel updates…", Toast.LENGTH_SHORT).show()
                uiScope.launch {
                    val latest = StandaloneEngine.checkLatestReleaseApk()
                    if (latest == null) {
                        Toast.makeText(this@MainActivity, "Could not reach GitHub Releases right now.", Toast.LENGTH_LONG).show()
                    } else {
                        val (apkUrl, _) = latest
                        sheet.dismiss()
                        Toast.makeText(this@MainActivity, "Downloading latest Kestrel APK — tap Open File when complete!", Toast.LENGTH_LONG).show()
                        enqueueStandaloneDownload(
                            url = apkUrl,
                            title = "Kestrel-Android-Latest",
                            kind = TaskKind.DIRECT,
                            quality = "best",
                            audioOnly = false,
                            downloadDir = getSavedDownloadDir()
                        )
                    }
                }
            }
        }
        root.addView(btnAppUpdate)

        root.addView(fieldLabel("Optional PC / LAN Server URL (for PC / LAN tab)"))
        val remoteEdit = styledInput(getSavedServerUrl(), DEFAULT_URL)
        root.addView(remoteEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(18) })

        // Section 6: About Us
        root.addView(sectionHeader("ABOUT US"))
        root.addView(
            buildAboutUsCard(compact = true),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(20) }
        )

        // Save Button
        val saveBtn = Button(this).apply {
            text = "Save All Settings"
            isAllCaps = false
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(14))
            setPadding(dp(16), dp(13), dp(16), dp(13))
            setOnClickListener {
                val d = dirEdit.text.toString().trim().ifBlank { StandaloneEngine.defaultDownloadDir }
                saveDownloadDir(d)
                saveContainer(chosenContainer)
                saveConnections(chosenConns)
                saveSpeedLimit(speedEdit.text.toString().trim().ifBlank { "0" })
                saveServerUrl(remoteEdit.text.toString().trim().ifBlank { DEFAULT_URL })
                dirHintLabel.text = "📁 $d"
                updateHeaderEngineBadge(true)
                Toast.makeText(this@MainActivity, "Settings saved!", Toast.LENGTH_SHORT).show()
                sheet.dismiss()
            }
        }
        root.addView(saveBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        sheet.setContentView(ScrollView(this).apply { addView(root) })
        sheet.show()
    }

    // =========================================================================
    // About Us Sheet & Contact Cards (Muhammad Rehan & Muhammad Adnan)
    // =========================================================================

    private fun showAboutUsSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#141A2C", "#0B0F1A", dp(26), "#3384E6D0")
            setPadding(dp(20), dp(16), dp(20), dp(28))
        }

        root.addView(
            View(this).apply { background = roundedRect("#40FFFFFF", dp(99)) },
            LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        )

        // Brand Header Row
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        val logoBox = FrameLayout(this).apply {
            background = gradientCard("#162338", "#0D1322", dp(14), "#4084E6D0")
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) }
        }
        logoBox.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.kestrel_logo)
                scaleType = ImageView.ScaleType.CENTER_CROP
            },
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
                val p = dp(4)
                setMargins(p, p, p, p)
            }
        )
        val brandTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        brandTextCol.addView(TextView(this).apply {
            text = "About Us"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        })
        brandTextCol.addView(TextView(this).apply {
            text = "Kestrel All-in-One Downloader · v2.4"
            textSize = 12f
            setTextColor(Color.parseColor("#84E6D0"))
        })
        brandRow.addView(logoBox)
        brandRow.addView(brandTextCol)
        root.addView(brandRow)

        root.addView(buildAboutUsCard(compact = false))

        val closeBtn = Button(this).apply {
            text = "Close"
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(14))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(18)
            }
            setOnClickListener { sheet.dismiss() }
        }
        root.addView(closeBtn)

        sheet.setContentView(ScrollView(this).apply { addView(root) })
        sheet.show()
    }

    private fun buildAboutUsCard(compact: Boolean): LinearLayout {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val developers = listOf(
            "Muhammad Rehan" to "+923256981196",
            "Muhammad Adnan" to "+923096814886"
        )

        developers.forEachIndexed { idx, (personName, phone) ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedRect("#111728", dp(16), "#2884E6D0")
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (idx < developers.lastIndex) bottomMargin = dp(10)
                }
            }

            card.addView(TextView(this).apply {
                text = personName
                textSize = if (compact) 15f else 16.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F4F7FF"))
            })

            card.addView(TextView(this).apply {
                text = "Contact : $phone"
                textSize = 13.5f
                setTextColor(Color.parseColor("#84E6D0"))
                setPadding(0, dp(4), 0, dp(10))
            })

            val actionsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val callBtn = TextView(this).apply {
                text = "📞  Call"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#EEF0F7"))
                background = roundedRect("#1C2438", dp(10), "#2EFFFFFF")
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener {
                    runCatching {
                        startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")))
                    }
                }
            }

            val waBtn = TextView(this).apply {
                text = "💬  WhatsApp"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#061C18"))
                background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(10))
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener {
                    val digits = phone.trimStart('+')
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits")))
                    }
                }
            }

            actionsRow.addView(callBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            actionsRow.addView(waBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.2f))
            card.addView(actionsRow)

            wrapper.addView(card)
        }

        return wrapper
    }

    private fun sectionHeader(title: String): TextView {
        return TextView(this).apply {
            text = title
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setTextColor(Color.parseColor("#6D7896"))
            setPadding(0, dp(2), 0, dp(8))
        }
    }

    /**
     * Kestrel Unified Sign-In Hub ("Connect All Apps with One Sign-In on Kestrel"):
     * - Sign in once with Google to simultaneously unlock Google Search, YouTube (4K/8K age-gated/members),
     *   YouTube Music, Google Drive, and "Continue with Google" OAuth across X, TikTok, Reddit, Vimeo, etc.!
     * - Sign in once with Meta/Facebook to connect Instagram, Threads & Facebook!
     * - Auto-syncs every session cookie in real time across Kestrel's Built-in Browser, yt-dlp, and Aria2c!
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun showSocialAccountsSheet(initialSiteUrl: String = "https://accounts.google.com/ServiceLogin?hl=en&continue=https://www.youtube.com") {
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A0D16"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#121726", 0)
            setPadding(dp(14), dp(38), dp(14), dp(10))
        }

        lateinit var loginWeb: WebView
        lateinit var connectedSummaryBar: TextView

        fun refreshConnectedBanner() {
            val connected = StandaloneEngine.getConnectedAppsSummary(this)
            connectedSummaryBar.text = if (connected.isNotEmpty()) {
                "✓ Connected Apps: ${connected.joinToString(" · ")}"
            } else {
                "Sign in once with Google or Meta below — Kestrel shares your session across Browser + all downloaders automatically!"
            }
            connectedSummaryBar.setTextColor(
                Color.parseColor(if (connected.isNotEmpty()) "#9AF5E1" else "#9AA5C4")
            )
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "🔑 Kestrel Unified Sign-In"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        })
        titleCol.addView(TextView(this).apply {
            text = "Connect All Apps with One Sign-In on Kestrel"
            textSize = 11f
            setTextColor(Color.parseColor("#84E6D0"))
        })

        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(Color.parseColor("#A7ADC0"))
            setPadding(dp(10), dp(6), dp(12), dp(6))
            setOnClickListener {
                uiScope.launch(Dispatchers.IO) {
                    runCatching { StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity) }
                    runOnUiThread { updateHeaderEngineBadge(true) }
                }
                dialog.dismiss()
            }
        }

        val saveCookiesBtn = Button(this).apply {
            text = "Sync & Done"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(11))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                val count = StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity)
                val apps = StandaloneEngine.getConnectedAppsSummary(this@MainActivity)
                updateHeaderEngineBadge(true)
                val appMsg = if (apps.isNotEmpty()) " (${apps.joinToString(", ")})" else ""
                Toast.makeText(
                    this@MainActivity,
                    "Synced $count session cookies across all Kestrel engines$appMsg!",
                    Toast.LENGTH_LONG
                ).show()
                dialog.dismiss()
                pendingRetryTask?.let { failed ->
                    pendingRetryTask = null
                    tasks.remove(failed)
                    enqueueStandaloneDownload(
                        url = failed.url,
                        title = failed.title,
                        kind = failed.kind,
                        quality = failed.quality,
                        audioOnly = failed.audioOnly,
                        downloadDir = failed.downloadDir,
                        mirrorUrls = failed.mirrorUrls,
                        extraTrackers = failed.extraTrackers
                    )
                }
            }
        }

        topBar.addView(closeBtn)
        topBar.addView(titleCol)
        topBar.addView(saveCookiesBtn)
        container.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        connectedSummaryBar = TextView(this).apply {
            textSize = 11.5f
            setBackgroundColor(Color.parseColor("#0D1524"))
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        refreshConnectedBanner()
        container.addView(connectedSummaryBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Scrollable Ecosystem & App Switcher Bar (Google SSO unlocks YT + Drive + Continue-with-Google!)
        val siteScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor("#0E1320"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val siteBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "🌐 Google SSO (All Apps)" to "https://accounts.google.com/ServiceLogin?hl=en&continue=https://www.youtube.com",
            "📸 Instagram / Threads" to "https://www.instagram.com/accounts/login/",
            "📘 Facebook / Meta" to "https://m.facebook.com/login/",
            "𝕏 Twitter / X" to "https://x.com/i/flow/login",
            "🎵 TikTok" to "https://www.tiktok.com/login",
            "👽 Reddit" to "https://www.reddit.com/login/",
            "🐙 GitHub" to "https://github.com/login"
        ).forEach { (name, url) ->
            siteBar.addView(
                smallActionBtn(name, "#84E6D0") { loginWeb.loadUrl(url) },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            )
        }
        siteScroll.addView(siteBar)
        container.addView(siteScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        loginWeb = WebView(this).apply {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                // Clean Chrome mobile UA (without '; wv') so Google OAuth ("Sign in with Google"), Meta & Instagram never block WebView login!
                userAgentString = StandaloneEngine.MOBILE_UA
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    CookieManager.getInstance().flush()
                    // Auto-sync cookies into Kestrel's Unified Vault on every login redirect!
                    uiScope.launch(Dispatchers.IO) {
                        runCatching { StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity) }
                        runOnUiThread {
                            refreshConnectedBanner()
                            updateHeaderEngineBadge(true)
                        }
                    }
                }
            }
            loadUrl(initialSiteUrl)
        }
        container.addView(loginWeb, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        dialog.setContentView(container)
        dialog.show()
    }

    // =========================================================================
    // Queue & Saved Files Rendering
    // =========================================================================

    private fun renderTasks(force: Boolean = false) {
        updateLiveSpeedAndSizeMeter()
        if (!force && currentTab != Tab.DOWNLOADS) return
        tasksListLayout.removeAllViews()

        if (tasks.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = roundedRect("#0E1320", dp(20), "#1AFFFFFF")
                setPadding(dp(24), dp(42), dp(24), dp(42))
            }
            emptyCard.addView(TextView(this).apply {
                text = "All-in-One Downloader Ready"
                textSize = 16.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#F4F7FF"))
            })
            emptyCard.addView(TextView(this).apply {
                text = "• Tap '🌐 Browser' above for IDM-style on-video popup grabbing (no copying links!)\n" +
                    "• 8K / 4K Videos & MP3 Audio (1,800+ websites, YouTube, Instagram, TikTok, X)\n" +
                    "• 16× Multi-Connection Direct Files & Standalone BitTorrent (Magnet + .Torrent)"
                textSize = 12.5f
                gravity = Gravity.CENTER
                setLineSpacing(dp(3).toFloat(), 1f)
                setTextColor(Color.parseColor("#7D87A3"))
                setPadding(0, dp(10), 0, 0)
            })
            val openBrowserBtn = Button(this).apply {
                text = "🌐  Open IDM Video Grabber Browser"
                isAllCaps = false
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#84E6D0"))
                background = roundedRect("#142628", dp(12), "#4D84E6D0")
                setPadding(dp(16), dp(10), dp(16), dp(10))
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    topMargin = dp(14)
                }
                setOnClickListener { switchTab(Tab.BROWSER) }
            }
            emptyCard.addView(openBrowserBtn)
            tasksListLayout.addView(emptyCard)
            return
        }

        // Global Queue Control Bar (Pause All / Resume All / Clear Finished) when applicable!
        val activeTasks = tasks.filter {
            it.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING)
        }
        val pausedTasks = tasks.filter { it.state == DownloadState.PAUSED }
        val finishedTasks = tasks.filter {
            it.state in setOf(DownloadState.COMPLETE, DownloadState.CANCELED, DownloadState.ERROR)
        }
        if (activeTasks.size + pausedTasks.size > 0 || finishedTasks.size > 1) {
            val queueControlBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedRect("#0E1422", dp(13), "#1FFFFFFF")
                setPadding(dp(12), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            val summaryLabel = buildList {
                if (activeTasks.isNotEmpty()) add("${activeTasks.size} Active")
                if (pausedTasks.isNotEmpty()) add("${pausedTasks.size} Paused")
                if (finishedTasks.isNotEmpty()) add("${finishedTasks.size} Done")
            }.joinToString(" · ")
            queueControlBar.addView(TextView(this).apply {
                text = summaryLabel
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#9AA5C4"))
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            })
            if (activeTasks.isNotEmpty()) {
                queueControlBar.addView(smallActionBtn("⏸ Pause All", "#FFD580") {
                    activeTasks.forEach { pauseDownloadTask(it) }
                })
            }
            if (pausedTasks.isNotEmpty()) {
                queueControlBar.addView(smallActionBtn("▶ Resume All", "#9AF5E1") {
                    pausedTasks.forEach { resumeDownloadTask(it) }
                })
            }
            if (finishedTasks.size > 1 && activeTasks.isEmpty() && pausedTasks.isEmpty()) {
                queueControlBar.addView(smallActionBtn("Clear History", "#8A94B0") {
                    tasks.removeAll(finishedTasks.toSet())
                    persistTasks()
                    renderTasks(force = true)
                })
            }
            tasksListLayout.addView(queueControlBar)
        }

        for (task in tasks) {
            val borderHex = when (task.state) {
                DownloadState.ERROR -> "#4DF88BA0"
                DownloadState.PAUSED -> "#4DFFD580"
                DownloadState.COMPLETE -> "#3884E6D0"
                else -> "#24FFFFFF"
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = gradientCard("#131929", "#0E121E", dp(18), borderHex)
                setPadding(dp(15), dp(14), dp(15), dp(14))
            }
            val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            if (!task.thumbnailUrl.isNullOrBlank()) {
                val thumbImg = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = roundedRect("#090C15", dp(10), "#24FFFFFF")
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(dp(56), dp(42)).apply { marginEnd = dp(10) }
                }
                loadThumbnailInto(task.thumbnailUrl, thumbImg, showWhenLoaded = false)
                topRow.addView(thumbImg)
            }

            val titleTv = TextView(this).apply {
                text = task.title
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F4F7FF"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            }

            val badgeLabel = when {
                task.kind == TaskKind.TORRENT -> "TORRENT"
                task.kind == TaskKind.DIRECT -> "DIRECT"
                task.audioOnly -> "MP3"
                task.quality == "4320" -> "8K"
                task.quality == "2160" -> "4K"
                task.quality == "1440" -> "2K"
                task.quality == "best" -> "MAX"
                else -> "${task.quality}P"
            }
            val badgeColor = when (task.kind) {
                TaskKind.TORRENT -> "#B49AFF"
                TaskKind.DIRECT -> "#7CC4F5"
                TaskKind.MEDIA -> "#84E6D0"
            }
            val badgeTv = TextView(this).apply {
                text = badgeLabel
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(badgeColor))
                background = roundedRect("#1F84E6D0", dp(7))
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }
            topRow.addView(titleTv)
            topRow.addView(badgeTv)
            card.addView(topRow)

            // Download Availability Status + Resume Support Status Pill Row!
            val statusCapRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(7)
                }
            }
            val (availText, availHex, availBg) = when (task.availability) {
                AvailabilityStatus.AVAILABLE -> Triple(
                    "🟢 ${task.availabilityDetail.ifBlank { "Available" }}",
                    "#9AF5E1",
                    "#102824"
                )
                AvailabilityStatus.SWARM_READY -> Triple(
                    "🧲 ${task.availabilityDetail.ifBlank { "Swarm Ready" }}",
                    "#D6C6FF",
                    "#1D1633"
                )
                AvailabilityStatus.LOGIN_REQUIRED -> Triple(
                    "🔑 ${task.availabilityDetail.ifBlank { "Sign-In Needed" }}",
                    "#FFD580",
                    "#2B2112"
                )
                AvailabilityStatus.UNAVAILABLE -> Triple(
                    "🔴 ${task.availabilityDetail.ifBlank { "Unavailable" }}",
                    "#F88BA0",
                    "#2C141B"
                )
                AvailabilityStatus.CHECKING -> Triple(
                    if (task.state == DownloadState.COMPLETE) "🟢 Saved Offline" else "⏳ Checking Link…",
                    if (task.state == DownloadState.COMPLETE) "#9AF5E1" else "#9AA5C4",
                    "#141C2E"
                )
            }
            val (resText, resHex, resBg) = when (task.resumeCapability) {
                ResumeCapability.SUPPORTED -> Triple(
                    "↻ Resume Supported",
                    "#84E6D0",
                    "#102824"
                )
                ResumeCapability.UNSUPPORTED -> Triple(
                    "⚠ No Resume Support",
                    "#FFBE76",
                    "#2B1F12"
                )
                ResumeCapability.CHECKING -> Triple(
                    if (task.kind == TaskKind.TORRENT) "↻ Piece Resume" else "↻ Resume Ready",
                    "#84E6D0",
                    "#141C2E"
                )
            }
            statusCapRow.addView(TextView(this).apply {
                text = availText
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.parseColor(availHex))
                background = roundedRect(availBg, dp(6), "#24FFFFFF")
                setPadding(dp(7), dp(3), dp(7), dp(3))
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            })
            statusCapRow.addView(TextView(this).apply {
                text = resText
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                setTextColor(Color.parseColor(resHex))
                background = roundedRect(resBg, dp(6), "#24FFFFFF")
                setPadding(dp(7), dp(3), dp(7), dp(3))
            })
            card.addView(statusCapRow)

            // Status + Combined Downloaded / Total File Size + Speed + Peers + ETA
            val metaParts = mutableListOf<String>()
            val liveSpeedLabel = when {
                task.speedBytesPerSec > 0L -> "${StandaloneEngine.formatBytes(task.speedBytesPerSec)}/s"
                task.speedText.isNotBlank() -> task.speedText
                else -> ""
            }
            val sizeSummary = when {
                task.totalBytes > 0L && task.downloadedBytes > 0L ->
                    "${StandaloneEngine.formatBytes(task.downloadedBytes)} / ${StandaloneEngine.formatBytes(task.totalBytes)}"
                task.totalBytes > 0L -> StandaloneEngine.formatBytes(task.totalBytes)
                task.downloadedBytes > 0L -> StandaloneEngine.formatBytes(task.downloadedBytes)
                else -> ""
            }
            when (task.state) {
                DownloadState.QUEUED, DownloadState.FETCHING -> {
                    metaParts.add(task.statusLine.ifBlank { "Starting…" })
                    if (sizeSummary.isNotEmpty()) metaParts.add(sizeSummary)
                }
                DownloadState.DOWNLOADING -> {
                    metaParts.add("${"%.1f".format(task.progress)}%")
                    if (sizeSummary.isNotEmpty()) metaParts.add(sizeSummary)
                    if (liveSpeedLabel.isNotBlank()) metaParts.add("⬇ $liveSpeedLabel")
                    if (task.peersText.isNotBlank()) metaParts.add(task.peersText)
                    if (task.etaSeconds > 0) metaParts.add("ETA ${formatEta(task.etaSeconds)}")
                }
                DownloadState.PAUSED -> {
                    metaParts.add("⏸ Paused (${"%.1f".format(task.progress)}%)")
                    if (sizeSummary.isNotEmpty()) metaParts.add(sizeSummary)
                    metaParts.add("Ready to Resume")
                }
                DownloadState.MERGING -> {
                    metaParts.add(task.statusLine)
                    if (sizeSummary.isNotEmpty()) metaParts.add(sizeSummary)
                }
                DownloadState.COMPLETE -> {
                    val finalSz = task.outputPath?.let { File(it).takeIf { f -> f.exists() }?.length() }
                        ?: task.totalBytes
                    if (finalSz > 0L) metaParts.add(StandaloneEngine.formatBytes(finalSz))
                    metaParts.add("✓ Saved to Kestrel")
                }
                DownloadState.ERROR -> metaParts.add(task.errorMessage ?: "Download failed")
                DownloadState.CANCELED -> metaParts.add("Canceled")
            }

            val metaTv = TextView(this).apply {
                text = metaParts.joinToString("  ·  ")
                textSize = 12f
                setTextColor(
                    when (task.state) {
                        DownloadState.ERROR -> Color.parseColor("#F88BA0")
                        DownloadState.PAUSED -> Color.parseColor("#FFD580")
                        DownloadState.COMPLETE -> Color.parseColor("#9AF5E1")
                        else -> Color.parseColor("#9AA5C4")
                    }
                )
                setPadding(0, dp(6), 0, dp(8))
            }
            card.addView(metaTv)

            if (task.state in setOf(
                    DownloadState.QUEUED,
                    DownloadState.FETCHING,
                    DownloadState.DOWNLOADING,
                    DownloadState.PAUSED,
                    DownloadState.MERGING
                )
            ) {
                val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    val showIndeterminate = task.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.MERGING) &&
                        task.progress <= 0f && task.downloadedBytes <= 0L
                    isIndeterminate = showIndeterminate
                    if (!showIndeterminate) {
                        progress = (task.progress * 10f).toInt().coerceIn(0, 1000)
                    }
                    val tintHex = if (task.state == DownloadState.PAUSED) "#FFD580" else "#84E6D0"
                    progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(tintHex))
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(tintHex))
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#26FFFFFF"))
                }
                card.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(7)).apply { bottomMargin = dp(8) })
            }

            // Action Buttons (Prominent ⏸ Pause, ▶ Resume, Cancel, Open, Share, Retry, Remove)
            val actRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            if (task.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING)) {
                actRow.addView(smallActionBtn("⏸ Pause", "#FFD580") {
                    pauseDownloadTask(task)
                })
            }
            if (task.state == DownloadState.PAUSED) {
                actRow.addView(smallActionBtn("▶ Resume", "#9AF5E1") {
                    resumeDownloadTask(task)
                })
            }
            if (task.state in setOf(
                    DownloadState.QUEUED,
                    DownloadState.FETCHING,
                    DownloadState.DOWNLOADING,
                    DownloadState.PAUSED,
                    DownloadState.MERGING
                )
            ) {
                actRow.addView(smallActionBtn("✕ Cancel", "#F88BA0") {
                    if (task.state == DownloadState.PAUSED) {
                        task.state = DownloadState.CANCELED
                        task.statusLine = "Canceled"
                        persistTasks()
                        renderTasks(force = true)
                    } else {
                        StandaloneEngine.cancelDownload(task.id)
                    }
                })
            }
            if (task.state == DownloadState.COMPLETE && !task.outputPath.isNullOrBlank()) {
                actRow.addView(smallActionBtn("Open File", "#84E6D0") {
                    openLocalFile(File(task.outputPath!!))
                })
                actRow.addView(smallActionBtn("Share", "#7CC4F5") {
                    shareLocalFile(File(task.outputPath!!))
                })
            }
            // One-tap Connect Instagram / 1-Sign-In button right on the card if a site asked for login!
            if (task.state == DownloadState.ERROR && StandaloneEngine.isInstagramUrl(task.url)) {
                actRow.addView(smallActionBtn("🔑 1-Sign-In", "#9AF5E1") {
                    pendingRetryTask = task
                    showSocialAccountsSheet("https://www.instagram.com/accounts/login/")
                })
            }
            if (task.state in setOf(DownloadState.ERROR, DownloadState.CANCELED)) {
                actRow.addView(smallActionBtn("Retry", "#7CC4F5") {
                    tasks.remove(task)
                    enqueueStandaloneDownload(
                        url = task.url,
                        title = task.title,
                        kind = task.kind,
                        quality = task.quality,
                        audioOnly = task.audioOnly,
                        downloadDir = task.downloadDir,
                        localTorrentPath = task.localTorrentPath,
                        mirrorUrls = task.mirrorUrls,
                        extraTrackers = task.extraTrackers,
                        refererUrl = task.refererUrl,
                        customCookies = task.customCookies,
                        clipStart = task.clipStart,
                        clipEnd = task.clipEnd,
                        embedSubtitles = task.embedSubtitles,
                        thumbnailUrl = task.thumbnailUrl,
                        initialTotalBytes = task.totalBytes
                    )
                })
            }
            if (task.state in setOf(DownloadState.COMPLETE, DownloadState.ERROR, DownloadState.CANCELED)) {
                actRow.addView(smallActionBtn("Remove", "#8A94B0") {
                    tasks.remove(task)
                    persistTasks()
                    renderTasks(force = true)
                })
            }
            card.addView(actRow)
            tasksListLayout.addView(card, lp)
        }
    }

    private fun renderSavedFiles() {
        filesListLayout.removeAllViews()
        val dir = File(getSavedDownloadDir())
        val files = dir.walkTopDown()
            .maxDepth(2)
            .filter {
                it.isFile &&
                    !it.name.endsWith(".part") &&
                    !it.name.endsWith(".ytdl") &&
                    !it.name.endsWith(".aria2")
            }
            .sortedByDescending { it.lastModified() }
            .toList()

        filesListLayout.addView(TextView(this).apply {
            text = "📁 ${dir.absolutePath}"
            textSize = 11.5f
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(dp(4), dp(2), dp(4), dp(12))
        })

        if (files.isEmpty()) {
            filesListLayout.addView(TextView(this).apply {
                text = "No finished files in ${dir.absolutePath} yet."
                textSize = 13.5f
                setTextColor(Color.parseColor("#7D87A3"))
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(40), dp(20), dp(40))
            })
            return
        }

        for (file in files) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = gradientCard("#131929", "#0E121E", dp(15), "#1FFFFFFF")
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            }
            infoCol.addView(TextView(this).apply {
                text = file.name
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F4F7FF"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            infoCol.addView(TextView(this).apply {
                text = StandaloneEngine.formatBytes(file.length())
                textSize = 11.5f
                setTextColor(Color.parseColor("#7D87A3"))
            })

            row.addView(infoCol)
            row.addView(smallActionBtn("Open", "#84E6D0") { openLocalFile(file) })
            row.addView(smallActionBtn("Share", "#7CC4F5") { shareLocalFile(file) })
            row.addView(smallActionBtn("Hash", "#D6C6FF") { showFileHashVerifierDialog(file) })
            row.addView(smallActionBtn("Del", "#F88BA0") {
                file.delete()
                renderSavedFiles()
            })

            filesListLayout.addView(
                row,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
            )
        }
    }

    private fun shareLocalFile(file: File) {
        if (!file.exists()) return
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val ext = file.extension.lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Share ${file.name}"))
        }
    }

    private fun showFileHashVerifierDialog(file: File) {
        if (!file.exists()) return
        Toast.makeText(this, "Calculating SHA-256 & MD5 for ${file.name}…", Toast.LENGTH_SHORT).show()
        uiScope.launch {
            val hashes = withContext(Dispatchers.IO) {
                runCatching {
                    val sha = java.security.MessageDigest.getInstance("SHA-256")
                    val md5 = java.security.MessageDigest.getInstance("MD5")
                    file.inputStream().use { input ->
                        val buf = ByteArray(128 * 1024)
                        var n: Int
                        while (input.read(buf).also { n = it } > 0) {
                            sha.update(buf, 0, n)
                            md5.update(buf, 0, n)
                        }
                    }
                    val shaHex = sha.digest().joinToString("") { "%02x".format(it) }
                    val md5Hex = md5.digest().joinToString("") { "%02x".format(it) }
                    shaHex to md5Hex
                }.getOrNull()
            } ?: return@launch

            val sheet = BottomSheetDialog(this@MainActivity)
            val root = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                background = gradientCard("#141B2D", "#0B0F1A", dp(24), "#3384E6D0")
                setPadding(dp(20), dp(18), dp(20), dp(26))
            }
            root.addView(TextView(this@MainActivity).apply {
                text = "🛡 File Integrity Checksum"
                textSize = 17.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F4F7FF"))
            })
            root.addView(TextView(this@MainActivity).apply {
                text = "${file.name}  ·  ${StandaloneEngine.formatBytes(file.length())}"
                textSize = 12f
                setTextColor(Color.parseColor("#84E6D0"))
                setPadding(0, dp(4), 0, dp(14))
            })
            root.addView(fieldLabel("SHA-256"))
            root.addView(TextView(this@MainActivity).apply {
                text = hashes.first
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#EEF0F7"))
                background = roundedRect("#0A0D16", dp(10), "#24FFFFFF")
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("SHA-256", hashes.first))
                    Toast.makeText(this@MainActivity, "Copied SHA-256 to clipboard!", Toast.LENGTH_SHORT).show()
                }
            })
            root.addView(View(this@MainActivity), LinearLayout.LayoutParams(MATCH_PARENT, dp(10)))
            root.addView(fieldLabel("MD5"))
            root.addView(TextView(this@MainActivity).apply {
                text = hashes.second
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#EEF0F7"))
                background = roundedRect("#0A0D16", dp(10), "#24FFFFFF")
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("MD5", hashes.second))
                    Toast.makeText(this@MainActivity, "Copied MD5 to clipboard!", Toast.LENGTH_SHORT).show()
                }
            })
            root.addView(TextView(this@MainActivity).apply {
                text = "Tap either hash above to copy & verify against your mirror / ISO / APK publisher."
                textSize = 11f
                setTextColor(Color.parseColor("#8A94B0"))
                setPadding(0, dp(10), 0, 0)
            })
            sheet.setContentView(root)
            sheet.show()
        }
    }

    private fun openLocalFile(file: File) {
        if (!file.exists()) {
            Toast.makeText(this, "File not found on disk", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val ext = file.extension.lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(viewIntent, file.name))
        } catch (_: Exception) {
            Toast.makeText(this, "Saved at: ${file.absolutePath}", Toast.LENGTH_LONG).show()
        }
    }

    // =========================================================================
    // Built-in IDM Video Grabber Browser (On-Video Floating Popup + Stream Sniffer)
    // =========================================================================

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildIdmGrabberBrowserPanel(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#080B12"))
        }

        // 1. Address + Navigation Toolbar
        val addressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#121828", dp(15), "#26FFFFFF")
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val addressLp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
            bottomMargin = dp(6)
        }

        val backBtn = TextView(this).apply {
            text = "‹"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF0F7"))
            setPadding(dp(8), dp(2), dp(7), dp(4))
            setOnClickListener { if (browserWebView.canGoBack()) browserWebView.goBack() }
        }

        val fwdBtn = TextView(this).apply {
            text = "›"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#A7ADC0"))
            setPadding(dp(6), dp(2), dp(7), dp(4))
            setOnClickListener { if (browserWebView.canGoForward()) browserWebView.goForward() }
        }

        val homeBtn = TextView(this).apply {
            text = "🏠"
            textSize = 13.5f
            setPadding(dp(6), dp(5), dp(6), dp(5))
            setOnClickListener { loadBrowserHomeStartPage() }
        }

        // Tappable Search Engine Selector Pill (Google | DuckDuckGo | Brave | Bing | YouTube)
        val searchEnginePill = TextView(this).apply {
            fun syncEngineBadge(t: TextView) {
                t.text = when (getSavedSearchEngine()) {
                    "duckduckgo" -> "🦆"
                    "brave" -> "🦁"
                    "bing" -> "🅱"
                    "youtube" -> "▶"
                    else -> "🔍G"
                }
            }
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#84E6D0"))
            background = roundedRect("#162332", dp(9), "#3384E6D0")
            setPadding(dp(8), dp(6), dp(8), dp(6))
            syncEngineBadge(this)
            setOnClickListener {
                val order = listOf(
                    "google" to "Google Search",
                    "duckduckgo" to "DuckDuckGo Privacy Search",
                    "brave" to "Brave Search",
                    "bing" to "Microsoft Bing",
                    "youtube" to "YouTube Video Search"
                )
                val curIdx = order.indexOfFirst { it.first == getSavedSearchEngine() }.coerceAtLeast(0)
                val next = order[(curIdx + 1) % order.size]
                saveSearchEngine(next.first)
                syncEngineBadge(this)
                Toast.makeText(this@MainActivity, "Browser Search Engine: ${next.second}", Toast.LENGTH_SHORT).show()
            }
        }

        browserUrlBar = EditText(this).apply {
            hint = "Search web or enter URL / magnet…"
            setHintTextColor(Color.parseColor("#6D7690"))
            setTextColor(Color.parseColor("#F4F7FF"))
            textSize = 13f
            setSingleLine(true)
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = roundedRect("#090C15", dp(11))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = dp(5)
                marginEnd = dp(5)
            }
            setOnEditorActionListener { _, _, _ ->
                navigateBrowserTo(text.toString())
                true
            }
        }

        val goBtn = TextView(this).apply {
            text = "Go"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(10))
            setPadding(dp(11), dp(8), dp(11), dp(8))
            setOnClickListener { navigateBrowserTo(browserUrlBar.text.toString()) }
        }

        val desktopToggleBtn = TextView(this).apply {
            var desktopMode = false
            text = "📱"
            textSize = 13.5f
            setPadding(dp(6), dp(6), dp(5), dp(6))
            setOnClickListener {
                desktopMode = !desktopMode
                text = if (desktopMode) "🖥" else "📱"
                browserWebView.settings.apply {
                    userAgentString = if (desktopMode) StandaloneEngine.DESKTOP_UA else StandaloneEngine.MOBILE_UA
                    useWideViewPort = desktopMode
                    loadWithOverviewMode = desktopMode
                }
                browserWebView.reload()
                Toast.makeText(
                    this@MainActivity,
                    if (desktopMode) "Desktop Site Mode ON" else "Mobile Site Mode ON",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val shieldBtn = TextView(this).apply {
            fun syncLabel(t: TextView) {
                val on = getAdBlockEnabled()
                t.text = if (on) "🛡" else "🛡✕"
                t.setTextColor(Color.parseColor(if (on) "#84E6D0" else "#7D87A3"))
            }
            textSize = 13.5f
            setPadding(dp(5), dp(6), dp(5), dp(6))
            syncLabel(this)
            setOnClickListener {
                val next = !getAdBlockEnabled()
                saveAdBlockEnabled(next)
                syncLabel(this)
                Toast.makeText(
                    this@MainActivity,
                    if (next) "Ad & Popup Blocker ON" else "Ad & Popup Blocker OFF",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val reloadBtn = TextView(this).apply {
            text = "↻"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#A7ADC0"))
            setPadding(dp(5), dp(6), dp(5), dp(6))
            setOnClickListener { browserWebView.reload() }
        }

        addressRow.addView(backBtn)
        addressRow.addView(fwdBtn)
        addressRow.addView(homeBtn)
        addressRow.addView(searchEnginePill)
        addressRow.addView(browserUrlBar)
        addressRow.addView(goBtn)
        addressRow.addView(desktopToggleBtn)
        addressRow.addView(shieldBtn)
        addressRow.addView(reloadBtn)
        root.addView(addressRow, addressLp)

        // 2. Quick-Launch Popular Sites & Search Bar
        val quickScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(12), 0, dp(12), dp(6))
        }
        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "🏠 Start" to "kestrel://home",
            "🔍 Google" to "https://www.google.com",
            "▶ YouTube" to "https://m.youtube.com",
            "📸 Instagram" to "https://www.instagram.com",
            "🎵 TikTok" to "https://www.tiktok.com",
            "𝕏 Twitter" to "https://x.com",
            "🏛 Archive.org" to "https://archive.org",
            "🦆 DuckDuckGo" to "https://duckduckgo.com",
            "🦁 Brave" to "https://search.brave.com",
            "🔑 1-Sign-In" to "kestrel://sso"
        ).forEach { (label, siteUrl) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#C7D0E8"))
                background = roundedRect("#141B2D", dp(999), "#22FFFFFF")
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener {
                    when (siteUrl) {
                        "kestrel://home" -> loadBrowserHomeStartPage()
                        "kestrel://sso" -> showSocialAccountsSheet()
                        else -> navigateBrowserTo(siteUrl)
                    }
                }
            }
            quickRow.addView(chip)
        }
        quickScroll.addView(quickRow)
        root.addView(quickScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Thin Page Loading Progress Bar
        browserProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            progressDrawable.setColorFilter(Color.parseColor("#84E6D0"), android.graphics.PorterDuff.Mode.SRC_IN)
        }
        root.addView(browserProgress, LinearLayout.LayoutParams(MATCH_PARENT, dp(3)))

        // 3. WebView + Floating IDM Grabber Pill Frame
        val webFrame = FrameLayout(this)

        browserWebView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0D16"))
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadsImagesAutomatically = true
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = settings.userAgentString
                    .replace("; wv", "")
                    .replace(Regex("""Version/\d+\.\d+\s*"""), "")
            }

            addJavascriptInterface(KestrelIdmBridge(), "KestrelIDM")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString() ?: return false
                    // Automatically intercept magnet:? links clicked on ANY website right inside Kestrel Browser!
                    if (target.startsWith("magnet:?", ignoreCase = true)) {
                        runOnUiThread {
                            showDownloadConfirmSheet(
                                rawUrl = target,
                                refererUrl = currentBrowserPageUrl
                            )
                        }
                        return true
                    }
                    // Handle custom kestrel:// start-page actions
                    if (target.startsWith("kestrel://", ignoreCase = true)) {
                        runOnUiThread {
                            when {
                                target.startsWith("kestrel://sso", true) -> showSocialAccountsSheet()
                                target.startsWith("kestrel://search?", true) -> {
                                    val q = Uri.parse(target).getQueryParameter("q").orEmpty()
                                    val eng = Uri.parse(target).getQueryParameter("e") ?: getSavedSearchEngine()
                                    saveSearchEngine(eng)
                                    navigateBrowserTo(q)
                                }
                                else -> loadBrowserHomeStartPage()
                            }
                        }
                        return true
                    }
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (!url.isNullOrBlank() && !url.startsWith("data:")) {
                        currentBrowserPageUrl = url
                        detectedBrowserMedia.clear()
                        runOnUiThread {
                            browserUrlBar.setText(url)
                            updateFloatingGrabberBadge()
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val safeUrl = url.orEmpty()
                    if (!safeUrl.startsWith("data:")) {
                        currentBrowserPageUrl = safeUrl
                    }
                    currentBrowserPageTitle = view?.title.orEmpty()
                    // Sync cookies automatically into Kestrel Unified Sign-In Vault so yt-dlp & Aria2c inherit sessions!
                    CookieManager.getInstance().flush()
                    uiScope.launch(Dispatchers.IO) {
                        runCatching { StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity) }
                        runOnUiThread { updateHeaderEngineBadge(true) }
                    }
                    if (!safeUrl.startsWith("data:")) {
                        injectIdmOverlayScript(view)
                    }
                    runOnUiThread { updateFloatingGrabberBadge() }
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    // SPA route change (YouTube, Instagram, X, TikTok) — update URL & re-inject IDM overlay!
                    if (!url.isNullOrBlank() && url != currentBrowserPageUrl) {
                        currentBrowserPageUrl = url
                        detectedBrowserMedia.clear()
                        runOnUiThread {
                            browserUrlBar.setText(url)
                            updateFloatingGrabberBadge()
                        }
                        injectIdmOverlayScript(view)
                    }
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString()
                    if (!reqUrl.isNullOrBlank()) {
                        if (getAdBlockEnabled() && isBlockedAdOrTrackerUrl(reqUrl)) {
                            return WebResourceResponse(
                                "text/plain",
                                "UTF-8",
                                ByteArrayInputStream(ByteArray(0))
                            )
                        }
                        inspectNetworkMediaStream(reqUrl)
                    }
                    return super.shouldInterceptRequest(view, request)
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: android.os.Message?
                ): Boolean {
                    // Block invisible ad/clickjacking popups when AdBlock Shield is enabled!
                    if (getAdBlockEnabled()) {
                        return false
                    }
                    return super.onCreateWindow(view, isDialog, isUserGesture, resultMsg)
                }

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    browserProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                    browserProgress.progress = newProgress
                    if (newProgress >= 65) {
                        currentBrowserPageTitle = view?.title.orEmpty()
                        injectIdmOverlayScript(view)
                    }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    currentBrowserPageTitle = title.orEmpty()
                }
            }

            // Intercept direct file links clicked inside websites (.zip, .apk, .pdf, .mp4, .torrent)
            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                runOnUiThread {
                    val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    val cookies = CookieManager.getInstance().getCookie(url)
                    showDownloadConfirmSheet(
                        rawUrl = url,
                        suggestedTitle = guessed.substringBeforeLast('.'),
                        refererUrl = currentBrowserPageUrl,
                        customCookies = cookies
                    )
                }
            }
        }

        // Floating IDM Grabber Pill anchored at bottom-right of Browser
        grabberFloatingPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(999))
            elevation = dp(8).toFloat()
            setPadding(dp(16), dp(11), dp(16), dp(11))
            setOnClickListener { showGrabbedStreamsSheet() }
        }
        grabberFloatingText = TextView(this).apply {
            text = "⬇ Download Video"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#051B17"))
        }
        grabberFloatingPill.addView(grabberFloatingText)

        val pillLp = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            marginEnd = dp(14)
            bottomMargin = dp(14)
        }

        webFrame.addView(browserWebView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        webFrame.addView(grabberFloatingPill, pillLp)
        root.addView(webFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        return root
    }

    private fun buildSearchUrl(query: String, engine: String = getSavedSearchEngine()): String {
        val enc = Uri.encode(query)
        return when (engine.lowercase()) {
            "duckduckgo" -> "https://duckduckgo.com/?q=$enc"
            "brave" -> "https://search.brave.com/search?q=$enc"
            "bing" -> "https://www.bing.com/search?q=$enc"
            "youtube" -> "https://m.youtube.com/results?search_query=$enc"
            else -> "https://www.google.com/search?q=$enc"
        }
    }

    /**
     * Built-in Kestrel Browser Start Page with integrated Multi-Engine Search Bar
     * (Google, DuckDuckGo, Brave, Bing, YouTube), Magnet/InfoHash direct launch,
     * Kestrel 1-Sign-In status card, and Speed-Dial tiles!
     */
    private fun loadBrowserHomeStartPage() {
        val curEngine = getSavedSearchEngine()
        val connected = StandaloneEngine.getConnectedAppsSummary(this)
        val ssoBadge = if (connected.isNotEmpty()) {
            "✓ Connected (${connected.size}): ${connected.joinToString(" · ")}"
        } else {
            "🔑 Tap here to Sign In ONCE & Connect Google, YouTube, Instagram, X, TikTok & Drive"
        }
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
              <title>Kestrel Browser</title>
              <style>
                *{box-sizing:border-box;margin:0;padding:0;font-family:-apple-system,BlinkMacSystemFont,Roboto,sans-serif}
                body{background:radial-gradient(circle at 50% 0%,#132436 0%,#080B12 65%);color:#F4F7FF;min-height:100vh;padding:24px 16px 80px}
                .hero{text-align:center;margin:10px 0 18px}
                .title{font-size:24px;font-weight:800;letter-spacing:-.02em;background:linear-gradient(90deg,#9AF5E1,#65D6F2);-webkit-background-clip:text;-webkit-text-fill-color:transparent}
                .sub{font-size:12px;color:#8E9BB8;margin-top:4px}
                .sbox{background:#111726;border:1.5px solid rgba(132,230,208,.35);border-radius:18px;padding:12px;box-shadow:0 12px 30px rgba(0,0,0,.45)}
                .row{display:flex;gap:8px}
                input{flex:1;background:#080B14;border:1px solid rgba(255,255,255,.12);border-radius:12px;padding:12px 13px;color:#fff;font-size:15px;outline:none}
                input:focus{border-color:#84E6D0}
                button{background:linear-gradient(90deg,#9AF5E1,#4DC7E8);color:#051B17;border:0;border-radius:12px;padding:0 16px;font-weight:800;font-size:13.5px}
                .engs{display:flex;gap:6px;overflow-x:auto;margin-top:10px;padding-bottom:2px}
                .epill{padding:6px 11px;border-radius:999px;font-size:11.5px;font-weight:700;background:#172034;color:#A7B3CE;border:1px solid rgba(255,255,255,.08);white-space:nowrap}
                .epill.active{background:rgba(132,230,208,.18);color:#9AF5E1;border-color:#84E6D0}
                .sso{display:block;margin:14px 0;padding:12px 14px;border-radius:14px;background:linear-gradient(90deg,rgba(154,245,225,.12),rgba(77,199,232,.10));border:1px solid rgba(132,230,208,.32);color:#9AF5E1;font-size:12px;font-weight:700;text-decoration:none}
                .sec{font-size:10.5px;font-weight:800;letter-spacing:.08em;color:#6E7A96;margin:16px 2px 9px;text-transform:uppercase}
                .grid{display:grid;grid-template-columns:repeat(4,1fr);gap:9px}
                .tile{display:flex;flex-direction:column;align-items:center;justify-content:center;gap:6px;padding:13px 6px;background:#111726;border:1px solid rgba(255,255,255,.08);border-radius:14px;color:#E6ECFA;text-decoration:none;font-size:11.5px;font-weight:600;text-align:center}
                .ico{font-size:20px}
              </style>
            </head>
            <body>
              <div class="hero">
                <div class="title">Kestrel Browser</div>
                <div class="sub">Search Engine · IDM Video Grabber · Magnet &amp; Mirror Downloader</div>
              </div>
              <form class="sbox" onsubmit="doSearch(event)">
                <div class="row">
                  <input id="q" type="text" placeholder="Search web, videos, torrents, or paste URL…" autocomplete="off">
                  <button type="submit">Search</button>
                </div>
                <div class="engs" id="engRow">
                  <span class="epill" data-e="google" onclick="pickE('google')">🔍 Google</span>
                  <span class="epill" data-e="duckduckgo" onclick="pickE('duckduckgo')">🦆 DuckDuckGo</span>
                  <span class="epill" data-e="brave" onclick="pickE('brave')">🦁 Brave</span>
                  <span class="epill" data-e="bing" onclick="pickE('bing')">🅱 Bing</span>
                  <span class="epill" data-e="youtube" onclick="pickE('youtube')">▶ YouTube</span>
                </div>
              </form>

              <a class="sso" href="kestrel://sso">$ssoBadge</a>

              <div class="sec">Video, Social &amp; Cloud Apps</div>
              <div class="grid">
                <a class="tile" href="https://m.youtube.com"><span class="ico">▶️</span>YouTube</a>
                <a class="tile" href="https://www.instagram.com"><span class="ico">📸</span>Instagram</a>
                <a class="tile" href="https://www.tiktok.com"><span class="ico">🎵</span>TikTok</a>
                <a class="tile" href="https://x.com"><span class="ico">𝕏</span>Twitter/X</a>
                <a class="tile" href="https://m.facebook.com"><span class="ico">📘</span>Facebook</a>
                <a class="tile" href="https://www.reddit.com"><span class="ico">👽</span>Reddit</a>
                <a class="tile" href="https://vimeo.com/watch"><span class="ico">🎬</span>Vimeo</a>
                <a class="tile" href="https://soundcloud.com"><span class="ico">🎧</span>SoundCloud</a>
              </div>

              <div class="sec">Open Torrents, Mirrors &amp; Software Archives</div>
              <div class="grid">
                <a class="tile" href="https://archive.org"><span class="ico">🏛️</span>Archive.org</a>
                <a class="tile" href="https://fosshub.com"><span class="ico">⚡</span>FossHub</a>
                <a class="tile" href="https://github.com/explore"><span class="ico">🐙</span>GitHub</a>
                <a class="tile" href="https://legittorrents.info"><span class="ico">🧲</span>Torrents</a>
              </div>

              <script>
                var cur = '$curEngine';
                function syncE(){
                  var list = document.querySelectorAll('.epill');
                  for(var i=0;i<list.length;i++){
                    list[i].classList.toggle('active', list[i].getAttribute('data-e')===cur);
                  }
                }
                function pickE(e){ cur = e; syncE(); }
                function doSearch(ev){
                  ev.preventDefault();
                  var v = document.getElementById('q').value.trim();
                  if(!v) return;
                  location.href = 'kestrel://search?e=' + encodeURIComponent(cur) + '&q=' + encodeURIComponent(v);
                }
                syncE();
              </script>
            </body>
            </html>
        """.trimIndent()
        currentBrowserPageUrl = ""
        browserUrlBar.setText("")
        browserWebView.loadDataWithBaseURL("https://kestrel.local/", html, "text/html", "UTF-8", null)
    }

    private fun navigateBrowserTo(rawInput: String) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            loadBrowserHomeStartPage()
            return
        }
        val norm = StandaloneEngine.normalizeMagnetOrUrl(trimmed)
        if (norm.startsWith("magnet:?", ignoreCase = true)) {
            showDownloadConfirmSheet(norm)
            return
        }
        val finalUrl = when {
            norm.startsWith("http://", true) || norm.startsWith("https://", true) -> norm
            norm.contains(" ") || !norm.contains(".") -> buildSearchUrl(norm)
            else -> "https://$norm"
        }
        browserUrlBar.setText(finalUrl)
        browserWebView.loadUrl(finalUrl)
    }

    /**
     * Network-level stream sniffer (just like desktop IDM): catches HLS (.m3u8), DASH (.mpd),
     * and direct MP4/WebM/MP3 streams requested by ANY custom player on ANY website!
     */
    private fun inspectNetworkMediaStream(reqUrl: String) {
        val lower = reqUrl.lowercase()
        if (lower.startsWith("blob:") || lower.startsWith("data:")) return
        // Skip tiny ad/analytics/segment noise (.ts chunks, googlevideo range chunks handled better by yt-dlp page extractor)
        if (lower.contains("googlesyndication") || lower.contains("doubleclick") ||
            lower.contains("googlevideo.com/videoplayback") || lower.endsWith(".ts") ||
            lower.contains(".m4s?") || lower.endsWith(".m4s")
        ) {
            return
        }

        val cleanPath = lower.substringBefore('?').substringBefore('#')
        val badge = when {
            cleanPath.endsWith(".m3u8") || lower.contains("mpegurl") || lower.contains(".m3u8?") -> "HLS · M3U8"
            cleanPath.endsWith(".mpd") || lower.contains(".mpd?") -> "DASH · MPD"
            cleanPath.endsWith(".mp4") -> "MP4 Stream"
            cleanPath.endsWith(".webm") -> "WebM Stream"
            cleanPath.endsWith(".mkv") -> "MKV Video"
            cleanPath.endsWith(".mp3") || cleanPath.endsWith(".m4a") -> "Audio Stream"
            else -> return
        }

        if (detectedBrowserMedia.any { it.url == reqUrl }) return
        val pageTitle = currentBrowserPageTitle.ifBlank { StandaloneEngine.guessTitleFromUrl(reqUrl) }
        val item = GrabbedMediaItem(
            url = reqUrl,
            label = pageTitle,
            formatBadge = badge,
            pageTitle = pageTitle,
            pageUrl = currentBrowserPageUrl
        )
        detectedBrowserMedia.add(0, item)
        while (detectedBrowserMedia.size > 15) {
            detectedBrowserMedia.removeAt(detectedBrowserMedia.lastIndex)
        }
        runOnUiThread { updateFloatingGrabberBadge() }
    }

    private fun updateFloatingGrabberBadge() {
        if (!::grabberFloatingText.isInitialized) return
        val count = detectedBrowserMedia.size
        grabberFloatingText.text = if (count > 0) {
            "⬇ Download Video ($count)"
        } else {
            "⬇ Download This Video"
        }
    }

    /**
     * Injects the Windows IDM-style floating "⬇ Download Video" overlay bar directly on top of
     * every HTML5 <video> player on the webpage — no link copying required!
     */
    private fun injectIdmOverlayScript(view: WebView?) {
        if (view == null) return
        val js = """
            (function() {
              if (window.__kestrelIdmActive) return;
              window.__kestrelIdmActive = true;

              function bestVideoUrl(v) {
                var s = v.currentSrc || v.src || '';
                if (!s) {
                  var srcEl = v.querySelector('source');
                  if (srcEl && srcEl.src) s = srcEl.src;
                }
                if (!s || s.indexOf('blob:') === 0) {
                  return location.href;
                }
                return s;
              }

              var badges = [];

              function attachOverlay(v) {
                if (v.__kestrelAttached) return;
                v.__kestrelAttached = true;

                var btn = document.createElement('div');
                btn.innerHTML = '⬇ Download Video';
                btn.style.cssText = [
                  'position:fixed',
                  'z-index:2147483647',
                  'background:linear-gradient(90deg,#9AF5E1,#4DC7E8)',
                  'color:#051B17',
                  'font-family:-apple-system,BlinkMacSystemFont,Roboto,sans-serif',
                  'font-size:12px',
                  'font-weight:800',
                  'letter-spacing:0.2px',
                  'padding:7px 13px',
                  'border-radius:999px',
                  'box-shadow:0 4px 16px rgba(0,0,0,0.65),0 0 0 1.5px rgba(255,255,255,0.35)',
                  'cursor:pointer',
                  'user-select:none',
                  '-webkit-tap-highlight-color:transparent',
                  'display:none',
                  'align-items:center',
                  'gap:5px'
                ].join(';');

                btn.addEventListener('click', function(e) {
                  e.preventDefault();
                  e.stopPropagation();
                  var targetUrl = bestVideoUrl(v);
                  if (window.KestrelIDM && window.KestrelIDM.onIdmPopupClicked) {
                    window.KestrelIDM.onIdmPopupClicked(targetUrl, location.href, document.title || '');
                  }
                }, true);

                document.documentElement.appendChild(btn);
                badges.push({ video: v, btn: btn });

                var src = v.currentSrc || v.src || '';
                if (src && src.indexOf('blob:') !== 0 && window.KestrelIDM && window.KestrelIDM.onVideoDetected) {
                  window.KestrelIDM.onVideoDetected(src, location.href, document.title || '');
                }
              }

              function syncPositions() {
                var list = document.querySelectorAll('video');
                for (var i = 0; i < list.length; i++) attachOverlay(list[i]);

                for (var j = badges.length - 1; j >= 0; j--) {
                  var item = badges[j];
                  if (!document.contains(item.video)) {
                    item.btn.remove();
                    badges.splice(j, 1);
                    continue;
                  }
                  var r = item.video.getBoundingClientRect();
                  if (r.width >= 130 && r.height >= 85 && r.bottom > 50 && r.top < window.innerHeight - 40) {
                    item.btn.style.display = 'flex';
                    var topPx = Math.max(8, r.top + 10);
                    var rightPx = Math.max(8, window.innerWidth - r.right + 10);
                    item.btn.style.top = topPx + 'px';
                    item.btn.style.right = rightPx + 'px';
                  } else {
                    item.btn.style.display = 'none';
                  }
                }
              }

              setInterval(syncPositions, 650);
              window.addEventListener('scroll', syncPositions, { passive: true });
              window.addEventListener('resize', syncPositions, { passive: true });
              syncPositions();
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    inner class KestrelIdmBridge {
        @JavascriptInterface
        fun onVideoDetected(srcUrl: String, pageUrl: String, pageTitle: String) {
            if (srcUrl.isBlank() || srcUrl.startsWith("blob:")) return
            inspectNetworkMediaStream(srcUrl)
        }

        @JavascriptInterface
        fun onIdmPopupClicked(videoOrPageUrl: String, pageUrl: String, pageTitle: String) {
            runOnUiThread {
                // Export fresh WebView cookies so login-gated sites (Instagram, X, etc.) work automatically!
                uiScope.launch(Dispatchers.IO) {
                    runCatching { StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity) }
                }
                val cookies = CookieManager.getInstance().getCookie(pageUrl.ifBlank { videoOrPageUrl })
                val cleanTitle = pageTitle
                    .replace(Regex("""^\(\d+\)\s*"""), "")
                    .trim()
                // Prefer detected HLS/MP4 stream if available on generic websites, or pageUrl for YT/IG/TikTok/X!
                val bestTarget = chooseBestGrabTarget(videoOrPageUrl, pageUrl)
                showDownloadConfirmSheet(
                    rawUrl = bestTarget,
                    suggestedTitle = cleanTitle.takeIf { it.isNotBlank() },
                    refererUrl = pageUrl.ifBlank { currentBrowserPageUrl },
                    customCookies = cookies
                )
            }
        }
    }

    private fun chooseBestGrabTarget(videoOrPageUrl: String, pageUrl: String): String {
        val pLower = pageUrl.lowercase()
        // For major platforms where yt-dlp unlocks 8K/4K DASH + audio merging, pass the page URL!
        val majorExtractorSite = listOf(
            "youtube.com", "youtu.be", "instagram.com", "tiktok.com",
            "x.com", "twitter.com", "facebook.com", "fb.watch",
            "reddit.com", "vimeo.com", "dailymotion.com", "twitch.tv"
        ).any { pLower.contains(it) }

        if (majorExtractorSite && pageUrl.startsWith("http")) {
            return pageUrl
        }
        if (videoOrPageUrl.startsWith("http") && videoOrPageUrl != pageUrl) {
            return videoOrPageUrl
        }
        // If our network sniffer caught an HLS .m3u8 or direct .mp4 on this custom website, use it!
        detectedBrowserMedia.firstOrNull()?.let { return it.url }
        return pageUrl.ifBlank { videoOrPageUrl }
    }

    /**
     * Opens the IDM Stream Grabber Sheet listing both:
     * 1. Smart Page Extraction (yt-dlp 1,800+ websites — 8K/4K/1080p/MP3)
     * 2. Every live HLS (.m3u8), DASH (.mpd), MP4, WebM, and Audio stream sniffed from the webpage!
     */
    private fun showGrabbedStreamsSheet() {
        val pageUrl = browserWebView.url ?: currentBrowserPageUrl
        if (pageUrl.isBlank()) {
            Toast.makeText(this, "Open any website or video first", Toast.LENGTH_SHORT).show()
            return
        }

        // Sync WebView session cookies in background so authenticated streams work seamlessly
        uiScope.launch(Dispatchers.IO) {
            runCatching { StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity) }
        }

        val pageTitle = (browserWebView.title ?: currentBrowserPageTitle)
            .replace(Regex("""^\(\d+\)\s*"""), "")
            .trim()
        val pageCookies = CookieManager.getInstance().getCookie(pageUrl)

        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#141B2D", "#0B0F1A", dp(26), "#3384E6D0")
            setPadding(dp(20), dp(16), dp(20), dp(26))
        }

        root.addView(
            View(this).apply { background = roundedRect("#40FFFFFF", dp(99)) },
            LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        )

        root.addView(TextView(this).apply {
            text = "IDM Video & Stream Grabber"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        })
        root.addView(TextView(this).apply {
            text = "Tap any detected video or stream below — no link copying needed"
            textSize = 12f
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(0, dp(3), 0, dp(14))
        })

        // Primary Option: Extract Current Webpage Video (yt-dlp 8K/4K/MP3)
        val pageCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect("#122129", dp(16), "#4D84E6D0")
            setPadding(dp(14), dp(13), dp(14), dp(13))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
            setOnClickListener {
                sheet.dismiss()
                showDownloadConfirmSheet(
                    rawUrl = pageUrl,
                    suggestedTitle = pageTitle.takeIf { it.isNotBlank() },
                    refererUrl = pageUrl,
                    customCookies = pageCookies
                )
            }
        }
        pageCard.addView(TextView(this).apply {
            text = "🎬  Extract Video / Audio from Current Page (Up to 8K / 4K)"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#9AF5E1"))
        })
        pageCard.addView(TextView(this).apply {
            text = pageTitle.ifBlank { pageUrl }
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#EEF0F7"))
            setPadding(0, dp(4), 0, dp(2))
        })
        pageCard.addView(TextView(this).apply {
            text = "Best for YouTube, Instagram, TikTok, X, Vimeo, Reddit & 1,800+ video sites"
            textSize = 11f
            setTextColor(Color.parseColor("#8A94B0"))
        })
        root.addView(pageCard)

        // Sniffed Raw Media Streams (.m3u8, .mp4, .mpd, .webm) for custom embedded players!
        root.addView(sectionHeader("DETECTED PLAYER STREAMS ON THIS PAGE (${detectedBrowserMedia.size})"))
        if (detectedBrowserMedia.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "Press Play ▶ on any embedded website video — Kestrel automatically sniffs hidden MP4 / HLS (.m3u8) streams and pops a '⬇ Download Video' button right on top of the video!"
                textSize = 12f
                setTextColor(Color.parseColor("#8A94B0"))
                background = roundedRect("#101522", dp(14), "#1FFFFFFF")
                setPadding(dp(14), dp(12), dp(14), dp(12))
            })
        } else {
            detectedBrowserMedia.forEachIndexed { idx, stream ->
                val sCard = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedRect("#111726", dp(14), "#24FFFFFF")
                    setPadding(dp(13), dp(11), dp(13), dp(11))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        bottomMargin = dp(8)
                    }
                    setOnClickListener {
                        sheet.dismiss()
                        showDownloadConfirmSheet(
                            rawUrl = stream.url,
                            suggestedTitle = stream.pageTitle.ifBlank { "Video_${idx + 1}" },
                            refererUrl = stream.pageUrl.ifBlank { pageUrl },
                            customCookies = CookieManager.getInstance().getCookie(stream.url) ?: pageCookies
                        )
                    }
                }

                val infoCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(10)
                    }
                }
                infoCol.addView(TextView(this).apply {
                    text = "${stream.formatBadge}  ·  ${stream.label.ifBlank { "Detected Video Stream" }}"
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(Color.parseColor("#EEF0F7"))
                })
                infoCol.addView(TextView(this).apply {
                    text = stream.url
                    textSize = 10.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setTextColor(Color.parseColor("#7D87A3"))
                    setPadding(0, dp(2), 0, 0)
                })

                val grabBtn = TextView(this).apply {
                    text = "Grab"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#061C18"))
                    background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(10))
                    setPadding(dp(13), dp(7), dp(13), dp(7))
                }

                sCard.addView(infoCol)
                sCard.addView(grabBtn)
                root.addView(sCard)
            }
        }

        // Page Link Sniffer: Scan current webpage DOM for all Magnet, .Torrent, and Direct File/Mirror Links!
        val scanPageLinksBtn = Button(this).apply {
            text = "🧲 Scan Page for Magnet, Torrent & Mirror File Links"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#D6C6FF"))
            background = roundedRect("#191730", dp(14), "#4DB49AFF")
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
            setOnClickListener {
                sheet.dismiss()
                scanWebpageForDownloadLinks()
            }
        }
        root.addView(scanPageLinksBtn)

        sheet.setContentView(ScrollView(this).apply { addView(root) })
        sheet.show()
    }

    /**
     * Scans all `<a href="...">` links on the currently open webpage for `magnet:?`, `.torrent`,
     * `.zip`, `.apk`, `.iso`, `.mp4`, `.mkv`, `.mp3`, `.pdf`, `.7z`, `.rar`, etc., and lets the user
     * grab individual links OR combine identical-filename Mirror links into one multi-server swarm!
     */
    private fun scanWebpageForDownloadLinks() {
        val js = """
            (function() {
              var out = [];
              var seen = {};
              var list = document.querySelectorAll('a[href]');
              var exts = /\.(torrent|zip|rar|7z|apk|iso|img|mp4|mkv|webm|mp3|flac|pdf|epub|tar\.gz|xz)(\?|#|$)/i;
              for (var i = 0; i < list.length; i++) {
                var h = list[i].href || '';
                if (!h || seen[h]) continue;
                if (h.indexOf('magnet:?') === 0 || exts.test(h)) {
                  seen[h] = 1;
                  var t = (list[i].innerText || list[i].title || '').trim().slice(0, 90);
                  out.push({ u: h, t: t });
                  if (out.length >= 40) break;
                }
              }
              return JSON.stringify(out);
            })();
        """.trimIndent()

        browserWebView.evaluateJavascript(js) { rawJson ->
            runCatching {
                val unescaped = org.json.JSONTokener(rawJson).nextValue()?.toString() ?: "[]"
                val arr = JSONArray(unescaped)
                if (arr.length() == 0) {
                    Toast.makeText(this, "No magnet or direct file links found on this page", Toast.LENGTH_SHORT).show()
                    return@evaluateJavascript
                }
                val items = mutableListOf<Pair<String, String>>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("u")
                    val t = o.optString("t")
                    if (u.isNotBlank()) items.add(u to t)
                }
                showScannedPageLinksDialog(items)
            }.onFailure {
                Toast.makeText(this, "Could not scan links on this page", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showScannedPageLinksDialog(links: List<Pair<String, String>>) {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#141B2D", "#0B0F1A", dp(26), "#3384E6D0")
            setPadding(dp(20), dp(16), dp(20), dp(26))
        }
        root.addView(TextView(this).apply {
            text = "🧲 Found ${links.size} Links on Page"
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        })
        root.addView(TextView(this).apply {
            text = "Tap any Magnet / File link to download, or swarm multiple HTTP mirrors together"
            textSize = 12f
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(0, dp(3), 0, dp(12))
        })

        // If 2+ HTTP file links exist on the page, offer 1-tap "Combine as Multi-Mirror Swarm" button!
        val httpLinks = links.map { it.first }.filter { it.startsWith("http", true) && !it.endsWith(".torrent", true) }
        if (httpLinks.size >= 2) {
            val swarmBtn = Button(this).apply {
                text = "⚡ Swarm Top ${httpLinks.size.coerceAtMost(8)} HTTP Links Together as Mirrors"
                isAllCaps = false
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#061C18"))
                background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(12))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
                setOnClickListener {
                    sheet.dismiss()
                    val primary = httpLinks.first()
                    val mirrors = httpLinks.drop(1).take(7)
                    enqueueStandaloneDownload(
                        url = primary,
                        title = StandaloneEngine.guessTitleFromUrl(primary),
                        kind = TaskKind.DIRECT,
                        quality = "best",
                        audioOnly = false,
                        downloadDir = getSavedDownloadDir(),
                        mirrorUrls = mirrors,
                        refererUrl = currentBrowserPageUrl
                    )
                }
            }
            root.addView(swarmBtn)
        }

        links.forEach { (url, label) ->
            val isMag = url.startsWith("magnet:?", true)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedRect("#111726", dp(13), if (isMag) "#38B49AFF" else "#24FFFFFF")
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    sheet.dismiss()
                    showDownloadConfirmSheet(
                        rawUrl = url,
                        suggestedTitle = label.takeIf { it.isNotBlank() && !it.startsWith("http") },
                        refererUrl = currentBrowserPageUrl
                    )
                }
            }
            card.addView(TextView(this).apply {
                text = (if (isMag) "🧲 MAGNET · " else "📦 FILE · ") +
                    (label.ifBlank { StandaloneEngine.guessTitleFromUrl(url) })
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.parseColor(if (isMag) "#D6C6FF" else "#EEF0F7"))
            })
            card.addView(TextView(this).apply {
                text = url
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setTextColor(Color.parseColor("#7D87A3"))
                setPadding(0, dp(2), 0, 0)
            })
            root.addView(card)
        }

        sheet.setContentView(ScrollView(this).apply { addView(root) })
        sheet.show()
    }

    // =========================================================================
    // Optional PC / LAN Remote Server Tab
    // =========================================================================

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildRemoteWebViewContainer(): FrameLayout {
        val frame = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#07090F"))
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#07090F"))
            CookieManager.getInstance().setAcceptCookie(true)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (request.isForMainFrame) {
                        Toast.makeText(
                            this@MainActivity,
                            "PC Server not connected — tap '← Phone Engine' below for standalone downloads!",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = filePathCallback
                    val chooser = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    pickWebViewFileLauncher.launch(chooser)
                    return true
                }
            }
            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                runCatching {
                    val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    val req = DownloadManager.Request(Uri.parse(url)).apply {
                        setTitle(fileName)
                        setMimeType(mimeType)
                        addRequestHeader("User-Agent", userAgent)
                        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Kestrel/$fileName")
                    }
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.enqueue(req)
                }
            }
        }

        val backPill = Button(this).apply {
            text = "← Phone Engine"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(999))
            setPadding(dp(15), dp(7), dp(15), dp(7))
            setOnClickListener { switchTab(Tab.DOWNLOADS) }
        }
        val pillLp = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            marginStart = dp(16)
            bottomMargin = dp(16)
        }

        frame.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frame.addView(backPill, pillLp)
        return frame
    }

    // =========================================================================
    // Visual Primitives & Preferences
    // =========================================================================

    private fun fieldLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#B4BED8"))
            setPadding(0, 0, 0, dp(6))
        }
    }

    private fun styledInput(initial: String, hintText: String): EditText {
        return EditText(this).apply {
            setText(initial)
            hint = hintText
            setHintTextColor(Color.parseColor("#616B85"))
            setTextColor(Color.parseColor("#F4F7FF"))
            textSize = 13.5f
            background = roundedRect("#090C15", dp(13), "#28FFFFFF")
            setPadding(dp(13), dp(11), dp(13), dp(11))
        }
    }

    private fun createChoiceChip(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { onClick() }
        }
    }

    private fun styleChoiceChip(view: TextView, selected: Boolean) {
        if (selected) {
            view.setTextColor(Color.parseColor("#9AF5E1"))
            view.background = roundedRect("#2484E6D0", dp(12), "#84E6D0")
        } else {
            view.setTextColor(Color.parseColor("#9BA6C2"))
            view.background = roundedRect("#141929", dp(12), "#22FFFFFF")
        }
    }

    private fun smallActionBtn(label: String, hexColor: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(hexColor))
            background = roundedRect("#1A2135", dp(10), "#26FFFFFF")
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun roundedRect(fillHex: String, radiusPx: Int, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = radiusPx.toFloat()
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun gradientCard(topHex: String, bottomHex: String, radiusPx: Int, strokeHex: String): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor(topHex), Color.parseColor(bottomHex))
        ).apply {
            cornerRadius = radiusPx.toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun horizontalGradient(leftHex: String, rightHex: String, radiusPx: Int): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor(leftHex), Color.parseColor(rightHex))
        ).apply {
            cornerRadius = radiusPx.toFloat()
        }
    }

    private fun verticalGradient(topHex: String, bottomHex: String): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor(topHex), Color.parseColor(bottomHex))
        )
    }

    // =========================================================================
    // Live Speed + Combined Total Size Meter, Foreground Service, AdBlock & History
    // =========================================================================

    private fun updateLiveSpeedAndSizeMeter() {
        if (!::liveMeterBar.isInitialized) return
        val active = tasks.filter {
            it.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING)
        }
        if (active.isEmpty()) {
            liveMeterBar.visibility = View.GONE
            return
        }
        liveMeterBar.visibility = View.VISIBLE
        val sumSpeed = active.sumOf { it.speedBytesPerSec }
        val sumDone = active.sumOf { it.downloadedBytes }
        val sumTotal = active.sumOf { it.totalBytes }

        liveMeterSpeedTv.text = if (sumSpeed > 0L) {
            "⬇ ${StandaloneEngine.formatBytes(sumSpeed)}/s"
        } else if (active.any { it.state == DownloadState.MERGING }) {
            "⚡ Merging FFmpeg…"
        } else {
            "⬇ Connecting…"
        }

        val sizePart = when {
            sumTotal > 0L -> "${StandaloneEngine.formatBytes(sumDone)} / ${StandaloneEngine.formatBytes(sumTotal)} Total"
            sumDone > 0L -> "${StandaloneEngine.formatBytes(sumDone)} Downloaded"
            else -> "Calculating total size…"
        }
        liveMeterTotalsTv.text = "${active.size} active  ·  $sizePart"
    }

    private fun syncForegroundNotification() {
        val active = tasks.filter {
            it.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING)
        }
        if (active.isEmpty()) {
            DownloadForegroundService.stop(this)
            return
        }
        val sumSpeed = active.sumOf { it.speedBytesPerSec }
        val sumDone = active.sumOf { it.downloadedBytes }
        val sumTotal = active.sumOf { it.totalBytes }
        val avgProgress = if (sumTotal > 0L) {
            ((sumDone * 100L) / sumTotal).toInt().coerceIn(0, 100)
        } else {
            active.map { it.progress }.average().toInt().coerceIn(0, 100)
        }
        val title = if (active.size == 1) {
            active.first().title
        } else {
            "Downloading ${active.size} files"
        }
        val sizeText = if (sumTotal > 0L) {
            "${StandaloneEngine.formatBytes(sumDone)} / ${StandaloneEngine.formatBytes(sumTotal)}"
        } else if (sumDone > 0L) {
            StandaloneEngine.formatBytes(sumDone)
        } else {
            "$avgProgress%"
        }
        val spdText = if (sumSpeed > 0L) " · ${StandaloneEngine.formatBytes(sumSpeed)}/s" else ""
        DownloadForegroundService.update(this, title, "$sizeText$spdText", avgProgress)
    }

    private fun formatEta(sec: Long): String {
        if (sec < 60L) return "${sec}s"
        val m = sec / 60L
        val s = sec % 60L
        if (m < 60L) return "${m}m ${s}s"
        return "${m / 60L}h ${m % 60L}m"
    }

    private fun checkClipboardForLinkBanner() {
        if (!::clipboardBanner.isInitialized || currentTab == Tab.BROWSER) return
        val clip = runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        }.getOrNull() ?: return

        val found = Regex("""(https?://\S+|magnet:\?\S+)""", RegexOption.IGNORE_CASE)
            .find(clip)?.value ?: return

        if (found == lastPromptedClipboardUrl || tasks.any { it.url == found }) return
        lastPromptedClipboardUrl = found
        clipboardBannerUrlTv.text = "📋 Copied link: $found"
        clipboardBanner.visibility = View.VISIBLE
    }

    private fun loadThumbnailInto(url: String, imageView: ImageView, showWhenLoaded: Boolean) {
        thumbCache[url]?.let { bmp ->
            imageView.setImageBitmap(bmp)
            if (showWhenLoaded) imageView.visibility = View.VISIBLE
            return
        }
        uiScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching {
                    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 5000
                        readTimeout = 6000
                        setRequestProperty("User-Agent", StandaloneEngine.MOBILE_UA)
                    }
                    val decoded = conn.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) }
                    conn.disconnect()
                    decoded
                }.getOrNull()
            }
            if (bmp != null) {
                thumbCache[url] = bmp
                imageView.setImageBitmap(bmp)
                if (showWhenLoaded) imageView.visibility = View.VISIBLE
            }
        }
    }

    private fun isBlockedAdOrTrackerUrl(rawUrl: String): Boolean {
        val host = runCatching { Uri.parse(rawUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isEmpty()) return false
        return AD_BLOCK_DOMAINS.any { host == it || host.endsWith(".$it") }
    }

    private fun persistTasks() {
        runCatching {
            val arr = JSONArray()
            tasks.take(60).forEach { t ->
                val persistedState = when (t.state) {
                    DownloadState.COMPLETE, DownloadState.ERROR, DownloadState.CANCELED, DownloadState.PAUSED -> t.state.name
                    else -> DownloadState.PAUSED.name // Interrupted active downloads safely recover as PAUSED!
                }
                val obj = JSONObject().apply {
                    put("id", t.id)
                    put("url", t.url)
                    put("title", t.title)
                    put("kind", t.kind.name)
                    put("quality", t.quality)
                    put("audioOnly", t.audioOnly)
                    put("container", t.container)
                    put("connections", t.connections)
                    put("speedLimit", t.speedLimit)
                    put("downloadDir", t.downloadDir)
                    put("localTorrentPath", t.localTorrentPath ?: "")
                    put("refererUrl", t.refererUrl ?: "")
                    put("customCookies", t.customCookies ?: "")
                    put("clipStart", t.clipStart ?: "")
                    put("clipEnd", t.clipEnd ?: "")
                    put("embedSubtitles", t.embedSubtitles)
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
            File(filesDir, "kestrel_tasks_history.json").writeText(arr.toString())
        }
    }

    private fun loadPersistedTasks() {
        runCatching {
            val f = File(filesDir, "kestrel_tasks_history.json")
            if (!f.exists()) return
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val savedState = runCatching { DownloadState.valueOf(o.optString("state")) }
                    .getOrDefault(DownloadState.COMPLETE)
                val outPath = o.optString("outputPath").takeIf { it.isNotBlank() }
                val mirrors = mutableListOf<String>()
                o.optJSONArray("mirrorUrls")?.let { ma ->
                    for (j in 0 until ma.length()) ma.optString(j).takeIf { it.isNotBlank() }?.let { mirrors.add(it) }
                }
                val trackers = mutableListOf<String>()
                o.optJSONArray("extraTrackers")?.let { ta ->
                    for (j in 0 until ta.length()) ta.optString(j).takeIf { it.isNotBlank() }?.let { trackers.add(it) }
                }
                tasks.add(
                    DownloadTask(
                        id = o.optString("id", "hist_$i"),
                        url = o.optString("url"),
                        title = o.optString("title", "Saved Download"),
                        kind = runCatching { TaskKind.valueOf(o.optString("kind")) }.getOrDefault(TaskKind.MEDIA),
                        quality = o.optString("quality", "best"),
                        audioOnly = o.optBoolean("audioOnly", false),
                        container = o.optString("container", getSavedContainer()),
                        connections = o.optInt("connections", getSavedConnections()).coerceIn(1, 16),
                        speedLimit = o.optString("speedLimit", getSavedSpeedLimit()),
                        downloadDir = o.optString("downloadDir", StandaloneEngine.defaultDownloadDir),
                        localTorrentPath = o.optString("localTorrentPath").takeIf { it.isNotBlank() },
                        mirrorUrls = mirrors,
                        extraTrackers = trackers,
                        refererUrl = o.optString("refererUrl").takeIf { it.isNotBlank() },
                        customCookies = o.optString("customCookies").takeIf { it.isNotBlank() },
                        clipStart = o.optString("clipStart").takeIf { it.isNotBlank() },
                        clipEnd = o.optString("clipEnd").takeIf { it.isNotBlank() },
                        embedSubtitles = o.optBoolean("embedSubtitles", false),
                        thumbnailUrl = o.optString("thumbnailUrl").takeIf { it.isNotBlank() },
                        state = savedState,
                        progress = o.optDouble("progress", if (savedState == DownloadState.COMPLETE) 100.0 else 0.0).toFloat(),
                        totalBytes = o.optLong("totalBytes", 0L),
                        downloadedBytes = o.optLong("downloadedBytes", 0L),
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

    private fun getAdBlockEnabled(): Boolean = prefs().getBoolean(KEY_ADBLOCK, true)
    private fun saveAdBlockEnabled(enabled: Boolean) = prefs().edit().putBoolean(KEY_ADBLOCK, enabled).apply()

    private fun getSavedSearchEngine(): String = prefs().getString(KEY_SEARCH_ENGINE, "google") ?: "google"
    private fun saveSearchEngine(engine: String) = prefs().edit().putString(KEY_SEARCH_ENGINE, engine).apply()

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun getSavedDownloadDir(): String =
        prefs().getString(KEY_DOWNLOAD_DIR, StandaloneEngine.defaultDownloadDir)
            ?.takeIf { it.isNotBlank() } ?: StandaloneEngine.defaultDownloadDir

    private fun saveDownloadDir(path: String) = prefs().edit().putString(KEY_DOWNLOAD_DIR, path).apply()

    private fun getSavedDefaultQuality(): String = prefs().getString(KEY_QUALITY, "best") ?: "best"
    private fun saveDefaultQuality(q: String) = prefs().edit().putString(KEY_QUALITY, q).apply()

    private fun getSavedContainer(): String = prefs().getString(KEY_CONTAINER, "mp4") ?: "mp4"
    private fun saveContainer(c: String) = prefs().edit().putString(KEY_CONTAINER, c).apply()

    private fun getSavedConnections(): Int = prefs().getInt(KEY_CONNECTIONS, 8).coerceIn(1, 16)
    private fun saveConnections(n: Int) = prefs().edit().putInt(KEY_CONNECTIONS, n.coerceIn(1, 16)).apply()

    private fun getSavedSpeedLimit(): String = prefs().getString(KEY_SPEED_LIMIT, "0") ?: "0"
    private fun saveSpeedLimit(s: String) = prefs().edit().putString(KEY_SPEED_LIMIT, s).apply()

    private fun getSavedServerUrl(): String =
        prefs().getString(KEY_SERVER_URL, DEFAULT_URL)?.takeIf { it.isNotBlank() } ?: DEFAULT_URL

    private fun saveServerUrl(url: String) = prefs().edit().putString(KEY_SERVER_URL, url).apply()

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val PREFS = "kestrel_android"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DOWNLOAD_DIR = "download_dir"
        private const val KEY_QUALITY = "default_quality"
        private const val KEY_CONTAINER = "default_container"
        private const val KEY_CONNECTIONS = "parallel_connections"
        private const val KEY_SPEED_LIMIT = "speed_limit"
        private const val KEY_ADBLOCK = "browser_adblock"
        private const val KEY_SEARCH_ENGINE = "browser_search_engine"
        private const val DEFAULT_URL = "http://127.0.0.1:8777"

        private val AD_BLOCK_DOMAINS = setOf(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "adnxs.com", "popads.net", "popcash.net", "propellerads.com",
            "exoclick.com", "juicyads.com", "trafficjunky.net", "adsterra.com",
            "clickadu.com", "hilltopads.net", "taboola.com", "outbrain.com",
            "zedo.com", "mgid.com", "revcontent.com", "bidvertiser.com"
        )
    }
}
