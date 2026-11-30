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
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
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
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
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

    private val tasks: CopyOnWriteArrayList<DownloadTask>
        get() = DownloadQueueManager.tasks
    private var currentTab: Tab = Tab.DOWNLOADS
    private var queueFilter: QueueFilter = QueueFilter.ALL
    private var filesCategory: String = "ALL"
    private var filesSearchQuery: String = ""
    private val queueUiListener: (Boolean) -> Unit = { force ->
        renderTasks(force = force)
        if (force && currentTab == Tab.FILES) {
            renderSavedFiles()
        }
    }

    private enum class QueueFilter { ALL, ACTIVE, PAUSED, COMPLETED, FAILED }

    private lateinit var standaloneView: LinearLayout
    private lateinit var headerBar: LinearLayout
    private lateinit var navRowView: LinearLayout
    private lateinit var remoteContainer: FrameLayout
    private lateinit var pcPanel: LinearLayout
    private lateinit var pcServerInput: EditText
    private lateinit var pcStatusTv: TextView
    private lateinit var webView: WebView

    private lateinit var urlInput: EditText
    private lateinit var engineBadge: TextView
    private lateinit var dirHintLabel: TextView
    private lateinit var tabDownloadsBtn: TextView
    private lateinit var tabBrowserBtn: TextView
    private lateinit var tabFilesBtn: TextView
    private lateinit var tabRemoteBtn: TextView

    private lateinit var browserPanel: LinearLayout
    private lateinit var browserTopChrome: LinearLayout
    private lateinit var browserQuickStrip: android.widget.HorizontalScrollView
    private lateinit var browserWebView: WebView
    private lateinit var browserUrlBar: EditText
    private lateinit var browserStarBtn: TextView
    private lateinit var browserMenuBtn: TextView
    private lateinit var browserProgress: ProgressBar
    private lateinit var grabberFloatingPill: LinearLayout
    private lateinit var grabberFloatingText: TextView
    private lateinit var browserExitImmersiveBtn: TextView
    private lateinit var browserHtml5VideoLayer: FrameLayout
    private var html5CustomView: View? = null
    private var html5CustomCallback: WebChromeClient.CustomViewCallback? = null
    private var browserImmersiveMode: Boolean = false
    private var browserIncognitoMode: Boolean = false
    private var adBlockedCountSession: Int = 0
    private var sysInsetTopPx: Int = 0
    private var sysInsetBottomPx: Int = 0
    private var lastCookieSyncMs: Long = 0L

    data class BookmarkEntry(val title: String, val url: String, val addedAt: Long = System.currentTimeMillis())
    data class HistoryEntry(val title: String, val url: String, val visitedAt: Long = System.currentTimeMillis())
    private val browserBookmarks = CopyOnWriteArrayList<BookmarkEntry>()
    private val browserHistory = CopyOnWriteArrayList<HistoryEntry>()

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

    // Native Netscape cookies.txt file importer (syncs into BOTH yt-dlp AND live Browser WebView)!
    private val pickCookiesLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            val count = StandaloneEngine.saveNetscapeCookiesText(this, content)
            updateHeaderEngineBadge(true)
            if (currentTab == Tab.BROWSER && ::browserWebView.isInitialized) {
                if (currentBrowserPageUrl.isBlank()) loadBrowserHomeStartPage() else browserWebView.reload()
            }
            Toast.makeText(this, "Imported $count cookies into Browser & Download Engine!", Toast.LENGTH_LONG).show()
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
        browserHtml5VideoLayer = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
        }

        root.addView(standaloneView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(remoteContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(browserHtml5VideoLayer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)

        // Apply exact status bar & navigation bar safe-area padding dynamically
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            sysInsetTopPx = sysBars.top
            sysInsetBottomPx = sysBars.bottom
            applyDynamicSafeAreaInsets()
            insets
        }

        DownloadQueueManager.ensureLoaded(applicationContext)
        DownloadQueueManager.registerUiListener(queueUiListener)
        loadBrowserBookmarks()
        loadBrowserHistory()
        switchTab(Tab.DOWNLOADS)

        // Pre-warm embedded yt-dlp + FFmpeg + Aria2c engine
        uiScope.launch {
            val ok = StandaloneEngine.ensureInitialized(this@MainActivity)
            updateHeaderEngineBadge(ok)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (html5CustomView != null) {
                    exitHtml5VideoFullscreen()
                } else if (currentTab == Tab.BROWSER && browserImmersiveMode) {
                    setBrowserImmersiveMode(false)
                } else if (currentTab == Tab.BROWSER && ::browserWebView.isInitialized && browserWebView.canGoBack()) {
                    browserWebView.goBack()
                } else if (currentTab == Tab.REMOTE && remoteContainer.visibility == View.VISIBLE) {
                    if (::webView.isInitialized && webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        remoteContainer.visibility = View.GONE
                        standaloneView.visibility = View.VISIBLE
                    }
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
        DownloadQueueManager.registerUiListener(queueUiListener)
        renderTasks(force = true)
        if (currentTab == Tab.FILES) renderSavedFiles()
        window.decorView.postDelayed({ checkClipboardForLinkBanner() }, 280L)
    }

    override fun onStop() {
        super.onStop()
        // Save checkpoint & ensure ForegroundService stays active when swiping away / backgrounding
        DownloadQueueManager.persistTasks(applicationContext)
        DownloadQueueManager.syncForegroundNotification(applicationContext)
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
        DownloadQueueManager.unregisterUiListener(queueUiListener)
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
        navRowView = navRow
        val navParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(8)
        }

        tabDownloadsBtn = createNavTab("Queue") { switchTab(Tab.DOWNLOADS) }
        tabBrowserBtn = createNavTab("🌐 Browser") { switchTab(Tab.BROWSER) }
        tabFilesBtn = createNavTab("Files") { switchTab(Tab.FILES) }
        tabRemoteBtn = createNavTab("💻 PC / LAN") { switchTab(Tab.REMOTE) }

        navRow.addView(tabDownloadsBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.85f))
        navRow.addView(tabBrowserBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.25f))
        navRow.addView(tabFilesBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.80f))
        navRow.addView(tabRemoteBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.10f))
        mainCol.addView(navRow, navParams)

        // 4. Content Lists, Full-Screen IDM Browser & Dedicated PC / LAN Hub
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

        pcPanel = buildPcLanHubPanel()

        bodyFrame.addView(downloadsScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(browserPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(filesScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(pcPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        mainCol.addView(bodyFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        return mainCol
    }

    private fun applyDynamicSafeAreaInsets() {
        val topPad = sysInsetTopPx
        val botPad = sysInsetBottomPx
        headerBar.setPadding(dp(20), topPad + dp(12), dp(18), dp(10))
        // When headerBar is GONE (in Browser tab), navRowView is at the VERY TOP of the screen —
        // give standaloneView topPad so the Android status-bar clock/battery NEVER overlaps Queue | Browser | Files | PC!
        val topChromeCollapsed = headerBar.visibility == View.GONE && !browserImmersiveMode
        standaloneView.setPadding(0, if (topChromeCollapsed) topPad + dp(6) else 0, 0, 0)
        tasksListLayout.setPadding(dp(16), dp(4), dp(16), botPad + dp(28))
        filesListLayout.setPadding(dp(16), dp(4), dp(16), botPad + dp(28))
        if (::pcPanel.isInitialized) {
            pcPanel.setPadding(dp(16), dp(4), dp(16), botPad + dp(24))
        }
        browserPanel.setPadding(0, 0, 0, if (browserImmersiveMode) 0 else botPad)
        remoteContainer.setPadding(0, topPad, 0, botPad)
    }

    private fun setBrowserImmersiveMode(immersive: Boolean) {
        browserImmersiveMode = immersive
        if (::browserTopChrome.isInitialized) {
            browserTopChrome.visibility = if (immersive) View.GONE else View.VISIBLE
        }
        if (::browserQuickStrip.isInitialized) {
            browserQuickStrip.visibility = if (immersive) View.GONE else if (getBrowserQuickBarVisible()) View.VISIBLE else View.GONE
        }
        if (::navRowView.isInitialized) {
            navRowView.visibility = if (immersive && currentTab == Tab.BROWSER) View.GONE else View.VISIBLE
        }
        if (::browserExitImmersiveBtn.isInitialized) {
            browserExitImmersiveBtn.visibility = if (immersive && currentTab == Tab.BROWSER) View.VISIBLE else View.GONE
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (immersive && currentTab == Tab.BROWSER) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        applyDynamicSafeAreaInsets()
    }

    private fun exitHtml5VideoFullscreen() {
        val view = html5CustomView ?: return
        browserHtml5VideoLayer.removeView(view)
        browserHtml5VideoLayer.visibility = View.GONE
        html5CustomView = null
        html5CustomCallback?.onCustomViewHidden()
        html5CustomCallback = null
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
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
        if (currentTab == Tab.BROWSER && tab != Tab.BROWSER && browserImmersiveMode) {
            setBrowserImmersiveMode(false)
        }
        currentTab = tab

        remoteContainer.visibility = View.GONE
        standaloneView.visibility = View.VISIBLE

        // In Browser mode, automatically collapse the bulky top Header + Hero + LiveMeter so Browser gets FULL SCREEN!
        headerBar.visibility = if (tab == Tab.BROWSER) View.GONE else View.VISIBLE
        heroCardView.visibility = if (tab == Tab.DOWNLOADS) View.VISIBLE else View.GONE
        navRowView.visibility = if (tab == Tab.BROWSER && browserImmersiveMode) View.GONE else View.VISIBLE

        downloadsScroll.visibility = if (tab == Tab.DOWNLOADS) View.VISIBLE else View.GONE
        browserPanel.visibility = if (tab == Tab.BROWSER) View.VISIBLE else View.GONE
        filesScroll.visibility = if (tab == Tab.FILES) View.VISIBLE else View.GONE
        pcPanel.visibility = if (tab == Tab.REMOTE) View.VISIBLE else View.GONE

        styleNavTab(tabDownloadsBtn, tab == Tab.DOWNLOADS)
        styleNavTab(tabBrowserBtn, tab == Tab.BROWSER)
        styleNavTab(tabFilesBtn, tab == Tab.FILES)
        styleNavTab(tabRemoteBtn, tab == Tab.REMOTE)

        applyDynamicSafeAreaInsets()
        updateLiveSpeedAndSizeMeter()

        when (tab) {
            Tab.BROWSER -> {
                if (browserWebView.url.isNullOrBlank()) {
                    loadBrowserHomeStartPage()
                }
            }
            Tab.FILES -> renderSavedFiles()
            Tab.REMOTE -> {
                if (::pcServerInput.isInitialized) {
                    pcServerInput.setText(getSavedServerUrl())
                }
            }
            Tab.DOWNLOADS -> renderTasks(force = true)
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
        btnAudioMode = createChoiceChip("🎵  Audio Only (${getSavedAudioFormat().uppercase()})") {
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
        var embedSubs = getAutoEmbedSubs()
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
        styleChoiceChip(subsToggleChip, embedSubs)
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

        attachScrollableSheet(sheet, root)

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

        attachScrollableSheet(sheet, root)
        sheet.show()
    }

    /**
     * Attaches content inside a NestedScrollView that properly coordinates upward & downward
     * scrolling inside BottomSheetDialog (fixing the bug where scrolling down locked upward scroll!).
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachScrollableSheet(
        sheet: BottomSheetDialog,
        content: View,
        stickyHeader: View? = null,
        stickyFooter: View? = null
    ) {
        val scroll = NestedScrollView(this).apply {
            isFillViewport = true
            isSmoothScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setOnTouchListener { v, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    // Prevent CoordinatorLayout/BottomSheetBehavior from hijacking upward scroll!
                    if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                false
            }
            addView(content)
        }

        if (stickyHeader != null || stickyFooter != null) {
            val maxH = (resources.displayMetrics.heightPixels * 0.90f).toInt()
            val wrapper = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = gradientCard("#141A2B", "#0B0E18", dp(26), "#3384E6D0")
                layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, maxH)
            }
            stickyHeader?.let { wrapper.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
            wrapper.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            stickyFooter?.let { wrapper.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
            sheet.setContentView(wrapper)
        } else {
            sheet.setContentView(scroll)
        }

        sheet.setOnShowListener {
            sheet.behavior.apply {
                state = BottomSheetBehavior.STATE_EXPANDED
                skipCollapsed = true
                isDraggable = stickyHeader == null // Fixed sheets with sticky header/footer never hijack vertical scroll
            }
        }
    }

    private fun isOnUnmeteredWifiOrEthernet(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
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
        embedSubtitles: Boolean = getAutoEmbedSubs(),
        thumbnailUrl: String? = null,
        initialTotalBytes: Long = 0L,
        initialAvailability: AvailabilityStatus = AvailabilityStatus.CHECKING,
        initialAvailabilityDetail: String = "",
        initialResumeCapability: ResumeCapability = ResumeCapability.CHECKING,
        initialResumeDetail: String = ""
    ) {
        val normUrl = StandaloneEngine.normalizeMagnetOrUrl(url)
        val wifiBlocked = getWifiOnlyEnabled() && !isOnUnmeteredWifiOrEthernet()
        val task = DownloadTask(
            url = normUrl,
            title = title,
            kind = kind,
            quality = quality,
            audioOnly = audioOnly,
            audioFormat = getSavedAudioFormat(),
            playlist = false,
            container = getSavedContainer(),
            connections = getSavedConnections(),
            speedLimit = getSavedSpeedLimit(),
            proxyUrl = getSavedProxyUrl(),
            btMaxPeers = getSavedBtMaxPeers(),
            btSeedMinutes = getSavedBtSeedMinutes(),
            sponsorBlock = getSponsorBlockEnabled(),
            embedMetadata = getEmbedMetadataEnabled(),
            retriesCount = getSavedRetriesCount(),
            socketTimeoutSec = getSavedSocketTimeoutSec(),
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
            state = if (wifiBlocked) DownloadState.PAUSED else DownloadState.QUEUED,
            statusLine = if (wifiBlocked) "Paused · Wi-Fi Only Guard ON (tap ▶ Resume to override)" else "Waiting in queue…",
            totalBytes = initialTotalBytes,
            availability = initialAvailability,
            availabilityDetail = initialAvailabilityDetail,
            resumeCapability = initialResumeCapability,
            resumeDetail = initialResumeDetail
        )
        DownloadQueueManager.enqueue(this, task, autoPump = !wifiBlocked)
        switchTab(Tab.DOWNLOADS)
        renderTasks(force = true)
        maybeOfferUnrestrictedBackgroundPrompt()
        if (wifiBlocked) {
            Toast.makeText(this, "Queued as Paused (Wi-Fi Only mode active)", Toast.LENGTH_LONG).show()
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun requestUnrestrictedBackgroundAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun maybeOfferUnrestrictedBackgroundPrompt() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (isIgnoringBatteryOptimizations()) return
        if (prefs().getBoolean("prompted_bg_battery_opt", false)) return
        prefs().edit().putBoolean("prompted_bg_battery_opt", true).apply()
        Toast.makeText(
            this,
            "Tip: Allow Unrestricted Background usage so Android never freezes downloads when swiping Kestrel!",
            Toast.LENGTH_LONG
        ).show()
        requestUnrestrictedBackgroundAccess()
    }

    private fun pauseDownloadTask(task: DownloadTask) {
        DownloadQueueManager.pauseTask(this, task)
    }

    private fun resumeDownloadTask(task: DownloadTask) {
        DownloadQueueManager.resumeTask(this, task)
    }

    private fun pumpDownloadQueue() {
        DownloadQueueManager.pumpQueue(this)
    }

    // =========================================================================
    // Rich Full-Featured Advanced Settings Sheet (Smooth Up/Down Scroll + Sticky Header/Footer)
    // =========================================================================

    private fun buildSettingsToggleRow(
        title: String,
        subtitle: String,
        initialValue: Boolean,
        onChanged: (Boolean) -> Unit
    ): LinearLayout {
        var current = initialValue
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#101625", dp(13), "#1FFFFFFF")
            setPadding(dp(13), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) }
        }
        textCol.addView(TextView(this).apply {
            text = title
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF0F7"))
        })
        textCol.addView(TextView(this).apply {
            text = subtitle
            textSize = 11f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(0, dp(2), 0, 0)
        })
        val pill = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(52)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        fun syncPill() {
            if (current) {
                pill.text = "ON"
                pill.setTextColor(Color.parseColor("#061C18"))
                pill.background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(999))
            } else {
                pill.text = "OFF"
                pill.setTextColor(Color.parseColor("#949EB8"))
                pill.background = roundedRect("#1A2236", dp(999), "#26FFFFFF")
            }
        }
        syncPill()
        val toggle = {
            current = !current
            syncPill()
            onChanged(current)
        }
        row.setOnClickListener { toggle() }
        pill.setOnClickListener { toggle() }
        row.addView(textCol)
        row.addView(pill)
        return row
    }

    private fun showRichSettingsSheet() {
        val sheet = BottomSheetDialog(this)

        // Sticky Header (always reachable at top, with instant ✕ Close button!)
        val stickyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(18), dp(10))
            background = roundedRect("#141A2B", dp(0))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "⚙ Kestrel Advanced Settings"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        })
        titleCol.addView(TextView(this).apply {
            text = "32× Engine · Queue · 8K/Audio · Torrents · Browser · Privacy"
            textSize = 11.5f
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(0, dp(2), 0, 0)
        })
        val closeTopBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#C7D0E8"))
            background = roundedRect("#1D253B", dp(999), "#28FFFFFF")
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { sheet.dismiss() }
        }
        titleRow.addView(titleCol)
        titleRow.addView(closeTopBtn)
        stickyHeader.addView(titleRow)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(20))
        }

        // Local mutable setting states saved when tapping "Save All Settings"
        var chosenQuality = getSavedDefaultQuality()
        var chosenContainer = getSavedContainer()
        var chosenAudioFmt = getSavedAudioFormat()
        var chosenConns = getSavedConnections()
        var chosenMaxConc = getSavedMaxConcurrent()
        var chosenWifiOnly = getWifiOnlyEnabled()
        var chosenClipboardDetect = getClipboardDetectEnabled()
        var chosenEmbedSubs = getAutoEmbedSubs()
        var chosenEmbedMeta = getEmbedMetadataEnabled()
        var chosenSponsorBlock = getSponsorBlockEnabled()
        var chosenBtMaxPeers = getSavedBtMaxPeers()
        var chosenBtSeedMin = getSavedBtSeedMinutes()
        var chosenRetries = getSavedRetriesCount()
        var chosenAdBlock = getAdBlockEnabled()
        var chosenDesktopUa = getSavedDesktopBrowserMode()
        var chosenQuickBar = getBrowserQuickBarVisible()
        var chosenSearchEng = getSavedSearchEngine()

        // 1. Kestrel Unified Sign-In Vault
        root.addView(sectionHeader("1 · UNIFIED SIGN-IN VAULT (ALL APPS)"))
        val connectedApps = StandaloneEngine.getConnectedAppsSummary(this)
        val cookieStatus = StandaloneEngine.hasSavedCookies(this) || connectedApps.isNotEmpty()
        val socialCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect("#101625", dp(15), "#2684E6D0")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        socialCard.addView(TextView(this).apply {
            text = if (connectedApps.isNotEmpty()) {
                "✓ Connected via Kestrel Single Sign-On:\n${connectedApps.joinToString("  ·  ")}"
            } else if (cookieStatus) {
                "✓ Kestrel Unified Session Vault active across Built-in Browser, yt-dlp & Aria2c"
            } else {
                "Sign in ONCE inside Kestrel to unlock YouTube, Drive, Instagram, Facebook, Threads, X, TikTok & Reddit across Browser & download engines."
            }
            textSize = 12f
            setTextColor(Color.parseColor(if (cookieStatus) "#84E6D0" else "#B8C1DA"))
            setPadding(0, 0, 0, dp(10))
        })
        val socialBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val loginIgBtn = Button(this).apply {
            text = "🔑 Connect Apps"
            isAllCaps = false
            textSize = 12f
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
        socialBtnRow.addView(loginIgBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.2f).apply { marginEnd = dp(8) })
        socialBtnRow.addView(importCookiesBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        socialCard.addView(socialBtnRow)
        if (cookieStatus) {
            socialCard.addView(TextView(this).apply {
                text = "Clear saved login cookies"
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

        // 2. Storage & Queue Scheduler
        root.addView(sectionHeader("2 · STORAGE, QUEUE & NETWORK GUARD"))
        root.addView(fieldLabel("Default Download Directory"))
        val dirEdit = styledInput(getSavedDownloadDir(), StandaloneEngine.defaultDownloadDir)
        root.addView(dirEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })

        root.addView(fieldLabel("Max Simultaneous Active Downloads"))
        val concOptions = listOf(1, 2, 3, 4, 6)
        val concViews = mutableMapOf<Int, TextView>()
        val concRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun updateConcUi() { concViews.forEach { (n, v) -> styleChoiceChip(v, n == chosenMaxConc) } }
        concOptions.forEachIndexed { idx, n ->
            val chip = createChoiceChip("$n Active") { chosenMaxConc = n; updateConcUi() }
            concViews[n] = chip
            concRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < concOptions.lastIndex) marginEnd = dp(5)
            })
        }
        updateConcUi()
        root.addView(concRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        root.addView(buildSettingsToggleRow(
            "📶 Wi-Fi / Unmetered Only Guard",
            "Auto-pause new downloads when on mobile data to prevent cellular overages",
            chosenWifiOnly
        ) { chosenWifiOnly = it })

        // Background Unrestricted Mode Card (prevents OEM Doze / Swipe freeze)
        val bgOk = isIgnoringBatteryOptimizations()
        val bgCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#101625", dp(13), if (bgOk) "#3384E6D0" else "#4DFFD580")
            setPadding(dp(13), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val bgTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) }
        }
        bgTextCol.addView(TextView(this).apply {
            text = if (bgOk) "🛡 Unrestricted Background Engine: Active" else "⚠ Background Battery Protection: Restricted"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(if (bgOk) "#9AF5E1" else "#FFD580"))
        })
        bgTextCol.addView(TextView(this).apply {
            text = "Keeps downloads running smoothly when Kestrel is swiped away or screen is locked"
            textSize = 11f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(0, dp(2), 0, 0)
        })
        bgCard.addView(bgTextCol)
        bgCard.addView(smallActionBtn(if (bgOk) "✓ Enabled" else "Allow", if (bgOk) "#84E6D0" else "#FFD580") {
            requestUnrestrictedBackgroundAccess()
        })
        root.addView(bgCard)

        root.addView(buildSettingsToggleRow(
            "📋 Smart Clipboard Link Banner",
            "Automatically detect copied video, file, or magnet links when opening Kestrel",
            chosenClipboardDetect
        ) { chosenClipboardDetect = it })

        // 3. Engine Speed, Connections, Retries & Proxy
        root.addView(sectionHeader("3 · ENGINE SPEED, CONNECTIONS & PROXY"))
        root.addView(fieldLabel("Parallel Connections / Fragments per Download"))
        val connOptions = listOf(4, 8, 16, 24, 32)
        val connViews = mutableMapOf<Int, TextView>()
        val connRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun updateConnUi() { connViews.forEach { (n, v) -> styleChoiceChip(v, n == chosenConns) } }
        connOptions.forEachIndexed { idx, n ->
            val chip = createChoiceChip("${n}×") { chosenConns = n; updateConnUi() }
            connViews[n] = chip
            connRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < connOptions.lastIndex) marginEnd = dp(5)
            })
        }
        updateConnUi()
        root.addView(connRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        root.addView(fieldLabel("Auto-Retry Attempts on Network Drop"))
        val retryOptions = listOf(3, 5, 10, 20)
        val retryViews = mutableMapOf<Int, TextView>()
        val retryRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun updateRetryUi() { retryViews.forEach { (n, v) -> styleChoiceChip(v, n == chosenRetries) } }
        retryOptions.forEachIndexed { idx, n ->
            val chip = createChoiceChip("${n}×") { chosenRetries = n; updateRetryUi() }
            retryViews[n] = chip
            retryRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < retryOptions.lastIndex) marginEnd = dp(6)
            })
        }
        updateRetryUi()
        root.addView(retryRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        root.addView(fieldLabel("Global Speed Limit (0 = Unlimited, e.g. 10M, 2M, 500K)"))
        val speedEdit = styledInput(getSavedSpeedLimit(), "0")
        root.addView(speedEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        root.addView(fieldLabel("Custom HTTP / SOCKS5 Proxy (Optional)"))
        val proxyEdit = styledInput(getSavedProxyUrl(), "socks5://127.0.0.1:9050 or http://host:port")
        root.addView(proxyEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })

        // 4. Video, Audio & Post-Processing Defaults
        root.addView(sectionHeader("4 · VIDEO, AUDIO & POST-PROCESSING"))
        root.addView(fieldLabel("Default Video Quality"))
        val qualPresetList = listOf("best" to "Max/8K", "2160" to "4K", "1080" to "1080p", "720" to "720p", "480" to "480p")
        val qualViews = mutableMapOf<String, TextView>()
        val qualRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun updateQualUi() { qualViews.forEach { (k, v) -> styleChoiceChip(v, k == chosenQuality) } }
        qualPresetList.forEachIndexed { idx, (qKey, qLbl) ->
            val chip = createChoiceChip(qLbl) { chosenQuality = qKey; updateQualUi() }
            qualViews[qKey] = chip
            qualRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < qualPresetList.lastIndex) marginEnd = dp(5)
            })
        }
        updateQualUi()
        root.addView(qualRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        root.addView(fieldLabel("Preferred Video Container"))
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
        root.addView(contRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        root.addView(fieldLabel("Audio Extraction Format (for Audio-Only mode)"))
        val audOptions = listOf("mp3" to "MP3", "m4a" to "M4A", "flac" to "FLAC", "opus" to "OPUS")
        val audViews = mutableMapOf<String, TextView>()
        val audRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun updateAudUi() { audViews.forEach { (k, v) -> styleChoiceChip(v, k == chosenAudioFmt) } }
        audOptions.forEachIndexed { idx, (aKey, aLbl) ->
            val chip = createChoiceChip(aLbl) { chosenAudioFmt = aKey; updateAudUi() }
            audViews[aKey] = chip
            audRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < audOptions.lastIndex) marginEnd = dp(6)
            })
        }
        updateAudUi()
        root.addView(audRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        root.addView(buildSettingsToggleRow(
            "💬 Auto-Embed Subtitles",
            "Automatically fetch & mux English/auto captions into downloaded videos",
            chosenEmbedSubs
        ) { chosenEmbedSubs = it })

        root.addView(buildSettingsToggleRow(
            "🎵 Embed Metadata & Cover Art",
            "Write artist/title tags and album cover thumbnails into audio & video files",
            chosenEmbedMeta
        ) { chosenEmbedMeta = it })

        root.addView(buildSettingsToggleRow(
            "⏭ SponsorBlock (Auto-Remove Sponsors)",
            "Automatically strip in-video sponsor & self-promo segments on YouTube via FFmpeg",
            chosenSponsorBlock
        ) { chosenSponsorBlock = it })

        // 5. BitTorrent & Swarm Engine
        root.addView(sectionHeader("5 · BITTORRENT & DHT SWARM"))
        root.addView(fieldLabel("Max Peers per Torrent"))
        val peerOptions = listOf(60, 120, 200, 300)
        val peerViews = mutableMapOf<Int, TextView>()
        val peerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun updatePeerUi() { peerViews.forEach { (n, v) -> styleChoiceChip(v, n == chosenBtMaxPeers) } }
        peerOptions.forEachIndexed { idx, n ->
            val chip = createChoiceChip("$n Peers") { chosenBtMaxPeers = n; updatePeerUi() }
            peerViews[n] = chip
            peerRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < peerOptions.lastIndex) marginEnd = dp(6)
            })
        }
        updatePeerUi()
        root.addView(peerRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        root.addView(fieldLabel("Post-Download Seeding Time"))
        val seedOptions = listOf(0 to "0m (Stop)", 15 to "15 min", 60 to "60 min", 180 to "3 hrs")
        val seedViews = mutableMapOf<Int, TextView>()
        val seedRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun updateSeedUi() { seedViews.forEach { (n, v) -> styleChoiceChip(v, n == chosenBtSeedMin) } }
        seedOptions.forEachIndexed { idx, (mins, lbl) ->
            val chip = createChoiceChip(lbl) { chosenBtSeedMin = mins; updateSeedUi() }
            seedViews[mins] = chip
            seedRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < seedOptions.lastIndex) marginEnd = dp(6)
            })
        }
        updateSeedUi()
        root.addView(seedRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })

        // 6. Built-in IDM Browser & Privacy
        root.addView(sectionHeader("6 · BUILT-IN BROWSER & PRIVACY"))
        root.addView(fieldLabel("Default Browser Search Engine"))
        val seList = listOf("google" to "Google", "duckduckgo" to "DuckDuckGo", "brave" to "Brave", "bing" to "Bing")
        val seViews = mutableMapOf<String, TextView>()
        val seRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun updateSeUi() { seViews.forEach { (k, v) -> styleChoiceChip(v, k == chosenSearchEng) } }
        seList.forEachIndexed { idx, (sKey, sLbl) ->
            val chip = createChoiceChip(sLbl) { chosenSearchEng = sKey; updateSeUi() }
            seViews[sKey] = chip
            seRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < seList.lastIndex) marginEnd = dp(6)
            })
        }
        updateSeUi()
        root.addView(seRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        root.addView(buildSettingsToggleRow(
            "🛡 Built-in Ad & Popup Shield",
            "Block ad networks, trackers & invisible redirect popups inside Browser",
            chosenAdBlock
        ) { chosenAdBlock = it })

        root.addView(buildSettingsToggleRow(
            "🖥 Default Desktop User-Agent",
            "Request desktop layouts by default inside Kestrel Browser",
            chosenDesktopUa
        ) { chosenDesktopUa = it })

        root.addView(buildSettingsToggleRow(
            "⚡ Show Quick-Launch Site Strip",
            "Display quick site shortcuts under the address bar (auto-hides on scroll)",
            chosenQuickBar
        ) { chosenQuickBar = it })

        val clearCacheRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        val clearWebBtn = Button(this).apply {
            text = "🧹 Clear Browser Cache"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(Color.parseColor("#EEF0F7"))
            background = roundedRect("#1B2236", dp(11), "#26FFFFFF")
            setOnClickListener {
                if (::browserWebView.isInitialized) browserWebView.clearCache(true)
                cacheDir.walkBottomUp().filter { it.isFile && it != cacheDir }.forEach { runCatching { it.delete() } }
                Toast.makeText(this@MainActivity, "Cleared Browser & temp cache!", Toast.LENGTH_SHORT).show()
            }
        }
        val openPcTabBtn = Button(this).apply {
            text = "💻 Configure PC / LAN"
            isAllCaps = false
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#84E6D0"))
            background = roundedRect("#13252B", dp(11), "#3384E6D0")
            setOnClickListener {
                sheet.dismiss()
                switchTab(Tab.REMOTE)
            }
        }
        clearCacheRow.addView(clearWebBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        clearCacheRow.addView(openPcTabBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(clearCacheRow)

        // 7. Extractor Maintenance & App Updates
        root.addView(sectionHeader("7 · ENGINE MAINTENANCE & UPDATES"))
        val btnNightly = Button(this).apply {
            text = "🔄 Update yt-dlp Extractor (Nightly — Best for IG/YT)"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#84E6D0"))
            background = roundedRect("#142628", dp(12), "#4D84E6D0")
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
            setOnClickListener {
                Toast.makeText(this@MainActivity, "Updating yt-dlp to latest Nightly…", Toast.LENGTH_SHORT).show()
                uiScope.launch {
                    val msg = runCatching { StandaloneEngine.updateExtractor(this@MainActivity, nightly = true) }
                        .getOrElse { "Update error: ${it.message}" }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
        root.addView(btnNightly)

        val btnAppUpdate = Button(this).apply {
            text = "⬆ Check for Kestrel APK Update (GitHub Release)"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#7CC4F5"))
            background = roundedRect("#132036", dp(12), "#4D7CC4F5")
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) }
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

        // 8. About Us
        root.addView(sectionHeader("8 · ABOUT KESTREL"))
        root.addView(
            buildAboutUsCard(compact = true),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        )

        // Sticky Footer Save Bar (Always visible so you don't even have to scroll down to save!)
        val stickyFooter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), dp(10), dp(20), dp(18))
            background = roundedRect("#0D121F", dp(0))
        }
        val saveBtn = Button(this).apply {
            text = "✓ Save All Settings"
            isAllCaps = false
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(14))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener {
                val d = dirEdit.text.toString().trim().ifBlank { StandaloneEngine.defaultDownloadDir }
                saveDownloadDir(d)
                saveDefaultQuality(chosenQuality)
                saveContainer(chosenContainer)
                saveAudioFormat(chosenAudioFmt)
                saveConnections(chosenConns)
                saveMaxConcurrent(chosenMaxConc)
                saveWifiOnlyEnabled(chosenWifiOnly)
                saveClipboardDetectEnabled(chosenClipboardDetect)
                saveAutoEmbedSubs(chosenEmbedSubs)
                saveEmbedMetadataEnabled(chosenEmbedMeta)
                saveSponsorBlockEnabled(chosenSponsorBlock)
                saveBtMaxPeers(chosenBtMaxPeers)
                saveBtSeedMinutes(chosenBtSeedMin)
                saveRetriesCount(chosenRetries)
                saveSpeedLimit(speedEdit.text.toString().trim().ifBlank { "0" })
                saveProxyUrl(proxyEdit.text.toString().trim())
                saveAdBlockEnabled(chosenAdBlock)
                saveDesktopBrowserMode(chosenDesktopUa)
                saveBrowserQuickBarVisible(chosenQuickBar)
                saveSearchEngine(chosenSearchEng)

                if (::browserQuickStrip.isInitialized && !browserImmersiveMode) {
                    browserQuickStrip.visibility = if (chosenQuickBar) View.VISIBLE else View.GONE
                }
                if (::browserWebView.isInitialized) {
                    browserWebView.settings.apply {
                        userAgentString = if (chosenDesktopUa) StandaloneEngine.DESKTOP_UA else StandaloneEngine.MOBILE_UA
                        useWideViewPort = chosenDesktopUa
                        loadWithOverviewMode = chosenDesktopUa
                    }
                }
                dirHintLabel.text = "📁 $d"
                updateHeaderEngineBadge(true)
                pumpDownloadQueue()
                Toast.makeText(this@MainActivity, "All Kestrel Settings saved!", Toast.LENGTH_SHORT).show()
                sheet.dismiss()
            }
        }
        stickyFooter.addView(saveBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        attachScrollableSheet(sheet, root, stickyHeader = stickyHeader, stickyFooter = stickyFooter)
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
        val appVerLabel = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("2.7.0")
        brandTextCol.addView(TextView(this).apply {
            text = "Kestrel All-in-One Downloader · v$appVerLabel"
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

        attachScrollableSheet(sheet, root)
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
        val siteBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        fun refreshConnectedBanner() {
            val statuses = StandaloneEngine.getDetailedAccountStatuses(this)
            val connectedCount = statuses.count { it.connected }
            connectedSummaryBar.text = if (connectedCount > 0) {
                "✓ Connected ($connectedCount/${statuses.size}): " +
                    statuses.filter { it.connected }.joinToString(" · ") { it.title } +
                    "\n💡 Note: Google unlocks YouTube/Drive & 'Continue with Google'; Meta (Instagram/Facebook) requires signing in once on its tab below."
            } else {
                "Sign in below — Kestrel automatically syncs your session across Kestrel Browser, yt-dlp & Aria2c!"
            }
            connectedSummaryBar.setTextColor(
                Color.parseColor(if (connectedCount > 0) "#9AF5E1" else "#9AA5C4")
            )
            siteBar.removeAllViews()
            statuses.forEach { st ->
                val badge = if (st.connected) "✓ ${st.icon} ${st.title.substringBefore(" ·")}" else "${st.icon} ${st.title.substringBefore(" ·")}"
                val hex = if (st.connected) "#9AF5E1" else "#8A94B0"
                siteBar.addView(
                    smallActionBtn(badge, hex) {
                        loginWeb.loadUrl(if (st.connected) st.homeUrl else st.loginUrl)
                    },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
                )
            }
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

        // Scrollable Ecosystem & App Switcher Bar with live ✓ Connected indicators!
        val siteScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor("#0E1320"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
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
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                // Clean Chrome mobile UA (without '; wv') so Google OAuth ("Sign in with Google"), Meta & Instagram never block WebView login!
                userAgentString = StandaloneEngine.MOBILE_UA
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString() ?: return false
                    // Keep Instagram / Facebook / Google / X OAuth inside the WebView instead of bouncing to external instagram:// deep links!
                    if (!target.startsWith("http://", true) && !target.startsWith("https://", true)) {
                        if (target.startsWith("intent://", true)) {
                            val fallback = Regex("""S\.browser_fallback_url=([^;]+)""").find(target)?.groupValues?.getOrNull(1)
                            if (!fallback.isNullOrBlank()) {
                                view?.loadUrl(Uri.decode(fallback))
                            }
                        }
                        return true
                    }
                    return false
                }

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
            loadUrl(initialSiteUrl)
        }
        container.addView(loginWeb, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        dialog.setOnDismissListener {
            CookieManager.getInstance().flush()
            uiScope.launch(Dispatchers.IO) {
                runCatching { StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity) }
                runOnUiThread {
                    updateHeaderEngineBadge(true)
                    if (currentTab == Tab.BROWSER && ::browserWebView.isInitialized) {
                        val u = browserWebView.url.orEmpty()
                        if (u.isBlank() || u.startsWith("data:") || u.startsWith("https://kestrel.local")) {
                            loadBrowserHomeStartPage()
                        } else {
                            browserWebView.reload()
                        }
                    }
                }
            }
        }
        dialog.setContentView(container)
        dialog.show()
    }

    // =========================================================================
    // Queue & Saved Files Rendering (View-Recycled Fast In-Place Progress Updates!)
    // =========================================================================

    private class TaskCardRefs(
        val taskId: String,
        var renderedState: DownloadState,
        val titleTv: TextView,
        val pctPillTv: TextView,
        val availTv: TextView,
        val resTv: TextView,
        val metaTv: TextView,
        val speedEtaTv: TextView,
        val progressBar: ProgressBar?
    )

    private var lastQueueStructureKey: String = ""
    private val activeTaskCardMap = HashMap<String, TaskCardRefs>()

    private fun formatTaskPercentBadge(task: DownloadTask): String {
        return when (task.state) {
            DownloadState.COMPLETE -> "100%"
            DownloadState.MERGING -> "99.5%"
            DownloadState.ERROR -> "ERR"
            DownloadState.CANCELED -> "STOP"
            DownloadState.QUEUED, DownloadState.FETCHING -> {
                if (task.progress > 0f) "${"%.1f".format(task.progress.coerceIn(0f, 100f))}%" else "WAIT"
            }
            DownloadState.PAUSED -> "${"%.1f".format(task.progress.coerceIn(0f, 100f))}%"
            DownloadState.DOWNLOADING -> {
                val p = when {
                    task.progress > 0f -> task.progress
                    task.totalBytes > 0L && task.downloadedBytes > 0L ->
                        ((task.downloadedBytes * 100.0) / task.totalBytes).toFloat()
                    else -> 0f
                }.coerceIn(0f, 99.9f)
                "${"%.1f".format(p)}%"
            }
        }
    }

    private fun buildTaskMetaText(task: DownloadTask): String {
        val sizeSummary = when {
            task.totalBytes > 0L && task.downloadedBytes > 0L ->
                "${StandaloneEngine.formatBytes(task.downloadedBytes)} / ${StandaloneEngine.formatBytes(task.totalBytes)}"
            task.totalBytes > 0L -> "Total ${StandaloneEngine.formatBytes(task.totalBytes)}"
            task.downloadedBytes > 0L -> "${StandaloneEngine.formatBytes(task.downloadedBytes)} downloaded"
            else -> ""
        }
        return when (task.state) {
            DownloadState.QUEUED, DownloadState.FETCHING -> buildList {
                add(task.statusLine.ifBlank { "Starting…" })
                if (sizeSummary.isNotEmpty()) add(sizeSummary)
            }.joinToString("  ·  ")
            DownloadState.DOWNLOADING -> buildList {
                if (sizeSummary.isNotEmpty()) add(sizeSummary) else add(task.statusLine.ifBlank { "Downloading stream…" })
                if (task.peersText.isNotBlank()) add(task.peersText)
                if (task.streamIndex > 1 && task.kind == TaskKind.MEDIA) add("Stream ${task.streamIndex}/2")
            }.joinToString("  ·  ")
            DownloadState.PAUSED -> buildList {
                add(task.statusLine.takeIf { it.contains("Wi-Fi", true) } ?: "⏸ Paused")
                if (sizeSummary.isNotEmpty()) add(sizeSummary)
            }.joinToString("  ·  ")
            DownloadState.MERGING -> buildList {
                add(task.statusLine.ifBlank { "⚡ Merging Video + Audio with FFmpeg…" })
                if (sizeSummary.isNotEmpty()) add(sizeSummary)
            }.joinToString("  ·  ")
            DownloadState.COMPLETE -> {
                val finalSz = task.outputPath?.let { File(it).takeIf { f -> f.exists() }?.length() }
                    ?: task.totalBytes
                buildList {
                    if (finalSz > 0L) add(StandaloneEngine.formatBytes(finalSz))
                    add("✓ Saved to Kestrel")
                }.joinToString("  ·  ")
            }
            DownloadState.ERROR -> task.errorMessage ?: "Download failed"
            DownloadState.CANCELED -> "Canceled"
        }
    }

    private fun buildTaskSpeedEtaText(task: DownloadTask): String {
        val liveSpeedLabel = when {
            task.speedBytesPerSec > 0L -> "${StandaloneEngine.formatBytes(task.speedBytesPerSec)}/s"
            task.speedText.isNotBlank() -> task.speedText
            else -> ""
        }
        return when (task.state) {
            DownloadState.DOWNLOADING -> buildList {
                if (liveSpeedLabel.isNotBlank()) add("⬇ $liveSpeedLabel") else add("⬇ Connecting…")
                if (task.etaSeconds > 0) add("ETA ${formatEta(task.etaSeconds)}")
            }.joinToString("  ·  ")
            DownloadState.MERGING -> "⚡ FFmpeg Muxing"
            DownloadState.PAUSED -> "Tap ▶ Resume"
            DownloadState.QUEUED, DownloadState.FETCHING -> "⏳ Queued"
            else -> ""
        }
    }

    private fun matchesQueueFilter(task: DownloadTask): Boolean {
        return when (queueFilter) {
            QueueFilter.ALL -> true
            QueueFilter.ACTIVE -> task.state in setOf(
                DownloadState.QUEUED,
                DownloadState.FETCHING,
                DownloadState.DOWNLOADING,
                DownloadState.MERGING
            )
            QueueFilter.PAUSED -> task.state == DownloadState.PAUSED
            QueueFilter.COMPLETED -> task.state == DownloadState.COMPLETE
            QueueFilter.FAILED -> task.state in setOf(DownloadState.ERROR, DownloadState.CANCELED)
        }
    }

    private fun renderTasks(force: Boolean = false) {
        updateLiveSpeedAndSizeMeter()
        if (!force && currentTab != Tab.DOWNLOADS) return

        val visibleTasks = tasks.filter { matchesQueueFilter(it) }
        val bgOptOk = isIgnoringBatteryOptimizations()
        val structureKey = "$queueFilter|$bgOptOk|" + visibleTasks.joinToString("|") {
            "${it.id}:${it.state.name}:${it.availability.name}:${it.resumeCapability.name}"
        }

        // Fast-path: If task list & states haven't changed, update percentage pills, progress bars & telemetry IN PLACE!
        if (!force && structureKey == lastQueueStructureKey && visibleTasks.isNotEmpty() && activeTaskCardMap.size == visibleTasks.size) {
            for (task in visibleTasks) {
                val refs = activeTaskCardMap[task.id] ?: continue
                if (refs.titleTv.text.toString() != task.title) refs.titleTv.text = task.title
                refs.pctPillTv.text = formatTaskPercentBadge(task)
                refs.metaTv.text = buildTaskMetaText(task)
                val spdEta = buildTaskSpeedEtaText(task)
                refs.speedEtaTv.text = spdEta
                refs.speedEtaTv.visibility = if (spdEta.isEmpty()) View.GONE else View.VISIBLE
                refs.progressBar?.let { bar ->
                    val showIndeterminate = task.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING) &&
                        task.progress <= 0f && task.downloadedBytes <= 0L
                    if (bar.isIndeterminate != showIndeterminate) bar.isIndeterminate = showIndeterminate
                    if (!showIndeterminate) {
                        val targetProg = when (task.state) {
                            DownloadState.MERGING -> 995
                            DownloadState.COMPLETE -> 1000
                            else -> (task.progress * 10f).toInt().coerceIn(0, 1000)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            bar.setProgress(targetProg, true)
                        } else {
                            bar.progress = targetProg
                        }
                    }
                }
            }
            return
        }

        lastQueueStructureKey = structureKey
        activeTaskCardMap.clear()
        tasksListLayout.removeAllViews()

        val activeTasks = tasks.filter {
            it.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING)
        }
        val pausedTasks = tasks.filter { it.state == DownloadState.PAUSED }
        val completedTasks = tasks.filter { it.state == DownloadState.COMPLETE }
        val failedTasks = tasks.filter { it.state in setOf(DownloadState.ERROR, DownloadState.CANCELED) }
        val finishedTasks = completedTasks + failedTasks

        // Background Unrestricted Guard Banner (when active downloads exist & Android battery saver might throttle)
        if (!bgOptOk && (activeTasks.isNotEmpty() || pausedTasks.isNotEmpty())) {
            val bgBanner = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedRect("#1B2114", dp(13), "#4DFFD580")
                setPadding(dp(12), dp(9), dp(10), dp(9))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = dp(9)
                }
            }
            bgBanner.addView(TextView(this).apply {
                text = "🛡 Keep downloads alive when swiped away: Enable Unrestricted Background"
                textSize = 11.5f
                setTextColor(Color.parseColor("#FFE2A4"))
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            })
            bgBanner.addView(smallActionBtn("Allow", "#9AF5E1") {
                requestUnrestrictedBackgroundAccess()
            })
            tasksListLayout.addView(bgBanner)
        }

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
                text = "• Tap '🌐 Browser' above for Full-Screen IDM on-video popup grabbing\n" +
                    "• 8K / 4K Videos, SponsorBlock & Audio (${getSavedAudioFormat().uppercase()}) across 1,800+ sites\n" +
                    "• ${getSavedConnections()}× Multi-Connection Direct Files & Standalone BitTorrent\n" +
                    "• True Background Engine — downloads continue even if swiped away!"
                textSize = 12.5f
                gravity = Gravity.CENTER
                setLineSpacing(dp(3).toFloat(), 1f)
                setTextColor(Color.parseColor("#7D87A3"))
                setPadding(0, dp(10), 0, 0)
            })
            val openBrowserBtn = Button(this).apply {
                text = "🌐  Open Full-Screen IDM Browser"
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

        // Queue Filter Strip (All | Active | Paused | Done | Failed)
        val filterScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val filterDefs = listOf(
            QueueFilter.ALL to "All (${tasks.size})",
            QueueFilter.ACTIVE to "⬇ Active (${activeTasks.size})",
            QueueFilter.PAUSED to "⏸ Paused (${pausedTasks.size})",
            QueueFilter.COMPLETED to "✓ Done (${completedTasks.size})",
            QueueFilter.FAILED to "⚠ Failed (${failedTasks.size})"
        )
        filterDefs.forEach { (flt, label) ->
            val selected = queueFilter == flt
            val chip = TextView(this).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(if (selected) "#061C18" else "#9AA5C4"))
                background = if (selected) {
                    horizontalGradient("#9AF5E1", "#65D6F2", dp(999))
                } else {
                    roundedRect("#111726", dp(999), "#20FFFFFF")
                }
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
                setOnClickListener {
                    queueFilter = flt
                    renderTasks(force = true)
                }
            }
            filterRow.addView(chip)
        }
        filterScroll.addView(filterRow)
        tasksListLayout.addView(filterScroll)

        // Global Queue Control Bar (Pause All / Resume All / Retry Failed / Clear Done)
        if (activeTasks.isNotEmpty() || pausedTasks.isNotEmpty() || finishedTasks.isNotEmpty()) {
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
                if (completedTasks.isNotEmpty()) add("${completedTasks.size} Saved")
                if (failedTasks.isNotEmpty()) add("${failedTasks.size} Failed")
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
                    DownloadQueueManager.pauseAll(this)
                })
            }
            if (pausedTasks.isNotEmpty()) {
                queueControlBar.addView(smallActionBtn("▶ Resume All", "#9AF5E1") {
                    DownloadQueueManager.resumeAll(this)
                })
            }
            if (failedTasks.isNotEmpty() && activeTasks.isEmpty()) {
                queueControlBar.addView(smallActionBtn("↻ Retry Failed", "#7CC4F5") {
                    failedTasks.forEach { DownloadQueueManager.resumeTask(this, it) }
                })
            }
            if (finishedTasks.isNotEmpty() && activeTasks.isEmpty()) {
                queueControlBar.addView(smallActionBtn("Clear Done", "#8A94B0") {
                    tasks.removeAll(finishedTasks.toSet())
                    persistTasks()
                    renderTasks(force = true)
                })
            }
            tasksListLayout.addView(queueControlBar)
        }

        if (visibleTasks.isEmpty()) {
            tasksListLayout.addView(TextView(this).apply {
                text = "No downloads in this filter right now."
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#7D87A3"))
                setPadding(dp(16), dp(32), dp(16), dp(32))
            })
            return
        }

        for (task in visibleTasks) {
            val borderHex = when (task.state) {
                DownloadState.ERROR -> "#4DF88BA0"
                DownloadState.PAUSED -> "#4DFFD580"
                DownloadState.COMPLETE -> "#3884E6D0"
                DownloadState.DOWNLOADING, DownloadState.MERGING -> "#4D65D6F2"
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

            // Prominent Live Percentage Counter Badge!
            val pctColor = when (task.state) {
                DownloadState.COMPLETE -> "#9AF5E1"
                DownloadState.PAUSED -> "#FFD580"
                DownloadState.ERROR, DownloadState.CANCELED -> "#F88BA0"
                else -> "#65D6F2"
            }
            val pctPillTv = TextView(this).apply {
                text = formatTaskPercentBadge(task)
                textSize = 12.5f
                typeface = Typeface.MONOSPACE
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.parseColor(pctColor))
                background = roundedRect("#162235", dp(8), "#2EFFFFFF")
                setPadding(dp(9), dp(4), dp(9), dp(4))
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            }

            val badgeLabel = when {
                task.kind == TaskKind.TORRENT -> "TORRENT"
                task.kind == TaskKind.DIRECT -> "DIRECT"
                task.audioOnly -> task.audioFormat.uppercase()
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
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            topRow.addView(titleTv)
            topRow.addView(pctPillTv)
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
            val availTv = TextView(this).apply {
                text = availText
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.parseColor(availHex))
                background = roundedRect(availBg, dp(6), "#24FFFFFF")
                setPadding(dp(7), dp(3), dp(7), dp(3))
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            }
            val resTv = TextView(this).apply {
                text = resText
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                setTextColor(Color.parseColor(resHex))
                background = roundedRect(resBg, dp(6), "#24FFFFFF")
                setPadding(dp(7), dp(3), dp(7), dp(3))
            }
            statusCapRow.addView(availTv)
            statusCapRow.addView(resTv)
            card.addView(statusCapRow)

            // Split telemetry row: Left = Downloaded/Total Size + Stream/Peers, Right = Live Speed + ETA!
            val telemetryRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(7), 0, dp(7))
            }
            val metaTv = TextView(this).apply {
                text = buildTaskMetaText(task)
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(
                    when (task.state) {
                        DownloadState.ERROR -> Color.parseColor("#F88BA0")
                        DownloadState.PAUSED -> Color.parseColor("#FFD580")
                        DownloadState.COMPLETE -> Color.parseColor("#9AF5E1")
                        else -> Color.parseColor("#B6C2DF")
                    }
                )
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            }
            val spdEtaStr = buildTaskSpeedEtaText(task)
            val speedEtaTv = TextView(this).apply {
                text = spdEtaStr
                visibility = if (spdEtaStr.isEmpty()) View.GONE else View.VISIBLE
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#84E6D0"))
            }
            telemetryRow.addView(metaTv)
            telemetryRow.addView(speedEtaTv)
            card.addView(telemetryRow)

            var barRef: ProgressBar? = null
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
                    val showIndeterminate = task.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING) &&
                        task.progress <= 0f && task.downloadedBytes <= 0L
                    isIndeterminate = showIndeterminate
                    if (!showIndeterminate) {
                        progress = when (task.state) {
                            DownloadState.MERGING -> 995
                            else -> (task.progress * 10f).toInt().coerceIn(0, 1000)
                        }
                    }
                    val tintHex = if (task.state == DownloadState.PAUSED) "#FFD580" else "#84E6D0"
                    progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(tintHex))
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(tintHex))
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#26FFFFFF"))
                }
                barRef = bar
                card.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(8)).apply { bottomMargin = dp(9) })
            }

            activeTaskCardMap[task.id] = TaskCardRefs(
                taskId = task.id,
                renderedState = task.state,
                titleTv = titleTv,
                pctPillTv = pctPillTv,
                availTv = availTv,
                resTv = resTv,
                metaTv = metaTv,
                speedEtaTv = speedEtaTv,
                progressBar = barRef
            )

            // Action Buttons (Prominent ⏸ Pause, ▶ Resume, Cancel, Open, Share, Copy URL, Retry, Remove)
            val actRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            actRow.addView(smallActionBtn("🔗 Link", "#8A94B0") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Download URL", task.url))
                Toast.makeText(this, "Copied source link!", Toast.LENGTH_SHORT).show()
            })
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
                    DownloadQueueManager.cancelTask(this, task)
                })
            }
            if (task.state == DownloadState.COMPLETE && !task.outputPath.isNullOrBlank()) {
                actRow.addView(smallActionBtn("▶ Open", "#84E6D0") {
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
                actRow.addView(smallActionBtn("↻ Retry", "#7CC4F5") {
                    if (task.downloadedBytes > 0L && task.state == DownloadState.ERROR) {
                        // Resume in-place keeping already downloaded .part/.aria2 bytes!
                        DownloadQueueManager.resumeTask(this, task)
                    } else {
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
                    }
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

    private fun classifySavedFileCategory(file: File): Pair<String, String> {
        val ext = file.extension.lowercase()
        return when (ext) {
            in setOf("mp4", "mkv", "webm", "mov", "avi", "flv", "ts") -> "VIDEO" to "🎬"
            in setOf("mp3", "m4a", "flac", "wav", "ogg", "opus", "aac") -> "AUDIO" to "🎵"
            in setOf("apk", "xapk", "apks") -> "APK" to "📦"
            in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "iso", "img") -> "ARCHIVE" to "🗜"
            in setOf("pdf", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv") -> "DOCS" to "📄"
            in setOf("jpg", "jpeg", "png", "webp", "gif", "heic") -> "IMAGE" to "🖼"
            else -> "OTHER" to "📁"
        }
    }

    private fun renderSavedFiles() {
        filesListLayout.removeAllViews()
        val dir = File(getSavedDownloadDir())
        val allFiles = if (dir.exists()) {
            dir.walkTopDown()
                .maxDepth(3)
                .filter {
                    it.isFile &&
                        !it.name.endsWith(".part") &&
                        !it.name.endsWith(".ytdl") &&
                        !it.name.endsWith(".aria2") &&
                        !it.name.endsWith(".temp")
                }
                .sortedByDescending { it.lastModified() }
                .toList()
        } else {
            emptyList()
        }

        // Storage Summary Card
        val totalUsedBytes = allFiles.sumOf { it.length() }
        val freeDiskBytes = runCatching {
            val target = if (dir.exists()) dir else Environment.getExternalStorageDirectory()
            android.os.StatFs(target.absolutePath).availableBytes
        }.getOrDefault(0L)

        val storageCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#121A2B", "#0C111E", dp(16), "#2E84E6D0")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }
        storageCard.addView(TextView(this).apply {
            text = "📁 ${dir.absolutePath}"
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setTextColor(Color.parseColor("#84E6D0"))
        })
        storageCard.addView(TextView(this).apply {
            val freeTxt = if (freeDiskBytes > 0L) "  ·  ${StandaloneEngine.formatBytes(freeDiskBytes)} Free" else ""
            text = "${allFiles.size} Saved Files  ·  ${StandaloneEngine.formatBytes(totalUsedBytes)} Used$freeTxt"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
            setPadding(0, dp(4), 0, 0)
        })
        filesListLayout.addView(storageCard)

        // Instant Search Bar
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val searchBox = styledInput(filesSearchQuery, "🔍 Search downloaded files…").apply {
            setSingleLine(true)
        }
        val searchGoBtn = smallActionBtn("Filter", "#9AF5E1") {
            filesSearchQuery = searchBox.text.toString().trim()
            renderSavedFiles()
        }
        searchBox.setOnEditorActionListener { _, _, _ ->
            filesSearchQuery = searchBox.text.toString().trim()
            renderSavedFiles()
            true
        }
        searchRow.addView(searchBox, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        searchRow.addView(searchGoBtn)
        if (filesSearchQuery.isNotEmpty()) {
            searchRow.addView(smallActionBtn("✕", "#F88BA0") {
                filesSearchQuery = ""
                renderSavedFiles()
            })
        }
        filesListLayout.addView(searchRow)

        // Category Filter Chips (All | Video | Audio | APK | Archive | Docs)
        val catScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }
        val catRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cats = listOf(
            "ALL" to "All (${allFiles.size})",
            "VIDEO" to "🎬 Video",
            "AUDIO" to "🎵 Audio",
            "APK" to "📦 APKs",
            "ARCHIVE" to "🗜 Archives",
            "DOCS" to "📄 Docs"
        )
        cats.forEach { (code, label) ->
            val sel = filesCategory == code
            catRow.addView(TextView(this).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(if (sel) "#061C18" else "#9AA5C4"))
                background = if (sel) horizontalGradient("#9AF5E1", "#65D6F2", dp(999)) else roundedRect("#111726", dp(999), "#20FFFFFF")
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
                setOnClickListener {
                    filesCategory = code
                    renderSavedFiles()
                }
            })
        }
        catScroll.addView(catRow)
        filesListLayout.addView(catScroll)

        val filtered = allFiles.filter { f ->
            val (cat, _) = classifySavedFileCategory(f)
            val catOk = filesCategory == "ALL" || cat == filesCategory
            val qOk = filesSearchQuery.isBlank() || f.name.contains(filesSearchQuery, ignoreCase = true)
            catOk && qOk
        }

        if (filtered.isEmpty()) {
            filesListLayout.addView(TextView(this).apply {
                text = if (allFiles.isEmpty()) "No finished files in ${dir.absolutePath} yet." else "No matching files found."
                textSize = 13.5f
                setTextColor(Color.parseColor("#7D87A3"))
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(36), dp(20), dp(36))
            })
            return
        }

        val sdf = java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US)
        for (file in filtered) {
            val (_, icon) = classifySavedFileCategory(file)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = gradientCard("#131929", "#0E121E", dp(15), "#1FFFFFFF")
                setPadding(dp(14), dp(12), dp(14), dp(11))
                setOnClickListener { openLocalFile(file) }
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(this).apply {
                text = "$icon  ${file.name}"
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F4F7FF"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            infoCol.addView(TextView(this).apply {
                text = "${StandaloneEngine.formatBytes(file.length())}  ·  ${sdf.format(java.util.Date(file.lastModified()))}"
                textSize = 11.5f
                setTextColor(Color.parseColor("#7D87A3"))
                setPadding(0, dp(3), 0, dp(8))
            })
            top.addView(infoCol)
            card.addView(top)

            val actRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            actRow.addView(smallActionBtn("▶ Open", "#84E6D0") { openLocalFile(file) })
            actRow.addView(smallActionBtn("Share", "#7CC4F5") { shareLocalFile(file) })
            actRow.addView(smallActionBtn("Rename", "#FFD580") { showRenameFileDialog(file) })
            actRow.addView(smallActionBtn("Hash", "#D6C6FF") { showFileHashVerifierDialog(file) })
            actRow.addView(smallActionBtn("Del", "#F88BA0") {
                file.delete()
                renderSavedFiles()
            })
            card.addView(actRow)

            filesListLayout.addView(
                card,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
            )
        }
    }

    private fun showRenameFileDialog(file: File) {
        if (!file.exists()) return
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#141B2D", "#0B0F1A", dp(24), "#3384E6D0")
            setPadding(dp(20), dp(18), dp(20), dp(26))
        }
        root.addView(TextView(this).apply {
            text = "✏ Rename Downloaded File"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
            setPadding(0, 0, 0, dp(12))
        })
        val nameIn = styledInput(file.name, "New file name…").apply { setSingleLine(true) }
        root.addView(nameIn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })
        val saveBtn = Button(this).apply {
            text = "Save New Name"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(13))
            setOnClickListener {
                val raw = StandaloneEngine.sanitizeFileName(nameIn.text.toString().trim(), "")
                if (raw.isNotEmpty()) {
                    val finalName = if (raw.contains('.') || file.extension.isEmpty()) raw else "$raw.${file.extension}"
                    val dest = File(file.parentFile, finalName)
                    if (file.renameTo(dest)) {
                        tasks.filter { it.outputPath == file.absolutePath }.forEach {
                            it.outputPath = dest.absolutePath
                            it.title = dest.name
                        }
                        persistTasks()
                        sheet.dismiss()
                        renderSavedFiles()
                        Toast.makeText(this@MainActivity, "Renamed to ${dest.name}", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Could not rename file", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        root.addView(saveBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheet.setContentView(root)
        sheet.show()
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

        // 1. Compact Full-Width Browser Bar (replaces bulky app header when in Browser!)
        val addressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#101624", dp(13), "#22FFFFFF")
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        browserTopChrome = addressRow
        val addressLp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
            bottomMargin = dp(4)
        }

        val backBtn = TextView(this).apply {
            text = "‹"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF0F7"))
            setPadding(dp(7), dp(2), dp(6), dp(4))
            setOnClickListener { if (browserWebView.canGoBack()) browserWebView.goBack() }
        }

        val fwdBtn = TextView(this).apply {
            text = "›"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#A7ADC0"))
            setPadding(dp(5), dp(2), dp(6), dp(4))
            setOnClickListener { if (browserWebView.canGoForward()) browserWebView.goForward() }
        }

        val homeBtn = TextView(this).apply {
            text = "🏠"
            textSize = 13f
            setPadding(dp(5), dp(5), dp(5), dp(5))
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
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#84E6D0"))
            background = roundedRect("#162332", dp(8), "#3384E6D0")
            setPadding(dp(7), dp(5), dp(7), dp(5))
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
            hint = "Search or enter URL / magnet…"
            setHintTextColor(Color.parseColor("#6D7690"))
            setTextColor(Color.parseColor("#F4F7FF"))
            textSize = 12.5f
            setSingleLine(true)
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = roundedRect("#090C15", dp(10))
            setPadding(dp(9), dp(7), dp(9), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
            setOnEditorActionListener { _, _, _ ->
                navigateBrowserTo(text.toString())
                true
            }
        }

        val goBtn = TextView(this).apply {
            text = "Go"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(9))
            setPadding(dp(9), dp(7), dp(9), dp(7))
            setOnClickListener { navigateBrowserTo(browserUrlBar.text.toString()) }
        }

        val desktopToggleBtn = TextView(this).apply {
            var desktopMode = getSavedDesktopBrowserMode()
            text = if (desktopMode) "🖥" else "📱"
            textSize = 13f
            setPadding(dp(5), dp(5), dp(4), dp(5))
            setOnClickListener {
                desktopMode = !desktopMode
                saveDesktopBrowserMode(desktopMode)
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

        browserStarBtn = TextView(this).apply {
            text = "☆"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFD580"))
            setPadding(dp(5), dp(4), dp(5), dp(5))
            setOnClickListener { toggleCurrentPageBookmark() }
        }

        val shieldBtn = TextView(this).apply {
            fun syncLabel(t: TextView) {
                val on = getAdBlockEnabled()
                t.text = if (on) "🛡" else "🛡✕"
                t.setTextColor(Color.parseColor(if (on) "#84E6D0" else "#7D87A3"))
            }
            textSize = 13f
            setPadding(dp(4), dp(5), dp(4), dp(5))
            syncLabel(this)
            setOnClickListener {
                val next = !getAdBlockEnabled()
                saveAdBlockEnabled(next)
                syncLabel(this)
                Toast.makeText(
                    this@MainActivity,
                    if (next) "Ad & Tracker Shield ON (${adBlockedCountSession} blocked this session)" else "Ad & Tracker Shield OFF",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val fullScreenToggleBtn = TextView(this).apply {
            text = "⛶"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#9AF5E1"))
            setPadding(dp(4), dp(5), dp(4), dp(5))
            setOnClickListener {
                setBrowserImmersiveMode(true)
                Toast.makeText(this@MainActivity, "Full-Screen Browser ON · Tap ✕ Exit Fullscreen or Back", Toast.LENGTH_SHORT).show()
            }
        }

        browserMenuBtn = TextView(this).apply {
            text = "⋮"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF0F7"))
            background = roundedRect("#172034", dp(8), "#28FFFFFF")
            setPadding(dp(8), dp(3), dp(8), dp(4))
            setOnClickListener { showBrowserHubSheet() }
        }

        addressRow.addView(backBtn)
        addressRow.addView(fwdBtn)
        addressRow.addView(homeBtn)
        addressRow.addView(searchEnginePill)
        addressRow.addView(browserUrlBar)
        addressRow.addView(goBtn)
        addressRow.addView(browserStarBtn)
        addressRow.addView(desktopToggleBtn)
        addressRow.addView(shieldBtn)
        addressRow.addView(fullScreenToggleBtn)
        addressRow.addView(browserMenuBtn)
        root.addView(addressRow, addressLp)

        // 2. Quick-Launch Sites, Bookmarks, History & Account Data Strip
        val quickScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = if (getBrowserQuickBarVisible()) View.VISIBLE else View.GONE
            setPadding(dp(8), 0, dp(8), dp(4))
        }
        browserQuickStrip = quickScroll
        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "🏠 Start" to "kestrel://home",
            "⭐ Bookmarks" to "kestrel://bookmarks",
            "🕒 History" to "kestrel://history",
            "👤 Accounts" to "kestrel://accounts",
            "🔍 Google" to "https://www.google.com",
            "▶ YouTube" to "https://m.youtube.com",
            "📸 Instagram" to "https://www.instagram.com",
            "🎵 TikTok" to "https://www.tiktok.com",
            "𝕏 Twitter" to "https://x.com",
            "🏛 Archive.org" to "https://archive.org",
            "🦆 DuckDuckGo" to "https://duckduckgo.com",
            "🦁 Brave" to "https://search.brave.com"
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
                        "kestrel://bookmarks" -> showBrowserHubSheet(initialTab = 0)
                        "kestrel://history" -> showBrowserHubSheet(initialTab = 1)
                        "kestrel://accounts", "kestrel://sso" -> showBrowserHubSheet(initialTab = 2)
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
            // IMPORTANT: Keep default layer type (LAYER_TYPE_NONE) + smooth vertical nested touch handling
            // so upward & downward scrolling inside modern SPAs (Instagram, YouTube, X) NEVER locks up!
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)

            val initDesktop = getSavedDesktopBrowserMode()
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
                loadsImagesAutomatically = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = initDesktop
                loadWithOverviewMode = initDesktop
                // Do NOT enable setSupportMultipleWindows without routing WebViewTransport:
                // Instagram "Log in", "Continue with Facebook", and "Continue with Google" rely on
                // standard navigation / popups that silently die if onCreateWindow returns false!
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = if (initDesktop) StandaloneEngine.DESKTOP_UA else StandaloneEngine.MOBILE_UA
            }

            // Ensure parent containers NEVER hijack upward or downward swipe gestures inside WebView!
            setOnTouchListener { v, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                }
                false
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
                                target.startsWith("kestrel://bookmarks", true) -> showBrowserHubSheet(initialTab = 0)
                                target.startsWith("kestrel://history", true) -> showBrowserHubSheet(initialTab = 1)
                                target.startsWith("kestrel://sso", true) || target.startsWith("kestrel://accounts", true) ->
                                    showBrowserHubSheet(initialTab = 2)
                                target.startsWith("kestrel://login?", true) -> {
                                    val u = Uri.parse(target).getQueryParameter("u").orEmpty()
                                    if (u.isNotBlank()) showSocialAccountsSheet(u) else showSocialAccountsSheet()
                                }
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
                    // Block malicious ad-redirect navigations while allowing normal & OAuth/Instagram/Google/Facebook navigations!
                    if (getAdBlockEnabled() && request?.isForMainFrame == true && isBlockedAdOrTrackerUrl(target)) {
                        adBlockedCountSession++
                        return true
                    }
                    // Prevent instagram:// or intent:// deep-link bounce from kicking user out of WebView during login!
                    if (!target.startsWith("http://", true) && !target.startsWith("https://", true)) {
                        if (target.startsWith("intent://", true)) {
                            val fallback = Regex("""S\.browser_fallback_url=([^;]+)""").find(target)?.groupValues?.getOrNull(1)
                            if (!fallback.isNullOrBlank()) {
                                view?.loadUrl(Uri.decode(fallback))
                            }
                        }
                        return true
                    }
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    val safe = url.orEmpty()
                    val isHome = safe.startsWith("data:") || safe.startsWith("https://kestrel.local")
                    if (!isHome && safe.isNotBlank()) {
                        currentBrowserPageUrl = safe
                        detectedBrowserMedia.clear()
                    } else if (isHome) {
                        currentBrowserPageUrl = ""
                    }
                    runOnUiThread {
                        browserUrlBar.setText(if (isHome) "" else safe)
                        syncBookmarkStarIcon()
                        updateFloatingGrabberBadge()
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val safeUrl = url.orEmpty()
                    val isHome = safeUrl.startsWith("data:") || safeUrl.startsWith("https://kestrel.local")
                    if (!isHome && safeUrl.isNotBlank()) {
                        currentBrowserPageUrl = safeUrl
                    } else if (isHome) {
                        currentBrowserPageUrl = ""
                    }
                    currentBrowserPageTitle = view?.title.orEmpty()
                    if (!isHome && safeUrl.startsWith("http", true)) {
                        recordBrowserHistoryVisit(currentBrowserPageTitle, safeUrl)
                    }
                    // Debounced background cookie sync into Kestrel Unified Sign-In Vault
                    val now = System.currentTimeMillis()
                    if (!browserIncognitoMode && now - lastCookieSyncMs > 4000L) {
                        lastCookieSyncMs = now
                        CookieManager.getInstance().flush()
                        uiScope.launch(Dispatchers.IO) {
                            runCatching { StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity) }
                            runOnUiThread { updateHeaderEngineBadge(true) }
                        }
                    }
                    if (!isHome) {
                        if (getAdBlockEnabled()) injectCosmeticAdShieldScript(view)
                        injectIdmOverlayScript(view)
                    }
                    runOnUiThread {
                        if (isHome) browserUrlBar.setText("")
                        syncBookmarkStarIcon()
                        updateFloatingGrabberBadge()
                    }
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    val safe = url.orEmpty()
                    val isHome = safe.startsWith("data:") || safe.startsWith("https://kestrel.local")
                    if (!isHome && safe.isNotBlank() && safe != currentBrowserPageUrl) {
                        currentBrowserPageUrl = safe
                        detectedBrowserMedia.clear()
                        recordBrowserHistoryVisit(view?.title.orEmpty(), safe)
                        runOnUiThread {
                            browserUrlBar.setText(safe)
                            syncBookmarkStarIcon()
                            updateFloatingGrabberBadge()
                        }
                        if (getAdBlockEnabled()) injectCosmeticAdShieldScript(view)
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
                            adBlockedCountSession++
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
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) return
                    if (html5CustomView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    html5CustomView = view
                    html5CustomCallback = callback
                    browserHtml5VideoLayer.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    browserHtml5VideoLayer.visibility = View.VISIBLE
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        hide(WindowInsetsCompat.Type.systemBars())
                        systemBarsBehavior =
                            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    }
                }

                override fun onHideCustomView() {
                    exitHtml5VideoFullscreen()
                }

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

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    browserProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                    browserProgress.progress = newProgress
                    if (newProgress == 100) {
                        currentBrowserPageTitle = view?.title.orEmpty()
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

        // Floating Exit-Immersive Pill (only visible when True Full-Screen Browser Mode is active)
        browserExitImmersiveBtn = TextView(this).apply {
            text = "✕ Exit Fullscreen"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            visibility = View.GONE
            setTextColor(Color.parseColor("#EEF0F7"))
            background = roundedRect("#CC101624", dp(999), "#4D84E6D0")
            elevation = dp(8).toFloat()
            setPadding(dp(13), dp(8), dp(13), dp(8))
            setOnClickListener { setBrowserImmersiveMode(false) }
        }
        val exitImmersiveLp = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            marginStart = dp(14)
            bottomMargin = dp(14)
        }

        // Floating IDM Grabber Pill anchored at bottom-right of Browser
        grabberFloatingPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(999))
            elevation = dp(8).toFloat()
            setPadding(dp(15), dp(10), dp(15), dp(10))
            setOnClickListener { showGrabbedStreamsSheet() }
        }
        grabberFloatingText = TextView(this).apply {
            text = "⬇ Download Video"
            textSize = 12.5f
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
        webFrame.addView(browserExitImmersiveBtn, exitImmersiveLp)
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
        val statuses = StandaloneEngine.getDetailedAccountStatuses(this)
        val connectedCount = statuses.count { it.connected }
        val accountChipsHtml = statuses.joinToString("") { st ->
            val cls = if (st.connected) "acct ok" else "acct"
            val mark = if (st.connected) "✓" else "+"
            val targetLink = if (st.connected) st.homeUrl else "kestrel://login?u=${Uri.encode(st.loginUrl)}"
            val shortName = st.title.substringBefore(" ·").substringBefore(" &").substringBefore(" /")
            """<a class="$cls" href="$targetLink">${st.icon} $shortName <b>$mark</b></a>"""
        }
        val savedBmHtml = if (browserBookmarks.isEmpty()) {
            ""
        } else {
            val items = browserBookmarks.take(8).joinToString("") { bm ->
                val safeT = bm.title.take(18).replace("<", "&lt;").replace(">", "&gt;")
                val safeU = bm.url.replace("\"", "&quot;")
                """<a class="tile" href="$safeU"><span class="ico">⭐</span>$safeT</a>"""
            }
            """<div class="sec">Saved Bookmarks <a href="kestrel://bookmarks" style="float:right;color:#84E6D0;text-decoration:none">Manage ›</a></div><div class="grid">$items</div>"""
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
                html,body{overflow-y:auto;-webkit-overflow-scrolling:touch;overscroll-behavior-y:contain}
                body{background:radial-gradient(circle at 50% 0%,#132436 0%,#080B12 65%);color:#F4F7FF;min-height:100vh;padding:18px 16px 96px}
                .hero{text-align:center;margin:6px 0 14px}
                .title{font-size:23px;font-weight:800;letter-spacing:-.02em;background:linear-gradient(90deg,#9AF5E1,#65D6F2);-webkit-background-clip:text;-webkit-text-fill-color:transparent}
                .sub{font-size:11.5px;color:#8E9BB8;margin-top:3px}
                .sbox{background:#111726;border:1.5px solid rgba(132,230,208,.35);border-radius:18px;padding:12px;box-shadow:0 12px 30px rgba(0,0,0,.45)}
                .row{display:flex;gap:8px}
                input{flex:1;background:#080B14;border:1px solid rgba(255,255,255,.12);border-radius:12px;padding:11px 13px;color:#fff;font-size:14.5px;outline:none}
                input:focus{border-color:#84E6D0}
                button{background:linear-gradient(90deg,#9AF5E1,#4DC7E8);color:#051B17;border:0;border-radius:12px;padding:0 16px;font-weight:800;font-size:13.5px}
                .engs{display:flex;gap:6px;overflow-x:auto;margin-top:10px;padding-bottom:2px}
                .epill{padding:6px 11px;border-radius:999px;font-size:11.5px;font-weight:700;background:#172034;color:#A7B3CE;border:1px solid rgba(255,255,255,.08);white-space:nowrap}
                .epill.active{background:rgba(132,230,208,.18);color:#9AF5E1;border-color:#84E6D0}
                .vault{margin:13px 0;padding:11px 12px;border-radius:15px;background:rgba(17,23,38,.9);border:1px solid rgba(132,230,208,.28)}
                .vhdr{display:flex;justify-content:space-between;align-items:center;font-size:11.5px;font-weight:700;color:#9AF5E1;margin-bottom:8px}
                .vhdr a{color:#7CC4F5;text-decoration:none;font-size:11px}
                .accts{display:flex;gap:6px;overflow-x:auto;padding-bottom:2px}
                .acct{padding:5px 10px;border-radius:999px;font-size:11px;font-weight:600;background:#151D30;color:#9AA5C4;border:1px solid rgba(255,255,255,.1);text-decoration:none;white-space:nowrap}
                .acct.ok{background:rgba(132,230,208,.15);color:#9AF5E1;border-color:rgba(132,230,208,.45)}
                .qbar{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin-bottom:4px}
                .qbtn{padding:9px 6px;background:#12192B;border:1px solid rgba(255,255,255,.09);border-radius:12px;color:#D7E0F5;text-decoration:none;font-size:11.5px;font-weight:700;text-align:center}
                .sec{font-size:10.5px;font-weight:800;letter-spacing:.08em;color:#6E7A96;margin:15px 2px 8px;text-transform:uppercase}
                .grid{display:grid;grid-template-columns:repeat(4,1fr);gap:9px}
                .tile{display:flex;flex-direction:column;align-items:center;justify-content:center;gap:6px;padding:12px 6px;background:#111726;border:1px solid rgba(255,255,255,.08);border-radius:14px;color:#E6ECFA;text-decoration:none;font-size:11px;font-weight:600;text-align:center;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
                .ico{font-size:19px}
              </style>
            </head>
            <body>
              <div class="hero">
                <div class="title">Kestrel Browser</div>
                <div class="sub">AdShield+ · Bookmarks &amp; History · Account Vault · IDM Grabber</div>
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

              <div class="vault">
                <div class="vhdr">
                  <span>🔑 Connected Accounts ($connectedCount/${statuses.size})</span>
                  <a href="kestrel://accounts">Manage Data ›</a>
                </div>
                <div class="accts">$accountChipsHtml</div>
              </div>

              <div class="qbar">
                <a class="qbtn" href="kestrel://bookmarks">⭐ Bookmarks (${browserBookmarks.size})</a>
                <a class="qbtn" href="kestrel://history">🕒 History (${browserHistory.size})</a>
                <a class="qbtn" href="kestrel://accounts">👤 Account Data</a>
              </div>

              $savedBmHtml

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
        currentBrowserPageTitle = "Kestrel Browser"
        browserUrlBar.setText("")
        syncBookmarkStarIcon()
        updateFloatingGrabberBadge()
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

    // =========================================================================
    // Advanced Browser Hub: Bookmarks, History, Account Data & Cosmetic AdShield+
    // =========================================================================

    private fun syncBookmarkStarIcon() {
        if (!::browserStarBtn.isInitialized) return
        val cur = currentBrowserPageUrl.trim()
        val starred = cur.isNotEmpty() && browserBookmarks.any { it.url.equals(cur, ignoreCase = true) }
        browserStarBtn.text = if (starred) "★" else "☆"
        browserStarBtn.setTextColor(Color.parseColor(if (starred) "#FFD580" else "#A7ADC0"))
    }

    private fun toggleCurrentPageBookmark() {
        val url = currentBrowserPageUrl.trim()
        if (url.isEmpty() || url.startsWith("https://kestrel.local")) {
            showBrowserHubSheet(initialTab = 0)
            return
        }
        val existingIdx = browserBookmarks.indexOfFirst { it.url.equals(url, ignoreCase = true) }
        if (existingIdx >= 0) {
            browserBookmarks.removeAt(existingIdx)
            saveBrowserBookmarks()
            syncBookmarkStarIcon()
            Toast.makeText(this, "Removed from Bookmarks", Toast.LENGTH_SHORT).show()
        } else {
            val title = currentBrowserPageTitle.trim().ifBlank { StandaloneEngine.guessTitleFromUrl(url) }
            browserBookmarks.add(0, BookmarkEntry(title = title, url = url))
            saveBrowserBookmarks()
            syncBookmarkStarIcon()
            Toast.makeText(this, "⭐ Saved to Bookmarks: $title", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveBrowserBookmarks() {
        runCatching {
            val arr = JSONArray()
            browserBookmarks.take(200).forEach { b ->
                arr.put(JSONObject().apply {
                    put("title", b.title)
                    put("url", b.url)
                    put("addedAt", b.addedAt)
                })
            }
            File(filesDir, "kestrel_browser_bookmarks.json").writeText(arr.toString())
        }
    }

    private fun loadBrowserBookmarks() {
        browserBookmarks.clear()
        val f = File(filesDir, "kestrel_browser_bookmarks.json")
        if (!f.exists()) {
            // Seed helpful default bookmarks on first run
            browserBookmarks.addAll(
                listOf(
                    BookmarkEntry("YouTube", "https://m.youtube.com"),
                    BookmarkEntry("Instagram", "https://www.instagram.com"),
                    BookmarkEntry("Internet Archive", "https://archive.org"),
                    BookmarkEntry("GitHub", "https://github.com")
                )
            )
            saveBrowserBookmarks()
            return
        }
        runCatching {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("url")
                if (u.isNotBlank()) {
                    browserBookmarks.add(
                        BookmarkEntry(
                            title = o.optString("title", u),
                            url = u,
                            addedAt = o.optLong("addedAt", System.currentTimeMillis())
                        )
                    )
                }
            }
        }
    }

    private fun recordBrowserHistoryVisit(rawTitle: String, rawUrl: String) {
        if (browserIncognitoMode) return
        val u = rawUrl.trim()
        if (u.isEmpty() || u.startsWith("data:") || u.startsWith("https://kestrel.local")) return
        val cleanTitle = rawTitle.trim().ifBlank { StandaloneEngine.guessTitleFromUrl(u) }
        browserHistory.removeAll { it.url.equals(u, ignoreCase = true) }
        browserHistory.add(0, HistoryEntry(title = cleanTitle, url = u, visitedAt = System.currentTimeMillis()))
        while (browserHistory.size > 250) {
            browserHistory.removeAt(browserHistory.lastIndex)
        }
        uiScope.launch(Dispatchers.IO) { saveBrowserHistory() }
    }

    private fun saveBrowserHistory() {
        runCatching {
            val arr = JSONArray()
            browserHistory.take(250).forEach { h ->
                arr.put(JSONObject().apply {
                    put("title", h.title)
                    put("url", h.url)
                    put("visitedAt", h.visitedAt)
                })
            }
            File(filesDir, "kestrel_browser_history.json").writeText(arr.toString())
        }
    }

    private fun loadBrowserHistory() {
        browserHistory.clear()
        val f = File(filesDir, "kestrel_browser_history.json")
        if (!f.exists()) return
        runCatching {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("url")
                if (u.isNotBlank()) {
                    browserHistory.add(
                        HistoryEntry(
                            title = o.optString("title", u),
                            url = u,
                            visitedAt = o.optLong("visitedAt", System.currentTimeMillis())
                        )
                    )
                }
            }
        }
    }

    /**
     * Multi-layer DOM Cosmetic Ad, Sponsored Banner & Clickjacking Overlay Blocker!
     * Runs alongside network-level blocking without touching OAuth / Instagram / Google login forms.
     */
    private fun injectCosmeticAdShieldScript(view: WebView?) {
        if (view == null) return
        val js = """
            (function() {
              if (window.__kestrelAdShieldInstalled) return;
              window.__kestrelAdShieldInstalled = true;
              try {
                var style = document.createElement('style');
                style.id = 'kestrel-adshield-css';
                style.textContent = [
                  'ins.adsbygoogle, [id^="div-gpt-ad"], [id^="google_ads_iframe"], iframe[src*="doubleclick.net"],',
                  'iframe[src*="googlesyndication"], iframe[src*="adnxs.com"], iframe[src*="exoclick"],',
                  'iframe[src*="popads"], iframe[src*="adsterra"], [class*="taboola"], [id*="taboola"],',
                  '[class*="outbrain"], [id*="outbrain"], [class*="mgid"], a[href*="popads.net"],',
                  'a[href*="propellerads"], ytm-promoted-sparkles-web-renderer, ytm-companion-ad-renderer,',
                  'ytd-ad-slot-renderer, ytd-in-feed-ad-layout-renderer, .ytp-ad-overlay-container,',
                  '.ad-showing .video-ads { display: none !important; visibility: hidden !important; height: 0 !important; pointer-events: none !important; }'
                ].join(' ');
                (document.head || document.documentElement).appendChild(style);

                // Auto-skip YouTube video pre-roll ads & mute ad playback
                setInterval(function() {
                  var skipBtn = document.querySelector('.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button');
                  if (skipBtn) { try { skipBtn.click(); } catch(_){} }
                  var player = document.querySelector('#movie_player.ad-showing video, .ad-showing video');
                  if (player && isFinite(player.duration) && player.duration > 0 && player.duration < 120) {
                    player.muted = true;
                    player.currentTime = player.duration;
                  }
                  // Remove transparent full-screen clickjacking popunder divs placed over video players
                  var overlays = document.querySelectorAll('div[style*="z-index: 2147483647"], div[style*="z-index:2147483647"]');
                  for (var i = 0; i < overlays.length; i++) {
                    var el = overlays[i];
                    if (el.innerText !== '⬇ Download Video' && el.offsetWidth >= window.innerWidth * 0.85 && el.offsetHeight >= window.innerHeight * 0.75) {
                      var bg = window.getComputedStyle(el).backgroundColor || '';
                      if (bg === 'rgba(0, 0, 0, 0)' || bg === 'transparent') {
                        el.remove();
                      }
                    }
                  }
                }, 900);
              } catch (_) {}
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    /**
     * Unified Browser Hub Sheet (`⋮` menu):
     * Tab 0 = ⭐ Bookmarks
     * Tab 1 = 🕒 History
     * Tab 2 = 👤 Account Data & Sign-In Vault (Instagram, Google/YouTube, Facebook, X, TikTok, Reddit, GitHub)
     * Tab 3 = 🛠 Browser Tools (Find in Page, Copy/Share Link, Scan Page Links, Incognito Mode, Export Cookies, Clear Data)
     */
    private fun showBrowserHubSheet(initialTab: Int = 0) {
        val sheet = BottomSheetDialog(this)

        val stickyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(16), dp(8))
            background = roundedRect("#141A2B", 0)
        }
        val hdrRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "🌐 Kestrel Browser Hub"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        })
        titleCol.addView(TextView(this).apply {
            val incogLbl = if (browserIncognitoMode) " · 🕶 Incognito ON" else ""
            text = "🛡 $adBlockedCountSession ads/trackers blocked$incogLbl"
            textSize = 11.5f
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(0, dp(2), 0, 0)
        })
        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#C7D0E8"))
            background = roundedRect("#1D253B", dp(999), "#28FFFFFF")
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { sheet.dismiss() }
        }
        hdrRow.addView(titleCol)
        hdrRow.addView(closeBtn)
        stickyHeader.addView(hdrRow)

        val tabStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedRect("#0E1322", dp(12), "#1FFFFFFF")
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        val tabLabels = listOf("⭐ Bookmarks", "🕒 History", "👤 Accounts", "🛠 Tools")
        val tabViews = mutableListOf<TextView>()
        val bodyCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(26))
        }

        fun renderHubTab(idx: Int) {
            tabViews.forEachIndexed { i, tv -> styleNavTab(tv, i == idx) }
            bodyCol.removeAllViews()
            when (idx) {
                0 -> { // BOOKMARKS
                    val curUrl = currentBrowserPageUrl.trim()
                    if (curUrl.isNotEmpty() && !curUrl.startsWith("https://kestrel.local")) {
                        val isStarred = browserBookmarks.any { it.url.equals(curUrl, ignoreCase = true) }
                        bodyCol.addView(Button(this).apply {
                            text = if (isStarred) "★ Remove Current Page Bookmark" else "☆ Bookmark Current Page"
                            isAllCaps = false
                            textSize = 12.5f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(Color.parseColor("#061C18"))
                            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(12))
                            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
                            setOnClickListener {
                                toggleCurrentPageBookmark()
                                renderHubTab(0)
                            }
                        })
                    }
                    if (browserBookmarks.isEmpty()) {
                        bodyCol.addView(TextView(this).apply {
                            text = "No bookmarks yet. Tap ☆ in the address bar on any site to save it here!"
                            textSize = 12.5f
                            setTextColor(Color.parseColor("#8A94B0"))
                            setPadding(dp(6), dp(24), dp(6), dp(24))
                        })
                    } else {
                        browserBookmarks.forEach { bm ->
                            val row = LinearLayout(this).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                background = roundedRect("#111728", dp(13), "#22FFFFFF")
                                setPadding(dp(13), dp(10), dp(10), dp(10))
                                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                                setOnClickListener {
                                    sheet.dismiss()
                                    switchTab(Tab.BROWSER)
                                    navigateBrowserTo(bm.url)
                                }
                            }
                            val info = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
                            }
                            info.addView(TextView(this).apply {
                                text = "⭐ ${bm.title}"
                                textSize = 13f
                                typeface = Typeface.DEFAULT_BOLD
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setTextColor(Color.parseColor("#F4F7FF"))
                            })
                            info.addView(TextView(this).apply {
                                text = bm.url
                                textSize = 11f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.MIDDLE
                                setTextColor(Color.parseColor("#7D87A3"))
                            })
                            row.addView(info)
                            row.addView(smallActionBtn("Del", "#F88BA0") {
                                browserBookmarks.remove(bm)
                                saveBrowserBookmarks()
                                syncBookmarkStarIcon()
                                renderHubTab(0)
                            })
                            bodyCol.addView(row)
                        }
                    }
                }
                1 -> { // HISTORY
                    if (browserHistory.isNotEmpty()) {
                        val clearHistBtn = Button(this).apply {
                            text = "🗑 Clear All Browsing History (${browserHistory.size})"
                            isAllCaps = false
                            textSize = 12f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(Color.parseColor("#F88BA0"))
                            background = roundedRect("#241520", dp(11), "#4DF88BA0")
                            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
                            setOnClickListener {
                                browserHistory.clear()
                                saveBrowserHistory()
                                if (::browserWebView.isInitialized) browserWebView.clearHistory()
                                Toast.makeText(this@MainActivity, "Cleared browsing history", Toast.LENGTH_SHORT).show()
                                renderHubTab(1)
                            }
                        }
                        bodyCol.addView(clearHistBtn)
                    }
                    if (browserHistory.isEmpty()) {
                        bodyCol.addView(TextView(this).apply {
                            text = if (browserIncognitoMode) "🕶 Incognito Mode is active — history is not recorded." else "Your browsing history is empty."
                            textSize = 12.5f
                            setTextColor(Color.parseColor("#8A94B0"))
                            setPadding(dp(6), dp(24), dp(6), dp(24))
                        })
                    } else {
                        val sdf = java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US)
                        browserHistory.take(80).forEach { h ->
                            val row = LinearLayout(this).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                background = roundedRect("#111728", dp(13), "#1FFFFFFF")
                                setPadding(dp(13), dp(10), dp(10), dp(10))
                                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(7) }
                                setOnClickListener {
                                    sheet.dismiss()
                                    switchTab(Tab.BROWSER)
                                    navigateBrowserTo(h.url)
                                }
                            }
                            val info = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
                            }
                            info.addView(TextView(this).apply {
                                text = h.title
                                textSize = 12.5f
                                typeface = Typeface.DEFAULT_BOLD
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setTextColor(Color.parseColor("#EEF0F7"))
                            })
                            info.addView(TextView(this).apply {
                                text = "${sdf.format(java.util.Date(h.visitedAt))}  ·  ${h.url}"
                                textSize = 10.5f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setTextColor(Color.parseColor("#7D87A3"))
                            })
                            row.addView(info)
                            row.addView(smallActionBtn("✕", "#8A94B0") {
                                browserHistory.remove(h)
                                saveBrowserHistory()
                                renderHubTab(1)
                            })
                            bodyCol.addView(row)
                        }
                    }
                }
                2 -> { // ACCOUNT DATA & SIGN-IN VAULT
                    bodyCol.addView(TextView(this).apply {
                        text = "How Kestrel Unified Sign-In Works:\n" +
                            "• Signing into Google automatically logs you into YouTube, Google Drive & enables 1-tap 'Continue with Google' on X, TikTok & Reddit.\n" +
                            "• Meta (Instagram / Threads / Facebook) uses separate security cookies — tap Connect next to Instagram below once, and Kestrel keeps you logged in across both Browser & Reels/Story downloads!"
                        textSize = 11.5f
                        setLineSpacing(dp(2).toFloat(), 1f)
                        setTextColor(Color.parseColor("#9AA5C4"))
                        background = roundedRect("#0E1525", dp(13), "#2884E6D0")
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
                    })

                    val statuses = StandaloneEngine.getDetailedAccountStatuses(this)
                    statuses.forEach { st ->
                        val card = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            background = roundedRect("#111728", dp(14), if (st.connected) "#3884E6D0" else "#20FFFFFF")
                            setPadding(dp(13), dp(11), dp(13), dp(11))
                            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                        }
                        val top = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        top.addView(TextView(this).apply {
                            text = "${st.icon}  ${st.title}"
                            textSize = 13.5f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(Color.parseColor("#F4F7FF"))
                            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                        })
                        top.addView(TextView(this).apply {
                            text = if (st.connected) "🟢 Signed In" else "⚪ Not Signed In"
                            textSize = 11f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(Color.parseColor(if (st.connected) "#9AF5E1" else "#8A94B0"))
                        })
                        card.addView(top)
                        card.addView(TextView(this).apply {
                            text = st.detail
                            textSize = 11f
                            setTextColor(Color.parseColor("#8A94B0"))
                            setPadding(0, dp(4), 0, dp(8))
                        })
                        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                        btnRow.addView(smallActionBtn(if (st.connected) "Open ${st.title.substringBefore(' ')}" else "🔑 Sign In", "#9AF5E1") {
                            sheet.dismiss()
                            if (st.connected) {
                                switchTab(Tab.BROWSER)
                                navigateBrowserTo(st.homeUrl)
                            } else {
                                showSocialAccountsSheet(st.loginUrl)
                            }
                        })
                        if (st.connected) {
                            btnRow.addView(smallActionBtn("Sign Out", "#F88BA0") {
                                StandaloneEngine.clearDomainCookies(this@MainActivity, st.domain, st.targetUrls)
                                updateHeaderEngineBadge(true)
                                Toast.makeText(this@MainActivity, "Signed out of ${st.title}", Toast.LENGTH_SHORT).show()
                                renderHubTab(2)
                            })
                        }
                        card.addView(btnRow)
                        bodyCol.addView(card)
                    }

                    // Import / Export Cookies Row
                    val ioRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
                    }
                    val importBtn = Button(this).apply {
                        text = "📥 Import cookies.txt"
                        isAllCaps = false
                        textSize = 12f
                        setTextColor(Color.parseColor("#EEF0F7"))
                        background = roundedRect("#1B2338", dp(11), "#28FFFFFF")
                        setOnClickListener {
                            sheet.dismiss()
                            pickCookiesLauncher.launch("*/*")
                        }
                    }
                    val exportBtn = Button(this).apply {
                        text = "📤 Export cookies.txt"
                        isAllCaps = false
                        textSize = 12f
                        setTextColor(Color.parseColor("#84E6D0"))
                        background = roundedRect("#13252B", dp(11), "#3384E6D0")
                        setOnClickListener {
                            val count = StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity)
                            val outFile = File(getSavedDownloadDir(), "kestrel_exported_cookies.txt")
                            runCatching {
                                outFile.parentFile?.mkdirs()
                                StandaloneEngine.cookiesFile(this@MainActivity).copyTo(outFile, overwrite = true)
                                Toast.makeText(this@MainActivity, "Exported $count cookies to ${outFile.absolutePath}", Toast.LENGTH_LONG).show()
                            }.onFailure {
                                Toast.makeText(this@MainActivity, "No cookies to export yet", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    ioRow.addView(importBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                    ioRow.addView(exportBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    bodyCol.addView(ioRow)
                }
                3 -> { // BROWSER TOOLS
                    // Find in Page bar
                    bodyCol.addView(fieldLabel("Find Text on Current Webpage"))
                    val findRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
                    }
                    val findInput = styledInput("", "Type word to highlight on page…").apply { setSingleLine(true) }
                    val findBtn = Button(this).apply {
                        text = "Find"
                        isAllCaps = false
                        textSize = 12.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.parseColor("#061C18"))
                        background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(11))
                        setOnClickListener {
                            val q = findInput.text.toString().trim()
                            if (q.isNotEmpty() && ::browserWebView.isInitialized) {
                                browserWebView.findAllAsync(q)
                                Toast.makeText(this@MainActivity, "Highlighting '$q' on page", Toast.LENGTH_SHORT).show()
                                sheet.dismiss()
                            }
                        }
                    }
                    findRow.addView(findInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                    findRow.addView(findBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    bodyCol.addView(findRow)

                    bodyCol.addView(buildSettingsToggleRow(
                        "🕶 Incognito / Private Browsing",
                        "Pause browsing history & automatic cookie-vault saving during this session",
                        browserIncognitoMode
                    ) {
                        browserIncognitoMode = it
                        Toast.makeText(this, if (it) "Incognito Mode ON" else "Incognito Mode OFF", Toast.LENGTH_SHORT).show()
                    })

                    val actions = listOf<Pair<String, () -> Unit>>(
                        "↻ Reload Current Page" to {
                            sheet.dismiss()
                            if (currentBrowserPageUrl.isBlank()) loadBrowserHomeStartPage() else browserWebView.reload()
                        },
                        "⬆ Scroll Page Back to Top" to {
                            sheet.dismiss()
                            browserWebView.scrollTo(0, 0)
                            browserWebView.evaluateJavascript("window.scrollTo({top:0,behavior:'smooth'});", null)
                        },
                        "🔗 Copy & Share Current Page URL" to {
                            val u = currentBrowserPageUrl.ifBlank { browserUrlBar.text.toString() }
                            if (u.isNotBlank()) {
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("URL", u))
                                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, u)
                                }, "Share Link"))
                            }
                            sheet.dismiss()
                        },
                        "🧲 Scan Page for All Magnet / File / Mirror Links" to {
                            sheet.dismiss()
                            scanWebpageForDownloadLinks()
                        },
                        "⬇ Grab Video / Audio from Current Page" to {
                            sheet.dismiss()
                            showGrabbedStreamsSheet()
                        },
                        "🧹 Clear WebView Cache (Keep Logins)" to {
                            browserWebView.clearCache(true)
                            Toast.makeText(this, "Cleared Browser image & script cache (logins preserved)!", Toast.LENGTH_SHORT).show()
                            sheet.dismiss()
                        },
                        "⚙ Open Full Kestrel App Settings" to {
                            sheet.dismiss()
                            showRichSettingsSheet()
                        }
                    )
                    actions.forEach { (lbl, act) ->
                        bodyCol.addView(Button(this).apply {
                            text = lbl
                            isAllCaps = false
                            gravity = Gravity.START or Gravity.CENTER_VERTICAL
                            textSize = 12.5f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(Color.parseColor("#EEF0F7"))
                            background = roundedRect("#12192B", dp(12), "#22FFFFFF")
                            setPadding(dp(14), dp(11), dp(14), dp(11))
                            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                            setOnClickListener { act() }
                        })
                    }
                }
            }
        }

        tabLabels.forEachIndexed { idx, lbl ->
            val tv = createNavTab(lbl) { renderHubTab(idx) }.apply { textSize = 11.5f }
            tabViews.add(tv)
            tabStrip.addView(tv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        stickyHeader.addView(tabStrip)
        renderHubTab(initialTab.coerceIn(0, 3))

        attachScrollableSheet(sheet, bodyCol, stickyHeader = stickyHeader)
        sheet.show()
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
        if (!::grabberFloatingText.isInitialized || !::grabberFloatingPill.isInitialized) return
        val onRealWebpage = currentBrowserPageUrl.isNotBlank() && !currentBrowserPageUrl.startsWith("https://kestrel.local")
        grabberFloatingPill.visibility = if (onRealWebpage) View.VISIBLE else View.GONE
        val count = detectedBrowserMedia.size
        grabberFloatingText.text = if (count > 0) {
            "⬇ Download Video ($count)"
        } else {
            "⬇ Download Video"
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

        attachScrollableSheet(sheet, root)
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

        attachScrollableSheet(sheet, root)
        sheet.show()
    }

    // =========================================================================
    // Dedicated PC / LAN Server Hub Tab (Server Link + Health Check + Full-Screen Remote UI)
    // =========================================================================

    private fun buildPcLanHubPanel(): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val scroll = NestedScrollView(this).apply {
            isFillViewport = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#141B2E", "#0C111E", dp(22), "#3384E6D0")
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }

        card.addView(TextView(this).apply {
            text = "💻 Kestrel PC / LAN Remote Server"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        })
        card.addView(TextView(this).apply {
            text = "Control Kestrel running on your Windows / macOS / Linux PC over Wi-Fi LAN, or run locally via Termux."
            textSize = 12f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(0, dp(4), 0, dp(14))
        })

        card.addView(fieldLabel("PC / LAN Server Link (URL)"))
        pcServerInput = styledInput(getSavedServerUrl(), "http://192.168.1.100:8777").apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        card.addView(pcServerInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        // Quick LAN Preset Chips
        val presetsScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
        }
        val presetsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "🏠 Local (127.0.0.1:8777)" to "http://127.0.0.1:8777",
            "📶 192.168.1.x:8777" to "http://192.168.1.100:8777",
            "📶 192.168.0.x:8777" to "http://192.168.0.100:8777",
            "📱 Hotspot (192.168.43.x)" to "http://192.168.43.1:8777"
        ).forEach { (lbl, presetUrl) ->
            presetsRow.addView(
                TextView(this).apply {
                    text = lbl
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#84E6D0"))
                    background = roundedRect("#12222B", dp(999), "#3384E6D0")
                    setPadding(dp(11), dp(6), dp(11), dp(6))
                    layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
                    setOnClickListener {
                        pcServerInput.setText(presetUrl)
                        pcServerInput.setSelection(presetUrl.length)
                    }
                }
            )
        }
        presetsScroll.addView(presetsRow)
        card.addView(presetsScroll)

        pcStatusTv = TextView(this).apply {
            text = "Status: Enter your PC's IP:8777 above to test or launch remote UI"
            textSize = 12f
            setTextColor(Color.parseColor("#9AA5C4"))
            background = roundedRect("#0B0F1A", dp(12), "#1FFFFFFF")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        card.addView(pcStatusTv)

        val actRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val testBtn = Button(this).apply {
            text = "🔍 Test Ping"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#7CC4F5"))
            background = roundedRect("#132036", dp(13), "#4D7CC4F5")
            setOnClickListener {
                val raw = normalizeServerUrl(pcServerInput.text.toString())
                pcServerInput.setText(raw)
                saveServerUrl(raw)
                pcStatusTv.text = "⏳ Pinging $raw/api/health …"
                pcStatusTv.setTextColor(Color.parseColor("#FFD580"))
                uiScope.launch {
                    val res = withContext(Dispatchers.IO) {
                        runCatching {
                            val t0 = System.currentTimeMillis()
                            val conn = (URL("$raw/api/health").openConnection() as HttpURLConnection).apply {
                                connectTimeout = 3500
                                readTimeout = 3500
                                setRequestProperty("x-kestrel", "1")
                            }
                            val code = conn.responseCode
                            val body = conn.inputStream.bufferedReader().use { it.readText() }
                            conn.disconnect()
                            Triple(code, System.currentTimeMillis() - t0, body)
                        }.getOrNull()
                    }
                    if (res != null && res.first in 200..299) {
                        val o = runCatching { JSONObject(res.third) }.getOrNull()
                        val ver = o?.optString("yt_dlp", "").orEmpty()
                        val dir = o?.optString("download_dir", "").orEmpty()
                        pcStatusTv.text = "🟢 Online (${res.second} ms) · yt-dlp $ver\n📁 PC Folder: $dir"
                        pcStatusTv.setTextColor(Color.parseColor("#9AF5E1"))
                    } else {
                        pcStatusTv.text = "🔴 Could not reach $raw — verify Kestrel is running on PC with --remote"
                        pcStatusTv.setTextColor(Color.parseColor("#F88BA0"))
                    }
                }
            }
        }
        val connectBtn = Button(this).apply {
            text = "🚀 Connect & Open Full-Screen"
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(13))
            setOnClickListener {
                val raw = normalizeServerUrl(pcServerInput.text.toString())
                pcServerInput.setText(raw)
                saveServerUrl(raw)
                standaloneView.visibility = View.GONE
                remoteContainer.visibility = View.VISIBLE
                webView.loadUrl(raw)
            }
        }
        actRow.addView(testBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        actRow.addView(connectBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.65f))
        card.addView(actRow)
        col.addView(card)

        // Quick PC Setup Guide Card
        val guideCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect("#101624", dp(18), "#1FFFFFFF")
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        guideCard.addView(TextView(this).apply {
            text = "⚡ How to Start Kestrel LAN Server on Your PC"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF0F7"))
        })
        val cmdStr = "kestrel --host 0.0.0.0 --port 8777 --remote"
        guideCard.addView(TextView(this).apply {
            text = "1. On your PC (same Wi-Fi), run:\n   $cmdStr\n2. Enter http://<YOUR-PC-IP>:8777 above and tap Connect!\n(Tap this box to copy the command)"
            textSize = 11.5f
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(0, dp(6), 0, 0)
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Kestrel PC Command", cmdStr))
                Toast.makeText(this@MainActivity, "Copied PC command to clipboard!", Toast.LENGTH_SHORT).show()
            }
        })
        col.addView(guideCard)

        scroll.addView(col)
        outer.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        return outer
    }

    private fun normalizeServerUrl(raw: String): String {
        val t = raw.trim().trimEnd('/')
        if (t.isEmpty()) return DEFAULT_URL
        return if (t.startsWith("http://", true) || t.startsWith("https://", true)) t else "http://$t"
    }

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
                            "Could not reach PC Server — returning to PC / LAN setup",
                            Toast.LENGTH_LONG
                        ).show()
                        remoteContainer.visibility = View.GONE
                        standaloneView.visibility = View.VISIBLE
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

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(6).toFloat()
        }
        val backPill = Button(this).apply {
            text = "← PC Settings"
            isAllCaps = false
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF0F7"))
            background = roundedRect("#172034", dp(999), "#38FFFFFF")
            setPadding(dp(13), dp(6), dp(13), dp(6))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) }
            setOnClickListener {
                remoteContainer.visibility = View.GONE
                standaloneView.visibility = View.VISIBLE
            }
        }
        val queuePill = Button(this).apply {
            text = "Phone Queue"
            isAllCaps = false
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(999))
            setPadding(dp(13), dp(6), dp(13), dp(6))
            setOnClickListener { switchTab(Tab.DOWNLOADS) }
        }
        bar.addView(backPill)
        bar.addView(queuePill)
        val pillLp = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            marginStart = dp(14)
            bottomMargin = dp(14)
        }

        frame.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frame.addView(bar, pillLp)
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
        if (active.isEmpty() || currentTab == Tab.BROWSER) {
            liveMeterBar.visibility = View.GONE
            return
        }
        liveMeterBar.visibility = View.VISIBLE
        val sumSpeed = active.sumOf { it.speedBytesPerSec }
        val sumDone = active.sumOf { it.downloadedBytes }
        val sumTotal = active.sumOf { it.totalBytes }
        val avgPct = if (active.all { it.totalBytes > 0L } && sumTotal > 0L) {
            ((sumDone * 100.0) / sumTotal).toFloat().coerceIn(0f, 99.9f)
        } else {
            active.map { it.progress.coerceIn(0f, 100f) }.average().toFloat()
        }
        val pctPart = "${"%.1f".format(avgPct)}%"

        liveMeterSpeedTv.text = if (sumSpeed > 0L) {
            "⬇ ${StandaloneEngine.formatBytes(sumSpeed)}/s  ·  $pctPart"
        } else if (active.any { it.state == DownloadState.MERGING }) {
            "⚡ Merging FFmpeg…  ·  99.5%"
        } else {
            "⬇ Connecting…  ·  $pctPart"
        }

        val sizePart = when {
            sumTotal > 0L && sumDone > 0L -> "${StandaloneEngine.formatBytes(sumDone)} / ${StandaloneEngine.formatBytes(sumTotal)}"
            sumDone > 0L -> "${StandaloneEngine.formatBytes(sumDone)} Downloaded"
            else -> "Preparing streams…"
        }
        liveMeterTotalsTv.text = "${active.size} active  ·  $sizePart"
    }

    private fun syncForegroundNotification() {
        DownloadQueueManager.syncForegroundNotification(this)
    }

    private fun formatEta(sec: Long): String {
        if (sec < 60L) return "${sec}s"
        val m = sec / 60L
        val s = sec % 60L
        if (m < 60L) return "${m}m ${s}s"
        return "${m / 60L}h ${m % 60L}m"
    }

    private fun checkClipboardForLinkBanner() {
        if (!getClipboardDetectEnabled() || !::clipboardBanner.isInitialized || currentTab == Tab.BROWSER) return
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
                if (thumbCache.size >= 40) thumbCache.clear()
                thumbCache[url] = bmp
                imageView.setImageBitmap(bmp)
                if (showWhenLoaded) imageView.visibility = View.VISIBLE
            }
        }
    }

    private fun isBlockedAdOrTrackerUrl(rawUrl: String): Boolean {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        // NEVER block OAuth / Identity / Login CDN hosts (Google, Instagram, Facebook, X, TikTok, Reddit, GitHub)!
        if (OAUTH_SAFE_DOMAINS.any { host == it || host.endsWith(".$it") }) {
            val lowerPath = uri.path?.lowercase().orEmpty()
            // Only block YouTube's dedicated ad-ping endpoints while keeping YouTube playback & auth intact
            if ((host.endsWith("youtube.com") || host.endsWith("googlevideo.com")) &&
                (lowerPath.startsWith("/api/stats/ads") || lowerPath.startsWith("/pagead/") || lowerPath.contains("/ptracking"))
            ) {
                return true
            }
            return false
        }
        if (AD_BLOCK_DOMAINS.any { host == it || host.endsWith(".$it") }) return true
        val lower = rawUrl.lowercase()
        return AD_URL_PATTERNS.any { lower.contains(it) }
    }

    private fun persistTasks() {
        DownloadQueueManager.persistTasks(this)
    }

    private fun getAdBlockEnabled(): Boolean = prefs().getBoolean(KEY_ADBLOCK, true)
    private fun saveAdBlockEnabled(enabled: Boolean) = prefs().edit().putBoolean(KEY_ADBLOCK, enabled).apply()

    private fun getSavedSearchEngine(): String = prefs().getString(KEY_SEARCH_ENGINE, "google") ?: "google"
    private fun saveSearchEngine(engine: String) = prefs().edit().putString(KEY_SEARCH_ENGINE, engine).apply()

    private fun getSavedDesktopBrowserMode(): Boolean = prefs().getBoolean(KEY_BROWSER_DESKTOP, false)
    private fun saveDesktopBrowserMode(on: Boolean) = prefs().edit().putBoolean(KEY_BROWSER_DESKTOP, on).apply()

    private fun getBrowserQuickBarVisible(): Boolean = prefs().getBoolean(KEY_BROWSER_QUICKBAR, true)
    private fun saveBrowserQuickBarVisible(on: Boolean) = prefs().edit().putBoolean(KEY_BROWSER_QUICKBAR, on).apply()

    private fun getSavedAudioFormat(): String = prefs().getString(KEY_AUDIO_FORMAT, "mp3") ?: "mp3"
    private fun saveAudioFormat(fmt: String) = prefs().edit().putString(KEY_AUDIO_FORMAT, fmt).apply()

    private fun getSavedMaxConcurrent(): Int = prefs().getInt(KEY_MAX_CONCURRENT, 3).coerceIn(1, 6)
    private fun saveMaxConcurrent(n: Int) = prefs().edit().putInt(KEY_MAX_CONCURRENT, n.coerceIn(1, 6)).apply()

    private fun getWifiOnlyEnabled(): Boolean = prefs().getBoolean(KEY_WIFI_ONLY, false)
    private fun saveWifiOnlyEnabled(on: Boolean) = prefs().edit().putBoolean(KEY_WIFI_ONLY, on).apply()

    private fun getClipboardDetectEnabled(): Boolean = prefs().getBoolean(KEY_CLIPBOARD_DETECT, true)
    private fun saveClipboardDetectEnabled(on: Boolean) = prefs().edit().putBoolean(KEY_CLIPBOARD_DETECT, on).apply()

    private fun getAutoEmbedSubs(): Boolean = prefs().getBoolean(KEY_AUTO_EMBED_SUBS, false)
    private fun saveAutoEmbedSubs(on: Boolean) = prefs().edit().putBoolean(KEY_AUTO_EMBED_SUBS, on).apply()

    private fun getEmbedMetadataEnabled(): Boolean = prefs().getBoolean(KEY_EMBED_METADATA, true)
    private fun saveEmbedMetadataEnabled(on: Boolean) = prefs().edit().putBoolean(KEY_EMBED_METADATA, on).apply()

    private fun getSponsorBlockEnabled(): Boolean = prefs().getBoolean(KEY_SPONSORBLOCK, false)
    private fun saveSponsorBlockEnabled(on: Boolean) = prefs().edit().putBoolean(KEY_SPONSORBLOCK, on).apply()

    private fun getSavedBtMaxPeers(): Int = prefs().getInt(KEY_BT_MAX_PEERS, 120).coerceIn(20, 400)
    private fun saveBtMaxPeers(n: Int) = prefs().edit().putInt(KEY_BT_MAX_PEERS, n.coerceIn(20, 400)).apply()

    private fun getSavedBtSeedMinutes(): Int = prefs().getInt(KEY_BT_SEED_MINUTES, 0).coerceIn(0, 1440)
    private fun saveBtSeedMinutes(n: Int) = prefs().edit().putInt(KEY_BT_SEED_MINUTES, n.coerceIn(0, 1440)).apply()

    private fun getSavedRetriesCount(): Int = prefs().getInt(KEY_RETRIES_COUNT, 10).coerceIn(1, 30)
    private fun saveRetriesCount(n: Int) = prefs().edit().putInt(KEY_RETRIES_COUNT, n.coerceIn(1, 30)).apply()

    private fun getSavedSocketTimeoutSec(): Int = prefs().getInt(KEY_SOCKET_TIMEOUT, 20).coerceIn(5, 60)

    private fun getSavedProxyUrl(): String = prefs().getString(KEY_PROXY_URL, "") ?: ""
    private fun saveProxyUrl(url: String) = prefs().edit().putString(KEY_PROXY_URL, url).apply()

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun getSavedDownloadDir(): String =
        prefs().getString(KEY_DOWNLOAD_DIR, StandaloneEngine.defaultDownloadDir)
            ?.takeIf { it.isNotBlank() } ?: StandaloneEngine.defaultDownloadDir

    private fun saveDownloadDir(path: String) = prefs().edit().putString(KEY_DOWNLOAD_DIR, path).apply()

    private fun getSavedDefaultQuality(): String = prefs().getString(KEY_QUALITY, "best") ?: "best"
    private fun saveDefaultQuality(q: String) = prefs().edit().putString(KEY_QUALITY, q).apply()

    private fun getSavedContainer(): String = prefs().getString(KEY_CONTAINER, "mp4") ?: "mp4"
    private fun saveContainer(c: String) = prefs().edit().putString(KEY_CONTAINER, c).apply()

    private fun getSavedConnections(): Int = prefs().getInt(KEY_CONNECTIONS, 16).coerceIn(1, 32)
    private fun saveConnections(n: Int) = prefs().edit().putInt(KEY_CONNECTIONS, n.coerceIn(1, 32)).apply()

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
        private const val KEY_AUDIO_FORMAT = "audio_format"
        private const val KEY_CONNECTIONS = "parallel_connections"
        private const val KEY_MAX_CONCURRENT = "max_concurrent_downloads"
        private const val KEY_WIFI_ONLY = "wifi_only_guard"
        private const val KEY_CLIPBOARD_DETECT = "clipboard_auto_detect"
        private const val KEY_AUTO_EMBED_SUBS = "auto_embed_subs"
        private const val KEY_EMBED_METADATA = "embed_metadata"
        private const val KEY_SPONSORBLOCK = "sponsorblock_skip"
        private const val KEY_BT_MAX_PEERS = "bt_max_peers"
        private const val KEY_BT_SEED_MINUTES = "bt_seed_minutes"
        private const val KEY_RETRIES_COUNT = "retries_count"
        private const val KEY_SOCKET_TIMEOUT = "socket_timeout_sec"
        private const val KEY_PROXY_URL = "proxy_url"
        private const val KEY_SPEED_LIMIT = "speed_limit"
        private const val KEY_ADBLOCK = "browser_adblock"
        private const val KEY_BROWSER_DESKTOP = "browser_desktop_ua"
        private const val KEY_BROWSER_QUICKBAR = "browser_quickbar_visible"
        private const val KEY_SEARCH_ENGINE = "browser_search_engine"
        private const val DEFAULT_URL = "http://127.0.0.1:8777"

        private val OAUTH_SAFE_DOMAINS = setOf(
            "instagram.com", "cdninstagram.com", "fbcdn.net", "facebook.com", "threads.net",
            "accounts.google.com", "gstatic.com", "googleapis.com", "google.com", "youtube.com",
            "ytimg.com", "googlevideo.com", "x.com", "twitter.com", "twimg.com", "tiktok.com",
            "tiktokcdn.com", "reddit.com", "redd.it", "github.com", "githubusercontent.com",
            "hcaptcha.com", "recaptcha.net"
        )

        private val AD_BLOCK_DOMAINS = setOf(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com", "2mdn.net",
            "adservice.google.com", "googletagmanager.com", "googletagservices.com",
            "google-analytics.com", "adnxs.com", "popads.net", "popcash.net", "propellerads.com",
            "exoclick.com", "exosrv.com", "syndication.exoclick.com", "juicyads.com",
            "trafficjunky.net", "trafficstars.com", "adsterra.com", "adsterratools.com",
            "highperformanceformat.com", "profitablecpmrate.com", "clickadu.com", "hilltopads.net",
            "taboola.com", "outbrain.com", "zedo.com", "mgid.com", "revcontent.com",
            "bidvertiser.com", "criteo.com", "criteo.net", "pubmatic.com", "rubiconproject.com",
            "openx.net", "casalemedia.com", "moatads.com", "scorecardresearch.com",
            "quantserve.com", "amazon-adsystem.com", "adsrvr.org", "smartadserver.com",
            "teads.tv", "sharethrough.com", "sovrn.com", "lijit.com", "3lift.com",
            "indexww.com", "yieldmo.com", "richaudience.com", "rtbhouse.com",
            "a-ads.com", "coinzilla.com", "galaksion.com", "evadav.com", "pushground.com",
            "mondiad.com", "rollerads.com", "admaven.com", "adcash.com", "onclickmax.com",
            "onclkds.com", "onmarshtompor.com", "betweendigital.com", "adform.net",
            "hotjar.com", "clarity.ms", "mixpanel.com", "amplitude.com", "branch.io",
            "appsflyer.com", "adjust.com"
        )

        private val AD_URL_PATTERNS = listOf(
            "/pagead/", "/ads/ga-audiences", "/adserver/", "/popunder", "/clickunder",
            "ads.js", "popads.js", "adblock-detect", "/banner_ads/", "/sponsored_ads/"
        )
    }
}
