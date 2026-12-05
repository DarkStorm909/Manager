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
import android.view.ViewGroup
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
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.drawerlayout.widget.DrawerLayout
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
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
    private var filesSortOrder: String = "NEWEST"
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
    private lateinit var tabStudioBtn: TextView
    private lateinit var tabRemoteBtn: TextView
    private lateinit var studioScroll: ScrollView
    private lateinit var browserSwipeRefresh: SwipeRefreshLayout
    @Volatile private var webPageJsScrollY: Int = 0

    private lateinit var mainDrawerLayout: DrawerLayout
    private lateinit var sidebarDrawerView: LinearLayout
    private lateinit var sidebarVpnSubtitleTv: TextView
    private lateinit var sidebarTabSubtitleTv: TextView

    private lateinit var browserPanel: LinearLayout
    private lateinit var browserTopChrome: LinearLayout
    private lateinit var browserToolbarRow: android.widget.HorizontalScrollView
    private lateinit var browserQuickStrip: android.widget.HorizontalScrollView
    private lateinit var browserWebViewHost: FrameLayout
    private lateinit var browserWebView: WebView
    private lateinit var browserUrlBar: EditText
    private lateinit var browserStarBtn: ImageView
    private lateinit var browserBookmarkChipLabel: TextView
    private lateinit var browserBookmarkChipIcon: ImageView
    private lateinit var browserAdBlockChipLabel: TextView
    private lateinit var browserAdBlockChipIcon: ImageView
    private lateinit var browserDesktopChipLabel: TextView
    private lateinit var browserDesktopChipIcon: ImageView
    private lateinit var browserVpnChipLabel: TextView
    private lateinit var browserVpnChipIcon: ImageView
    private lateinit var browserTabsCountTv: TextView
    private lateinit var browserMenuBtn: ImageView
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

    inner class BrowserTabSession(
        val id: String,
        val webView: WebView,
        var isIncognito: Boolean = false,
        var pageTitle: String = "New Tab",
        var pageUrl: String = "",
        var jsScrollY: Int = 0,
        val mediaItems: CopyOnWriteArrayList<GrabbedMediaItem> = CopyOnWriteArrayList()
    )

    private val browserTabs = CopyOnWriteArrayList<BrowserTabSession>()
    private var activeBrowserTabId: String = ""
    private var nextBrowserTabSeq: Int = 1

    private fun activeBrowserSession(): BrowserTabSession? {
        return browserTabs.firstOrNull { it.id == activeBrowserTabId } ?: browserTabs.firstOrNull()
    }

    data class BookmarkEntry(val title: String, val url: String, val addedAt: Long = System.currentTimeMillis())
    data class HistoryEntry(val title: String, val url: String, val visitedAt: Long = System.currentTimeMillis())
    private val browserBookmarks = CopyOnWriteArrayList<BookmarkEntry>()
    private val browserHistory = CopyOnWriteArrayList<HistoryEntry>()

    private val detectedBrowserMedia: CopyOnWriteArrayList<GrabbedMediaItem>
        get() = activeBrowserSession()?.mediaItems ?: fallbackDetectedMedia
    private val fallbackDetectedMedia = CopyOnWriteArrayList<GrabbedMediaItem>()
    private var currentBrowserPageTitle: String
        get() = activeBrowserSession()?.pageTitle.orEmpty()
        set(value) { activeBrowserSession()?.pageTitle = value }
    private var currentBrowserPageUrl: String
        get() = activeBrowserSession()?.pageUrl.orEmpty()
        set(value) { activeBrowserSession()?.pageUrl = value }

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

    private enum class Tab { DOWNLOADS, BROWSER, FILES, STUDIO, REMOTE }

    data class GrabbedMediaItem(
        val url: String,
        val label: String,
        val formatBadge: String,
        val pageTitle: String,
        val pageUrl: String,
        val isPageExtractor: Boolean = false
    )

    private val qualityOptions = listOf(
        "best" to "Best available",
        "8640" to "16K · 8640p",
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

    // Full Kestrel Backup (.kestrel.json) Restore Launcher
    private val pickBackupFileLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            val (ok, msg) = KestrelSuiteModules.restoreFullBackupFromJson(this, raw)
            if (ok) {
                loadBrowserBookmarks()
                loadBrowserHistory()
                DownloadQueueManager.tasks.clear()
                renderTasks(force = true)
                Toast.makeText(this, "$msg Restart Kestrel if open tabs changed.", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }.onFailure {
            Toast.makeText(this, "Backup restore failed: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private var browserBgAudioEnabled: Boolean = false
    private var localAudioPlayer: android.media.MediaPlayer? = null
    private var localAudioTitle: String = ""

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
            setBackgroundColor(Color.parseColor("#06090F"))
        }

        standaloneView = buildStandaloneUi()
        sidebarDrawerView = buildToolsSidebarDrawer()
        mainDrawerLayout = DrawerLayout(this).apply {
            setScrimColor(Color.parseColor("#B805070B"))
            drawerElevation = dp(18).toFloat()
            addView(standaloneView, DrawerLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(
                sidebarDrawerView,
                DrawerLayout.LayoutParams(dp(306), MATCH_PARENT).apply {
                    gravity = GravityCompat.START
                }
            )
            addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
                override fun onDrawerOpened(drawerView: View) {
                    refreshSidebarDynamicBadges()
                }
            })
        }
        remoteContainer = buildRemoteWebViewContainer()
        browserHtml5VideoLayer = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
        }

        root.addView(mainDrawerLayout, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(remoteContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(browserHtml5VideoLayer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)

        // Sync saved VPN / Proxy tunnel rules on launch
        VpnProxyManager.syncRuntimeProxy(this) { _, _ ->
            runOnUiThread { refreshVpnUiIndicators() }
        }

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

        // Pre-warm embedded yt-dlp + FFmpeg + Aria2c engine and auto-refresh Nightly extractor if stale
        uiScope.launch {
            val ok = StandaloneEngine.ensureInitialized(this@MainActivity)
            updateHeaderEngineBadge(ok)
            if (ok) {
                val updated = StandaloneEngine.autoUpdateExtractorIfStale(this@MainActivity)
                if (updated) {
                    updateHeaderEngineBadge(true)
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::mainDrawerLayout.isInitialized && mainDrawerLayout.isDrawerOpen(GravityCompat.START)) {
                    mainDrawerLayout.closeDrawer(GravityCompat.START)
                } else if (html5CustomView != null) {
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
        VpnProxyManager.syncRuntimeProxy(this) { _, _ ->
            runOnUiThread {
                refreshVpnUiIndicators()
                if (VpnProxyManager.isProtectedNow(this)) {
                    DownloadQueueManager.pumpQueue(applicationContext)
                }
            }
        }
        renderTasks(force = true)
        if (currentTab == Tab.FILES) renderSavedFiles()
        window.decorView.postDelayed({ checkClipboardForLinkBanner() }, 280L)
    }

    override fun onStop() {
        super.onStop()
        // Save open Browser tabs + checkpoint & ensure ForegroundService stays active when backgrounding
        saveOpenBrowserTabs()
        DownloadQueueManager.persistTasks(applicationContext)
        DownloadQueueManager.syncForegroundNotification(applicationContext)
    }

    private fun updateHeaderEngineBadge(ok: Boolean = true) {
        val connected = StandaloneEngine.getConnectedAppsSummary(this)
        engineBadge.text = when {
            !ok -> "Engine notice · Tap Settings"
            connected.isNotEmpty() -> "Sovereign Suite · ${connected.size} Connected · 8K · Torrent · Browser"
            else -> "Sovereign 8K · BitTorrent DHT · 32× Mirrors · Browser"
        }
        engineBadge.setTextColor(Color.parseColor(if (ok) KestrelIcons.GOLD_PRIMARY else "#F5C97A"))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        DownloadQueueManager.unregisterUiListener(queueUiListener)
        KestrelSuiteModules.stopWifiDropServer()
        runCatching { localAudioPlayer?.release() }
        localAudioPlayer = null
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
    // Royal Obsidian & Champagne Gold Luxury All-in-One UI (v3.0)
    // =========================================================================

    private fun buildStandaloneUi(): LinearLayout {
        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = verticalGradient("#12213A", "#050A14")
        }

        // 1. Safe-Area Top Header Bar with Calligraphic Brand Emblem & Vector Action Icons
        headerBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(42), dp(16), dp(10)) // Dynamically updated by WindowInsets!
        }

        val logoCard = FrameLayout(this).apply {
            background = gradientCard("#171215", "#090809", dp(15), KestrelIcons.STROKE_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                marginEnd = dp(12)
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
            text = KestrelIcons.buildCalligraphicBrandLine("Kestrel", "")
            contentDescription = getString(R.string.app_name)
            textSize = 23f
            letterSpacing = 0.02f
        }
        engineBadge = TextView(this).apply {
            text = "Initializing Sovereign 8K · Torrent · Browser Suite…"
            textSize = 11f
            typeface = KestrelIcons.calligraphicSerifItalic
            setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
        }
        titleCol.addView(appTitle)
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.app_edition)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(KestrelIcons.CYAN_ACCENT))
        })
        titleCol.addView(engineBadge)

        fun createHeaderIconBtn(brand: KestrelIcons.Brand, tint: String, onClick: () -> Unit): FrameLayout {
            return FrameLayout(this).apply {
                background = gradientCard("#191417", "#0C0A0B", dp(12), KestrelIcons.STROKE_SUBTLE)
                layoutParams = LinearLayout.LayoutParams(dp(39), dp(39)).apply { marginStart = dp(7) }
                addView(
                    ImageView(this@MainActivity).apply {
                        setImageDrawable(KestrelIcons.drawable(this@MainActivity, brand, 19, tint))
                    },
                    FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
                )
                setOnClickListener { onClick() }
            }
        }

        val sidebarOpenBtn = FrameLayout(this).apply {
            background = gradientCard("#191417", "#0C0A0B", dp(13), KestrelIcons.STROKE_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(10) }
            addView(
                ImageView(this@MainActivity).apply {
                    setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.SIDEBAR_MENU, 20, KestrelIcons.GOLD_BRIGHT))
                },
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            )
            setOnClickListener { openToolsSidebar() }
        }

        val vpnHeaderBtn = createHeaderIconBtn(KestrelIcons.Brand.VPN_SHIELD, KestrelIcons.CYAN_ACCENT) {
            showVpnHubSheet()
        }
        val igQuickBtn = createHeaderIconBtn(KestrelIcons.Brand.ACCOUNT_SHIELD, KestrelIcons.GOLD_BRIGHT) {
            showSocialAccountsSheet()
        }
        val settingsBtn = createHeaderIconBtn(KestrelIcons.Brand.SETTINGS, KestrelIcons.GOLD_PRIMARY) {
            showRichSettingsSheet()
        }

        headerBar.addView(sidebarOpenBtn)
        headerBar.addView(logoCard)
        headerBar.addView(titleCol)
        headerBar.addView(vpnHeaderBtn)
        headerBar.addView(igQuickBtn)
        headerBar.addView(settingsBtn)
        mainCol.addView(headerBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 2. Flagship Royal Glass Hero Composer Card
        heroCardView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#152A45", "#091426", dp(22), KestrelIcons.STROKE_SUBTLE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val heroCard = heroCardView
        val heroParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(15)
            marginEnd = dp(15)
            bottomMargin = dp(10)
        }

        // Calligraphic Hero Crest + Supported Engine Vector Capability Badges
        val crestTitle = TextView(this).apply {
            text = "Universal Media, Torrent & Multi-Mirror Downloads"
            textSize = 11.5f
            typeface = KestrelIcons.calligraphicSerifItalic
            setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
            setPadding(0, 0, 0, dp(8))
            setLeadingIcon(this, KestrelIcons.Brand.SPARKLE, KestrelIcons.GOLD_PRIMARY, 13, 6)
        }
        heroCard.addView(crestTitle)

        val capsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        capsRow.addView(miniVectorBadge(KestrelIcons.Brand.YOUTUBE, "8K Video & Audio", "#DF0626", "#22FF2E3B"))
        capsRow.addView(miniVectorBadge(KestrelIcons.Brand.MIRROR_GLOBE, "32× Mirrors", "#AAB7C7", "#1FAAB7C7"))
        capsRow.addView(miniVectorBadge(KestrelIcons.Brand.TORRENT_MAGNET, "Magnet · DHT", "#DADFE6", "#22C2CBD7"))
        heroCard.addView(capsRow)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        urlInput = EditText(this).apply {
            hint = "Paste Video URL, Magnet URI, InfoHash, or Mirror…"
            setHintTextColor(Color.parseColor("#647B97"))
            setTextColor(Color.parseColor("#DADFE6"))
            textSize = 14f
            maxLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = roundedRect("#130A0C", dp(14), "#55FF2E4C")
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }

        val pasteBtn = TextView(this).apply {
            text = "Paste"
            textSize = 12.5f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor(KestrelIcons.GOLD_BRIGHT))
            background = roundedRect("#66132A", dp(13), KestrelIcons.STROKE_SUBTLE)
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

        // Primary Royal Gold CTA + Batch + .Torrent Picker Row
        val ctaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(11)
            }
        }

        val actionBtn = Button(this).apply {
            text = "Download  ·  Options"
            isAllCaps = false
            textSize = 13.5f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(14))
            setPadding(dp(12), dp(11), dp(12), dp(11))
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

        val batchBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.BATCH_LAYERS,
            "Batch",
            textHex = "#BBC5D2",
            bgHex = "#111B2A",
            strokeHex = "#4DAAB7C7",
            iconSizeDp = 15
        ) { showBatchDownloadSheet() }.apply {
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }

        val torrentBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.TORRENT_MAGNET,
            ".Torrent",
            textHex = "#DADFE6",
            bgHex = "#111B2B",
            strokeHex = "#4DC2CBD7",
            iconSizeDp = 15
        ) { pickTorrentLauncher.launch("*/*") }.apply {
            setPadding(dp(12), dp(11), dp(12), dp(11))
        }

        ctaRow.addView(actionBtn)
        ctaRow.addView(batchBtn)
        ctaRow.addView(torrentBtn)
        heroCard.addView(ctaRow)

        dirHintLabel = TextView(this).apply {
            text = "Storage Vault: ${getSavedDownloadDir()}"
            textSize = 11f
            typeface = KestrelIcons.calligraphicSerifItalic
            setTextColor(Color.parseColor("#9FADBF"))
            setPadding(dp(2), dp(9), dp(2), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setOnClickListener { showRichSettingsSheet() }
        }
        heroCard.addView(dirHintLabel)

        // Auto-Clipboard Detection Banner
        clipboardBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = roundedRect("#111B2A", dp(12), KestrelIcons.STROKE_GOLD)
            setPadding(dp(12), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(9)
            }
        }
        clipboardBannerUrlTv = TextView(this).apply {
            text = ""
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#D1D8E1"))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        }
        val clipGrabBtn = TextView(this).apply {
            text = "Grab Link"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(9))
            setPadding(dp(11), dp(6), dp(11), dp(6))
            setOnClickListener {
                val u = lastPromptedClipboardUrl
                clipboardBanner.visibility = View.GONE
                if (u.isNotBlank()) showDownloadConfirmSheet(u)
            }
        }
        val clipDismissBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.CANCEL_STOP, 15, "#899BB1"))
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
            background = gradientCard("#4A0D19", "#210A0F", dp(14), KestrelIcons.STROKE_SUBTLE)
            setPadding(dp(14), dp(9), dp(14), dp(9))
        }
        val meterParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(15)
            marginEnd = dp(15)
            bottomMargin = dp(8)
        }
        liveMeterSpeedTv = TextView(this).apply {
            text = "0 B/s"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(KestrelIcons.GOLD_BRIGHT))
        }
        liveMeterTotalsTv = TextView(this).apply {
            text = ""
            textSize = 11.5f
            gravity = Gravity.END
            setTextColor(Color.parseColor("#DAE0E7"))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(10) }
        }
        liveMeterBar.addView(liveMeterSpeedTv)
        liveMeterBar.addView(liveMeterTotalsTv)
        mainCol.addView(liveMeterBar, meterParams)

        // 3. Well-Organized 5-Section Luxury Segmented Dock:
        //    Queue | Browser | Files | Studio (All Tools) | PC/LAN
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedRect("#250B11", dp(15), KestrelIcons.STROKE_SUBTLE)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        navRowView = navRow
        val navParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(15)
            marginEnd = dp(15)
            bottomMargin = dp(8)
        }

        tabDownloadsBtn = createNavTab(KestrelIcons.Brand.DOWNLOAD, "Queue") { switchTab(Tab.DOWNLOADS) }
        tabBrowserBtn = createNavTab(KestrelIcons.Brand.MIRROR_GLOBE, "Browser") { switchTab(Tab.BROWSER) }
        tabFilesBtn = createNavTab(KestrelIcons.Brand.FOLDER, "Files") { switchTab(Tab.FILES) }
        tabStudioBtn = createNavTab(KestrelIcons.Brand.STUDIO_TOOLS, "Studio") { switchTab(Tab.STUDIO) }
        tabRemoteBtn = createNavTab(KestrelIcons.Brand.PC_LAN, "PC/LAN") { switchTab(Tab.REMOTE) }

        navRow.addView(tabDownloadsBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.95f))
        navRow.addView(tabBrowserBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.12f))
        navRow.addView(tabFilesBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.90f))
        navRow.addView(tabStudioBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.02f))
        navRow.addView(tabRemoteBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.02f))
        mainCol.addView(navRow, navParams)

        // 4. Content Panels: Queue, Full-Screen Browser, Files, Command Studio & PC/LAN Hub
        val bodyFrame = FrameLayout(this)

        tasksListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(4), dp(15), dp(28))
        }
        downloadsScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(tasksListLayout)
        }

        browserPanel = buildIdmGrabberBrowserPanel()

        filesListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(4), dp(15), dp(28))
        }
        filesScroll = ScrollView(this).apply {
            isFillViewport = true
            visibility = View.GONE
            addView(filesListLayout)
        }

        studioScroll = buildStudioHubPanel()
        pcPanel = buildPcLanHubPanel()

        bodyFrame.addView(downloadsScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(browserPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(filesScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(studioScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(pcPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        mainCol.addView(bodyFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        return mainCol
    }

    private fun applyDynamicSafeAreaInsets() {
        val topPad = sysInsetTopPx
        val botPad = sysInsetBottomPx
        headerBar.setPadding(dp(18), topPad + dp(12), dp(16), dp(10))
        if (::sidebarDrawerView.isInitialized) {
            sidebarDrawerView.setPadding(0, topPad + dp(10), 0, botPad + dp(10))
        }
        val topChromeCollapsed = headerBar.visibility == View.GONE && !browserImmersiveMode
        standaloneView.setPadding(0, if (topChromeCollapsed) topPad + dp(6) else 0, 0, 0)
        tasksListLayout.setPadding(dp(15), dp(4), dp(15), botPad + dp(28))
        filesListLayout.setPadding(dp(15), dp(4), dp(15), botPad + dp(28))
        if (::studioScroll.isInitialized) {
            studioScroll.getChildAt(0)?.setPadding(dp(15), dp(4), dp(15), botPad + dp(28))
        }
        if (::pcPanel.isInitialized) {
            pcPanel.setPadding(dp(15), dp(4), dp(15), botPad + dp(24))
        }
        browserPanel.setPadding(0, 0, 0, if (browserImmersiveMode) 0 else botPad)
        remoteContainer.setPadding(0, topPad, 0, botPad)
    }

    private fun setBrowserImmersiveMode(immersive: Boolean) {
        browserImmersiveMode = immersive
        if (::headerBar.isInitialized) {
            headerBar.visibility = if (immersive || currentTab == Tab.BROWSER) View.GONE else View.VISIBLE
        }
        if (::browserTopChrome.isInitialized) {
            browserTopChrome.visibility = if (immersive) View.GONE else View.VISIBLE
        }
        if (::browserToolbarRow.isInitialized) {
            browserToolbarRow.visibility = if (immersive) View.GONE else View.VISIBLE
        }
        if (::browserQuickStrip.isInitialized) {
            browserQuickStrip.visibility = if (immersive) View.GONE else if (getBrowserQuickBarVisible()) View.VISIBLE else View.GONE
        }
        if (::navRowView.isInitialized) {
            navRowView.visibility = if (immersive && currentTab == Tab.BROWSER) View.GONE else View.VISIBLE
        }
        if (::liveMeterBar.isInitialized && immersive && currentTab == Tab.BROWSER) {
            liveMeterBar.visibility = View.GONE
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
            updateLiveSpeedAndSizeMeter()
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

    private fun miniVectorBadge(brand: KestrelIcons.Brand, text: String, textHex: String, bgHex: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect(bgHex, dp(999), "#24FFFFFF")
            setPadding(dp(8), dp(4), dp(9), dp(4))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
            addView(ImageView(this@MainActivity).apply {
                setImageDrawable(KestrelIcons.drawable(this@MainActivity, brand, 13, textHex))
                layoutParams = LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginEnd = dp(5) }
            })
            addView(TextView(this@MainActivity).apply {
                this.text = text
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(textHex))
            })
        }
    }

    private fun createNavTab(brand: KestrelIcons.Brand, label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            tag = brand
            textSize = 11.5f
            typeface = KestrelIcons.editorialSerifBold
            gravity = Gravity.CENTER
            compoundDrawablePadding = dp(4)
            setPadding(dp(4), dp(8), dp(4), dp(8))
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

        headerBar.visibility = if (tab == Tab.BROWSER) View.GONE else View.VISIBLE
        heroCardView.visibility = if (tab == Tab.DOWNLOADS) View.VISIBLE else View.GONE
        navRowView.visibility = if (tab == Tab.BROWSER && browserImmersiveMode) View.GONE else View.VISIBLE

        downloadsScroll.visibility = if (tab == Tab.DOWNLOADS) View.VISIBLE else View.GONE
        browserPanel.visibility = if (tab == Tab.BROWSER) View.VISIBLE else View.GONE
        filesScroll.visibility = if (tab == Tab.FILES) View.VISIBLE else View.GONE
        studioScroll.visibility = if (tab == Tab.STUDIO) View.VISIBLE else View.GONE
        pcPanel.visibility = if (tab == Tab.REMOTE) View.VISIBLE else View.GONE

        styleNavTab(tabDownloadsBtn, tab == Tab.DOWNLOADS)
        styleNavTab(tabBrowserBtn, tab == Tab.BROWSER)
        styleNavTab(tabFilesBtn, tab == Tab.FILES)
        if (::tabStudioBtn.isInitialized) styleNavTab(tabStudioBtn, tab == Tab.STUDIO)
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
            Tab.STUDIO -> {
                val parent = studioScroll.parent as? FrameLayout
                if (parent != null) {
                    val idx = parent.indexOfChild(studioScroll)
                    parent.removeView(studioScroll)
                    studioScroll = buildStudioHubPanel().apply { visibility = View.VISIBLE }
                    parent.addView(studioScroll, idx, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    applyDynamicSafeAreaInsets()
                }
            }
            Tab.REMOTE -> {
                if (::pcServerInput.isInitialized) {
                    pcServerInput.setText(getSavedServerUrl())
                }
            }
            Tab.DOWNLOADS -> renderTasks(force = true)
        }
    }

    private fun styleNavTab(view: TextView, active: Boolean) {
        val brand = view.tag as? KestrelIcons.Brand
        if (active) {
            val fg = "#FFFFFF"
            view.setTextColor(Color.parseColor(fg))
            view.background = horizontalGradient("#A80F2B", "#780B20", dp(11))
            if (brand != null) {
                view.setCompoundDrawablesWithIntrinsicBounds(
                    KestrelIcons.drawable(this, brand, 13, fg), null, null, null
                )
            }
        } else {
            val fg = "#A0AEBF"
            view.setTextColor(Color.parseColor(fg))
            view.background = null
            if (brand != null) {
                view.setCompoundDrawablesWithIntrinsicBounds(
                    KestrelIcons.drawable(this, brand, 13, KestrelIcons.TEXT_MUTED), null, null, null
                )
            }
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
            background = gradientCard("#111B2A", "#0B111A", dp(26), "#33BE273D")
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
                TaskKind.TORRENT -> "Confirm Torrent & DHT Download"
                TaskKind.DIRECT -> "Confirm Multi-Mirror File Download"
                TaskKind.MEDIA -> "Confirm Sovereign Media Download"
            }
            KestrelIcons.applyCalligraphicHeading(this, 19.5f, KestrelIcons.GOLD_BRIGHT)
        }
        val probeStatus = TextView(this).apply {
            text = "Probing availability, streams & resume capability…"
            textSize = 12f
            typeface = KestrelIcons.calligraphicSerifItalic
            setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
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
            text = if (detectedKind == TaskKind.TORRENT) "Swarm Ready" else "Checking Availability…"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            val initHex = if (detectedKind == TaskKind.TORRENT) "#DADFE6" else "#9FADBF"
            setTextColor(Color.parseColor(initHex))
            background = roundedRect("#121C2C", dp(9), "#28FFFFFF")
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setLeadingIcon(
                this,
                if (detectedKind == TaskKind.TORRENT) KestrelIcons.Brand.TORRENT_MAGNET else KestrelIcons.Brand.CLOCK_WAIT,
                initHex,
                13,
                5
            )
        }
        val resumeBadgeTv = TextView(this).apply {
            text = if (detectedKind == TaskKind.TORRENT) "Resume Supported" else "Checking Resume…"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            val initHex = if (detectedKind == TaskKind.TORRENT) "#E01634" else "#9FADBF"
            setTextColor(Color.parseColor(initHex))
            background = roundedRect("#121C2C", dp(9), "#28FFFFFF")
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setLeadingIcon(
                this,
                if (detectedKind == TaskKind.TORRENT) KestrelIcons.Brand.CHECK_VERIFIED else KestrelIcons.Brand.CLOCK_WAIT,
                initHex,
                13,
                5
            )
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
                    availabilityBadgeTv.text = availDetail.ifBlank { "Available Online" }
                    availabilityBadgeTv.setTextColor(Color.parseColor("#E01634"))
                    availabilityBadgeTv.background = roundedRect("#0F1725", dp(9), "#4DBE273D")
                    setLeadingIcon(availabilityBadgeTv, KestrelIcons.Brand.CHECK_VERIFIED, "#E01634", 13, 5)
                }
                AvailabilityStatus.SWARM_READY -> {
                    availabilityBadgeTv.text = availDetail.ifBlank { "Swarm Ready" }
                    availabilityBadgeTv.setTextColor(Color.parseColor("#DADFE6"))
                    availabilityBadgeTv.background = roundedRect("#131F31", dp(9), "#4DC2CBD7")
                    setLeadingIcon(availabilityBadgeTv, KestrelIcons.Brand.TORRENT_MAGNET, "#DADFE6", 13, 5)
                }
                AvailabilityStatus.LOGIN_REQUIRED -> {
                    availabilityBadgeTv.text = availDetail.ifBlank { "Sign-In Needed" }
                    availabilityBadgeTv.setTextColor(Color.parseColor("#FFD580"))
                    availabilityBadgeTv.background = roundedRect("#111B2C", dp(9), "#4DFFD580")
                    setLeadingIcon(availabilityBadgeTv, KestrelIcons.Brand.LOCK_KEY, "#FFD580", 13, 5)
                    availabilityBadgeTv.setOnClickListener {
                        sheet.dismiss()
                        showSocialAccountsSheet()
                    }
                }
                AvailabilityStatus.UNAVAILABLE -> {
                    availabilityBadgeTv.text = availDetail.ifBlank { "Unavailable / Offline" }
                    availabilityBadgeTv.setTextColor(Color.parseColor("#E30E2E"))
                    availabilityBadgeTv.background = roundedRect("#2C141B", dp(9), "#4DE30E2E")
                    setLeadingIcon(availabilityBadgeTv, KestrelIcons.Brand.CANCEL_STOP, "#E30E2E", 13, 5)
                }
                AvailabilityStatus.CHECKING -> {
                    availabilityBadgeTv.text = "Checking Availability…"
                    availabilityBadgeTv.setTextColor(Color.parseColor("#9FADBF"))
                    setLeadingIcon(availabilityBadgeTv, KestrelIcons.Brand.CLOCK_WAIT, "#9FADBF", 13, 5)
                }
            }

            when (resCap) {
                ResumeCapability.SUPPORTED -> {
                    resumeBadgeTv.text = resDetail.ifBlank { "Resume Supported" }
                    resumeBadgeTv.setTextColor(Color.parseColor("#BE273D"))
                    resumeBadgeTv.background = roundedRect("#0F1725", dp(9), "#4DBE273D")
                    setLeadingIcon(resumeBadgeTv, KestrelIcons.Brand.RETRY_CW, "#BE273D", 13, 5)
                }
                ResumeCapability.UNSUPPORTED -> {
                    resumeBadgeTv.text = resDetail.ifBlank { "No Resume Support" }
                    resumeBadgeTv.setTextColor(Color.parseColor("#FFBE76"))
                    resumeBadgeTv.background = roundedRect("#111B2C", dp(9), "#4DFFBE76")
                    setLeadingIcon(resumeBadgeTv, KestrelIcons.Brand.ABOUT_INFO, "#FFBE76", 13, 5)
                }
                ResumeCapability.CHECKING -> {
                    resumeBadgeTv.text = "Checking Resume…"
                    resumeBadgeTv.setTextColor(Color.parseColor("#9FADBF"))
                    setLeadingIcon(resumeBadgeTv, KestrelIcons.Brand.CLOCK_WAIT, "#9FADBF", 13, 5)
                }
            }
        }

        // Optional Probed Video Thumbnail Preview!
        var probedThumbUrl: String? = null
        var probedApproxBytes: Long = 0L
        var probedQualityBytes: Map<String, Long> = emptyMap()
        var probedAudioBytes: Long = 0L
        var probedInfoRef: ProbeResult? = null
        var probeFinished = false
        val previewThumbView = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedRect("#080D14", dp(14), "#28FFFFFF")
            clipToOutline = true
        }
        root.addView(
            previewThumbView,
            LinearLayout.LayoutParams(MATCH_PARENT, dp(145)).apply { bottomMargin = dp(12) }
        )

        // Preview the original page without downloading. This uses the user's browser;
        // it is not a preview of a trimmed clip or a selected stream.
        if (rawUrl.startsWith("https://", true) || rawUrl.startsWith("http://", true)) {
            val previewButton = createChoiceChip("Preview original in browser", KestrelIcons.Brand.PLAY_RESUME) {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rawUrl))) }
                    .onFailure { Toast.makeText(this@MainActivity, "No browser available for preview", Toast.LENGTH_SHORT).show() }
            }
            root.addView(previewButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        }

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
        var isVideoOnly = false
        var refreshQualityDetails: () -> Unit = {}
        var selectedQuality = getSavedDefaultQuality()
        lateinit var btnVideoMode: TextView
        lateinit var btnSilentVideoMode: TextView
        lateinit var btnAudioMode: TextView
        lateinit var qualitySection: LinearLayout

        fun currentSelectedBytes(): Long {
            return when {
                detectedKind != TaskKind.MEDIA -> probedApproxBytes
                isAudioOnly -> probedAudioBytes
                isVideoOnly -> probedInfoRef?.videoOnlyBytesMap?.get(selectedQuality) ?: 0L
                selectedQuality == "best" -> probedQualityBytes["best"] ?: probedApproxBytes
                else -> probedQualityBytes[selectedQuality] ?: 0L
            }
        }

        fun refreshProbeSummaryLabel() {
            val info = probedInfoRef ?: return
            val sz = currentSelectedBytes()
            val details = buildList {
                if (!info.uploader.isNullOrBlank()) add(info.uploader)
                if (info.maxHeight > 0 && !isAudioOnly) add("Up to ${info.maxHeight}p")
                if (sz > 0L) add(if (info.kind == TaskKind.MEDIA) "Source estimate ~${StandaloneEngine.formatBytes(sz)}" else "~${StandaloneEngine.formatBytes(sz)}")
                when (info.kind) {
                    TaskKind.TORRENT -> add("BitTorrent / DHT")
                    TaskKind.DIRECT -> add("Direct File")
                    TaskKind.MEDIA -> add(if (isAudioOnly) "Audio only" else if (isVideoOnly) "Video only" else "Video + Audio")
                }
            }.joinToString(" · ")
            probeStatus.text = details
            setLeadingIcon(probeStatus, KestrelIcons.Brand.CHECK_VERIFIED, "#BE273D", 13, 5)
        }

        fun updateModeUi() {
            styleChoiceChip(btnVideoMode, !isAudioOnly && !isVideoOnly)
            styleChoiceChip(btnSilentVideoMode, isVideoOnly)
            styleChoiceChip(btnAudioMode, isAudioOnly)
            qualitySection.visibility = if (isAudioOnly) View.GONE else View.VISIBLE
            refreshQualityDetails()
            refreshProbeSummaryLabel()
        }

        mediaOptionsContainer.addView(fieldLabel("Format Type"))
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnVideoMode = createChoiceChip("Video + Audio", KestrelIcons.Brand.VIDEO_FILM) {
            isAudioOnly = false
            isVideoOnly = false
            updateModeUi()
        }
        btnSilentVideoMode = createChoiceChip("Video only", KestrelIcons.Brand.VIDEO_FILM) {
            isAudioOnly = false
            isVideoOnly = true
            updateModeUi()
        }
        btnAudioMode = createChoiceChip("Audio Only (${getSavedAudioFormat().uppercase()})", KestrelIcons.Brand.AUDIO_WAVE) {
            isAudioOnly = true
            isVideoOnly = false
            updateModeUi()
        }
        modeRow.addView(btnVideoMode, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        modeRow.addView(btnSilentVideoMode, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        modeRow.addView(btnAudioMode, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        mediaOptionsContainer.addView(modeRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })

        // Quality Grid (Best, 8K, 4K, 2K, 1080p, 720p, 480p, 360p)
        qualitySection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        qualitySection.addView(fieldLabel("Video Quality · fetched source sizes"))
        qualitySection.addView(TextView(this).apply {
            text = "Source sizes are fetched per format; ~ means estimated. A range means formats differ; + ? means some sizes are unknown. Trim, conversion and merging change the final size."
            textSize = 11f
            setTextColor(Color.parseColor(KestrelIcons.TEXT_MUTED))
            setPadding(0, 0, 0, dp(8))
        })
        val qualityChipViews = mutableMapOf<String, TextView>()

        fun refreshQualitySelection() {
            qualityChipViews.forEach { (code, view) -> styleChoiceChip(view, code == selectedQuality) }
            refreshProbeSummaryLabel()
        }

        for (slice in qualityOptions.chunked(4)) {
            val qRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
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
        refreshQualityDetails = {
            val heights = if (isVideoOnly) probedInfoRef?.videoOnlyHeights.orEmpty() else probedInfoRef?.availableVideoHeights.orEmpty()
            val ranges = if (isVideoOnly) probedInfoRef?.videoOnlySourceRanges.orEmpty() else probedInfoRef?.qualitySourceRanges.orEmpty()
            qualityOptions.forEach { (code, label) ->
                val range = ranges[code]
                val detail = when {
                    range != null -> {
                        val prefix = if (range.approximate) "~" else ""
                        val first = StandaloneEngine.formatBytes(range.min)
                        val last = StandaloneEngine.formatBytes(range.max)
                        val span = if (range.min == range.max) first else "$first–$last"
                        "$prefix$span${if (range.incomplete) " + ?" else ""}"
                    }
                    probedInfoRef == null && !probeFinished -> "Checking…"
                    code != "best" && heights.isNotEmpty() && code.toIntOrNull() !in heights -> "Not found"
                    else -> "Size unknown"
                }
                qualityChipViews[code]?.text = "$label\n$detail"
            }
        }
        refreshQualityDetails()
        refreshQualitySelection()
        mediaOptionsContainer.addView(qualitySection)
        mediaOptionsContainer.addView(TextView(this).apply {
            text = "Requested quality is tried first. If unavailable, a lower or best available stream may be downloaded (best can be higher); check the reported resolution."
            textSize = 11f
            setTextColor(Color.parseColor("#AAB8C9"))
            setPadding(0, 0, 0, dp(8))
        })

        // Clip Trimmer, Subtitles, SponsorBlock, Chapters, Thumbnail & Pro Stream Options!
        var embedSubs = getAutoEmbedSubs()
        var taskSponsorBlock = getSponsorBlockEnabled()
        var taskSplitChapters = false
        var taskSaveThumb = false
        var taskPlaylistMode = false
        var taskLiveFromStart = false
        var taskPreferCodec = "auto"
        var taskContainer = getSavedContainer()
        var taskAudioFmt = getSavedAudioFormat()
        var trimExpanded = false
        var proStudioExpanded = false

        val extraRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(8)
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

        val trimPreviewBtn = createChoiceChip("Preview selected trim (available streams)", KestrelIcons.Brand.PLAY_RESUME) {
            val startText = trimStartInput.text.toString().trim()
            val endText = trimEndInput.text.toString().trim()
            val start = if (startText.isEmpty()) 0.0 else VideoQuality.trimSeconds(startText)
            val end = VideoQuality.trimSeconds(endText)
            val info = probedInfoRef
            when {
                start == null || end == null || end <= start || end > Int.MAX_VALUE / 1000.0 ->
                    Toast.makeText(this, "Enter a valid start and end time for the preview.", Toast.LENGTH_LONG).show()
                VpnProxyManager.resolveConfiguredProxyUrl(this).isNotBlank() || getSavedProxyUrl().isNotBlank() ->
                    Toast.makeText(this, "Trim preview cannot use the configured proxy. No preview connection was made.", Toast.LENGTH_LONG).show()
                info?.previewUrl.isNullOrBlank() ->
                    Toast.makeText(this, "Trim preview unavailable: no compatible public video+audio stream was found.", Toast.LENGTH_LONG).show()
                else -> showTrimPreview(info!!.previewUrl!!, info.previewHeaders, start, end)
            }
        }.apply { visibility = View.GONE }
        lateinit var trimToggleChip: TextView
        lateinit var subsToggleChip: TextView
        lateinit var sbToggleChip: TextView
        trimToggleChip = createChoiceChip("Trim Clip") {
            trimExpanded = !trimExpanded
            styleChoiceChip(trimToggleChip, trimExpanded)
            trimBox.visibility = if (trimExpanded) View.VISIBLE else View.GONE
            trimPreviewBtn.visibility = if (trimExpanded) View.VISIBLE else View.GONE
        }
        subsToggleChip = createChoiceChip("Subtitles") {
            embedSubs = !embedSubs
            styleChoiceChip(subsToggleChip, embedSubs)
        }
        sbToggleChip = createChoiceChip("SponsorBlock") {
            taskSponsorBlock = !taskSponsorBlock
            styleChoiceChip(sbToggleChip, taskSponsorBlock)
        }
        styleChoiceChip(trimToggleChip, false)
        styleChoiceChip(subsToggleChip, embedSubs)
        styleChoiceChip(sbToggleChip, taskSponsorBlock)
        extraRow.addView(trimToggleChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.9f).apply { marginEnd = dp(6) })
        extraRow.addView(subsToggleChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.95f).apply { marginEnd = dp(6) })
        extraRow.addView(sbToggleChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.15f))
        mediaOptionsContainer.addView(extraRow)
        mediaOptionsContainer.addView(trimBox)
        mediaOptionsContainer.addView(trimPreviewBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        // Expandable Pro Media Options Panel (Codec, Container, Audio Format, Playlist Range, Chapters, Live-from-Start)
        val proMediaPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedRect("#0C121D", dp(14), KestrelIcons.STROKE_GOLD)
            setPadding(dp(12), dp(12), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }

        proMediaPanel.addView(fieldLabel("Video Codec Preference"))
        val codecRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }
        val codecChips = mutableMapOf<String, TextView>()
        fun syncCodecs() = codecChips.forEach { (k, v) -> styleChoiceChip(v, k == taskPreferCodec) }
        listOf("auto" to "Auto", "h264" to "H.264", "hevc" to "HEVC", "av1" to "AV1").forEachIndexed { idx, (cKey, cLbl) ->
            val ch = createChoiceChip(cLbl) { taskPreferCodec = cKey; syncCodecs() }
            codecChips[cKey] = ch
            codecRow.addView(ch, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (idx < 3) marginEnd = dp(6) })
        }
        syncCodecs()
        proMediaPanel.addView(codecRow)

        proMediaPanel.addView(fieldLabel("Container / Audio Format"))
        val fmtRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }
        val contMp4 = createChoiceChip("MP4") {}
        val contMkv = createChoiceChip("MKV") {}
        val audMp3 = createChoiceChip("MP3") {}
        val audFlac = createChoiceChip("FLAC") {}
        val audWav = createChoiceChip("WAV") {}
        fun syncFmtRow() {
            styleChoiceChip(contMp4, taskContainer == "mp4")
            styleChoiceChip(contMkv, taskContainer == "mkv")
            styleChoiceChip(audMp3, taskAudioFmt == "mp3")
            styleChoiceChip(audFlac, taskAudioFmt == "flac")
            styleChoiceChip(audWav, taskAudioFmt == "wav")
        }
        contMp4.setOnClickListener { taskContainer = "mp4"; syncFmtRow() }
        contMkv.setOnClickListener { taskContainer = "mkv"; syncFmtRow() }
        audMp3.setOnClickListener { taskAudioFmt = "mp3"; btnAudioMode.text = "Audio Only (MP3)"; syncFmtRow() }
        audFlac.setOnClickListener { taskAudioFmt = "flac"; btnAudioMode.text = "Audio Only (FLAC)"; syncFmtRow() }
        audWav.setOnClickListener { taskAudioFmt = "wav"; btnAudioMode.text = "Audio Only (WAV)"; syncFmtRow() }
        syncFmtRow()
        listOf(contMp4, contMkv, audMp3, audFlac, audWav).forEachIndexed { i, v ->
            fmtRow.addView(v, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i < 4) marginEnd = dp(5) })
        }
        proMediaPanel.addView(fmtRow)

        val flagsRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        lateinit var chapChip: TextView
        lateinit var thumbChip: TextView
        chapChip = createChoiceChip("Split Chapters") {
            taskSplitChapters = !taskSplitChapters
            styleChoiceChip(chapChip, taskSplitChapters)
        }
        thumbChip = createChoiceChip("Save Cover JPG") {
            taskSaveThumb = !taskSaveThumb
            styleChoiceChip(thumbChip, taskSaveThumb)
        }
        styleChoiceChip(chapChip, false)
        styleChoiceChip(thumbChip, false)
        flagsRow1.addView(chapChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        flagsRow1.addView(thumbChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        proMediaPanel.addView(flagsRow1)

        val flagsRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        lateinit var playlistChip: TextView
        lateinit var liveChip: TextView
        playlistChip = createChoiceChip("Full Playlist") {
            taskPlaylistMode = !taskPlaylistMode
            styleChoiceChip(playlistChip, taskPlaylistMode)
        }
        liveChip = createChoiceChip("Live From Start") {
            taskLiveFromStart = !taskLiveFromStart
            styleChoiceChip(liveChip, taskLiveFromStart)
        }
        styleChoiceChip(playlistChip, false)
        styleChoiceChip(liveChip, false)
        flagsRow2.addView(playlistChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        flagsRow2.addView(liveChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        proMediaPanel.addView(flagsRow2)

        val playlistItemsInput = styledInput("", "Playlist Items Range (optional, e.g. 1-10 or 1,3,5)").apply {
            setSingleLine(true)
        }
        proMediaPanel.addView(playlistItemsInput)

        lateinit var proToggleBtn: TextView
        proToggleBtn = createChoiceChip(
            "Pro Studio Options (Codec · Chapters · Playlist · FLAC/WAV)",
            KestrelIcons.Brand.STUDIO_TOOLS
        ) {
            proStudioExpanded = !proStudioExpanded
            styleChoiceChip(proToggleBtn, proStudioExpanded)
            proMediaPanel.visibility = if (proStudioExpanded) View.VISIBLE else View.GONE
        }
        styleChoiceChip(proToggleBtn, false)
        mediaOptionsContainer.addView(proToggleBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        mediaOptionsContainer.addView(proMediaPanel)

        updateModeUi()
        root.addView(mediaOptionsContainer)

        // Engine switcher pill when user pasted a URL (allows forcing Direct + Mirrors Aria2 vs Media yt-dlp)
        var forceDirectMode = (detectedKind == TaskKind.DIRECT)
        lateinit var mirrorsBoxWrapper: LinearLayout

        if (detectedKind != TaskKind.TORRENT) {
            val engineToggle = TextView(this).apply {
                fun syncEngineToggle(tv: TextView) {
                    if (forceDirectMode) {
                        tv.text = "Engine: Direct + Mirrors (${getSavedConnections()}× Aria2c) — tap to switch to Video Extractor"
                        setLeadingIcon(tv, KestrelIcons.Brand.BOLT_SPEED, "#AAB7C7", 13, 5)
                    } else {
                        tv.text = "Engine: Smart Media Extractor (yt-dlp + FFmpeg) — tap to force Direct + Mirrors"
                        setLeadingIcon(tv, KestrelIcons.Brand.VIDEO_FILM, "#AAB7C7", 13, 5)
                    }
                }
                textSize = 11.5f
                setTextColor(Color.parseColor("#AAB7C7"))
                setPadding(0, dp(4), 0, dp(10))
                syncEngineToggle(this)
                setOnClickListener {
                    forceDirectMode = !forceDirectMode
                    detectedKind = if (forceDirectMode) TaskKind.DIRECT else TaskKind.MEDIA
                    mediaOptionsContainer.visibility = if (forceDirectMode) View.GONE else View.VISIBLE
                    mirrorsBoxWrapper.visibility = if (forceDirectMode) View.VISIBLE else View.GONE
                    syncEngineToggle(this)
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
                    setTextColor(Color.parseColor("#BE273D"))
                    setPadding(0, dp(2), 0, dp(6))
                }
            )
            addView(mirrorsInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            addView(trackersInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        }
        lateinit var mirrorsToggleBtn: TextView
        mirrorsToggleBtn = createChoiceChip(
            if (detectedKind == TaskKind.TORRENT) "+ Add WebSeed Mirrors / Extra Trackers" else "+ Add Mirror URLs (Multi-Server Swarm)",
            KestrelIcons.Brand.MIRROR_GLOBE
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

        // Optional Advanced Network / Headers / Per-Task Speed Cap & Connections
        var netAdvExpanded = false
        var taskConnections = getSavedConnections()
        val taskSpeedInput = styledInput("", "Per-task speed limit (optional, e.g. 5M or 800K)").apply {
            setSingleLine(true)
        }
        val taskHeadersInput = styledInput("", "Custom HTTP Headers (optional, Key: Value per line)").apply {
            setSingleLine(false)
            maxLines = 3
        }
        val netAdvBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedRect("#0C121D", dp(14), "#26A0AEC0")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
        }
        netAdvBox.addView(fieldLabel("Parallel Connections Override"))
        val connRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val connChips = mutableMapOf<Int, TextView>()
        fun syncConns() = connChips.forEach { (k, v) -> styleChoiceChip(v, k == taskConnections) }
        listOf(4, 8, 16, 32).forEachIndexed { idx, cVal ->
            val ch = createChoiceChip("${cVal}×") { taskConnections = cVal; syncConns() }
            connChips[cVal] = ch
            connRow.addView(ch, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (idx < 3) marginEnd = dp(6) })
        }
        syncConns()
        netAdvBox.addView(connRow)
        netAdvBox.addView(taskSpeedInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        netAdvBox.addView(taskHeadersInput)

        lateinit var netAdvToggle: TextView
        netAdvToggle = createChoiceChip(
            "Network & Headers Override (${taskConnections}× · Speed Cap · Headers)",
            KestrelIcons.Brand.BOLT_SPEED
        ) {
            netAdvExpanded = !netAdvExpanded
            styleChoiceChip(netAdvToggle, netAdvExpanded)
            netAdvBox.visibility = if (netAdvExpanded) View.VISIBLE else View.GONE
        }
        styleChoiceChip(netAdvToggle, false)
        root.addView(netAdvToggle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        root.addView(netAdvBox)

        // Selective Torrent File-Tree Picker (for .torrent files & remote .torrent URLs)
        val isMagnet = localTorrentPath.isNullOrBlank() && StandaloneEngine.normalizeMagnetOrUrl(rawUrl).startsWith("magnet:?", true)
        var selectedTorrentIndicesSpec: String? = null
        if (detectedKind == TaskKind.TORRENT) {
            val torrentPickerBtn = createChoiceChip(
                "Inspect & Select Specific Files Inside Torrent",
                KestrelIcons.Brand.TORRENT_MAGNET
            ) {}
            torrentPickerBtn.setOnClickListener {
                if (isMagnet && getSavedProxyUrl().isNotBlank()) {
                    Toast.makeText(this@MainActivity, "Magnet inspection is unavailable with an app proxy; use a system VPN or a .torrent file.", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                torrentPickerBtn.isEnabled = false
                Toast.makeText(this@MainActivity, if (isMagnet) "Fetching magnet metadata from peers (up to 60 seconds)…" else "Reading torrent file tree…", Toast.LENGTH_LONG).show()
                uiScope.launch {
                    val entries = try {
                        if (isMagnet) StandaloneEngine.inspectMagnetFiles(this@MainActivity, StandaloneEngine.normalizeMagnetOrUrl(rawUrl))
                        else StandaloneEngine.listTorrentFiles(this@MainActivity, localTorrentPath, rawUrl)
                    } finally { torrentPickerBtn.isEnabled = true }
                    if (!sheet.isShowing) return@launch
                    if (entries.isEmpty()) {
                        Toast.makeText(this@MainActivity, "Could not inspect files. Check peers, network, VPN guard or proxy; selection unchanged.", Toast.LENGTH_SHORT).show()
                    } else {
                        showTorrentFilePickerDialog(entries, selectedTorrentIndicesSpec) { spec ->
                            selectedTorrentIndicesSpec = spec
                            torrentPickerBtn.text = if (spec.isNullOrBlank()) {
                                "All ${entries.size} Torrent Files Selected"
                            } else {
                                "Selected Torrent File Indices: $spec"
                            }
                            styleChoiceChip(torrentPickerBtn, !spec.isNullOrBlank())
                        }
                    }
                }
            }
            styleChoiceChip(torrentPickerBtn, false)
            root.addView(torrentPickerBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }

        // Schedule / Off-Peak Night Queue Selector + Priority
        var chosenScheduleMode = "NOW" // "NOW", "1H", "NIGHT_1AM", "TOP_PRIORITY"
        root.addView(fieldLabel("Start Timing & Queue Priority"))
        val schedScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
        }
        val schedRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val schedChips = mutableListOf<Pair<String, TextView>>()
        fun syncSchedUi() {
            schedChips.forEach { (code, tv) -> styleChoiceChip(tv, chosenScheduleMode == code) }
        }
        listOf(
            Triple("NOW", "Start Now", KestrelIcons.Brand.PLAY_RESUME),
            Triple("TOP_PRIORITY", "Top Priority", KestrelIcons.Brand.ARROW_UP),
            Triple("1H", "In 1 Hour", KestrelIcons.Brand.CLOCK_WAIT),
            Triple("NIGHT_1AM", "Night Queue (1:00 AM)", KestrelIcons.Brand.CLOCK_WAIT)
        ).forEach { (code, lbl, ico) ->
            val chip = createChoiceChip(lbl, ico) {
                chosenScheduleMode = code
                syncSchedUi()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            }
            schedChips.add(code to chip)
            schedRow.addView(chip)
        }
        syncSchedUi()
        schedScroll.addView(schedRow)
        root.addView(schedScroll)

        // Download Directory
        root.addView(fieldLabel("Download Directory"))
        val dirInput = styledInput(getSavedDownloadDir(), StandaloneEngine.defaultDownloadDir)
        root.addView(dirInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(18) })

        // Action Buttons
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cancelBtn = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            setTextColor(Color.parseColor("#A4B2C3"))
            background = roundedRect("#131E30", dp(14), "#22FFFFFF")
            setOnClickListener { sheet.dismiss() }
        }
        val startBtn = Button(this).apply {
            text = "Start Download"
            isAllCaps = false
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(14))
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
                probeFinished = true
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
                refreshQualityDetails()
                refreshProbeSummaryLabel()
            }.onFailure {
                probeFinished = true
                val isIgNoCookie = StandaloneEngine.isInstagramUrl(rawUrl) && !StandaloneEngine.hasSavedCookies(this@MainActivity, "instagram")
                val hint = if (isIgNoCookie) {
                    "Ready · Tip: tap Sign-In if Instagram asks for login"
                } else {
                    "Ready to download (filename resolves automatically)"
                }
                qualityChipViews.forEach { (code, view) ->
                    val label = qualityOptions.firstOrNull { it.first == code }?.second ?: code
                    view.text = "$label\nSize unknown"
                }
                probeStatus.text = hint
                probeStatus.setTextColor(Color.parseColor("#A4B2C3"))
                applyAvailabilityAndResumeUi(
                    if (isIgNoCookie) AvailabilityStatus.LOGIN_REQUIRED else AvailabilityStatus.AVAILABLE,
                    if (isIgNoCookie) "Sign-In Recommended" else "Ready Online",
                    ResumeCapability.SUPPORTED,
                    "Resume Supported"
                )
            }
        }

        sheet.setOnDismissListener { probeJob.cancel() }

        fun startSelectedDownload(downloadQuality: String) {
            if (trimExpanded && detectedKind == TaskKind.MEDIA) {
                val start = trimStartInput.text.toString().trim()
                val end = trimEndInput.text.toString().trim()
                val startSecs = if (start.isBlank()) 0.0 else VideoQuality.trimSeconds(start)
                val endSecs = if (end.isBlank()) null else VideoQuality.trimSeconds(end)
                if (startSecs == null || (end.isNotBlank() && endSecs == null) ||
                    (endSecs != null && endSecs <= startSecs)) {
                    Toast.makeText(this, "Enter valid trim times; end must be after start.", Toast.LENGTH_LONG).show()
                    return
                }
            }
            probeJob.cancel()
            val chosenDir = dirInput.text.toString().trim().ifBlank { StandaloneEngine.defaultDownloadDir }
            saveDownloadDir(chosenDir)
            dirHintLabel.text = "Storage Vault: $chosenDir"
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
            val selectedTotal = if (detectedKind == TaskKind.MEDIA) 0L else currentSelectedBytes()
            val pInfo = probedInfoRef
            val customSpd = taskSpeedInput.text.toString().trim().takeIf { it.isNotEmpty() }
            val customHdrs = taskHeadersInput.text.toString().trim().takeIf { it.isNotEmpty() }
            val plItems = playlistItemsInput.text.toString().trim().takeIf { it.isNotEmpty() }
            urlInput.setText("")
            sheet.dismiss()
            enqueueStandaloneDownload(
                url = StandaloneEngine.normalizeMagnetOrUrl(rawUrl),
                title = chosenTitle,
                kind = detectedKind,
                quality = downloadQuality,
                audioOnly = isAudioOnly && detectedKind == TaskKind.MEDIA,
                videoOnly = isVideoOnly && detectedKind == TaskKind.MEDIA,
                downloadDir = chosenDir,
                localTorrentPath = localTorrentPath,
                mirrorUrls = parsedMirrors,
                extraTrackers = parsedTrackers,
                refererUrl = refererUrl,
                customCookies = customCookies,
                clipStart = startTrim,
                clipEnd = endTrim,
                embedSubtitles = embedSubs && detectedKind == TaskKind.MEDIA,
                sponsorBlockOverride = taskSponsorBlock,
                splitChapters = taskSplitChapters && detectedKind == TaskKind.MEDIA,
                saveThumbnailFile = taskSaveThumb && detectedKind == TaskKind.MEDIA,
                preferCodec = taskPreferCodec,
                containerOverride = taskContainer,
                audioFormatOverride = taskAudioFmt,
                playlistOverride = taskPlaylistMode || !plItems.isNullOrBlank(),
                playlistItemsSpec = plItems,
                selectTorrentFileIndices = selectedTorrentIndicesSpec,
                scheduledAfterMs = computeScheduledEpochMs(chosenScheduleMode),
                priority = if (chosenScheduleMode == "TOP_PRIORITY") 1 else 0,
                liveFromStart = taskLiveFromStart && detectedKind == TaskKind.MEDIA,
                connectionsOverride = taskConnections,
                speedLimitOverride = customSpd,
                customHeaders = customHdrs,
                thumbnailUrl = probedThumbUrl,
                initialTotalBytes = selectedTotal,
                initialAvailability = pInfo?.availability ?: AvailabilityStatus.CHECKING,
                initialAvailabilityDetail = pInfo?.availabilityDetail.orEmpty(),
                initialResumeCapability = pInfo?.resumeCapability ?: ResumeCapability.CHECKING,
                initialResumeDetail = pInfo?.resumeDetail.orEmpty()
            )
        }

        startBtn.setOnClickListener {
            val requested = VideoQuality.requestedHeight(selectedQuality)
            if (detectedKind != TaskKind.MEDIA || isAudioOnly || requested == null) {
                startSelectedDownload(selectedQuality)
            } else if (probeJob.isActive) {
                Toast.makeText(this, "Checking available video qualities; please wait…", Toast.LENGTH_SHORT).show()
            } else {
                val heights = if (isVideoOnly) probedInfoRef?.videoOnlyHeights.orEmpty() else probedInfoRef?.availableVideoHeights.orEmpty()
                if (requested in heights) {
                    startSelectedDownload(selectedQuality)
                } else {
                    val lower = VideoQuality.lowerHeight(requested, heights)
                    val message = if (heights.isEmpty()) {
                        "Available resolutions could not be verified. Kestrel tries ${requested}p first, then a lower quality or best available (which can be higher) if the requested format is unavailable."
                    } else {
                        "The probe did not find ${requested}p. It found up to ${heights.maxOrNull()}p " +
                            "for the best probe profile. If unavailable during download, Kestrel will try lower quality, then best available (which may be higher)."
                    }
                    val dialog = AlertDialog.Builder(this)
                        .setTitle("Requested quality not verified")
                        .setMessage(message)
                        .setNegativeButton("Cancel", null)
                        .setNeutralButton("Try ${requested}p") { _, _ -> startSelectedDownload(selectedQuality) }
                    if (lower != null) {
                        dialog.setPositiveButton("Use ${lower}p") { _, _ -> startSelectedDownload(lower.toString()) }
                    } else if (heights.isEmpty()) {
                        dialog.setPositiveButton("Use best available") { _, _ -> startSelectedDownload("best") }
                    }
                    dialog.show()
                }
            }
        }

        sheet.show()
    }

    /** Preview a progressive stream only; this is not the chosen output format. */
    private fun showTrimPreview(url: String, headers: Map<String, String>, startSec: Double, endSec: Double) {
        val video = android.widget.VideoView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            addView(TextView(this@MainActivity).apply {
                text = "Preview stream may differ from the download quality. Streaming uses data."
                setPadding(0, 0, 0, dp(8))
            })
            addView(video, LinearLayout.LayoutParams(MATCH_PARENT, dp(220)))
        }
        val dialog = AlertDialog.Builder(this).setTitle("Trim preview")
            .setView(container).setNegativeButton("Close", null).create()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val endMs = (endSec * 1000).toInt()
        val startMs = (startSec * 1000).toInt()
        val monitor = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (video.isPlaying && video.currentPosition >= endMs) {
                    dialog.dismiss()
                } else {
                    handler.postDelayed(this, 200)
                }
            }
        }
        video.setOnPreparedListener {
            video.seekTo(startMs)
            video.start()
            handler.post(monitor)
        }
        video.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "Preview could not play this stream. Try opening the source in your browser.", Toast.LENGTH_LONG).show()
            dialog.dismiss()
            true
        }
        video.setOnCompletionListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            handler.removeCallbacks(monitor)
            video.stopPlayback()
        }
        dialog.show()
        video.setVideoURI(Uri.parse(url), headers)
    }

    /**
     * Multi-Link Batch Grabber Sheet: Paste 2–30 Video, Direct File, Mirror, or Magnet links
     * at once (one per line) and queue all of them in a single tap!
     */
    private fun showBatchDownloadSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#111B2A", "#0B111A", dp(26), "#33BE273D")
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
            text = "Batch Multi-Link Grabber"
            textSize = 18f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#DADFE6"))
            setLeadingIcon(this, KestrelIcons.Brand.BATCH_LAYERS, KestrelIcons.GOLD_BRIGHT, 18, 7)
        })
        root.addView(TextView(this).apply {
            text = "Paste multiple video links, direct file URLs, or magnet:? links (one per line) to queue them all at once"
            textSize = 12f
            setTextColor(Color.parseColor("#BE273D"))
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
        bVidBtn = createChoiceChip("Video (${getSavedDefaultQuality()})", KestrelIcons.Brand.VIDEO_FILM) {
            batchAudioOnly = false
            styleChoiceChip(bVidBtn, true)
            styleChoiceChip(bAudBtn, false)
        }
        bAudBtn = createChoiceChip("MP3 Audio Only", KestrelIcons.Brand.AUDIO_WAVE) {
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
            setTextColor(Color.parseColor("#DADFE6"))
            background = roundedRect("#152134", dp(14))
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
            setTextColor(Color.parseColor("#090E17"))
            background = horizontalGradient("#E01634", "#B5172F", dp(14))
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
                background = gradientCard("#111B2A", "#090F18", dp(26), "#33BE273D")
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
        videoOnly: Boolean = false,
        localTorrentPath: String? = null,
        mirrorUrls: List<String> = emptyList(),
        extraTrackers: List<String> = emptyList(),
        refererUrl: String? = null,
        customCookies: String? = null,
        clipStart: String? = null,
        clipEnd: String? = null,
        embedSubtitles: Boolean = getAutoEmbedSubs(),
        sponsorBlockOverride: Boolean = getSponsorBlockEnabled(),
        splitChapters: Boolean = false,
        saveThumbnailFile: Boolean = false,
        preferCodec: String = "auto",
        containerOverride: String? = null,
        audioFormatOverride: String? = null,
        playlistOverride: Boolean = false,
        playlistItemsSpec: String? = null,
        selectTorrentFileIndices: String? = null,
        scheduledAfterMs: Long = 0L,
        priority: Int = 0,
        liveFromStart: Boolean = false,
        connectionsOverride: Int? = null,
        speedLimitOverride: String? = null,
        customHeaders: String? = null,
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
            videoOnly = videoOnly,
            audioFormat = audioFormatOverride ?: getSavedAudioFormat(),
            playlist = playlistOverride,
            playlistItemsSpec = playlistItemsSpec,
            selectTorrentFileIndices = selectTorrentFileIndices,
            priority = priority,
            scheduledAfterMs = scheduledAfterMs,
            container = containerOverride ?: getSavedContainer(),
            connections = (connectionsOverride ?: getSavedConnections()).coerceIn(1, 32),
            speedLimit = speedLimitOverride ?: getSavedSpeedLimit(),
            proxyUrl = getSavedProxyUrl(),
            btMaxPeers = getSavedBtMaxPeers(),
            btSeedMinutes = getSavedBtSeedMinutes(),
            sponsorBlock = sponsorBlockOverride,
            embedMetadata = getEmbedMetadataEnabled(),
            retriesCount = getSavedRetriesCount(),
            socketTimeoutSec = getSavedSocketTimeoutSec(),
            downloadDir = downloadDir,
            localTorrentPath = localTorrentPath,
            mirrorUrls = mirrorUrls,
            extraTrackers = extraTrackers,
            refererUrl = refererUrl,
            customCookies = customCookies,
            customHeaders = customHeaders,
            clipStart = clipStart,
            clipEnd = clipEnd,
            embedSubtitles = embedSubtitles,
            splitChapters = splitChapters,
            saveThumbnailFile = saveThumbnailFile,
            preferCodec = preferCodec,
            liveFromStart = liveFromStart,
            thumbnailUrl = thumbnailUrl,
            state = if (wifiBlocked) DownloadState.PAUSED else DownloadState.QUEUED,
            statusLine = if (wifiBlocked) "Paused · Wi-Fi Only Guard ON (tap Resume to override)" else "Waiting in queue…",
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
        brand: KestrelIcons.Brand? = null,
        onChanged: (Boolean) -> Unit
    ): LinearLayout {
        var current = initialValue
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#0E1623", dp(13), "#1FFFFFFF")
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
            setTextColor(Color.parseColor("#DADFE6"))
            if (brand != null) {
                setLeadingIcon(this, brand, KestrelIcons.GOLD_PRIMARY, 15, 6)
            }
        })
        textCol.addView(TextView(this).apply {
            text = subtitle
            textSize = 11f
            setTextColor(Color.parseColor("#899BB1"))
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
                pill.setTextColor(Color.parseColor("#090E17"))
                pill.background = horizontalGradient("#E01634", "#B5172F", dp(999))
            } else {
                pill.text = "OFF"
                pill.setTextColor(Color.parseColor("#94A4B8"))
                pill.background = roundedRect("#152236", dp(999), "#26FFFFFF")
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

        // Sticky Header (always reachable at top, with instant Close button!)
        val stickyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(18), dp(10))
            background = roundedRect("#111B2A", dp(0))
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
            text = "Kestrel Advanced Settings"
            textSize = 19f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#DADFE6"))
            setLeadingIcon(this, KestrelIcons.Brand.SETTINGS, KestrelIcons.GOLD_BRIGHT, 18, 7)
        })
        titleCol.addView(TextView(this).apply {
            text = "32× Engine · Queue · 8K/Audio · Torrents · Browser · Privacy"
            textSize = 11.5f
            setTextColor(Color.parseColor("#BE273D"))
            setPadding(0, dp(2), 0, 0)
        })
        val closeTopBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.CANCEL_STOP, 16, "#D0D7DF"))
            background = roundedRect("#18253B", dp(999), "#28FFFFFF")
            setPadding(dp(10), dp(10), dp(10), dp(10))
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
            background = roundedRect("#0E1623", dp(15), "#26BE273D")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        socialCard.addView(TextView(this).apply {
            text = if (connectedApps.isNotEmpty()) {
                "Connected via Kestrel Single Sign-On:\n${connectedApps.joinToString("  ·  ")}"
            } else if (cookieStatus) {
                "Kestrel Unified Session Vault active across Built-in Browser, yt-dlp & Aria2c"
            } else {
                "Sign in ONCE inside Kestrel to unlock YouTube, Drive, Instagram, Facebook, Threads, X, TikTok & Reddit across Browser & download engines."
            }
            textSize = 12f
            setTextColor(Color.parseColor(if (cookieStatus) "#BE273D" else "#BEC8D4"))
            setPadding(0, 0, 0, dp(10))
            if (cookieStatus) {
                setLeadingIcon(this, KestrelIcons.Brand.CHECK_VERIFIED, "#BE273D", 14, 6)
            }
        })
        val socialBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val loginIgBtn = Button(this).apply {
            text = "Connect Apps"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#090E17"))
            background = horizontalGradient("#E01634", "#CB112D", dp(11))
            setLeadingIcon(this, KestrelIcons.Brand.ACCOUNT_SHIELD, "#090E17", 14, 6)
            setOnClickListener {
                sheet.dismiss()
                showSocialAccountsSheet()
            }
        }
        val importCookiesBtn = Button(this).apply {
            text = "Import cookies.txt"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.parseColor("#DADFE6"))
            background = roundedRect("#18253B", dp(11), "#28FFFFFF")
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
                setTextColor(Color.parseColor("#E30E2E"))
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
            "Wi-Fi / Unmetered Only Guard",
            "Auto-pause new downloads when on mobile data to prevent cellular overages",
            chosenWifiOnly,
            KestrelIcons.Brand.WIFI_SIGNAL
        ) { chosenWifiOnly = it })

        // Background Unrestricted Mode Card (prevents OEM Doze / Swipe freeze)
        val bgOk = isIgnoringBatteryOptimizations()
        val bgCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#0E1623", dp(13), if (bgOk) "#33BE273D" else "#4DFFD580")
            setPadding(dp(13), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val bgTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) }
        }
        val bgHex = if (bgOk) "#E01634" else "#FFD580"
        bgTextCol.addView(TextView(this).apply {
            text = if (bgOk) "Unrestricted Background Engine: Active" else "Background Battery Protection: Restricted"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(bgHex))
            setLeadingIcon(this, if (bgOk) KestrelIcons.Brand.SHIELD else KestrelIcons.Brand.ABOUT_INFO, bgHex, 15, 6)
        })
        bgTextCol.addView(TextView(this).apply {
            text = "Keeps downloads running smoothly when Kestrel is swiped away or screen is locked"
            textSize = 11f
            setTextColor(Color.parseColor("#899BB1"))
            setPadding(0, dp(2), 0, 0)
        })
        bgCard.addView(bgTextCol)
        bgCard.addView(smallActionBtn(
            if (bgOk) "Enabled" else "Allow",
            if (bgOk) "#BE273D" else "#FFD580",
            if (bgOk) KestrelIcons.Brand.CHECK_VERIFIED else KestrelIcons.Brand.SHIELD
        ) {
            requestUnrestrictedBackgroundAccess()
        })
        root.addView(bgCard)

        var chosenSmartSubfolders = prefs().getBoolean("smart_subfolders_enabled", false)
        root.addView(buildSettingsToggleRow(
            "Smart Category Subfolders (Auto-Organizer)",
            "Automatically sort finished downloads into /Videos, /Music, /Torrents, /APKs, /Archives & /Images",
            chosenSmartSubfolders,
            KestrelIcons.Brand.FOLDER
        ) { chosenSmartSubfolders = it })

        root.addView(buildSettingsToggleRow(
            "Smart Clipboard Link Banner",
            "Automatically detect copied video, file, or magnet links when opening Kestrel",
            chosenClipboardDetect,
            KestrelIcons.Brand.LINK_CHAIN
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
        val qualPresetList = listOf("best" to "Best", "8640" to "16K", "4320" to "8K", "2160" to "4K", "1080" to "1080p", "720" to "720p", "480" to "480p")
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
            "Auto-Embed Subtitles",
            "Automatically fetch & mux English/auto captions into downloaded videos",
            chosenEmbedSubs,
            KestrelIcons.Brand.SUBTITLES_CC
        ) { chosenEmbedSubs = it })

        root.addView(buildSettingsToggleRow(
            "Embed Metadata & Cover Art",
            "Write artist/title tags and album cover thumbnails into audio & video files",
            chosenEmbedMeta,
            KestrelIcons.Brand.AUDIO_WAVE
        ) { chosenEmbedMeta = it })

        root.addView(buildSettingsToggleRow(
            "SponsorBlock (Auto-Remove Sponsors)",
            "Automatically strip in-video sponsor & self-promo segments on YouTube via FFmpeg",
            chosenSponsorBlock,
            KestrelIcons.Brand.FORWARD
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
            "Built-in Ad & Popup Shield",
            "Block ad networks, trackers & invisible redirect popups inside Browser",
            chosenAdBlock,
            KestrelIcons.Brand.SHIELD_ADBLOCK
        ) { chosenAdBlock = it })

        root.addView(buildSettingsToggleRow(
            "Default Desktop User-Agent",
            "Request desktop layouts by default inside Kestrel Browser",
            chosenDesktopUa,
            KestrelIcons.Brand.PC_LAN
        ) { chosenDesktopUa = it })

        root.addView(buildSettingsToggleRow(
            "Show Quick-Launch Site Strip",
            "Display quick site shortcuts under the address bar (auto-hides on scroll)",
            chosenQuickBar,
            KestrelIcons.Brand.BOLT_SPEED
        ) { chosenQuickBar = it })

        val clearCacheRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        val clearWebBtn = Button(this).apply {
            text = "Clear Browser Cache"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(Color.parseColor("#DADFE6"))
            background = roundedRect("#162236", dp(11), "#26FFFFFF")
            setLeadingIcon(this, KestrelIcons.Brand.TRASH_DELETE, "#DADFE6", 14, 5)
            setOnClickListener {
                if (::browserWebView.isInitialized) browserWebView.clearCache(true)
                cacheDir.walkBottomUp().filter { it.isFile && it != cacheDir }.forEach { runCatching { it.delete() } }
                Toast.makeText(this@MainActivity, "Cleared Browser & temp cache!", Toast.LENGTH_SHORT).show()
            }
        }
        val openPcTabBtn = Button(this).apply {
            text = "Configure PC / LAN"
            isAllCaps = false
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#BE273D"))
            background = roundedRect("#111B2A", dp(11), "#33BE273D")
            setLeadingIcon(this, KestrelIcons.Brand.PC_LAN, "#BE273D", 14, 5)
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
            text = "Update yt-dlp Extractor (Nightly — Best for IG/YT)"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#BE273D"))
            background = roundedRect("#101A29", dp(12), "#4DBE273D")
            setLeadingIcon(this, KestrelIcons.Brand.REFRESH, "#BE273D", 15, 6)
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
            text = "Check for Kestrel APK Update (Installed v${BuildConfig.VERSION_NAME})"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#AAB7C7"))
            background = roundedRect("#131F31", dp(12), "#4DAAB7C7")
            setLeadingIcon(this, KestrelIcons.Brand.DOWNLOAD_IMPORT, "#AAB7C7", 15, 6)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) }
            setOnClickListener {
                handleCheckForKestrelUpdate(onStartDownload = { sheet.dismiss() })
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
            background = roundedRect("#0C121D", dp(0))
        }
        val saveBtn = Button(this).apply {
            text = "Save All Settings"
            isAllCaps = false
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#090E17"))
            background = horizontalGradient("#E01634", "#B5172F", dp(14))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setLeadingIcon(this, KestrelIcons.Brand.CHECK_VERIFIED, "#090E17", 16, 6)
            setOnClickListener {
                val d = dirEdit.text.toString().trim().ifBlank { StandaloneEngine.defaultDownloadDir }
                saveDownloadDir(d)
                prefs().edit().putBoolean("smart_subfolders_enabled", chosenSmartSubfolders).apply()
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
                applyDesktopModeToAllTabs(chosenDesktopUa)
                syncBrowserToolbarStates()
                dirHintLabel.text = "Storage Vault: $d"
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

    private fun handleCheckForKestrelUpdate(onStartDownload: (() -> Unit)? = null) {
        val installedVer = BuildConfig.VERSION_NAME
        Toast.makeText(this, "Checking GitHub Releases (installed v$installedVer)…", Toast.LENGTH_SHORT).show()
        uiScope.launch {
            val info = StandaloneEngine.checkLatestReleaseApk(installedVer)
            when {
                info == null -> {
                    Toast.makeText(this@MainActivity, "Could not reach GitHub Releases right now.", Toast.LENGTH_LONG).show()
                }
                !info.isNewer -> {
                    Toast.makeText(
                        this@MainActivity,
                        "You are already on the latest Kestrel version (v$installedVer)!",
                        Toast.LENGTH_LONG
                    ).show()
                }
                else -> {
                    onStartDownload?.invoke()
                    Toast.makeText(
                        this@MainActivity,
                        "New Kestrel v${info.latestVersion} found! Downloading APK — tap Open when complete.",
                        Toast.LENGTH_LONG
                    ).show()
                    enqueueStandaloneDownload(
                        url = info.apkUrl,
                        title = "Kestrel-Android-v${info.latestVersion}",
                        kind = TaskKind.DIRECT,
                        quality = "best",
                        audioOnly = false,
                        downloadDir = getSavedDownloadDir()
                    )
                }
            }
        }
    }

    // =========================================================================
    // About Us Sheet & Contact Cards (Muhammad Rehan & Muhammad Adnan)
    // =========================================================================

    private fun showAboutUsSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#121D2E", "#090F18", dp(26), KestrelIcons.STROKE_GOLD)
            setPadding(dp(20), dp(16), dp(20), dp(28))
        }

        root.addView(
            View(this).apply { background = roundedRect("#40A0AEC0", dp(99)) },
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
            background = gradientCard("#152135", "#0C121D", dp(14), KestrelIcons.STROKE_GOLD)
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(50)).apply { marginEnd = dp(14) }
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
            text = "About ${getString(R.string.app_name)}"
            KestrelIcons.applyCalligraphicHeading(this, 21f, KestrelIcons.GOLD_BRIGHT)
        })
        val appVerLabel = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault(BuildConfig.VERSION_NAME)
        brandTextCol.addView(TextView(this).apply {
            text = "Sovereign All-in-One Media, Torrent & Browser Suite · v$appVerLabel"
            textSize = 11.5f
            typeface = KestrelIcons.calligraphicSerifItalic
            setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
        })
        brandRow.addView(logoBox)
        brandRow.addView(brandTextCol)
        root.addView(brandRow)

        root.addView(buildAboutUsCard(compact = false))

        val ghRow = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.GITHUB,
            "Open Official Kestrel GitHub Repository",
            textHex = "#DADFE6",
            bgHex = "#131D2E",
            strokeHex = KestrelIcons.STROKE_GOLD,
            iconSizeDp = 16
        ) {
            sheet.dismiss()
            switchTab(Tab.BROWSER)
            navigateBrowserTo("https://github.com/DarkStorm909/Kestrel")
        }.apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        root.addView(ghRow)

        val closeBtn = Button(this).apply {
            text = "Close"
            isAllCaps = false
            textSize = 14f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(14))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(14)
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
                background = roundedRect("#101A29", dp(16), KestrelIcons.STROKE_GOLD)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (idx < developers.lastIndex) bottomMargin = dp(10)
                }
            }

            card.addView(TextView(this).apply {
                text = personName
                KestrelIcons.applyCalligraphicHeading(this, if (compact) 15.5f else 17f, KestrelIcons.GOLD_BRIGHT)
            })

            card.addView(TextView(this).apply {
                text = "Direct Contact · $phone"
                textSize = 13f
                setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
                setPadding(0, dp(4), 0, dp(10))
            })

            val actionsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val callBtn = KestrelIcons.createIconChip(
                this,
                KestrelIcons.Brand.PHONE_CALL,
                "Call",
                textHex = "#DADFE6",
                bgHex = "#162338",
                strokeHex = "#2EA0AEC0",
                iconSizeDp = 14
            ) {
                runCatching { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone"))) }
            }.apply {
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(9), dp(14), dp(9))
            }

            val waBtn = KestrelIcons.createIconChip(
                this,
                KestrelIcons.Brand.CHAT_WHATSAPP,
                "WhatsApp",
                textHex = "#070C13",
                bgHex = KestrelIcons.GOLD_PRIMARY,
                strokeHex = KestrelIcons.GOLD_BRIGHT,
                iconSizeDp = 14
            ) {
                val digits = phone.trimStart('+')
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits"))) }
            }.apply {
                gravity = Gravity.CENTER
                background = horizontalGradient("#C8D0DA", "#7F92A9", dp(11))
                setPadding(dp(14), dp(9), dp(14), dp(9))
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
            textSize = 12f
            typeface = KestrelIcons.calligraphicSerifBoldItalic
            letterSpacing = 0.04f
            setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
            setPadding(0, dp(4), 0, dp(8))
            setLeadingIcon(this, KestrelIcons.Brand.SPARKLE, KestrelIcons.GOLD_PRIMARY, 12, 6)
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
            setBackgroundColor(Color.parseColor("#090D15"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#0F1725", 0)
            setPadding(dp(14), dp(38), dp(14), dp(10))
        }

        lateinit var loginWeb: WebView
        lateinit var connectedSummaryBar: TextView
        val siteBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        fun refreshConnectedBanner() {
            val statuses = StandaloneEngine.getDetailedAccountStatuses(this)
            val connectedCount = statuses.count { it.connected }
            connectedSummaryBar.text = if (connectedCount > 0) {
                "Connected ($connectedCount/${statuses.size}): " +
                    statuses.filter { it.connected }.joinToString(" · ") { it.title } +
                    "\nNote: Google unlocks YouTube/Drive & 'Continue with Google'; Meta (Instagram/Facebook) requires signing in once on its tab below."
            } else {
                "Sign in below — Kestrel automatically syncs your session across Kestrel Browser, yt-dlp & Aria2c!"
            }
            connectedSummaryBar.setTextColor(
                Color.parseColor(if (connectedCount > 0) "#E01634" else "#9FADBF")
            )
            setLeadingIcon(
                connectedSummaryBar,
                if (connectedCount > 0) KestrelIcons.Brand.CHECK_VERIFIED else KestrelIcons.Brand.ACCOUNT_SHIELD,
                if (connectedCount > 0) "#E01634" else "#9FADBF",
                14,
                6
            )
            siteBar.removeAllViews()
            statuses.forEach { st ->
                val shortLbl = st.title.substringBefore(" ·").substringBefore(" &").substringBefore(" /")
                val badgeLbl = if (st.connected) "$shortLbl (Active)" else shortLbl
                val chip = KestrelIcons.createIconChip(
                    this@MainActivity,
                    brandForAccountId(st.id),
                    badgeLbl,
                    textHex = if (st.connected) KestrelIcons.EMERALD_OK else "#DAE0E7",
                    bgHex = if (st.connected) "#0F1724" else "#121C2D",
                    strokeHex = if (st.connected) "#4DB52238" else "#26A0AEC0",
                    iconSizeDp = 14
                ) {
                    loginWeb.loadUrl(if (st.connected) st.homeUrl else st.loginUrl)
                }
                siteBar.addView(
                    chip,
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
                )
            }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Kestrel Unified Account Vault"
            KestrelIcons.applyCalligraphicHeading(this, 16.5f, KestrelIcons.GOLD_BRIGHT)
        })
        titleCol.addView(TextView(this).apply {
            text = "Sign in once · Auto-synced across Browser, yt-dlp & Aria2c"
            textSize = 11f
            setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
        })

        val closeBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.CANCEL_STOP, 18, "#A4B2C3"))
            setPadding(dp(10), dp(8), dp(12), dp(8))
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
            setTextColor(Color.parseColor("#090E17"))
            background = horizontalGradient("#E01634", "#B5172F", dp(11))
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
                        videoOnly = failed.videoOnly,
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
            setBackgroundColor(Color.parseColor("#0D1521"))
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        refreshConnectedBanner()
        container.addView(connectedSummaryBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Scrollable Ecosystem & App Switcher Bar with live Connected indicators!
        val siteScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor("#0C131F"))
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
        val streamQualityTv: TextView?,
        val availTv: TextView,
        val resTv: TextView,
        val metaTv: TextView,
        val speedEtaTv: TextView,
        val progressBar: ProgressBar?
    )

    private var lastQueueStructureKey: String = ""
    private val activeTaskCardMap = HashMap<String, TaskCardRefs>()

    private fun streamQualityLabel(task: DownloadTask): String =
        if (task.reportedVideoHeight > 0) "Reported video stream: ${task.reportedVideoHeight}p"
        else "Reported video stream: unknown"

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
                add(task.statusLine.takeIf { it.contains("Wi-Fi", true) } ?: "Paused")
                if (sizeSummary.isNotEmpty()) add(sizeSummary)
            }.joinToString("  ·  ")
            DownloadState.MERGING -> buildList {
                add(task.statusLine.ifBlank { "Merging Video + Audio with FFmpeg…" })
                if (sizeSummary.isNotEmpty()) add(sizeSummary)
            }.joinToString("  ·  ")
            DownloadState.COMPLETE -> {
                val finalSz = task.outputPath?.let { File(it).takeIf { f -> f.exists() }?.length() }
                    ?: task.totalBytes
                buildList {
                    if (finalSz > 0L) add(StandaloneEngine.formatBytes(finalSz))
                    add("Saved to Kestrel")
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
                if (liveSpeedLabel.isNotBlank()) add(liveSpeedLabel) else add("Connecting…")
                if (task.etaSeconds > 0) add("ETA ${formatEta(task.etaSeconds)}")
            }.joinToString("  ·  ")
            DownloadState.MERGING -> "FFmpeg Muxing"
            DownloadState.PAUSED -> "Tap Resume"
            DownloadState.QUEUED, DownloadState.FETCHING -> "Queued"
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
                refs.streamQualityTv?.text = streamQualityLabel(task)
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
                background = roundedRect("#0E1623", dp(13), "#4DFFD580")
                setPadding(dp(12), dp(9), dp(10), dp(9))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = dp(9)
                }
            }
            bgBanner.addView(TextView(this).apply {
                text = "Keep downloads alive when swiped away: Enable Unrestricted Background"
                textSize = 11.5f
                setTextColor(Color.parseColor("#C8D1DB"))
                setLeadingIcon(this, KestrelIcons.Brand.SHIELD, "#C8D1DB", 14, 6)
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            })
            bgBanner.addView(smallActionBtn("Allow", "#E01634", KestrelIcons.Brand.CHECK_VERIFIED) {
                requestUnrestrictedBackgroundAccess()
            })
            tasksListLayout.addView(bgBanner)
        }

        if (tasks.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = gradientCard("#111B2B", "#090F18", dp(22), KestrelIcons.STROKE_GOLD)
                setPadding(dp(24), dp(36), dp(24), dp(36))
            }
            emptyCard.addView(TextView(this).apply {
                text = "Kestrel Raven Edition Queue"
                textSize = 11.5f
                typeface = KestrelIcons.calligraphicSerifItalic
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
            })
            emptyCard.addView(TextView(this).apply {
                text = "Sovereign Media, Torrent & Mirror Engine Ready"
                KestrelIcons.applyCalligraphicHeading(this, 18f, KestrelIcons.GOLD_BRIGHT)
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, 0)
            })
            emptyCard.addView(TextView(this).apply {
                text = "• Tap 'Browser' above for Full-Screen IDM Video & Stream Grabbing + Pull-to-Refresh\n" +
                    "• 8K / 4K Videos, SponsorBlock, Chapters & Lossless Audio (${getSavedAudioFormat().uppercase()}) across 1,800+ sites\n" +
                    "• ${getSavedConnections()}× Parallel Multi-Mirror Files & Standalone BitTorrent / Magnet DHT\n" +
                    "• Tap 'Studio' for organized Torrent, Batch, Account Vault, Maintenance & About tools"
                textSize = 12f
                gravity = Gravity.CENTER
                setLineSpacing(dp(3).toFloat(), 1f)
                setTextColor(Color.parseColor("#A0AEBF"))
                setPadding(0, dp(10), 0, dp(14))
            })

            val quickLaunchRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            quickLaunchRow.addView(
                KestrelIcons.createIconChip(
                    this,
                    KestrelIcons.Brand.MIRROR_GLOBE,
                    "Open Browser",
                    textHex = "#070C13",
                    bgHex = KestrelIcons.GOLD_PRIMARY,
                    strokeHex = KestrelIcons.GOLD_BRIGHT,
                    iconSizeDp = 15
                ) { switchTab(Tab.BROWSER) }.apply {
                    background = horizontalGradient("#C8D0DA", "#7F92A9", dp(12))
                    setPadding(dp(15), dp(10), dp(15), dp(10))
                    layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) }
                }
            )
            quickLaunchRow.addView(
                KestrelIcons.createIconChip(
                    this,
                    KestrelIcons.Brand.STUDIO_TOOLS,
                    "Command Studio",
                    textHex = KestrelIcons.GOLD_BRIGHT,
                    bgHex = "#131D2E",
                    strokeHex = KestrelIcons.STROKE_GOLD,
                    iconSizeDp = 15
                ) { switchTab(Tab.STUDIO) }.apply {
                    setPadding(dp(15), dp(10), dp(15), dp(10))
                }
            )
            emptyCard.addView(quickLaunchRow)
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
            QueueFilter.ACTIVE to "Active (${activeTasks.size})",
            QueueFilter.PAUSED to "Paused (${pausedTasks.size})",
            QueueFilter.COMPLETED to "Completed (${completedTasks.size})",
            QueueFilter.FAILED to "Failed (${failedTasks.size})"
        )
        filterDefs.forEach { (flt, label) ->
            val selected = queueFilter == flt
            val chip = TextView(this).apply {
                text = label
                textSize = 11.5f
                typeface = KestrelIcons.editorialSerifBold
                setTextColor(Color.parseColor(if (selected) "#FFFFFF" else "#AAB7C6"))
                background = if (selected) {
                    horizontalGradient("#A80F2B", "#780B20", dp(999))
                } else {
                    roundedRect("#0F1827", dp(999), "#24A0AEC0")
                }
                setPadding(dp(13), dp(6), dp(13), dp(6))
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
                orientation = LinearLayout.VERTICAL
                background = roundedRect("#0D1420", dp(13), "#1FFFFFFF")
                setPadding(dp(12), dp(8), dp(12), dp(8))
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
                setTextColor(Color.parseColor("#9FADBF"))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }
            })
            val qBtnScroll = android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
            }
            val qBtnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            if (activeTasks.isNotEmpty()) {
                qBtnRow.addView(smallActionBtn("Pause All", "#FFD580", KestrelIcons.Brand.PAUSE) {
                    DownloadQueueManager.pauseAll(this)
                })
            }
            if (pausedTasks.isNotEmpty()) {
                qBtnRow.addView(smallActionBtn("Resume All", "#E01634", KestrelIcons.Brand.PLAY_RESUME) {
                    DownloadQueueManager.resumeAll(this)
                })
            }
            if (failedTasks.isNotEmpty()) {
                qBtnRow.addView(smallActionBtn("Retry Failed", "#AAB7C7", KestrelIcons.Brand.RETRY_CW) {
                    failedTasks.forEach { DownloadQueueManager.resumeTask(this, it) }
                })
            }
            if (finishedTasks.isNotEmpty()) {
                qBtnRow.addView(smallActionBtn("Clear Done", "#899BB1", KestrelIcons.Brand.TRASH_DELETE) {
                    tasks.removeAll(finishedTasks.toSet())
                    persistTasks()
                    renderTasks(force = true)
                })
            }
            qBtnScroll.addView(qBtnRow)
            queueControlBar.addView(qBtnScroll)
            tasksListLayout.addView(queueControlBar)
        }

        if (visibleTasks.isEmpty()) {
            tasksListLayout.addView(TextView(this).apply {
                text = "No downloads in this filter right now."
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#7A8EA6"))
                setPadding(dp(16), dp(32), dp(16), dp(32))
            })
            return
        }

        for (task in visibleTasks) {
            val borderHex = when (task.state) {
                DownloadState.ERROR -> "#4DE30E2E"
                DownloadState.PAUSED -> "#4DA0AEC0"
                DownloadState.COMPLETE -> "#4DB52238"
                DownloadState.DOWNLOADING, DownloadState.MERGING -> KestrelIcons.STROKE_GOLD
                else -> "#24A0AEC0"
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = gradientCard("#111B2C", "#0B111B", dp(18), borderHex)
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
                    background = roundedRect("#070B11", dp(10), KestrelIcons.STROKE_GOLD)
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(dp(56), dp(42)).apply { marginEnd = dp(10) }
                }
                loadThumbnailInto(task.thumbnailUrl, thumbImg, showWhenLoaded = false)
                topRow.addView(thumbImg)
            } else {
                val taskBrand = when {
                    task.kind == TaskKind.TORRENT -> KestrelIcons.Brand.TORRENT_MAGNET
                    task.url.contains("youtube.com", true) || task.url.contains("youtu.be", true) -> KestrelIcons.Brand.YOUTUBE
                    task.url.contains("github.com", true) -> KestrelIcons.Brand.GITHUB
                    task.url.contains("instagram.com", true) -> KestrelIcons.Brand.INSTAGRAM
                    task.url.contains("tiktok.com", true) -> KestrelIcons.Brand.TIKTOK
                    task.url.contains("x.com", true) || task.url.contains("twitter.com", true) -> KestrelIcons.Brand.X_TWITTER
                    task.url.contains("facebook.com", true) -> KestrelIcons.Brand.FACEBOOK
                    task.url.contains("reddit.com", true) -> KestrelIcons.Brand.REDDIT
                    task.kind == TaskKind.DIRECT -> KestrelIcons.Brand.MIRROR_GLOBE
                    else -> KestrelIcons.Brand.DOWNLOAD
                }
                val iconBox = FrameLayout(this).apply {
                    background = roundedRect("#0E1623", dp(10), "#2EA0AEC0")
                    layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(10) }
                    addView(
                        ImageView(this@MainActivity).apply {
                            setImageDrawable(KestrelIcons.drawable(this@MainActivity, taskBrand, 18))
                        },
                        FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                    )
                }
                topRow.addView(iconBox)
            }

            val titleTv = TextView(this).apply {
                text = task.title
                textSize = 14f
                typeface = KestrelIcons.editorialSerifBold
                setTextColor(Color.parseColor("#DADFE6"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            }

            // Prominent Live Percentage Counter Badge!
            val pctColor = when (task.state) {
                DownloadState.COMPLETE -> KestrelIcons.EMERALD_OK
                DownloadState.PAUSED -> KestrelIcons.GOLD_BRIGHT
                DownloadState.ERROR, DownloadState.CANCELED -> "#E30E2E"
                else -> KestrelIcons.GOLD_PRIMARY
            }
            val pctPillTv = TextView(this).apply {
                text = formatTaskPercentBadge(task)
                textSize = 12.5f
                typeface = Typeface.MONOSPACE
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.parseColor(pctColor))
                background = roundedRect("#131F31", dp(8), KestrelIcons.STROKE_GOLD)
                setPadding(dp(9), dp(4), dp(9), dp(4))
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            }

            val badgeLabel = when {
                task.kind == TaskKind.TORRENT -> "TORRENT"
                task.kind == TaskKind.DIRECT -> "DIRECT"
                task.audioOnly -> task.audioFormat.uppercase()
                task.quality == "8640" -> "REQ 16K"
                task.quality == "4320" -> "REQ 8K"
                task.quality == "2160" -> "REQ 4K"
                task.quality == "1440" -> "REQ 2K"
                task.quality == "best" -> "BEST AVAILABLE"
                else -> "REQ ${task.quality}P"
            }
            val badgeColor = when (task.kind) {
                TaskKind.TORRENT -> "#C2CBD7"
                TaskKind.DIRECT -> "#AAB7C7"
                TaskKind.MEDIA -> "#BE273D"
            }
            val badgeTv = TextView(this).apply {
                text = badgeLabel
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(badgeColor))
                background = roundedRect("#1FBE273D", dp(7))
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            topRow.addView(titleTv)
            topRow.addView(pctPillTv)
            topRow.addView(badgeTv)
            card.addView(topRow)

            // The request badge above is not evidence of the selected stream's resolution.
            val streamQualityTv = if (task.kind == TaskKind.MEDIA && !task.audioOnly) {
                TextView(this).apply {
                    text = streamQualityLabel(task)
                    textSize = 11f
                    setTextColor(Color.parseColor(KestrelIcons.TEXT_MUTED))
                    setPadding(0, dp(5), 0, 0)
                    card.addView(this)
                }
            } else null

            // Download Availability Status + Resume Support Status Pill Row!
            val statusCapRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(7)
                }
            }
            data class CapBadgeSpec(
                val text: String,
                val hex: String,
                val bg: String,
                val brand: KestrelIcons.Brand
            )
            val availSpec = when (task.availability) {
                AvailabilityStatus.AVAILABLE -> CapBadgeSpec(
                    task.availabilityDetail.ifBlank { "Available" },
                    "#E01634",
                    "#0F1725",
                    KestrelIcons.Brand.CHECK_VERIFIED
                )
                AvailabilityStatus.SWARM_READY -> CapBadgeSpec(
                    task.availabilityDetail.ifBlank { "Swarm Ready" },
                    "#DADFE6",
                    "#131F31",
                    KestrelIcons.Brand.TORRENT_MAGNET
                )
                AvailabilityStatus.LOGIN_REQUIRED -> CapBadgeSpec(
                    task.availabilityDetail.ifBlank { "Sign-In Needed" },
                    "#FFD580",
                    "#111B2C",
                    KestrelIcons.Brand.LOCK_KEY
                )
                AvailabilityStatus.UNAVAILABLE -> CapBadgeSpec(
                    task.availabilityDetail.ifBlank { "Unavailable" },
                    "#E30E2E",
                    "#2C141B",
                    KestrelIcons.Brand.CANCEL_STOP
                )
                AvailabilityStatus.CHECKING -> CapBadgeSpec(
                    if (task.state == DownloadState.COMPLETE) "Saved Offline" else "Checking Link…",
                    if (task.state == DownloadState.COMPLETE) "#E01634" else "#9FADBF",
                    "#121C2C",
                    if (task.state == DownloadState.COMPLETE) KestrelIcons.Brand.CHECK_VERIFIED else KestrelIcons.Brand.CLOCK_WAIT
                )
            }
            val resSpec = when (task.resumeCapability) {
                ResumeCapability.SUPPORTED -> CapBadgeSpec(
                    "Resume Supported",
                    "#BE273D",
                    "#0F1725",
                    KestrelIcons.Brand.RETRY_CW
                )
                ResumeCapability.UNSUPPORTED -> CapBadgeSpec(
                    "No Resume Support",
                    "#FFBE76",
                    "#111B2C",
                    KestrelIcons.Brand.ABOUT_INFO
                )
                ResumeCapability.CHECKING -> CapBadgeSpec(
                    if (task.kind == TaskKind.TORRENT) "Piece Resume" else "Resume Ready",
                    "#BE273D",
                    "#121C2C",
                    KestrelIcons.Brand.RETRY_CW
                )
            }
            val availTv = TextView(this).apply {
                text = availSpec.text
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.parseColor(availSpec.hex))
                background = roundedRect(availSpec.bg, dp(6), "#24FFFFFF")
                setPadding(dp(7), dp(3), dp(7), dp(3))
                setLeadingIcon(this, availSpec.brand, availSpec.hex, 11, 4)
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            }
            val resTv = TextView(this).apply {
                text = resSpec.text
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                setTextColor(Color.parseColor(resSpec.hex))
                background = roundedRect(resSpec.bg, dp(6), "#24FFFFFF")
                setPadding(dp(7), dp(3), dp(7), dp(3))
                setLeadingIcon(this, resSpec.brand, resSpec.hex, 11, 4)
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
                        DownloadState.ERROR -> Color.parseColor("#E30E2E")
                        DownloadState.PAUSED -> Color.parseColor("#FFD580")
                        DownloadState.COMPLETE -> Color.parseColor("#E01634")
                        else -> Color.parseColor("#C0C9D5")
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
                setTextColor(Color.parseColor("#BE273D"))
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
                    val tintHex = if (task.state == DownloadState.PAUSED) "#FFD580" else "#BE273D"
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
                streamQualityTv = streamQualityTv,
                availTv = availTv,
                resTv = resTv,
                metaTv = metaTv,
                speedEtaTv = speedEtaTv,
                progressBar = barRef
            )

            // Action Buttons (Crisp Vector Icons: Pause, Resume, Cancel, Open, Share, Link, Retry, Remove)
            val actScroll = android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
            }
            val actRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            actRow.addView(smallActionBtn("Link", "#899BB1", KestrelIcons.Brand.LINK_CHAIN) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Download URL", task.url))
                Toast.makeText(this, "Copied source link!", Toast.LENGTH_SHORT).show()
            })
            if (task.state == DownloadState.QUEUED) {
                actRow.addView(smallActionBtn("Top Priority", KestrelIcons.GOLD_BRIGHT, KestrelIcons.Brand.ARROW_UP) {
                    DownloadQueueManager.moveTaskToTopPriority(this, task)
                    Toast.makeText(this, "Moved '${task.title.take(24)}' to Top Priority!", Toast.LENGTH_SHORT).show()
                })
            }
            if (task.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING)) {
                actRow.addView(smallActionBtn("Pause", "#FFD580", KestrelIcons.Brand.PAUSE) {
                    pauseDownloadTask(task)
                })
            }
            if (task.state == DownloadState.PAUSED) {
                actRow.addView(smallActionBtn("Resume", "#E01634", KestrelIcons.Brand.PLAY_RESUME) {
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
                actRow.addView(smallActionBtn("Cancel", "#E30E2E", KestrelIcons.Brand.CANCEL_STOP) {
                    DownloadQueueManager.cancelTask(this, task)
                })
            }
            if (task.state == DownloadState.COMPLETE && !task.outputPath.isNullOrBlank()) {
                actRow.addView(smallActionBtn("Open", "#BE273D", KestrelIcons.Brand.PLAY_RESUME) {
                    openLocalFile(File(task.outputPath!!))
                })
                actRow.addView(smallActionBtn("Share", "#AAB7C7", KestrelIcons.Brand.SHARE_SEND) {
                    shareLocalFile(File(task.outputPath!!))
                })
            }
            // One-tap Connect Instagram / 1-Sign-In button right on the card if a site asked for login!
            if (task.state == DownloadState.ERROR && StandaloneEngine.isInstagramUrl(task.url)) {
                actRow.addView(smallActionBtn("Sign-In", "#E01634", KestrelIcons.Brand.LOCK_KEY) {
                    pendingRetryTask = task
                    showSocialAccountsSheet("https://www.instagram.com/accounts/login/")
                })
            }
            if (task.state in setOf(DownloadState.ERROR, DownloadState.CANCELED)) {
                actRow.addView(smallActionBtn("Retry", "#AAB7C7", KestrelIcons.Brand.RETRY_CW) {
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
                            videoOnly = task.videoOnly,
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
                actRow.addView(smallActionBtn("Remove", "#899BB1", KestrelIcons.Brand.TRASH_DELETE) {
                    tasks.remove(task)
                    persistTasks()
                    renderTasks(force = true)
                })
            }
            actScroll.addView(actRow)
            card.addView(actScroll)
            tasksListLayout.addView(card, lp)
        }
    }

    private fun classifySavedFileCategory(file: File): Pair<String, KestrelIcons.Brand> {
        val ext = file.extension.lowercase()
        return when (ext) {
            in setOf("mp4", "mkv", "webm", "mov", "avi", "flv", "ts") -> "VIDEO" to KestrelIcons.Brand.VIDEO_FILM
            in setOf("mp3", "m4a", "flac", "wav", "ogg", "opus", "aac") -> "AUDIO" to KestrelIcons.Brand.AUDIO_WAVE
            in setOf("apk", "xapk", "apks") -> "APK" to KestrelIcons.Brand.APK_PACKAGE
            in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "iso", "img") -> "ARCHIVE" to KestrelIcons.Brand.ARCHIVE_BOX
            in setOf("pdf", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv") -> "DOCS" to KestrelIcons.Brand.DOC_FILE
            in setOf("jpg", "jpeg", "png", "webp", "gif", "heic") -> "IMAGE" to KestrelIcons.Brand.IMAGE_PIC
            else -> "OTHER" to KestrelIcons.Brand.FOLDER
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
                        !it.absolutePath.contains(".KestrelVault") &&
                        !it.name.endsWith(".nomedia") &&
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
            background = gradientCard("#101A29", "#0B121D", dp(16), "#2EBE273D")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }
        storageCard.addView(TextView(this).apply {
            text = dir.absolutePath
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setTextColor(Color.parseColor("#BE273D"))
            setLeadingIcon(this, KestrelIcons.Brand.FOLDER, "#BE273D", 14, 6)
        })
        storageCard.addView(TextView(this).apply {
            val freeTxt = if (freeDiskBytes > 0L) "  ·  ${StandaloneEngine.formatBytes(freeDiskBytes)} Free" else ""
            text = "${allFiles.size} Saved Files  ·  ${StandaloneEngine.formatBytes(totalUsedBytes)} Used$freeTxt"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#DADFE6"))
            setPadding(0, dp(4), 0, dp(8))
        })
        val vaultQuickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        vaultQuickRow.addView(smallActionBtn(
            if (KestrelSuiteModules.isWifiDropRunning()) "Wi-Fi Drop LIVE" else "Wi-Fi File Drop",
            "#E01634",
            KestrelIcons.Brand.WIFI_SIGNAL
        ) { showWifiFileDropSheet() })
        vaultQuickRow.addView(smallActionBtn("Private Vault", "#DADFE6", KestrelIcons.Brand.FINGERPRINT_VAULT) {
            showPrivateVaultSheet()
        })
        vaultQuickRow.addView(smallActionBtn("Backup", KestrelIcons.GOLD_BRIGHT, KestrelIcons.Brand.BACKUP_VAULT) {
            showBackupAndRestoreSheet()
        })
        storageCard.addView(vaultQuickRow)
        filesListLayout.addView(storageCard)

        // Instant Search Bar
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val searchBox = styledInput(filesSearchQuery, "Search downloaded files…").apply {
            setSingleLine(true)
            setLeadingIcon(this, KestrelIcons.Brand.SEARCH, "#899BB1", 15, 7)
        }
        val searchGoBtn = smallActionBtn("Filter", "#E01634", KestrelIcons.Brand.SEARCH) {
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
            searchRow.addView(smallActionBtn("", "#E30E2E", KestrelIcons.Brand.CANCEL_STOP) {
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
            Triple("ALL", "All (${allFiles.size})", KestrelIcons.Brand.FOLDER),
            Triple("VIDEO", "Video", KestrelIcons.Brand.VIDEO_FILM),
            Triple("AUDIO", "Audio", KestrelIcons.Brand.AUDIO_WAVE),
            Triple("APK", "APKs", KestrelIcons.Brand.APK_PACKAGE),
            Triple("ARCHIVE", "Archives", KestrelIcons.Brand.ARCHIVE_BOX),
            Triple("DOCS", "Docs", KestrelIcons.Brand.DOC_FILE)
        )
        cats.forEach { (code, label, catBrand) ->
            val sel = filesCategory == code
            val fgHex = if (sel) "#090E17" else "#9FADBF"
            catRow.addView(TextView(this).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(fgHex))
                background = if (sel) horizontalGradient("#E01634", "#CB112D", dp(999)) else roundedRect("#0F1725", dp(999), "#20FFFFFF")
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setLeadingIcon(this, catBrand, fgHex, 13, 5)
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
                setOnClickListener {
                    filesCategory = code
                    renderSavedFiles()
                }
            })
        }
        catScroll.addView(catRow)
        filesListLayout.addView(catScroll)

        // Sort Order Selector Row (Newest | Largest | Name A-Z)
        val sortRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }
        sortRow.addView(TextView(this).apply {
            text = "Sort:"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#91A1B5"))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) }
        })
        listOf(
            "NEWEST" to "Newest",
            "LARGEST" to "Largest",
            "NAME" to "Name A–Z"
        ).forEach { (code, lbl) ->
            val sel = filesSortOrder == code
            sortRow.addView(TextView(this).apply {
                text = lbl
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(if (sel) KestrelIcons.GOLD_BRIGHT else "#91A1B5"))
                background = roundedRect(if (sel) "#17243A" else "#0E1622", dp(8), if (sel) KestrelIcons.STROKE_GOLD else "#1FFFFFFF")
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
                setOnClickListener {
                    filesSortOrder = code
                    renderSavedFiles()
                }
            })
        }
        filesListLayout.addView(sortRow)

        val filteredUnsorted = allFiles.filter { f ->
            val (cat, _) = classifySavedFileCategory(f)
            val catOk = filesCategory == "ALL" || cat == filesCategory
            val qOk = filesSearchQuery.isBlank() || f.name.contains(filesSearchQuery, ignoreCase = true)
            catOk && qOk
        }
        val filtered = when (filesSortOrder) {
            "LARGEST" -> filteredUnsorted.sortedByDescending { it.length() }
            "NAME" -> filteredUnsorted.sortedBy { it.name.lowercase() }
            else -> filteredUnsorted.sortedByDescending { it.lastModified() }
        }

        if (filtered.isEmpty()) {
            filesListLayout.addView(TextView(this).apply {
                text = if (allFiles.isEmpty()) "No finished files in ${dir.absolutePath} yet." else "No matching files found."
                textSize = 13.5f
                setTextColor(Color.parseColor("#7A8EA6"))
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(36), dp(20), dp(36))
            })
            return
        }

        val sdf = java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US)
        for (file in filtered) {
            val (fileCat, fileBrand) = classifySavedFileCategory(file)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = gradientCard("#101A29", "#0C121D", dp(15), "#1FFFFFFF")
                setPadding(dp(14), dp(12), dp(14), dp(11))
                setOnClickListener { openLocalFile(file) }
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val iconBadge = ImageView(this).apply {
                setImageDrawable(KestrelIcons.drawable(this@MainActivity, fileBrand, 34, KestrelIcons.GOLD_BRIGHT, withBadgeBg = true))
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(11) }
            }
            top.addView(iconBadge)
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(this).apply {
                text = file.name
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#DADFE6"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            infoCol.addView(TextView(this).apply {
                text = "${StandaloneEngine.formatBytes(file.length())}  ·  ${sdf.format(java.util.Date(file.lastModified()))}"
                textSize = 11.5f
                setTextColor(Color.parseColor("#7A8EA6"))
                setPadding(0, dp(3), 0, dp(8))
            })
            top.addView(infoCol)
            card.addView(top)

            val actScroll = android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
            }
            val actRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            actRow.addView(smallActionBtn("Open", "#BE273D", KestrelIcons.Brand.PLAY_RESUME) { openLocalFile(file) })
            if (fileCat == "VIDEO" || fileCat == "AUDIO") {
                actRow.addView(smallActionBtn("Player", "#E01634", KestrelIcons.Brand.HEADPHONES_BG) {
                    showBuiltInMediaPlayerSheet(file, fileCat == "VIDEO")
                })
                actRow.addView(smallActionBtn("Studio", KestrelIcons.GOLD_BRIGHT, KestrelIcons.Brand.SCISSORS_TRIM) {
                    showFfmpegMediaStudioSheet(file)
                })
            }
            actRow.addView(smallActionBtn("Vault", "#DADFE6", KestrelIcons.Brand.FINGERPRINT_VAULT) {
                val moved = KestrelSuiteModules.moveFileToPrivateVault(file, getSavedDownloadDir())
                if (moved != null) {
                    Toast.makeText(this, "Moved '${file.name}' into Private Vault!", Toast.LENGTH_SHORT).show()
                    renderSavedFiles()
                }
            })
            actRow.addView(smallActionBtn("Share", "#AAB7C7", KestrelIcons.Brand.SHARE_SEND) { shareLocalFile(file) })
            actRow.addView(smallActionBtn("Rename", "#FFD580", KestrelIcons.Brand.EDIT_RENAME) { showRenameFileDialog(file) })
            actRow.addView(smallActionBtn("Hash", "#DADFE6", KestrelIcons.Brand.SHIELD) { showFileHashVerifierDialog(file) })
            actRow.addView(smallActionBtn("Del", "#E30E2E", KestrelIcons.Brand.TRASH_DELETE) {
                file.delete()
                renderSavedFiles()
            })
            actScroll.addView(actRow)
            card.addView(actScroll)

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
            background = gradientCard("#111B2C", "#0A1019", dp(24), "#33BE273D")
            setPadding(dp(20), dp(18), dp(20), dp(26))
        }
        root.addView(TextView(this).apply {
            text = "Rename Downloaded File"
            textSize = 17f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#DADFE6"))
            setPadding(0, 0, 0, dp(12))
            setLeadingIcon(this, KestrelIcons.Brand.EDIT_RENAME, KestrelIcons.GOLD_BRIGHT, 16, 7)
        })
        val nameIn = styledInput(file.name, "New file name…").apply { setSingleLine(true) }
        root.addView(nameIn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })
        val saveBtn = Button(this).apply {
            text = "Save New Name"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#090E17"))
            background = horizontalGradient("#E01634", "#B5172F", dp(13))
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
                background = gradientCard("#111B2C", "#0A1019", dp(24), "#33BE273D")
                setPadding(dp(20), dp(18), dp(20), dp(26))
            }
            root.addView(TextView(this@MainActivity).apply {
                text = "File Integrity Checksum"
                textSize = 17.5f
                typeface = KestrelIcons.editorialSerifBold
                setTextColor(Color.parseColor("#DADFE6"))
                setLeadingIcon(this, KestrelIcons.Brand.SHIELD, KestrelIcons.GOLD_BRIGHT, 17, 7)
            })
            root.addView(TextView(this@MainActivity).apply {
                text = "${file.name}  ·  ${StandaloneEngine.formatBytes(file.length())}"
                textSize = 12f
                setTextColor(Color.parseColor("#BE273D"))
                setPadding(0, dp(4), 0, dp(14))
            })
            root.addView(fieldLabel("SHA-256"))
            root.addView(TextView(this@MainActivity).apply {
                text = hashes.first
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#DADFE6"))
                background = roundedRect("#090D15", dp(10), "#24FFFFFF")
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
                setTextColor(Color.parseColor("#DADFE6"))
                background = roundedRect("#090D15", dp(10), "#24FFFFFF")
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
                setTextColor(Color.parseColor("#899BB1"))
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
            if (ext == "apk") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                    Toast.makeText(
                        this,
                        "Allow 'Install unknown apps' for Kestrel, then tap Open again to install update!",
                        Toast.LENGTH_LONG
                    ).show()
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")
                        )
                    )
                    return
                }
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(installIntent)
                return
            }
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

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun buildIdmGrabberBrowserPanel(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#060A10"))
        }

        // 1. Clean, Spacious Browser Top Address Row (Sidebar · Back · Search Engine · Spacious URL Input · Reload/Go · + New Tab · Tab Switcher)
        val addressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = gradientCard("#101A29", "#0B111A", dp(14), KestrelIcons.STROKE_GOLD)
            setPadding(dp(7), dp(5), dp(7), dp(5))
        }
        browserTopChrome = addressRow
        val addressLp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
            bottomMargin = dp(5)
        }

        val sidebarBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.SIDEBAR_MENU, 17, KestrelIcons.GOLD_BRIGHT))
            background = roundedRect("#152135", dp(9), KestrelIcons.STROKE_GOLD)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            setOnClickListener { openToolsSidebar() }
        }

        val backBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.ARROW_BACK, 17, "#DADFE6"))
            setPadding(dp(6), dp(6), dp(4), dp(6))
            setOnClickListener { if (::browserWebView.isInitialized && browserWebView.canGoBack()) browserWebView.goBack() }
        }

        val homeAddressBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.HOME, 17, "#DADFE6"))
            contentDescription = "Browser home"
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setOnClickListener { loadBrowserHomeStartPage() }
        }

        // Tappable Vector Search Engine Selector Pill (Google | DuckDuckGo | Brave | Bing | YouTube)
        val searchEnginePill = ImageView(this).apply {
            fun syncEngineBadge(iv: ImageView) {
                val brand = when (getSavedSearchEngine()) {
                    "duckduckgo" -> KestrelIcons.Brand.DUCKDUCKGO
                    "brave" -> KestrelIcons.Brand.BRAVE
                    "bing" -> KestrelIcons.Brand.BING
                    "youtube" -> KestrelIcons.Brand.YOUTUBE
                    else -> KestrelIcons.Brand.GOOGLE
                }
                iv.setImageDrawable(KestrelIcons.drawable(this@MainActivity, brand, 16))
            }
            background = roundedRect("#152135", dp(9), "#33A0AEC0")
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(2) }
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
            setHintTextColor(Color.parseColor("#7287A1"))
            setTextColor(Color.parseColor("#DADFE6"))
            textSize = 13f
            setSingleLine(true)
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = roundedRect("#070B11", dp(10), "#2CA0AEC0")
            setPadding(dp(11), dp(8), dp(11), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
                marginEnd = dp(5)
            }
            setOnEditorActionListener { _, _, _ ->
                navigateBrowserTo(text.toString())
                true
            }
        }

        val goBtn = TextView(this).apply {
            text = "Go"
            textSize = 11.5f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(9))
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setOnClickListener { navigateBrowserTo(browserUrlBar.text.toString()) }
        }

        val newTabQuickBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.PLUS_NEW, 16, "#E01634"))
            background = roundedRect("#111B2A", dp(9), "#40E01634")
            setPadding(dp(7), dp(7), dp(7), dp(7))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(5) }
            setOnClickListener {
                createNewBrowserTab(initialUrl = null, incognito = browserIncognitoMode, switchToIt = true)
                Toast.makeText(this@MainActivity, "Opened New Tab (${browserTabs.size} open)", Toast.LENGTH_SHORT).show()
            }
            setOnLongClickListener {
                createNewBrowserTab(initialUrl = null, incognito = true, switchToIt = true)
                Toast.makeText(this@MainActivity, "Opened New Private / Incognito Tab", Toast.LENGTH_SHORT).show()
                true
            }
        }

        val tabsSwitcherBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedRect("#152135", dp(9), KestrelIcons.STROKE_GOLD)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(5) }
            setOnClickListener { showBrowserTabsSheet() }
        }
        tabsSwitcherBtn.addView(ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.TABS_STACK, 14, KestrelIcons.GOLD_BRIGHT))
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(4) }
        })
        browserTabsCountTv = TextView(this).apply {
            text = "1"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(KestrelIcons.GOLD_BRIGHT))
        }
        tabsSwitcherBtn.addView(browserTabsCountTv)

        addressRow.addView(sidebarBtn)
        addressRow.addView(backBtn)
        addressRow.addView(homeAddressBtn)
        addressRow.addView(searchEnginePill)
        addressRow.addView(browserUrlBar)
        addressRow.addView(goBtn)
        addressRow.addView(newTabQuickBtn)
        addressRow.addView(tabsSwitcherBtn)
        root.addView(addressRow, addressLp)

        // 2. Dedicated Organized Browser Action Toolbar:
        //    Bookmarks | AdBlock | Desktop Mode | VPN Shield | Reload / Home / Forward | Fullscreen | Hub
        //    (Automatically disappears together with Top Bar & Nav Dock in Fullscreen Mode!)
        val toolbarScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(8), 0, dp(8), dp(5))
        }
        browserToolbarRow = toolbarScroll
        val toolbarInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Toolbar Item 1: Bookmarks (Star toggle + tap-hold/manage Bookmarks Vault)
        val bookmarkToolbarPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#121C2D", dp(10), "#33A0AEC0")
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            setOnClickListener {
                val cur = currentBrowserPageUrl.trim()
                if (cur.isEmpty() || cur.startsWith("https://kestrel.local")) {
                    showBrowserHubSheet(initialTab = 0)
                } else {
                    toggleCurrentPageBookmark()
                }
            }
            setOnLongClickListener {
                showBrowserHubSheet(initialTab = 0)
                true
            }
        }
        browserStarBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.STAR_OUTLINE, 14, "#B7C2CF"))
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(5) }
        }
        browserBookmarkChipIcon = browserStarBtn
        browserBookmarkChipLabel = TextView(this).apply {
            text = "Bookmarks"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#DADFE6"))
        }
        bookmarkToolbarPill.addView(browserStarBtn)
        bookmarkToolbarPill.addView(browserBookmarkChipLabel)
        toolbarInner.addView(bookmarkToolbarPill)

        // Toolbar Item 2: AdBlock (AdShield+)
        val adBlockToolbarPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#0D1522", dp(10), "#40B52238")
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            setOnClickListener {
                val next = !getAdBlockEnabled()
                saveAdBlockEnabled(next)
                syncBrowserToolbarStates()
                Toast.makeText(
                    this@MainActivity,
                    if (next) "AdShield+ ON ($adBlockedCountSession ads/trackers blocked)" else "AdShield+ OFF",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        browserAdBlockChipIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(5) }
        }
        browserAdBlockChipLabel = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        adBlockToolbarPill.addView(browserAdBlockChipIcon)
        adBlockToolbarPill.addView(browserAdBlockChipLabel)
        toolbarInner.addView(adBlockToolbarPill)

        // Toolbar Item 3: Desktop Mode
        val desktopToolbarPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#121C2D", dp(10), "#2CA0AEC0")
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            setOnClickListener {
                val next = !getSavedDesktopBrowserMode()
                saveDesktopBrowserMode(next)
                applyDesktopModeToAllTabs(next)
                syncBrowserToolbarStates()
                if (::browserWebView.isInitialized && currentBrowserPageUrl.isNotBlank()) {
                    browserWebView.reload()
                }
                Toast.makeText(
                    this@MainActivity,
                    if (next) "Desktop Mode ON" else "Mobile Mode ON",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        browserDesktopChipIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(5) }
        }
        browserDesktopChipLabel = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        desktopToolbarPill.addView(browserDesktopChipIcon)
        desktopToolbarPill.addView(browserDesktopChipLabel)
        toolbarInner.addView(desktopToolbarPill)

        // Toolbar Item 4: VPN & Tunnel Shield
        val vpnToolbarPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect("#131D2E", dp(10), "#40AAB7C7")
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            setOnClickListener { showVpnHubSheet() }
        }
        browserVpnChipIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(5) }
        }
        browserVpnChipLabel = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        vpnToolbarPill.addView(browserVpnChipIcon)
        vpnToolbarPill.addView(browserVpnChipLabel)
        toolbarInner.addView(vpnToolbarPill)

        val searchSettingsBtn = KestrelIcons.createIconChip(
            this, KestrelIcons.Brand.GOOGLE, "Search settings",
            textHex = "#DAE0E7", bgHex = "#121C2D", strokeHex = "#26FFFFFF", iconSizeDp = 13
        ) {
            val names = arrayOf("Google SafeSearch", "Bing search settings", "DuckDuckGo settings", "Brave Search settings")
            val urls = arrayOf("https://www.google.com/safesearch", "https://www.bing.com/account/general",
                "https://duckduckgo.com/settings", "https://search.brave.com/settings")
            android.app.AlertDialog.Builder(this)
                .setTitle("Search provider settings")
                .setMessage("Settings are controlled by the search provider. Use a normal tab to save preferences; account, network or parental controls may lock SafeSearch.")
                .setItems(names) { _, which -> navigateBrowserTo(urls[which]) }
                .setNegativeButton("Cancel", null)
                .show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(searchSettingsBtn)

        // Toolbar Item 5: Home + Reload + Forward compact controls
        val homeToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.HOME,
            "Start",
            textHex = "#C8D0DA",
            bgHex = "#121C2D",
            strokeHex = "#2CA0AEC0",
            iconSizeDp = 13
        ) { loadBrowserHomeStartPage() }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(homeToolbarBtn)

        val reloadToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.REFRESH,
            "Reload",
            textHex = "#DAE0E7",
            bgHex = "#121C2D",
            strokeHex = "#26FFFFFF",
            iconSizeDp = 13
        ) {
            val cur = currentBrowserPageUrl
            if (cur.isBlank()) loadBrowserHomeStartPage() else browserWebView.reload()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(reloadToolbarBtn)

        val fwdToolbarBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.ARROW_FWD, 15, "#DADFE6"))
            background = roundedRect("#121C2D", dp(10), "#26FFFFFF")
            setPadding(dp(8), dp(7), dp(8), dp(7))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
            setOnClickListener { if (::browserWebView.isInitialized && browserWebView.canGoForward()) browserWebView.goForward() }
        }
        toolbarInner.addView(fwdToolbarBtn)

        // Toolbar Item 6: Distraction-Free Reader Mode + Video Speed + Save PDF
        val readerToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.READER_BOOK,
            "Reader",
            textHex = "#DADFE6",
            bgHex = "#111B2A",
            strokeHex = "#40C2CBD7",
            iconSizeDp = 13
        ) { toggleBrowserReaderMode() }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(readerToolbarBtn)

        val videoSpeedToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.BOLT_SPEED,
            "Speed",
            textHex = "#E01634",
            bgHex = "#0E1623",
            strokeHex = "#40E01634",
            iconSizeDp = 13
        ) { cycleWebpageVideoPlaybackSpeed() }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(videoSpeedToolbarBtn)

        val savePdfToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.DOC_FILE,
            "Save PDF",
            textHex = "#DADFE6",
            bgHex = "#121C2D",
            strokeHex = "#26FFFFFF",
            iconSizeDp = 13
        ) { exportCurrentWebpageAsPdf() }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(savePdfToolbarBtn)

        val bgAudioToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.HEADPHONES_BG,
            "BG Audio",
            textHex = "#BE273D",
            bgHex = "#0E1623",
            strokeHex = "#40BE273D",
            iconSizeDp = 13
        ) { toggleBrowserBackgroundAudio() }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(bgAudioToolbarBtn)

        val pipToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.PIP_WINDOW,
            "PiP Float",
            textHex = "#AAB7C7",
            bgHex = "#121C2D",
            strokeHex = "#40AAB7C7",
            iconSizeDp = 13
        ) { enterBrowserVideoPipMode() }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(pipToolbarBtn)

        val galleryToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.IMAGE_PIC,
            "Images",
            textHex = "#FFD580",
            bgHex = "#0D1521",
            strokeHex = "#40FFD580",
            iconSizeDp = 13
        ) { showWebpageImageGallerySheet() }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(galleryToolbarBtn)

        val scriptsToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.CODE_SCRIPT,
            "Scripts",
            textHex = "#DADFE6",
            bgHex = "#101A29",
            strokeHex = "#40C2CBD7",
            iconSizeDp = 13
        ) { showUserscriptsAndSiteShieldSheet() }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(scriptsToolbarBtn)

        val burnSiteToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.FLAME_BURN,
            "Burn Site",
            textHex = "#E30E2E",
            bgHex = "#671824",
            strokeHex = "#40E30E2E",
            iconSizeDp = 13
        ) { burnCurrentSiteDataNow() }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(burnSiteToolbarBtn)

        // Toolbar Item 7: Fullscreen Immersive Mode (hides Top Bar + Toolbar + Nav Dock!)
        val fullScreenToolbarBtn = KestrelIcons.createIconChip(
            this,
            KestrelIcons.Brand.FULLSCREEN,
            "Fullscreen",
            textHex = KestrelIcons.GOLD_BRIGHT,
            bgHex = "#152135",
            strokeHex = KestrelIcons.STROKE_GOLD,
            iconSizeDp = 13
        ) {
            setBrowserImmersiveMode(true)
            Toast.makeText(this@MainActivity, "Fullscreen ON · Top bars hidden (tap Exit Fullscreen or Back)", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        toolbarInner.addView(fullScreenToolbarBtn)

        browserMenuBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.MENU_DOTS, 15, KestrelIcons.GOLD_BRIGHT))
            background = roundedRect("#152135", dp(10), KestrelIcons.STROKE_GOLD)
            setPadding(dp(8), dp(7), dp(8), dp(7))
            setOnClickListener { showBrowserHubSheet() }
        }
        toolbarInner.addView(browserMenuBtn)

        toolbarScroll.addView(toolbarInner)
        root.addView(toolbarScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 3. Optional Quick-Launch App Strip (Clean vector icons, zero emojis)
        val quickScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = if (getBrowserQuickBarVisible()) View.VISIBLE else View.GONE
            setPadding(dp(8), 0, dp(8), dp(4))
        }
        browserQuickStrip = quickScroll
        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        data class QuickApp(val brand: KestrelIcons.Brand, val label: String, val url: String)
        listOf(
            QuickApp(KestrelIcons.Brand.YOUTUBE, "YouTube", "https://m.youtube.com"),
            QuickApp(KestrelIcons.Brand.GOOGLE, "Google", "https://www.google.com"),
            QuickApp(KestrelIcons.Brand.GITHUB, "GitHub", "https://github.com/explore"),
            QuickApp(KestrelIcons.Brand.INSTAGRAM, "Instagram", "https://www.instagram.com"),
            QuickApp(KestrelIcons.Brand.TIKTOK, "TikTok", "https://www.tiktok.com"),
            QuickApp(KestrelIcons.Brand.X_TWITTER, "X", "https://x.com"),
            QuickApp(KestrelIcons.Brand.REDDIT, "Reddit", "https://www.reddit.com"),
            QuickApp(KestrelIcons.Brand.ARCHIVE, "Archive", "https://archive.org"),
            QuickApp(KestrelIcons.Brand.DUCKDUCKGO, "DuckDuckGo", "https://duckduckgo.com"),
            QuickApp(KestrelIcons.Brand.BRAVE, "Brave", "https://search.brave.com"),
            QuickApp(KestrelIcons.Brand.TORRENT_MAGNET, "Torrents", "https://legittorrents.info")
        ).forEach { qa ->
            val chip = KestrelIcons.createIconChip(
                this,
                qa.brand,
                qa.label,
                textHex = "#DAE0E7",
                bgHex = "#101A29",
                strokeHex = "#24A0AEC0",
                iconSizeDp = 14
            ) {
                navigateBrowserTo(qa.url)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                }
            }
            quickRow.addView(chip)
        }
        quickScroll.addView(quickRow)
        root.addView(quickScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Thin Champagne-Gold Page Loading Progress Bar
        browserProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            progressDrawable.setColorFilter(Color.parseColor(KestrelIcons.GOLD_PRIMARY), android.graphics.PorterDuff.Mode.SRC_IN)
        }
        root.addView(browserProgress, LinearLayout.LayoutParams(MATCH_PARENT, dp(3)))

        // 4. SwipeRefreshLayout + Multi-Tab WebView Host + Floating IDM Grabber Pill Frame
        val webFrame = FrameLayout(this)
        browserWebViewHost = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#070B11"))
        }

        // Wrap Multi-Tab WebView Host inside SwipeRefreshLayout for native Pull-Down-to-Refresh at top of page
        browserSwipeRefresh = SwipeRefreshLayout(this).apply {
            setColorSchemeColors(
                Color.parseColor(KestrelIcons.GOLD_BRIGHT),
                Color.parseColor(KestrelIcons.GOLD_PRIMARY),
                Color.parseColor(KestrelIcons.CYAN_ACCENT)
            )
            setProgressBackgroundColorSchemeColor(Color.parseColor("#121C2D"))
            setDistanceToTriggerSync(dp(116))
            setOnChildScrollUpCallback { _, _ ->
                if (!::browserWebView.isInitialized) {
                    false
                } else {
                    val curUrl = browserWebView.url.orEmpty().ifBlank { currentBrowserPageUrl }
                    // NEVER allow Pull-to-Refresh to hijack swipe-down on Reels / Shorts / TikTok!
                    isSwipeFeedVideoPage(curUrl) ||
                        browserWebView.scrollY > 0 ||
                        webPageJsScrollY > 2 ||
                        browserWebView.canScrollVertically(-1)
                }
            }
            setOnRefreshListener {
                val cur = currentBrowserPageUrl
                if (cur.isBlank()) {
                    loadBrowserHomeStartPage()
                    isRefreshing = false
                } else if (::browserWebView.isInitialized) {
                    browserWebView.reload()
                } else {
                    isRefreshing = false
                }
            }
            addView(browserWebViewHost, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        // Restore saved Browser tabs from previous session or create initial primary Start Page tab
        if (!restoreOpenBrowserTabs()) {
            createNewBrowserTab(initialUrl = null, incognito = false, switchToIt = true, loadHomeImmediately = false)
        }
        syncBrowserToolbarStates()

        // Floating Exit-Immersive Pill (only visible when True Full-Screen Browser Mode is active)
        browserExitImmersiveBtn = TextView(this).apply {
            text = "Exit Fullscreen"
            textSize = 11.5f
            typeface = KestrelIcons.editorialSerifBold
            visibility = View.GONE
            setTextColor(Color.parseColor(KestrelIcons.GOLD_BRIGHT))
            background = roundedRect("#DD0E1623", dp(999), KestrelIcons.STROKE_GOLD)
            elevation = dp(8).toFloat()
            setPadding(dp(13), dp(8), dp(13), dp(8))
            setLeadingIcon(this, KestrelIcons.Brand.CANCEL_STOP, KestrelIcons.GOLD_BRIGHT, 13, 5)
            setOnClickListener { setBrowserImmersiveMode(false) }
        }
        val exitImmersiveLp = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            marginStart = dp(14)
            bottomMargin = dp(14)
        }

        // Floating Royal Gold IDM Grabber Pill anchored at bottom-right of Browser
        grabberFloatingPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = horizontalGradient("#C8D0DA", "#7F92A9", dp(999))
            elevation = dp(8).toFloat()
            setPadding(dp(14), dp(9), dp(15), dp(9))
            setOnClickListener { showGrabbedStreamsSheet() }
        }
        grabberFloatingPill.addView(ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.DOWNLOAD, 15, "#070C13"))
            layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) }
        })
        grabberFloatingText = TextView(this).apply {
            text = "Download Media"
            textSize = 12.5f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#070C13"))
        }
        grabberFloatingPill.addView(grabberFloatingText)

        val pillLp = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            marginEnd = dp(14)
            bottomMargin = dp(14)
        }

        webFrame.addView(browserSwipeRefresh, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        webFrame.addView(browserExitImmersiveBtn, exitImmersiveLp)
        webFrame.addView(grabberFloatingPill, pillLp)
        root.addView(webFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        return root
    }

    // =========================================================================
    // Multi-Tab Browser Engine + Dedicated Toolbar Sync + Sidebar + VPN Hub
    // =========================================================================

    /**
     * Detects vertical-swipe short-video feeds (Instagram Reels/Stories, YouTube Shorts, TikTok,
     * Facebook Reels, X Media) where pulling Finger-Down (`dy > 0`) MUST navigate back to the
     * previous Reel/Short instead of triggering Android's `SwipeRefreshLayout` page reload!
     */
    private fun isSwipeFeedVideoPage(rawUrl: String): Boolean {
        val u = rawUrl.lowercase()
        if (u.isBlank()) return false
        return u.contains("/reels") ||
            u.contains("/reel/") ||
            u.contains("/shorts") ||
            u.contains("/stories/") ||
            u.contains("tiktok.com") ||
            u.contains("douyin.com") ||
            u.contains("kwai.com")
    }

    private fun openToolsSidebar() {
        if (::mainDrawerLayout.isInitialized) {
            refreshSidebarDynamicBadges()
            mainDrawerLayout.openDrawer(GravityCompat.START)
        }
    }

    private fun closeToolsSidebar() {
        if (::mainDrawerLayout.isInitialized && mainDrawerLayout.isDrawerOpen(GravityCompat.START)) {
            mainDrawerLayout.closeDrawer(GravityCompat.START)
        }
    }

    private fun syncBrowserToolbarStates() {
        syncBookmarkStarIcon()
        if (::browserAdBlockChipIcon.isInitialized && ::browserAdBlockChipLabel.isInitialized) {
            val adOn = getAdBlockEnabled()
            browserAdBlockChipIcon.setImageDrawable(
                KestrelIcons.drawable(
                    this,
                    KestrelIcons.Brand.SHIELD_ADBLOCK,
                    14,
                    if (adOn) KestrelIcons.EMERALD_OK else "#899BB1"
                )
            )
            browserAdBlockChipLabel.text = if (adOn) "AdBlock ON" else "AdBlock OFF"
            browserAdBlockChipLabel.setTextColor(Color.parseColor(if (adOn) "#DA1E3A" else "#9FADBF"))
        }
        if (::browserDesktopChipIcon.isInitialized && ::browserDesktopChipLabel.isInitialized) {
            val desk = getSavedDesktopBrowserMode()
            browserDesktopChipIcon.setImageDrawable(
                KestrelIcons.drawable(
                    this,
                    if (desk) KestrelIcons.Brand.PC_LAN else KestrelIcons.Brand.MOBILE_PHONE,
                    14,
                    if (desk) KestrelIcons.GOLD_BRIGHT else "#BBC5D1"
                )
            )
            browserDesktopChipLabel.text = if (desk) "Desktop ON" else "Desktop"
            browserDesktopChipLabel.setTextColor(Color.parseColor(if (desk) KestrelIcons.GOLD_BRIGHT else "#DAE0E7"))
        }
        if (::browserTabsCountTv.isInitialized) {
            browserTabsCountTv.text = browserTabs.size.coerceAtLeast(1).toString()
        }
        refreshVpnUiIndicators()
    }

    private fun refreshVpnUiIndicators() {
        val snap = VpnProxyManager.snapshot(this)
        val active = snap.systemVpnActive || snap.tunnelProxyEnabled
        if (::browserVpnChipIcon.isInitialized && ::browserVpnChipLabel.isInitialized) {
            val tint = when {
                active -> KestrelIcons.EMERALD_OK
                snap.requireVpnGuard -> "#FFD580"
                else -> "#AAB7C7"
            }
            browserVpnChipIcon.setImageDrawable(
                KestrelIcons.drawable(this, KestrelIcons.Brand.VPN_SHIELD, 14, tint)
            )
            browserVpnChipLabel.text = snap.badgeLabel
            browserVpnChipLabel.setTextColor(Color.parseColor(if (active) "#DA1E3A" else "#DADFE6"))
        }
        refreshSidebarDynamicBadges()
    }

    private fun refreshSidebarDynamicBadges() {
        val snap = VpnProxyManager.snapshot(this)
        if (::sidebarVpnSubtitleTv.isInitialized) {
            sidebarVpnSubtitleTv.text = snap.statusSummary
            sidebarVpnSubtitleTv.setTextColor(
                Color.parseColor(
                    if (snap.systemVpnActive || snap.tunnelProxyEnabled) "#DA1E3A" else "#9FADBF"
                )
            )
        }
        if (::sidebarTabSubtitleTv.isInitialized) {
            val incCount = browserTabs.count { it.isIncognito }
            sidebarTabSubtitleTv.text = if (incCount > 0) {
                "${browserTabs.size} open tabs ($incCount private)"
            } else {
                "${browserTabs.size.coerceAtLeast(1)} open browser tab(s)"
            }
        }
    }

    private fun applyDesktopModeToAllTabs(desktopMode: Boolean) {
        browserTabs.forEach { tab ->
            tab.webView.settings.apply {
                userAgentString = if (desktopMode) StandaloneEngine.DESKTOP_UA else StandaloneEngine.MOBILE_UA
                useWideViewPort = desktopMode
                loadWithOverviewMode = desktopMode
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createConfiguredTabWebView(tabId: String, incognito: Boolean): WebView {
        return object : WebView(this@MainActivity) {
            override fun onWindowVisibilityChanged(visibility: Int) {
                // When Background Audio Play is ON, keep Chromium HTML5 <video>/<audio> alive in background!
                if (browserBgAudioEnabled && visibility != View.VISIBLE) {
                    super.onWindowVisibilityChanged(View.VISIBLE)
                } else {
                    super.onWindowVisibilityChanged(visibility)
                }
            }
        }.apply {
            setBackgroundColor(Color.parseColor("#070B11"))
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            overScrollMode = View.OVER_SCROLL_ALWAYS
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(!incognito)
            cm.setAcceptThirdPartyCookies(this, !incognito)

            val initDesktop = getSavedDesktopBrowserMode()
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = !incognito
                cacheMode = if (incognito) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
                loadsImagesAutomatically = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = initDesktop
                loadWithOverviewMode = initDesktop
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = if (initDesktop) StandaloneEngine.DESKTOP_UA else StandaloneEngine.MOBILE_UA
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    isAlgorithmicDarkeningAllowed = false
                }
            }

            setOnScrollChangeListener { _, _, scrollY, _, _ ->
                val sess = browserTabs.firstOrNull { it.id == tabId }
                if (sess != null && scrollY > 0 && sess.jsScrollY < scrollY) {
                    sess.jsScrollY = scrollY
                }
                if (tabId == activeBrowserTabId && scrollY > 0 && webPageJsScrollY < scrollY) {
                    webPageJsScrollY = scrollY
                }
            }

            var touchStartY = 0f
            var touchStartX = 0f
            setOnTouchListener { v, ev ->
                val sess = browserTabs.firstOrNull { it.id == tabId }
                val sessScroll = sess?.jsScrollY ?: webPageJsScrollY
                val pageUrl = sess?.pageUrl.orEmpty().ifBlank { (v as? WebView)?.url.orEmpty() }
                val onSwipeVideoFeed = isSwipeFeedVideoPage(pageUrl)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        touchStartY = ev.y
                        touchStartX = ev.x
                        // On Reels / Shorts / TikTok or when scrolled down, lock touch directly into WebView!
                        val atTop = !onSwipeVideoFeed && v.scrollY <= 0 && sessScroll <= 2 && !v.canScrollVertically(-1)
                        v.parent?.requestDisallowInterceptTouchEvent(!atTop)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = ev.y - touchStartY
                        val dx = kotlin.math.abs(ev.x - touchStartX)
                        val atTop = !onSwipeVideoFeed && v.scrollY <= 0 && sessScroll <= 2 && !v.canScrollVertically(-1)
                        val allowPullRefresh = atTop && dy > dp(14) && dy > dx * 1.4f
                        v.parent?.requestDisallowInterceptTouchEvent(!allowPullRefresh)
                    }
                }
                false
            }

            addJavascriptInterface(KestrelIdmBridge(), "KestrelIDM")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString() ?: return false
                    val sess = browserTabs.firstOrNull { it.id == tabId }
                    if (target.startsWith("magnet:?", ignoreCase = true)) {
                        runOnUiThread {
                            showDownloadConfirmSheet(
                                rawUrl = target,
                                refererUrl = sess?.pageUrl.orEmpty()
                            )
                        }
                        return true
                    }
                    if (target.startsWith("kestrel://", ignoreCase = true)) {
                        runOnUiThread {
                            when {
                                target.startsWith("kestrel://newtab", true) ->
                                    createNewBrowserTab(initialUrl = null, incognito = browserIncognitoMode, switchToIt = true)
                                target.startsWith("kestrel://tabs", true) -> showBrowserTabsSheet()
                                target.startsWith("kestrel://vpn", true) -> showVpnHubSheet()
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
                                target.startsWith("kestrel://retry?", true) -> {
                                    val u = Uri.parse(target).getQueryParameter("u").orEmpty()
                                    VpnProxyManager.disableCustomProxyAndUseSystemNetwork(this@MainActivity) {
                                        runOnUiThread {
                                            refreshVpnUiIndicators()
                                            if (u.isNotBlank()) view?.loadUrl(u) else loadBrowserHomeStartPage()
                                        }
                                    }
                                }
                                else -> loadBrowserHomeStartPage()
                            }
                        }
                        return true
                    }
                    if (getAdBlockEnabled() && request?.isForMainFrame == true && isBlockedAdOrTrackerUrl(target)) {
                        adBlockedCountSession++
                        return true
                    }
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
                    val sess = browserTabs.firstOrNull { it.id == tabId }
                    sess?.jsScrollY = 0
                    val safe = url.orEmpty()
                    val isHome = safe.startsWith("data:") || safe.startsWith("https://kestrel.local")
                    // Enforce per-domain JavaScript shield while keeping Start Page interactive
                    view?.settings?.javaScriptEnabled = isHome || !KestrelSuiteModules.isDomainJsDisabled(this@MainActivity, safe)
                    if (!isHome && safe.isNotBlank()) {
                        sess?.pageUrl = safe
                        sess?.mediaItems?.clear()
                    } else if (isHome) {
                        sess?.pageUrl = ""
                    }
                    if (tabId == activeBrowserTabId) {
                        webPageJsScrollY = 0
                        runOnUiThread {
                            browserUrlBar.setText(if (isHome) "" else safe)
                            syncBookmarkStarIcon()
                            updateFloatingGrabberBadge()
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val sess = browserTabs.firstOrNull { it.id == tabId }
                    val safeUrl = url.orEmpty()
                    val isHome = safeUrl.startsWith("data:") || safeUrl.startsWith("https://kestrel.local")
                    if (!isHome && safeUrl.isNotBlank()) {
                        sess?.pageUrl = safeUrl
                    } else if (isHome) {
                        sess?.pageUrl = ""
                    }
                    val resolvedTitle = view?.title.orEmpty().ifBlank { if (isHome) "Start Page" else StandaloneEngine.guessTitleFromUrl(safeUrl) }
                    sess?.pageTitle = resolvedTitle
                    if (!isHome && safeUrl.startsWith("http", true) && sess?.isIncognito != true && !browserIncognitoMode) {
                        recordBrowserHistoryVisit(resolvedTitle, safeUrl)
                    }
                    val now = System.currentTimeMillis()
                    if (sess?.isIncognito != true && !browserIncognitoMode && now - lastCookieSyncMs > 4000L) {
                        lastCookieSyncMs = now
                        CookieManager.getInstance().flush()
                        uiScope.launch(Dispatchers.IO) {
                            runCatching { StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity) }
                            runOnUiThread { updateHeaderEngineBadge(true) }
                        }
                    }
                    injectScrollUnlockAndTrackerScript(view)
                    if (!isHome) {
                        if (getAdBlockEnabled()) injectCosmeticAdShieldScript(view)
                        injectIdmOverlayScript(view)
                        view?.evaluateJavascript(KestrelSuiteModules.buildActiveUserscriptsJs(this@MainActivity), null)
                    }
                    if (tabId == activeBrowserTabId) {
                        runOnUiThread {
                            if (::browserSwipeRefresh.isInitialized) browserSwipeRefresh.isRefreshing = false
                            if (isHome) browserUrlBar.setText("")
                            syncBookmarkStarIcon()
                            updateFloatingGrabberBadge()
                        }
                    }
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    handleTabVisitedHistoryUpdate(view, url)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame != true) return
                    val failedUrl = request.url?.toString().orEmpty()
                    if (failedUrl.isBlank() || failedUrl.startsWith("https://kestrel.local")) return
                    val desc = error?.description?.toString().orEmpty()
                    // Automatic VPN / Proxy self-healing: if a custom proxy died mid-session, clear it & retry once!
                    if (desc.contains("PROXY", ignoreCase = true) ||
                        desc.contains("TUNNEL", ignoreCase = true) ||
                        VpnProxyManager.snapshot(this@MainActivity).tunnelProxyConfigured
                    ) {
                        VpnProxyManager.disableCustomProxyAndUseSystemNetwork(this@MainActivity) {
                            runOnUiThread {
                                refreshVpnUiIndicators()
                                Toast.makeText(
                                    this@MainActivity,
                                    "Switched Browser to System VPN / Direct connection & retrying…",
                                    Toast.LENGTH_SHORT
                                ).show()
                                view?.loadUrl(failedUrl)
                            }
                        }
                        return
                    }
                    runOnUiThread {
                        if (::browserSwipeRefresh.isInitialized) browserSwipeRefresh.isRefreshing = false
                        loadSmartBrowserErrorRecoveryPage(view, failedUrl, desc)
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
                        if (tabId == activeBrowserTabId) {
                            inspectNetworkMediaStream(reqUrl)
                        }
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
                    if (!isUserGesture) return false
                    val hitUrl = view?.hitTestResult?.extra
                    if (!hitUrl.isNullOrBlank() && (hitUrl.startsWith("http://", true) || hitUrl.startsWith("https://", true))) {
                        runOnUiThread {
                            createNewBrowserTab(initialUrl = hitUrl, incognito = incognito, switchToIt = true)
                            Toast.makeText(this@MainActivity, "Opened link in New Tab", Toast.LENGTH_SHORT).show()
                        }
                        return false
                    }
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val newSession = createNewBrowserTab(initialUrl = null, incognito = incognito, switchToIt = true, loadHomeImmediately = false)
                    transport.webView = newSession.webView
                    resultMsg.sendToTarget()
                    return true
                }

                override fun onCloseWindow(window: WebView?) {
                    val sess = browserTabs.firstOrNull { it.webView == window } ?: return
                    runOnUiThread { closeBrowserTab(sess.id) }
                }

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
                    if (tabId == activeBrowserTabId && ::browserProgress.isInitialized) {
                        browserProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                        browserProgress.progress = newProgress
                    }
                    if (newProgress == 100) {
                        browserTabs.firstOrNull { it.id == tabId }?.pageTitle =
                            view?.title.orEmpty().ifBlank { "Kestrel Browser" }
                    }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    if (!title.isNullOrBlank()) {
                        browserTabs.firstOrNull { it.id == tabId }?.pageTitle = title
                    }
                }
            }

            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                runOnUiThread {
                    val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    val cookies = CookieManager.getInstance().getCookie(url)
                    val ref = browserTabs.firstOrNull { it.id == tabId }?.pageUrl.orEmpty()
                    showDownloadConfirmSheet(
                        rawUrl = url,
                        suggestedTitle = guessed.substringBeforeLast('.'),
                        refererUrl = ref,
                        customCookies = cookies
                    )
                }
            }
        }
    }

    private fun handleTabVisitedHistoryUpdate(view: WebView?, url: String?) {
        val sess = browserTabs.firstOrNull { it.webView == view } ?: return
        val safe = url.orEmpty()
        val isHome = safe.startsWith("data:") || safe.startsWith("https://kestrel.local")
        if (!isHome && safe.isNotBlank() && safe != sess.pageUrl) {
            sess.jsScrollY = 0
            sess.pageUrl = safe
            sess.mediaItems.clear()
            if (!sess.isIncognito && !browserIncognitoMode) {
                recordBrowserHistoryVisit(view?.title.orEmpty(), safe)
            }
            if (sess.id == activeBrowserTabId) {
                webPageJsScrollY = 0
                runOnUiThread {
                    browserUrlBar.setText(safe)
                    syncBookmarkStarIcon()
                    updateFloatingGrabberBadge()
                }
            }
            injectScrollUnlockAndTrackerScript(view)
            if (getAdBlockEnabled()) injectCosmeticAdShieldScript(view)
            injectIdmOverlayScript(view)
        }
    }

    private fun createNewBrowserTab(
        initialUrl: String? = null,
        incognito: Boolean = false,
        switchToIt: Boolean = true,
        loadHomeImmediately: Boolean = true
    ): BrowserTabSession {
        val id = "tab_${nextBrowserTabSeq++}_${System.currentTimeMillis()}"
        val wv = createConfiguredTabWebView(id, incognito)
        val session = BrowserTabSession(
            id = id,
            webView = wv,
            isIncognito = incognito,
            pageTitle = if (incognito) "Private Tab" else "Start Page",
            pageUrl = initialUrl.orEmpty()
        )
        browserTabs.add(session)
        if (::browserWebViewHost.isInitialized) {
            wv.visibility = View.GONE
            browserWebViewHost.addView(wv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        if (switchToIt || activeBrowserTabId.isBlank()) {
            switchToBrowserTab(id)
        } else {
            syncBrowserToolbarStates()
        }
        if (!initialUrl.isNullOrBlank()) {
            val norm = StandaloneEngine.normalizeMagnetOrUrl(initialUrl.trim())
            val finalUrl = when {
                norm.startsWith("http://", true) || norm.startsWith("https://", true) -> norm
                norm.contains(" ") || !norm.contains(".") -> buildSearchUrl(norm)
                else -> "https://$norm"
            }
            session.pageUrl = finalUrl
            if (session.id == activeBrowserTabId && ::browserUrlBar.isInitialized) {
                browserUrlBar.setText(finalUrl)
            }
            wv.loadUrl(finalUrl)
        } else if (loadHomeImmediately) {
            if (session.id == activeBrowserTabId) {
                loadBrowserHomeStartPage()
            }
        }
        return session
    }

    private fun switchToBrowserTab(tabId: String) {
        val target = browserTabs.firstOrNull { it.id == tabId } ?: browserTabs.firstOrNull() ?: return
        activeBrowserTabId = target.id
        browserWebView = target.webView
        browserIncognitoMode = target.isIncognito
        // Cookie acceptance is global to WebView, not per tab. Restore it when leaving
        // a private tab so regular search preferences and sign-ins can be saved again.
        CookieManager.getInstance().setAcceptCookie(!target.isIncognito)
        webPageJsScrollY = target.jsScrollY

        browserTabs.forEach { s ->
            val active = s.id == target.id
            s.webView.visibility = if (active) View.VISIBLE else View.GONE
            if (active || browserBgAudioEnabled) s.webView.onResume() else s.webView.onPause()
        }

        if (::browserUrlBar.isInitialized) {
            browserUrlBar.setText(target.pageUrl)
        }
        syncBrowserToolbarStates()
        updateFloatingGrabberBadge()

        if (target.pageUrl.isBlank() && target.webView.url.isNullOrBlank() && currentTab == Tab.BROWSER) {
            loadBrowserHomeStartPage()
        }
    }

    private val recentlyClosedTabUrls = ArrayDeque<Pair<String, String>>()

    private fun saveOpenBrowserTabs() {
        runCatching {
            val arr = org.json.JSONArray()
            var activeUrl = ""
            browserTabs.filter { !it.isIncognito }.take(12).forEach { tab ->
                val u = tab.pageUrl.trim()
                if (u.startsWith("http://", true) || u.startsWith("https://", true)) {
                    if (!u.startsWith("https://kestrel.local")) {
                        arr.put(org.json.JSONObject().apply {
                            put("url", u)
                            put("title", tab.pageTitle.take(90))
                        })
                        if (tab.id == activeBrowserTabId) activeUrl = u
                    }
                }
            }
            prefs().edit()
                .putString("saved_open_tabs_v33", arr.toString())
                .putString("saved_active_tab_url_v33", activeUrl)
                .apply()
        }
    }

    private fun restoreOpenBrowserTabs(): Boolean {
        return runCatching {
            val raw = prefs().getString("saved_open_tabs_v33", null) ?: return false
            val arr = org.json.JSONArray(raw)
            if (arr.length() == 0) return false
            val targetActiveUrl = prefs().getString("saved_active_tab_url_v33", "").orEmpty()
            var activeTabIdToSelect: String? = null
            for (i in 0 until arr.length().coerceAtMost(10)) {
                val obj = arr.optJSONObject(i) ?: continue
                val u = obj.optString("url").trim()
                if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) continue
                val sess = createNewBrowserTab(
                    initialUrl = u,
                    incognito = false,
                    switchToIt = (i == 0),
                    loadHomeImmediately = false
                )
                sess.pageTitle = obj.optString("title").ifBlank { StandaloneEngine.guessTitleFromUrl(u) }
                if (u == targetActiveUrl) activeTabIdToSelect = sess.id
            }
            if (!activeTabIdToSelect.isNullOrBlank()) {
                switchToBrowserTab(activeTabIdToSelect)
            }
            browserTabs.isNotEmpty()
        }.getOrDefault(false)
    }

    private fun closeOtherBrowserTabs(keepTabId: String) {
        val toClose = browserTabs.filter { it.id != keepTabId }.map { it.id }
        toClose.forEach { closeBrowserTab(it) }
    }

    private fun closeBrowserTab(tabId: String) {
        val idx = browserTabs.indexOfFirst { it.id == tabId }
        if (idx < 0) return
        val removed = browserTabs.removeAt(idx)
        if (!removed.isIncognito && removed.pageUrl.startsWith("http", true) &&
            !removed.pageUrl.startsWith("https://kestrel.local")
        ) {
            recentlyClosedTabUrls.addFirst(removed.pageTitle to removed.pageUrl)
            while (recentlyClosedTabUrls.size > 10) recentlyClosedTabUrls.removeLast()
        }
        runCatching {
            if (::browserWebViewHost.isInitialized) {
                browserWebViewHost.removeView(removed.webView)
            }
            removed.webView.stopLoading()
            removed.webView.loadUrl("about:blank")
            removed.webView.destroy()
        }
        if (browserTabs.isEmpty()) {
            createNewBrowserTab(initialUrl = null, incognito = false, switchToIt = true, loadHomeImmediately = true)
        } else if (removed.id == activeBrowserTabId) {
            val nextIdx = (idx - 1).coerceIn(0, browserTabs.lastIndex)
            switchToBrowserTab(browserTabs[nextIdx].id)
        } else {
            syncBrowserToolbarStates()
        }
        saveOpenBrowserTabs()
    }

    private fun closeAllBrowserTabs(openPrivateAfter: Boolean = false) {
        val snapshot = browserTabs.toList()
        browserTabs.clear()
        snapshot.forEach { s ->
            runCatching {
                if (::browserWebViewHost.isInitialized) browserWebViewHost.removeView(s.webView)
                s.webView.stopLoading()
                s.webView.destroy()
            }
        }
        createNewBrowserTab(initialUrl = null, incognito = openPrivateAfter, switchToIt = true, loadHomeImmediately = true)
    }

    /**
     * Full Multi-Tab Manager Bottom Sheet:
     * - Shows every open tab with site brand icon, title, URL/host, ACTIVE or PRIVATE badge,
     *   Duplicate button, and Close (`X`) button.
     * - Quick `+ New Tab`, `+ Private Tab`, and `Close All` actions.
     */
    private fun showBrowserTabsSheet() {
        val sheet = BottomSheetDialog(this)
        val stickyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        stickyHeader.addView(
            View(this).apply { background = roundedRect("#40FFFFFF", dp(99)) },
            LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        )
        val hdrRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hdrRow.addView(ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.TABS_STACK, 20, KestrelIcons.GOLD_BRIGHT))
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(9) }
        })
        hdrRow.addView(TextView(this).apply {
            text = "Browser Tabs (${browserTabs.size})"
            KestrelIcons.applyCalligraphicHeading(this, 18.5f, KestrelIcons.GOLD_BRIGHT)
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        })
        hdrRow.addView(smallActionBtn("Close All", "#E30E2E", KestrelIcons.Brand.TRASH_DELETE) {
            closeAllBrowserTabs(openPrivateAfter = false)
            sheet.dismiss()
            Toast.makeText(this, "Closed all tabs & opened fresh Start Page", Toast.LENGTH_SHORT).show()
        })
        stickyHeader.addView(hdrRow)

        val actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        val addNormalBtn = Button(this).apply {
            text = "New Tab"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(12))
            setLeadingIcon(this, KestrelIcons.Brand.PLUS_NEW, "#070C13", 14, 6)
            setOnClickListener {
                sheet.dismiss()
                if (currentTab != Tab.BROWSER) switchTab(Tab.BROWSER)
                createNewBrowserTab(initialUrl = null, incognito = false, switchToIt = true)
            }
        }
        val addIncognitoBtn = Button(this).apply {
            text = "Private Tab"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#DADFE6"))
            background = roundedRect("#131D2E", dp(12), "#4DC2CBD7")
            setLeadingIcon(this, KestrelIcons.Brand.INCOGNITO_MASK, "#DADFE6", 14, 6)
            setOnClickListener {
                sheet.dismiss()
                if (currentTab != Tab.BROWSER) switchTab(Tab.BROWSER)
                createNewBrowserTab(initialUrl = null, incognito = true, switchToIt = true)
            }
        }
        actionBar.addView(addNormalBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        actionBar.addView(addIncognitoBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        stickyHeader.addView(actionBar)

        if (recentlyClosedTabUrls.isNotEmpty() || browserTabs.size > 1) {
            val extraRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
            }
            if (recentlyClosedTabUrls.isNotEmpty()) {
                extraRow.addView(smallActionBtn("Reopen Closed Tab", "#E01634", KestrelIcons.Brand.HISTORY) {
                    val (_, lastUrl) = recentlyClosedTabUrls.removeFirst()
                    sheet.dismiss()
                    if (currentTab != Tab.BROWSER) switchTab(Tab.BROWSER)
                    createNewBrowserTab(initialUrl = lastUrl, incognito = false, switchToIt = true)
                })
            }
            if (browserTabs.size > 1) {
                extraRow.addView(smallActionBtn("Close Other Tabs", "#FFD580", KestrelIcons.Brand.CANCEL_STOP) {
                    closeOtherBrowserTabs(activeBrowserTabId)
                    sheet.dismiss()
                    Toast.makeText(this, "Kept active tab & closed others", Toast.LENGTH_SHORT).show()
                })
            }
            stickyHeader.addView(extraRow)
        }

        val listCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(26))
        }

        fun renderTabCards() {
            listCol.removeAllViews()
            val pinnedSites = KestrelSuiteModules.getPinnedSites(this)
            if (pinnedSites.isNotEmpty()) {
                listCol.addView(fieldLabel("PINNED DAILY SITES"))
                val pinScroll = android.widget.HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
                }
                val pinRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                pinnedSites.forEach { (pTitle, pUrl) ->
                    val chip = KestrelIcons.createIconChip(
                        this,
                        KestrelIcons.brandForKey(pUrl),
                        pTitle.take(18),
                        textHex = KestrelIcons.GOLD_BRIGHT,
                        bgHex = "#152135",
                        strokeHex = KestrelIcons.STROKE_GOLD,
                        iconSizeDp = 14
                    ) {
                        sheet.dismiss()
                        if (currentTab != Tab.BROWSER) switchTab(Tab.BROWSER)
                        createNewBrowserTab(initialUrl = pUrl, incognito = false, switchToIt = true)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
                    }
                    pinRow.addView(chip)
                }
                pinScroll.addView(pinRow)
                listCol.addView(pinScroll)
            }
            browserTabs.forEachIndexed { index, tab ->
                val isCurrent = tab.id == activeBrowserTabId
                val stroke = when {
                    isCurrent -> KestrelIcons.GOLD_PRIMARY
                    tab.isIncognito -> "#55C2CBD7"
                    else -> "#24FFFFFF"
                }
                val bgTop = when {
                    isCurrent -> "#19273D"
                    tab.isIncognito -> "#111B2A"
                    else -> "#101A29"
                }
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = gradientCard(bgTop, "#0B111A", dp(15), stroke)
                    setPadding(dp(12), dp(11), dp(10), dp(11))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                    setOnClickListener {
                        sheet.dismiss()
                        if (currentTab != Tab.BROWSER) switchTab(Tab.BROWSER)
                        switchToBrowserTab(tab.id)
                    }
                }
                val siteBrand = when {
                    tab.isIncognito && tab.pageUrl.isBlank() -> KestrelIcons.Brand.INCOGNITO_MASK
                    tab.pageUrl.isBlank() -> KestrelIcons.Brand.HOME
                    else -> KestrelIcons.brandForKey(tab.pageUrl)
                }
                card.addView(ImageView(this).apply {
                    setImageDrawable(KestrelIcons.drawable(this@MainActivity, siteBrand, 28, withBadgeBg = true))
                    layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(10) }
                })

                val metaCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                }
                val badgePrefix = buildString {
                    append("#${index + 1} · ")
                    if (isCurrent) append("ACTIVE · ")
                    if (tab.isIncognito) append("PRIVATE · ")
                }
                metaCol.addView(TextView(this).apply {
                    text = tab.pageTitle.ifBlank { if (tab.pageUrl.isBlank()) "Kestrel Start Page" else StandaloneEngine.guessTitleFromUrl(tab.pageUrl) }
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(Color.parseColor(if (isCurrent) KestrelIcons.GOLD_BRIGHT else "#DADFE6"))
                })
                metaCol.addView(TextView(this).apply {
                    text = badgePrefix + tab.pageUrl.ifBlank { "kestrel://home" }
                    textSize = 11f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setTextColor(Color.parseColor(if (tab.isIncognito) "#D4DBE3" else "#91A1B5"))
                    setPadding(0, dp(2), 0, 0)
                })
                card.addView(metaCol)

                if (tab.pageUrl.isNotBlank()) {
                    val isPinned = pinnedSites.any { it.second.equals(tab.pageUrl, ignoreCase = true) }
                    card.addView(ImageView(this).apply {
                        setImageDrawable(
                            KestrelIcons.drawable(
                                this@MainActivity,
                                KestrelIcons.Brand.PIN_TACK,
                                15,
                                if (isPinned) KestrelIcons.GOLD_BRIGHT else "#7A8EA6"
                            )
                        )
                        setPadding(dp(8), dp(8), dp(8), dp(8))
                        setOnClickListener {
                            val nowPinned = KestrelSuiteModules.togglePinnedSite(this@MainActivity, tab.pageTitle, tab.pageUrl)
                            Toast.makeText(
                                this@MainActivity,
                                if (nowPinned) "Pinned '${tab.pageTitle.take(20)}'!" else "Unpinned site",
                                Toast.LENGTH_SHORT
                            ).show()
                            renderTabCards()
                        }
                    })
                    card.addView(ImageView(this).apply {
                        setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.PLUS_NEW, 15, "#BE273D"))
                        setPadding(dp(8), dp(8), dp(8), dp(8))
                        setOnClickListener {
                            createNewBrowserTab(initialUrl = tab.pageUrl, incognito = tab.isIncognito, switchToIt = true)
                            sheet.dismiss()
                            Toast.makeText(this@MainActivity, "Duplicated tab", Toast.LENGTH_SHORT).show()
                        }
                    })
                }

                card.addView(ImageView(this).apply {
                    setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.CANCEL_STOP, 15, "#E30E2E"))
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    setOnClickListener {
                        closeBrowserTab(tab.id)
                        renderTabCards()
                    }
                })

                listCol.addView(card)
            }
        }
        renderTabCards()

        attachScrollableSheet(sheet, listCol, stickyHeader = stickyHeader)
        sheet.show()
    }

    /**
     * Slide-Out Tools & Navigation Sidebar (`DrawerLayout`) so most tools, browser actions,
     * VPN controls, Studio utilities, and Queue operations live in one clean organized drawer!
     */
    private fun buildToolsSidebarDrawer(): LinearLayout {
        val drawerRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = verticalGradient("#0D1521", "#060A10")
            isClickable = true
            isFocusable = true
        }

        // Top Brand + Quick Status Header inside Sidebar
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(14), dp(12))
        }
        val logoFrame = FrameLayout(this).apply {
            background = gradientCard("#152135", "#0B111B", dp(13), KestrelIcons.STROKE_GOLD)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(11) }
            addView(
                ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.kestrel_logo)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                },
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
                    val m = dp(3)
                    setMargins(m, m, m, m)
                }
            )
        }
        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        brandCol.addView(TextView(this).apply {
            text = KestrelIcons.buildCalligraphicBrandLine("Kestrel", getString(R.string.app_edition))
            textSize = 19f
        })
        brandCol.addView(TextView(this).apply {
            text = "Tools · v${BuildConfig.VERSION_NAME}"
            textSize = 11f
            typeface = KestrelIcons.calligraphicSerifItalic
            setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
        })
        val closeDrawerBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.CANCEL_STOP, 16, "#9FADBF"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { closeToolsSidebar() }
        }
        hdr.addView(logoFrame)
        hdr.addView(brandCol)
        hdr.addView(closeDrawerBtn)
        drawerRoot.addView(hdr)

        drawerRoot.addView(
            View(this).apply { setBackgroundColor(Color.parseColor("#24A0AEC0")) },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(1))
        )

        val scroll = ScrollView(this).apply { isFillViewport = true }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(24))
        }

        fun addSectionTitle(title: String) {
            col.addView(TextView(this).apply {
                text = title
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.08f
                setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
                setPadding(dp(6), dp(12), dp(6), dp(6))
            })
        }

        fun addDrawerItem(
            brand: KestrelIcons.Brand,
            title: String,
            subtitle: String? = null,
            tintHex: String = KestrelIcons.GOLD_BRIGHT,
            subtitleRefReceiver: ((TextView) -> Unit)? = null,
            onClick: () -> Unit
        ) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedRect("#111B2A", dp(13), "#1FFFFFFF")
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }
                setOnClickListener {
                    closeToolsSidebar()
                    onClick()
                }
            }
            row.addView(ImageView(this).apply {
                setImageDrawable(KestrelIcons.drawable(this@MainActivity, brand, 18, tintHex))
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(12) }
            })
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = title
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#DADFE6"))
            })
            if (subtitle != null || subtitleRefReceiver != null) {
                val subTv = TextView(this).apply {
                    text = subtitle.orEmpty()
                    textSize = 11f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(Color.parseColor("#91A1B5"))
                    setPadding(0, dp(2), 0, 0)
                }
                subtitleRefReceiver?.invoke(subTv)
                textCol.addView(subTv)
            }
            row.addView(textCol)
            col.addView(row)
        }

        // Section 1: Privacy & VPN Shield
        addSectionTitle("VPN & PRIVACY SHIELD")
        addDrawerItem(
            KestrelIcons.Brand.VPN_SHIELD,
            "VPN & Proxy Tunnel Hub",
            "Checking VPN status…",
            tintHex = "#AAB7C7",
            subtitleRefReceiver = { sidebarVpnSubtitleTv = it }
        ) { showVpnHubSheet() }

        // Section 2: Browser & Multi-Tab Controls
        addSectionTitle("BROWSER & TAB MANAGEMENT")
        addDrawerItem(
            KestrelIcons.Brand.PLUS_NEW,
            "Open New Browser Tab",
            "Launch a clean Start Page tab",
            tintHex = "#E01634"
        ) {
            switchTab(Tab.BROWSER)
            createNewBrowserTab(initialUrl = null, incognito = false, switchToIt = true)
        }
        addDrawerItem(
            KestrelIcons.Brand.INCOGNITO_MASK,
            "Open Private / Incognito Tab",
            "Zero history & isolated session tab",
            tintHex = "#DADFE6"
        ) {
            switchTab(Tab.BROWSER)
            createNewBrowserTab(initialUrl = null, incognito = true, switchToIt = true)
        }
        addDrawerItem(
            KestrelIcons.Brand.TABS_STACK,
            "Manage Open Tabs",
            "1 open browser tab",
            tintHex = KestrelIcons.GOLD_BRIGHT,
            subtitleRefReceiver = { sidebarTabSubtitleTv = it }
        ) { showBrowserTabsSheet() }
        addDrawerItem(
            KestrelIcons.Brand.BOOKMARK,
            "Bookmarks & Reading Vault",
            "View, open & organize saved websites",
            tintHex = "#FFD580"
        ) { showBrowserHubSheet(initialTab = 0) }
        addDrawerItem(
            KestrelIcons.Brand.HISTORY,
            "Browsing History",
            "Revisit or clear recent web pages",
            tintHex = "#BE273D"
        ) { showBrowserHubSheet(initialTab = 1) }
        addDrawerItem(
            KestrelIcons.Brand.READER_BOOK,
            "Distraction-Free Reader Mode",
            "Clean editorial article view with dark typography",
            tintHex = "#DADFE6"
        ) {
            switchTab(Tab.BROWSER)
            toggleBrowserReaderMode()
        }
        addDrawerItem(
            KestrelIcons.Brand.SEARCH,
            "Find Text in Current Webpage",
            "Highlight & jump through matching words",
            tintHex = "#E01634"
        ) {
            switchTab(Tab.BROWSER)
            showFindInPageDialog()
        }
        addDrawerItem(
            KestrelIcons.Brand.BOLT_SPEED,
            "Cycle Video Playback Speed",
            "Boost HTML5 video to 1.25x, 1.5x, 2x or 1x",
            tintHex = "#BE273D"
        ) {
            switchTab(Tab.BROWSER)
            cycleWebpageVideoPlaybackSpeed()
        }
        addDrawerItem(
            KestrelIcons.Brand.DOC_FILE,
            "Save Webpage as Offline PDF",
            "Export current article or receipt via Android Print",
            tintHex = "#DADFE6"
        ) {
            switchTab(Tab.BROWSER)
            exportCurrentWebpageAsPdf()
        }
        addDrawerItem(
            KestrelIcons.Brand.HEADPHONES_BG,
            "Background Audio Play",
            "Keep YouTube & web audio playing when switching tabs/screen",
            tintHex = "#BE273D"
        ) {
            switchTab(Tab.BROWSER)
            toggleBrowserBackgroundAudio()
        }
        addDrawerItem(
            KestrelIcons.Brand.PIP_WINDOW,
            "Picture-in-Picture Floating Video",
            "Pop webpage video into Android floating mini-window",
            tintHex = "#AAB7C7"
        ) {
            switchTab(Tab.BROWSER)
            enterBrowserVideoPipMode()
        }
        addDrawerItem(
            KestrelIcons.Brand.CODE_SCRIPT,
            "Userscripts & Per-Site Shield",
            "Anti-App-Banner, Force Copy, Custom JS & Burn Site Data",
            tintHex = "#DADFE6"
        ) {
            switchTab(Tab.BROWSER)
            showUserscriptsAndSiteShieldSheet()
        }
        addDrawerItem(
            KestrelIcons.Brand.IMAGE_PIC,
            "Webpage Image Gallery Bulk Grabber",
            "Preview & batch-download high-res photos on current page",
            tintHex = "#FFD580"
        ) {
            switchTab(Tab.BROWSER)
            showWebpageImageGallerySheet()
        }
        addDrawerItem(
            KestrelIcons.Brand.FULLSCREEN,
            "Fullscreen Immersive Browser",
            "Hide top bars & navigation dock",
            tintHex = KestrelIcons.GOLD_PRIMARY
        ) {
            switchTab(Tab.BROWSER)
            setBrowserImmersiveMode(!browserImmersiveMode)
        }

        // Section 3: Media Grabber, Torrents & Downloads
        addSectionTitle("DOWNLOAD, STREAM & TORRENT TOOLS")
        addDrawerItem(
            KestrelIcons.Brand.DOWNLOAD,
            "IDM Video & Stream Grabber",
            "Sniff HLS/DASH/MP4 streams on current page",
            tintHex = "#E01634"
        ) {
            if (currentTab != Tab.BROWSER) switchTab(Tab.BROWSER)
            showGrabbedStreamsSheet()
        }
        addDrawerItem(
            KestrelIcons.Brand.RSS_WATCHLIST,
            "Channel & Playlist Watchlist Sync",
            "Check favorite YouTube channels/playlists for new uploads",
            tintHex = "#FFD580"
        ) { showWatchlistSyncSheet() }
        addDrawerItem(
            KestrelIcons.Brand.SEARCH,
            "Scan Webpage for All Links",
            "Extract all magnets, mirrors & direct files",
            tintHex = "#AAB7C7"
        ) {
            if (currentTab != Tab.BROWSER) switchTab(Tab.BROWSER)
            scanWebpageForDownloadLinks()
        }
        addDrawerItem(
            KestrelIcons.Brand.BATCH_LAYERS,
            "Batch Multi-URL Downloader",
            "Queue dozens of video or mirror links at once",
            tintHex = "#BBC5D2"
        ) { showBatchDownloadSheet() }
        addDrawerItem(
            KestrelIcons.Brand.TORRENT_MAGNET,
            "Open .Torrent File (Selective Picker)",
            "Choose exact episodes/files inside any .torrent swarm",
            tintHex = "#DADFE6"
        ) { pickTorrentLauncher.launch("*/*") }
        addDrawerItem(
            KestrelIcons.Brand.WIFI_SIGNAL,
            "Wi-Fi Instant File Drop (Phone <-> PC)",
            "Stream & share Saved Files over local Wi-Fi with QR badge",
            tintHex = "#E01634"
        ) { showWifiFileDropSheet() }
        addDrawerItem(
            KestrelIcons.Brand.FINGERPRINT_VAULT,
            "Private PIN / Biometric Vault",
            "Lock & hide sensitive downloads from public gallery",
            tintHex = "#DADFE6"
        ) { showPrivateVaultSheet() }
        addDrawerItem(
            KestrelIcons.Brand.BACKUP_VAULT,
            "Full Kestrel Backup & Restore",
            "Export or restore Bookmarks, Settings, Queue & Cookies",
            tintHex = "#C8D0DA"
        ) { showBackupAndRestoreSheet() }
        addDrawerItem(
            KestrelIcons.Brand.STUDIO_TOOLS,
            "Command Studio (All Tools)",
            "Full power-user dashboard & diagnostics",
            tintHex = KestrelIcons.GOLD_BRIGHT
        ) { switchTab(Tab.STUDIO) }

        // Section 4: Accounts, LAN & System
        addSectionTitle("ACCOUNTS, LAN & SYSTEM")
        addDrawerItem(
            KestrelIcons.Brand.ACCOUNT_SHIELD,
            "Connected Social Accounts Vault",
            "YouTube, Instagram, X, TikTok, Reddit & cookies.txt",
            tintHex = "#DA1E3A"
        ) { showSocialAccountsSheet() }
        addDrawerItem(
            KestrelIcons.Brand.PC_LAN,
            "PC / LAN Companion Server",
            "Connect remote Kestrel desktop queue",
            tintHex = "#AAB7C7"
        ) { switchTab(Tab.REMOTE) }
        addDrawerItem(
            KestrelIcons.Brand.SETTINGS,
            "App & Engine Settings",
            "Storage path, threads, yt-dlp, AdShield+, limits",
            tintHex = KestrelIcons.GOLD_PRIMARY
        ) { showRichSettingsSheet() }
        addDrawerItem(
            KestrelIcons.Brand.REFRESH,
            "Check for Kestrel APK Update",
            "Installed v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})",
            tintHex = "#BE273D"
        ) { handleCheckForKestrelUpdate() }
        addDrawerItem(
            KestrelIcons.Brand.ABOUT_INFO,
            "About Kestrel & Developer Contact",
            "Architecture & Muhammad Rehan / Muhammad Adnan",
            tintHex = "#DADFE6"
        ) { showAboutUsSheet() }

        scroll.addView(col)
        drawerRoot.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        return drawerRoot
    }

    /**
     * Comprehensive VPN & Proxy Shield Hub Bottom Sheet:
     * 1. Live Android System VPN Tunnel status (`TRANSPORT_VPN` detection) + 1-tap System VPN Settings.
     * 2. Installed Android VPN Apps launcher (WireGuard, ProtonVPN, Orbot, Cloudflare WARP, Mullvad, OpenVPN, etc.).
     * 3. Built-in Kestrel Browser & Download Tunnel Router (`ProxyController` + `yt-dlp`/`aria2c` proxy sync)
     *    with presets (System VPN, Tor/Orbot 9050, Orbot HTTP 8118, V2Ray 10808, Clash 7890, Custom SOCKS5/HTTP)
     *    + TCP Latency Probe + VPN Kill-Switch Guard ("Block downloads unless VPN/Tunnel is active").
     */
    private fun showVpnHubSheet() {
        val sheet = BottomSheetDialog(this)
        val stickyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        stickyHeader.addView(
            View(this).apply { background = roundedRect("#40FFFFFF", dp(99)) },
            LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        )
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.VPN_SHIELD, 22, "#AAB7C7"))
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) }
        })
        titleRow.addView(TextView(this).apply {
            text = "Kestrel VPN & Tunnel Shield"
            KestrelIcons.applyCalligraphicHeading(this, 19f, KestrelIcons.GOLD_BRIGHT)
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        })
        stickyHeader.addView(titleRow)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(22))
        }

        val snap = VpnProxyManager.snapshot(this)
        val protectedNow = snap.systemVpnActive || snap.tunnelProxyEnabled

        // Live Status Card
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard(
                if (protectedNow) "#0F1725" else "#131F31",
                "#0B111A",
                dp(16),
                if (protectedNow) "#55B52238" else "#38AAB7C7"
            )
            setPadding(dp(15), dp(13), dp(15), dp(13))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        val liveBadgeTv = TextView(this).apply {
            text = if (protectedNow) "PROTECTED CONNECTION ACTIVE" else "DIRECT CONNECTION (UNPROTECTED)"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setTextColor(Color.parseColor(if (protectedNow) "#DA1E3A" else "#FFD580"))
            setLeadingIcon(this, KestrelIcons.Brand.VPN_SHIELD, if (protectedNow) "#DA1E3A" else "#FFD580", 14, 6)
        }
        val liveDetailTv = TextView(this).apply {
            text = snap.statusSummary
            textSize = 12.5f
            setTextColor(Color.parseColor("#DADFE6"))
            setPadding(0, dp(5), 0, dp(10))
        }
        val sysBtnsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val openSysVpnBtn = Button(this).apply {
            text = "Android VPN Settings"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#090E17"))
            background = horizontalGradient("#E01634", "#CB112D", dp(11))
            setLeadingIcon(this, KestrelIcons.Brand.SETTINGS, "#090E17", 14, 5)
            setOnClickListener {
                VpnProxyManager.openSystemVpnSettings(this@MainActivity)
            }
        }
        val checkIpBtn = Button(this).apply {
            text = "Verify IP in Browser"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(KestrelIcons.GOLD_BRIGHT))
            background = roundedRect("#152135", dp(11), KestrelIcons.STROKE_GOLD)
            setLeadingIcon(this, KestrelIcons.Brand.MIRROR_GLOBE, KestrelIcons.GOLD_BRIGHT, 14, 5)
            setOnClickListener {
                sheet.dismiss()
                switchTab(Tab.BROWSER)
                createNewBrowserTab(initialUrl = "https://ipleak.net", incognito = false, switchToIt = true)
            }
        }
        sysBtnsRow.addView(openSysVpnBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        sysBtnsRow.addView(checkIpBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        statusCard.addView(liveBadgeTv)
        statusCard.addView(liveDetailTv)
        if (snap.autoFailSafeTriggered || snap.tunnelProxyConfigured) {
            val resetProxyBtn = Button(this).apply {
                text = if (snap.autoFailSafeTriggered) {
                    "Clear Offline Proxy & Use System VPN / Direct"
                } else {
                    "Switch Back to System VPN / Direct Mode"
                }
                isAllCaps = false
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#FA2948"))
                background = roundedRect("#681824", dp(10), "#55E30E2E")
                setLeadingIcon(this, KestrelIcons.Brand.REFRESH, "#E30E2E", 13, 5)
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    VpnProxyManager.disableCustomProxyAndUseSystemNetwork(this@MainActivity) {
                        runOnUiThread {
                            refreshVpnUiIndicators()
                            Toast.makeText(
                                this@MainActivity,
                                "Custom proxy cleared · Using System VPN / Direct connection!",
                                Toast.LENGTH_SHORT
                            ).show()
                            sheet.dismiss()
                        }
                    }
                }
            }
            statusCard.addView(resetProxyBtn)
        }
        statusCard.addView(sysBtnsRow)
        root.addView(statusCard)

        // Installed / Compatible VPN Clients Section
        root.addView(sectionHeader("1 · SYSTEM VPN CLIENTS (ONE-TAP CONNECT)"))
        val vpnApps = VpnProxyManager.detectVpnApps(this)
        val installedApps = vpnApps.filter { it.installed }
        if (installedApps.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "No third-party VPN app detected yet (supports WireGuard, Proton VPN, Orbot, 1.1.1.1 WARP, Mullvad, OpenVPN, v2rayNG). Use Android VPN Settings above or enable Kestrel's built-in SOCKS5/HTTP Tunnel below."
                textSize = 11.5f
                setTextColor(Color.parseColor("#9FADBF"))
                setPadding(dp(2), 0, dp(2), dp(12))
            })
        } else {
            installedApps.forEach { app ->
                val appRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedRect("#111B2A", dp(13), "#2CA0AEC0")
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(7) }
                }
                appRow.addView(ImageView(this).apply {
                    setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.VPN_SHIELD, 18, "#E01634"))
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
                })
                val colMeta = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                }
                colMeta.addView(TextView(this).apply {
                    text = app.name
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#DADFE6"))
                })
                colMeta.addView(TextView(this).apply {
                    text = app.subtitle
                    textSize = 11f
                    setTextColor(Color.parseColor("#91A1B5"))
                })
                appRow.addView(colMeta)
                appRow.addView(smallActionBtn("Open VPN", "#E01634", KestrelIcons.Brand.ARROW_FWD) {
                    VpnProxyManager.launchVpnApp(this@MainActivity, app.packageName)
                })
                root.addView(appRow)
            }
        }

        // Built-in Kestrel Browser & Download Tunnel Router
        root.addView(sectionHeader("2 · BUILT-IN BROWSER & ENGINE TUNNEL ROUTER"))
        var chosenTunnelEnabled = VpnProxyManager.isTunnelEnabled(this)
        var chosenPresetId = VpnProxyManager.getSelectedPresetId(this)
        var chosenRequireGuard = VpnProxyManager.isRequireVpnEnabled(this)
        var chosenBypassLan = VpnProxyManager.isBypassLanEnabled(this)

        root.addView(buildSettingsToggleRow(
            "Enable Custom Proxy / Tor Port Router (Advanced)",
            "Leave OFF when using Proton VPN, 1.1.1.1 WARP, WireGuard, or NordVPN — Android VPNs already protect Kestrel automatically! Enable ONLY for local Orbot (9050), v2rayNG (10808), Clash (7890), or custom SOCKS5/HTTP.",
            chosenTunnelEnabled,
            KestrelIcons.Brand.VPN_SHIELD
        ) { chosenTunnelEnabled = it })

        root.addView(buildSettingsToggleRow(
            "VPN Kill-Switch Guard for Downloads",
            "Automatically pause queued downloads if neither Android System VPN nor Kestrel Tunnel is active",
            chosenRequireGuard,
            KestrelIcons.Brand.LOCK_KEY
        ) { chosenRequireGuard = it })

        root.addView(buildSettingsToggleRow(
            "Bypass Tunnel for Local LAN (192.168.* / 10.*)",
            "Keep PC/LAN Companion Server fast on local Wi-Fi while tunneling internet traffic",
            chosenBypassLan,
            KestrelIcons.Brand.PC_LAN
        ) { chosenBypassLan = it })

        root.addView(fieldLabel("Select Tunnel Profile"))
        val presetContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }
        val customEndpointEdit = styledInput(
            VpnProxyManager.getCustomProxyUrl(this),
            "socks5://127.0.0.1:9050  or  http://user:pass@host:8080"
        ).apply { setSingleLine(true) }

        fun renderPresetRows() {
            presetContainer.removeAllViews()
            VpnProxyManager.presets.forEach { preset ->
                val sel = chosenPresetId == preset.id
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedRect(
                        if (sel) "#18253B" else "#0E1623",
                        dp(12),
                        if (sel) KestrelIcons.GOLD_PRIMARY else "#22FFFFFF"
                    )
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }
                    setOnClickListener {
                        chosenPresetId = preset.id
                        if (preset.proxyUrl.isNotBlank()) {
                            chosenTunnelEnabled = true
                        }
                        renderPresetRows()
                    }
                }
                row.addView(TextView(this).apply {
                    text = preset.label
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor(if (sel) KestrelIcons.GOLD_BRIGHT else "#DADFE6"))
                    setLeadingIcon(
                        this,
                        if (sel) KestrelIcons.Brand.CHECK_VERIFIED else KestrelIcons.Brand.VPN_SHIELD,
                        if (sel) KestrelIcons.GOLD_BRIGHT else "#AAB7C7",
                        14,
                        6
                    )
                })
                row.addView(TextView(this).apply {
                    text = preset.description
                    textSize = 11f
                    setTextColor(Color.parseColor("#91A1B5"))
                    setPadding(0, dp(3), 0, 0)
                })
                presetContainer.addView(row)
            }
        }
        renderPresetRows()
        root.addView(presetContainer)

        root.addView(fieldLabel("Custom SOCKS5 / HTTP Endpoint"))
        root.addView(customEndpointEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })

        val probeResultTv = TextView(this).apply {
            text = "Tip: Tap 'Test Endpoint' to verify local Orbot/V2Ray/Clash or remote proxy reachability."
            textSize = 11.5f
            setTextColor(Color.parseColor("#91A1B5"))
            setPadding(dp(2), dp(2), dp(2), dp(10))
        }
        val testEndpointBtn = Button(this).apply {
            text = "Test Tunnel Endpoint Latency"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#AAB7C7"))
            background = roundedRect("#131D2E", dp(11), "#40AAB7C7")
            setLeadingIcon(this, KestrelIcons.Brand.BOLT_SPEED, "#AAB7C7", 14, 6)
            setOnClickListener {
                val targetUrl = when (chosenPresetId) {
                    "custom" -> customEndpointEdit.text.toString().trim()
                    else -> VpnProxyManager.presets.firstOrNull { it.id == chosenPresetId }?.proxyUrl.orEmpty()
                }
                if (targetUrl.isBlank()) {
                    probeResultTv.text = "System VPN mode uses Android's OS network interface directly (no proxy host:port needed)."
                    probeResultTv.setTextColor(Color.parseColor("#DA1E3A"))
                    return@setOnClickListener
                }
                probeResultTv.text = "Testing $targetUrl…"
                probeResultTv.setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
                uiScope.launch {
                    val (ok, msg) = withContext(Dispatchers.IO) {
                        VpnProxyManager.probeProxyEndpoint(targetUrl)
                    }
                    probeResultTv.text = msg
                    probeResultTv.setTextColor(Color.parseColor(if (ok) "#DA1E3A" else "#E30E2E"))
                }
            }
        }
        root.addView(testEndpointBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        root.addView(probeResultTv)

        // Section 3: DNS-over-HTTPS (DoH) Encrypted Resolver
        root.addView(sectionHeader("3 · DNS-OVER-HTTPS (DoH) ENCRYPTED RESOLVER"))
        var chosenDohId = VpnProxyManager.getSelectedDohProviderId(this)
        val dohContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        val dohStatusTv = TextView(this).apply {
            text = "Test a DNS-over-HTTPS provider. This setting does not change DNS for browser or downloads."
            textSize = 11.5f
            setTextColor(Color.parseColor("#91A1B5"))
            setPadding(dp(2), dp(2), dp(2), dp(8))
        }
        fun renderDohRows() {
            dohContainer.removeAllViews()
            VpnProxyManager.dohProviders.forEach { p ->
                val sel = chosenDohId == p.id
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedRect(if (sel) "#152236" else "#0E1623", dp(12), if (sel) "#BB253B" else "#22FFFFFF")
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }
                    setOnClickListener {
                        chosenDohId = p.id
                        VpnProxyManager.setSelectedDohProviderId(this@MainActivity, p.id)
                        renderDohRows()
                    }
                }
                row.addView(TextView(this).apply {
                    text = p.label
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor(if (sel) "#E01634" else "#DADFE6"))
                    setLeadingIcon(this, KestrelIcons.Brand.DNS_CLOUD, if (sel) "#E01634" else "#AAB7C7", 14, 6)
                })
                row.addView(TextView(this).apply {
                    text = p.description
                    textSize = 11f
                    setTextColor(Color.parseColor("#91A1B5"))
                    setPadding(0, dp(2), 0, 0)
                })
                dohContainer.addView(row)
            }
        }
        renderDohRows()
        root.addView(dohContainer)
        root.addView(Button(this).apply {
            text = "Verify Encrypted DoH Lookup (youtube.com)"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E01634"))
            background = roundedRect("#0E1623", dp(11), "#40E01634")
            setLeadingIcon(this, KestrelIcons.Brand.DNS_CLOUD, "#E01634", 14, 6)
            setOnClickListener {
                val ep = VpnProxyManager.dohProviders.firstOrNull { it.id == chosenDohId }?.endpointUrl.orEmpty()
                if (ep.isBlank()) {
                    dohStatusTv.text = "System Default DNS selected — pick Cloudflare, AdGuard, Quad9, or Mullvad above to test DoH."
                    return@setOnClickListener
                }
                dohStatusTv.text = "Resolving youtube.com over encrypted DoH…"
                uiScope.launch {
                    val (_, msg) = withContext(Dispatchers.IO) { VpnProxyManager.resolveViaDoh("youtube.com", ep) }
                    dohStatusTv.text = msg
                    dohStatusTv.setTextColor(Color.parseColor("#DA1E3A"))
                }
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        root.addView(dohStatusTv)

        val stickyFooter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(18))
        }
        val applyVpnBtn = Button(this).apply {
            text = "Save & Apply VPN / Tunnel Shield"
            isAllCaps = false
            textSize = 14f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(14))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener {
                val customRaw = customEndpointEdit.text.toString().trim()
                if (chosenTunnelEnabled && chosenPresetId == "custom" && customRaw.isBlank()) {
                    Toast.makeText(this@MainActivity, "Enter a custom socks5:// or http:// proxy URL first", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                VpnProxyManager.updateConfiguration(
                    context = this@MainActivity,
                    enabled = chosenTunnelEnabled,
                    presetId = chosenPresetId,
                    customProxyUrl = customRaw,
                    requireVpnGuard = chosenRequireGuard,
                    bypassLan = chosenBypassLan
                ) { _, statusMsg ->
                    runOnUiThread {
                        refreshVpnUiIndicators()
                        if (VpnProxyManager.isProtectedNow(this@MainActivity)) {
                            DownloadQueueManager.pumpQueue(applicationContext)
                        }
                        Toast.makeText(this@MainActivity, statusMsg, Toast.LENGTH_SHORT).show()
                    }
                }
                sheet.dismiss()
            }
        }
        stickyFooter.addView(applyVpnBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        attachScrollableSheet(sheet, root, stickyHeader = stickyHeader, stickyFooter = stickyFooter)
        sheet.show()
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

    private fun brandForAccountId(id: String): KestrelIcons.Brand = when (id.lowercase()) {
        "google" -> KestrelIcons.Brand.GOOGLE
        "instagram" -> KestrelIcons.Brand.INSTAGRAM
        "facebook" -> KestrelIcons.Brand.FACEBOOK
        "x", "twitter" -> KestrelIcons.Brand.X_TWITTER
        "tiktok" -> KestrelIcons.Brand.TIKTOK
        "reddit" -> KestrelIcons.Brand.REDDIT
        "github" -> KestrelIcons.Brand.GITHUB
        else -> KestrelIcons.Brand.ACCOUNT_SHIELD
    }

    /**
     * Renders a helpful recovery page inside Kestrel Browser when a search engine or website fails
     * to load (e.g. VPN exit-node blocked by Google/Captcha, DNS issue, or offline network), with
     * 1-tap switching to DuckDuckGo, Brave, Bing, VPN Shield Hub, or Direct Retry!
     */
    private fun loadSmartBrowserErrorRecoveryPage(view: WebView?, failedUrl: String, errorDesc: String) {
        val targetView = view ?: (if (::browserWebView.isInitialized) browserWebView else null) ?: return
        val parsed = runCatching { Uri.parse(failedUrl) }.getOrNull()
        val extractedQuery = parsed?.getQueryParameter("q")
            ?: parsed?.getQueryParameter("search_query")
            ?: ""
        val safeFailed = failedUrl.replace("\"", "&quot;").replace("<", "&lt;")
        val safeErr = errorDesc.ifBlank { "Network or VPN endpoint unreachable" }
            .replace("<", "&lt;").replace(">", "&gt;")
        val retryHref = "kestrel://retry?u=${Uri.encode(failedUrl)}"
        val altSearchHtml = if (extractedQuery.isNotBlank()) {
            val encQ = Uri.encode(extractedQuery)
            """
              <div class="sec">VPN-Friendly Instant Search Alternatives</div>
              <div class="alts">
                <a class="abtn" href="kestrel://search?e=duckduckgo&q=$encQ">Search on DuckDuckGo</a>
                <a class="abtn" href="kestrel://search?e=brave&q=$encQ">Search on Brave</a>
                <a class="abtn" href="kestrel://search?e=bing&q=$encQ">Search on Bing</a>
              </div>
            """.trimIndent()
        } else {
            ""
        }
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>Connection Notice</title>
              <style>
                *{box-sizing:border-box;margin:0;padding:0;font-family:-apple-system,BlinkMacSystemFont,Roboto,sans-serif}
                body{background:radial-gradient(circle at 50% 0%,#17243A 0%,#060A10 72%);color:#DADFE6;min-height:100vh;padding:28px 18px;display:flex;align-items:center;justify-content:center}
                .card{max-width:440px;width:100%;background:#101928;border:1px solid rgba(230,195,122,.36);border-radius:20px;padding:22px 18px;text-align:center}
                .h{font-family:Georgia,serif;font-size:20px;font-weight:700;color:#D1D8E1;margin-bottom:8px}
                .p{font-size:12.5px;color:#AEBAC9;line-height:1.5;margin-bottom:10px}
                .code{font-family:monospace;font-size:11px;color:#E30E2E;background:#080D14;padding:8px 10px;border-radius:10px;word-break:break-all;margin-bottom:16px}
                .row{display:flex;gap:8px;justify-content:center;flex-wrap:wrap}
                .btn{display:inline-block;padding:10px 15px;border-radius:12px;text-decoration:none;font-size:12.5px;font-weight:700}
                .pri{background:linear-gradient(90deg,#C8D0DA,#7F92A9);color:#070C13}
                .secb{background:#162338;color:#DAE0E7;border:1px solid rgba(230,195,122,.3)}
                .sec{font-size:11.5px;font-weight:700;color:#BE273D;margin:16px 0 8px}
                .alts{display:flex;flex-direction:column;gap:7px}
                .abtn{display:block;padding:10px;background:#141F32;border:1px solid rgba(124,196,245,.32);border-radius:11px;color:#E01634;text-decoration:none;font-size:12.5px;font-weight:700}
              </style>
            </head>
            <body>
              <div class="card">
                <div class="h">Couldn't Reach This Page</div>
                <div class="p">Your VPN exit server, DNS resolver, or local proxy may be blocking or throttling this host.</div>
                <div class="code">$safeErr<br>$safeFailed</div>
                <div class="row">
                  <a class="btn pri" href="$retryHref">Reset Proxy &amp; Retry</a>
                  <a class="btn secb" href="kestrel://vpn">VPN Shield</a>
                  <a class="btn secb" href="kestrel://home">Start Page</a>
                </div>
                $altSearchHtml
              </div>
            </body>
            </html>
        """.trimIndent()
        targetView.loadDataWithBaseURL("https://kestrel.local/", html, "text/html", "UTF-8", null)
    }

    /**
     * Toggles Distraction-Free Editorial Reader Mode on the active webpage, stripping banners,
     * sticky sidebars, and popups into a comfortable serif dark-reading view (tap again to restore).
     */
    private fun toggleBrowserReaderMode() {
        if (!::browserWebView.isInitialized || currentBrowserPageUrl.isBlank() ||
            currentBrowserPageUrl.startsWith("https://kestrel.local")
        ) {
            Toast.makeText(this, "Open an article or webpage first to use Reader Mode", Toast.LENGTH_SHORT).show()
            return
        }
        val js = """
            (function() {
              var existing = document.getElementById('__kestrel_reader_overlay');
              if (existing) {
                existing.remove();
                document.documentElement.style.overflow = '';
                return 'OFF';
              }
              var root = document.querySelector('article, [role="main"], main, .post-content, .article-body, .entry-content') || document.body;
              var clone = root.cloneNode(true);
              var junk = clone.querySelectorAll('script, style, nav, header, footer, aside, iframe, form, button, svg, [aria-hidden="true"], .ad, .ads, .promo, .sidebar, .comments');
              for (var i = 0; i < junk.length; i++) junk[i].remove();
              var paragraphs = clone.querySelectorAll('h1, h2, h3, p, li, blockquote, pre');
              var htmlParts = [];
              var titleTxt = (document.querySelector('h1') ? document.querySelector('h1').innerText : document.title) || document.title;
              htmlParts.push('<h1 style="font-family:Georgia,serif;font-size:24px;line-height:1.3;color:#D1D8E1;margin-bottom:16px">' +
                titleTxt.replace(/</g,'&lt;') + '</h1>');
              for (var j = 0; j < paragraphs.length; j++) {
                var t = (paragraphs[j].innerText || '').trim();
                if (t.length < 18 && paragraphs[j].tagName === 'P') continue;
                var tag = paragraphs[j].tagName.toLowerCase();
                var safe = t.replace(/</g,'&lt;').replace(/>/g,'&gt;');
                if (tag === 'h2' || tag === 'h3') {
                  htmlParts.push('<h2 style="font-family:Georgia,serif;font-size:19px;color:#A0AEC0;margin:22px 0 10px">' + safe + '</h2>');
                } else if (tag === 'blockquote') {
                  htmlParts.push('<blockquote style="border-left:3px solid #A0AEC0;padding-left:12px;color:#D3D9E1;margin:14px 0;font-style:italic">' + safe + '</blockquote>');
                } else {
                  htmlParts.push('<p style="margin:0 0 15px;font-size:17px;line-height:1.72;color:#DADFE6">' + safe + '</p>');
                }
              }
              if (htmlParts.length <= 1) {
                var fallbackText = (root.innerText || '').trim().replace(/</g,'&lt;').replace(/\n{2,}/g, '</p><p style="margin:0 0 15px;font-size:17px;line-height:1.72;color:#DADFE6">');
                htmlParts.push('<p style="margin:0 0 15px;font-size:17px;line-height:1.72;color:#DADFE6">' + fallbackText + '</p>');
              }
              var ov = document.createElement('div');
              ov.id = '__kestrel_reader_overlay';
              ov.style.cssText = 'position:fixed;inset:0;z-index:2147483646;background:#090F18;color:#DADFE6;overflow-y:auto;-webkit-overflow-scrolling:touch;padding:22px 18px 80px;font-family:Georgia,serif';
              ov.innerHTML = '<div style="max-width:680px;margin:0 auto">' +
                '<div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:18px;padding-bottom:10px;border-bottom:1px solid rgba(230,195,122,0.28)">' +
                '<span style="font-family:sans-serif;font-size:11.5px;font-weight:700;letter-spacing:0.8px;color:#E01634">KESTREL READER VIEW</span>' +
                '<button id="__kestrel_reader_close" style="background:#172439;color:#D1D8E1;border:1px solid rgba(230,195,122,0.4);padding:6px 13px;border-radius:999px;font-family:sans-serif;font-size:12px;font-weight:700">Exit Reader</button>' +
                '</div>' + htmlParts.join('') + '</div>';
              document.body.appendChild(ov);
              document.getElementById('__kestrel_reader_close').onclick = function() {
                ov.remove();
                document.documentElement.style.overflow = '';
              };
              return 'ON';
            })();
        """.trimIndent()
        browserWebView.evaluateJavascript(js) { res ->
            val turnedOn = res?.contains("ON") == true
            Toast.makeText(
                this,
                if (turnedOn) "Reader Mode ON · Tap Reader again or Exit Reader to restore" else "Reader Mode OFF",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * Cycles HTML5 <video> / <audio> playback speed across 1.0x -> 1.25x -> 1.5x -> 1.75x -> 2.0x -> 1.0x
     * on any webpage (YouTube, lectures, courses, streams).
     */
    private var currentBrowserPlaybackSpeed = 1.0f
    private fun cycleWebpageVideoPlaybackSpeed() {
        if (!::browserWebView.isInitialized) return
        val speeds = listOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        val idx = speeds.indexOfFirst { kotlin.math.abs(it - currentBrowserPlaybackSpeed) < 0.05f }
        currentBrowserPlaybackSpeed = speeds[(idx + 1) % speeds.size]
        val rate = currentBrowserPlaybackSpeed
        val js = """
            (function() {
              var vids = document.querySelectorAll('video, audio');
              for (var i = 0; i < vids.length; i++) { vids[i].playbackRate = $rate; }
              return vids.length;
            })();
        """.trimIndent()
        browserWebView.evaluateJavascript(js) { countRaw ->
            val count = countRaw?.trim()?.toIntOrNull() ?: 0
            val msg = if (count > 0) {
                "Playback speed set to ${rate}x ($count active player${if (count == 1) "" else "s"})"
            } else {
                "Default video speed set to ${rate}x (start a video first to apply)"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Exports the currently loaded webpage to an offline PDF document via Android's PrintManager!
     */
    private fun exportCurrentWebpageAsPdf() {
        if (!::browserWebView.isInitialized || currentBrowserPageUrl.isBlank() ||
            currentBrowserPageUrl.startsWith("https://kestrel.local")
        ) {
            Toast.makeText(this, "Open a webpage first before saving as PDF", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val pm = getSystemService(Context.PRINT_SERVICE) as android.print.PrintManager
            val cleanTitle = browserWebView.title.orEmpty()
                .replace(Regex("""[^\w\s.-]"""), "")
                .trim()
                .take(48)
                .ifBlank { "Kestrel_Webpage" }
            val adapter = browserWebView.createPrintDocumentAdapter(cleanTitle)
            pm.print(cleanTitle, adapter, android.print.PrintAttributes.Builder().build())
        }.onFailure {
            Toast.makeText(this, "PDF Print Service unavailable: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Opens an interactive Find-in-Page bar dialog with Previous / Next / Clear match navigation!
     */
    private fun showFindInPageDialog() {
        if (!::browserWebView.isInitialized) return
        val sheet = BottomSheetDialog(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect("#0F1724", dp(20), KestrelIcons.STROKE_GOLD)
            setPadding(dp(18), dp(16), dp(18), dp(22))
        }
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }
        val matchCounterTv = TextView(this).apply {
            text = "Type to highlight matches"
            textSize = 12f
            setTextColor(Color.parseColor("#BE273D"))
        }
        hdr.addView(TextView(this).apply {
            text = "Find in Webpage"
            textSize = 16.5f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#DADFE6"))
            setLeadingIcon(this, KestrelIcons.Brand.SEARCH, KestrelIcons.GOLD_BRIGHT, 16, 7)
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        })
        hdr.addView(matchCounterTv)
        col.addView(hdr)

        browserWebView.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
            runOnUiThread {
                matchCounterTv.text = if (numberOfMatches > 0) {
                    "${activeMatchOrdinal + 1} / $numberOfMatches matches"
                } else {
                    "0 matches"
                }
            }
        }

        val input = styledInput("", "Search word or phrase on this page…").apply {
            setSingleLine(true)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    val q = s?.toString()?.trim().orEmpty()
                    if (q.isEmpty()) {
                        browserWebView.clearMatches()
                        matchCounterTv.text = "Type to highlight matches"
                    } else {
                        browserWebView.findAllAsync(q)
                    }
                }
            })
        }
        col.addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })

        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        navRow.addView(smallActionBtn("Previous", KestrelIcons.GOLD_BRIGHT, KestrelIcons.Brand.ARROW_UP) {
            browserWebView.findNext(false)
        })
        navRow.addView(smallActionBtn("Next Match", "#E01634", KestrelIcons.Brand.ARROW_DOWN) {
            browserWebView.findNext(true)
        })
        navRow.addView(smallActionBtn("Clear", "#E30E2E", KestrelIcons.Brand.CANCEL_STOP) {
            browserWebView.clearMatches()
            sheet.dismiss()
        })
        navRow.addView(smallActionBtn("Keep & Close", "#DADFE6", KestrelIcons.Brand.CHECK_VERIFIED) {
            sheet.dismiss()
        })
        col.addView(navRow)

        sheet.setContentView(col)
        sheet.show()
    }

    /**
     * Built-in Kestrel Browser Luxury Start Page with Calligraphic Typography, Real Inline SVG
     * App Logos (YouTube, GitHub, Google, Instagram, TikTok, X, Facebook, Reddit, DuckDuckGo,
     * Brave, Bing, Vimeo, SoundCloud, Archive.org, Torrents), Multi-Engine Search, and Account Vault!
     */
    private fun loadBrowserHomeStartPage() {
        val curEngine = getSavedSearchEngine()
        val statuses = StandaloneEngine.getDetailedAccountStatuses(this)
        val connectedCount = statuses.count { it.connected }
        val accountChipsHtml = statuses.joinToString("") { st ->
            val cls = if (st.connected) "acct ok" else "acct"
            val mark = if (st.connected) "ON" else "+"
            val targetLink = if (st.connected) st.homeUrl else "kestrel://login?u=${Uri.encode(st.loginUrl)}"
            val shortName = st.title.substringBefore(" ·").substringBefore(" &").substringBefore(" /")
            val svg = KestrelIcons.inlineBrandDataImg(this, brandForAccountId(st.id), 14)
            """<a class="$cls" href="$targetLink">$svg<span>$shortName</span><b>$mark</b></a>"""
        }
        val savedBmHtml = if (browserBookmarks.isEmpty()) {
            ""
        } else {
            val items = browserBookmarks.take(8).joinToString("") { bm ->
                val safeT = bm.title.take(18).replace("<", "&lt;").replace(">", "&gt;")
                val safeU = bm.url.replace("\"", "&quot;")
                val siteBrand = KestrelIcons.brandForKey(bm.url)
                val itemSvg = if (siteBrand != KestrelIcons.Brand.MIRROR_GLOBE) {
                    KestrelIcons.inlineBrandDataImg(this, siteBrand, 22)
                } else {
                    KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.BOOKMARK, 20)
                }
                """<a class="tile" href="$safeU"><span class="ico">$itemSvg</span>$safeT</a>"""
            }
            """<div class="sec">Saved Bookmarks <a href="kestrel://bookmarks" style="float:right;color:#A0AEC0;text-decoration:none">Manage ›</a></div><div class="grid">$items</div>"""
        }

        val svgGoogle = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.GOOGLE, 14)
        val svgDdg = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.DUCKDUCKGO, 14)
        val svgBrave = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.BRAVE, 14)
        val svgBing = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.BING, 14)
        val svgYtSmall = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.YOUTUBE, 14)

        val svgYt = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.YOUTUBE, 24)
        val svgIg = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.INSTAGRAM, 24)
        val svgTt = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.TIKTOK, 24)
        val svgX = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.X_TWITTER, 22)
        val svgFb = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.FACEBOOK, 24)
        val svgRd = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.REDDIT, 24)
        val svgVm = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.VIMEO, 24)
        val svgSc = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.SOUNDCLOUD, 24)
        val svgArch = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.ARCHIVE, 24)
        val svgGh = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.GITHUB, 24)
        val svgMag = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.TORRENT_MAGNET, 24)
        val svgGlobe = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.MIRROR_GLOBE, 24)
        val svgShield = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.ACCOUNT_SHIELD, 15)
        val svgHist = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.HISTORY, 15)
        val svgStar = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.BOOKMARK, 15)
        val svgTabs = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.TABS_STACK, 15, "#D1D8E0")
        val svgVpn = KestrelIcons.inlineBrandDataImg(this, KestrelIcons.Brand.VPN_SHIELD, 15, "#AAB7C7")
        val vpnBadge = VpnProxyManager.snapshot(this).badgeLabel

        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="color-scheme" content="dark">
              <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
              <title>Kestrel Sovereign Browser</title>
              <style>
                :root{color-scheme:dark}
                *{box-sizing:border-box;margin:0;padding:0;font-family:-apple-system,BlinkMacSystemFont,Roboto,sans-serif}
                svg{forced-color-adjust:none}
                html,body{overflow-y:auto!important;-webkit-overflow-scrolling:touch;touch-action:pan-y}
                body{background:radial-gradient(circle at 50% 0%,#19273D 0%,#060A10 68%);color:#DADFE6;min-height:100vh;padding:18px 15px 104px}
                .hero{text-align:center;margin:4px 0 15px}
                .crest{font-family:Georgia,'Palatino Linotype','Times New Roman',serif;font-style:italic;font-size:11.5px;letter-spacing:.14em;color:#A0AEC0;text-transform:uppercase;margin-bottom:3px}
                .title{font-family:Georgia,'Palatino Linotype','Times New Roman',serif;font-style:italic;font-size:27px;font-weight:700;letter-spacing:.02em;background:linear-gradient(90deg,#D1D8E0,#8294AB,#D1D8E0);-webkit-background-clip:text;-webkit-text-fill-color:transparent}
                .sub{font-size:11.5px;color:#A0AEBF;margin-top:4px}
                .sbox{background:linear-gradient(180deg,#121C2D,#0C121D);border:1px solid rgba(159,182,210,.38);border-radius:20px;padding:13px;box-shadow:0 14px 34px rgba(0,0,0,.55)}
                .row{display:flex;gap:8px}
                input{flex:1;background:#060A10;border:1px solid rgba(159,182,210,.22);border-radius:13px;padding:11px 13px;color:#fff;font-size:14px;outline:none}
                input:focus{border-color:#A0AEC0}
                button{background:linear-gradient(90deg,#C1122F,#7C0A1E);color:#FFFFFF;border:0;border-radius:13px;padding:0 17px;font-family:Georgia,serif;font-weight:700;font-size:13.5px}
                .engs{display:flex;gap:6px;overflow-x:auto;margin-top:11px;padding-bottom:2px}
                .epill{display:inline-flex;align-items:center;gap:6px;padding:6px 12px;border-radius:999px;font-size:11.5px;font-weight:700;background:#131D2E;color:#BBC5D1;border:1px solid rgba(255,255,255,.08);white-space:nowrap}
                .epill.active{background:rgba(159,182,210,.18);color:#D1D8E0;border-color:#A0AEC0}
                .vault{margin:13px 0;padding:12px;border-radius:16px;background:rgba(16,23,39,.92);border:1px solid rgba(159,182,210,.30)}
                .vhdr{display:flex;justify-content:space-between;align-items:center;font-size:11.5px;font-weight:700;color:#C8D0DA;margin-bottom:9px}
                .vhdr span{display:inline-flex;align-items:center;gap:6px}
                .vhdr a{color:#AAB7C7;text-decoration:none;font-size:11px}
                .accts{display:flex;gap:7px;overflow-x:auto;padding-bottom:2px}
                .acct{display:inline-flex;align-items:center;gap:6px;padding:6px 11px;border-radius:999px;font-size:11px;font-weight:600;background:#111B2C;color:#A9B6C5;border:1px solid rgba(255,255,255,.09);text-decoration:none;white-space:nowrap}
                .acct.ok{background:rgba(104,227,184,.13);color:#DA1E3A;border-color:rgba(104,227,184,.42)}
                .qbar{display:grid;grid-template-columns:repeat(4,1fr);gap:7px;margin-bottom:4px}
                .qbtn{display:flex;align-items:center;justify-content:center;gap:5px;padding:10px 4px;background:#101A29;border:1px solid rgba(159,182,210,.22);border-radius:13px;color:#DADFE6;text-decoration:none;font-size:11px;font-weight:700;text-align:center}
                .sec{font-family:Georgia,'Palatino Linotype',serif;font-style:italic;font-size:12.5px;font-weight:700;letter-spacing:.04em;color:#A0AEC0;margin:16px 2px 9px}
                .grid{display:grid;grid-template-columns:repeat(4,1fr);gap:9px}
                .tile{display:flex;flex-direction:column;align-items:center;justify-content:center;gap:7px;padding:13px 6px;background:linear-gradient(180deg,#121C2D,#0D141F);border:1px solid rgba(159,182,210,.18);border-radius:15px;color:#DADFE6;text-decoration:none;font-size:11px;font-weight:600;text-align:center;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
                .ico{display:flex;align-items:center;justify-content:center;height:26px}
              </style>
            </head>
            <body>
              <div class="hero">
                <div class="crest">Sovereign Web &amp; Media Suite</div>
                <div class="title">Kestrel Browser</div>
                <div class="sub">Pull-Down Refresh · AdShield+ · IDM Stream Grabber · Account Vault</div>
              </div>
              <form class="sbox" onsubmit="doSearch(event)">
                <div class="row">
                  <input id="q" type="text" placeholder="Search web, videos, torrents, or paste URL…" autocomplete="off">
                  <button type="submit">Search</button>
                </div>
                <div class="engs" id="engRow">
                  <span class="epill" data-e="google" onclick="pickE('google')">$svgGoogle Google</span>
                  <span class="epill" data-e="duckduckgo" onclick="pickE('duckduckgo')">$svgDdg DuckDuckGo</span>
                  <span class="epill" data-e="brave" onclick="pickE('brave')">$svgBrave Brave</span>
                  <span class="epill" data-e="bing" onclick="pickE('bing')">$svgBing Bing</span>
                  <span class="epill" data-e="youtube" onclick="pickE('youtube')">$svgYtSmall YouTube</span>
                </div>
              </form>

              <div class="vault">
                <div class="vhdr">
                  <span>$svgShield Connected Accounts ($connectedCount/${statuses.size})</span>
                  <a href="kestrel://accounts">Manage Vault ›</a>
                </div>
                <div class="accts">$accountChipsHtml</div>
              </div>

              <div class="qbar">
                <a class="qbtn" href="kestrel://tabs">$svgTabs Tabs (${browserTabs.size.coerceAtLeast(1)})</a>
                <a class="qbtn" href="kestrel://vpn">$svgVpn $vpnBadge</a>
                <a class="qbtn" href="kestrel://bookmarks">$svgStar Saved (${browserBookmarks.size})</a>
                <a class="qbtn" href="kestrel://history">$svgHist History</a>
              </div>

              $savedBmHtml

              <div class="sec">Video, Social &amp; Cloud Platforms</div>
              <div class="grid">
                <a class="tile" href="https://m.youtube.com"><span class="ico">$svgYt</span>YouTube</a>
                <a class="tile" href="https://www.instagram.com"><span class="ico">$svgIg</span>Instagram</a>
                <a class="tile" href="https://www.tiktok.com"><span class="ico">$svgTt</span>TikTok</a>
                <a class="tile" href="https://x.com"><span class="ico">$svgX</span>X / Twitter</a>
                <a class="tile" href="https://m.facebook.com"><span class="ico">$svgFb</span>Facebook</a>
                <a class="tile" href="https://www.reddit.com"><span class="ico">$svgRd</span>Reddit</a>
                <a class="tile" href="https://vimeo.com/watch"><span class="ico">$svgVm</span>Vimeo</a>
                <a class="tile" href="https://soundcloud.com"><span class="ico">$svgSc</span>SoundCloud</a>
              </div>

              <div class="sec">Open Source, Torrents &amp; Software Mirrors</div>
              <div class="grid">
                <a class="tile" href="https://github.com/explore"><span class="ico">$svgGh</span>GitHub</a>
                <a class="tile" href="https://archive.org"><span class="ico">$svgArch</span>Archive.org</a>
                <a class="tile" href="https://fosshub.com"><span class="ico">$svgGlobe</span>FossHub</a>
                <a class="tile" href="https://legittorrents.info"><span class="ico">$svgMag</span>Torrents</a>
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
        browserStarBtn.setImageDrawable(
            KestrelIcons.drawable(
                this,
                if (starred) KestrelIcons.Brand.STAR_FILLED else KestrelIcons.Brand.STAR_OUTLINE,
                14,
                if (starred) "#FFD580" else "#B7C2CF"
            )
        )
        if (::browserBookmarkChipLabel.isInitialized) {
            browserBookmarkChipLabel.text = when {
                cur.isEmpty() -> "Bookmarks (${browserBookmarks.size})"
                starred -> "Bookmarked"
                else -> "Bookmark"
            }
            browserBookmarkChipLabel.setTextColor(Color.parseColor(if (starred) "#FFD580" else "#DADFE6"))
        }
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
            Toast.makeText(this, "Saved to Bookmarks: $title", Toast.LENGTH_SHORT).show()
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
                    if (!el.hasAttribute('data-kestrel-idm') && el.offsetWidth >= window.innerWidth * 0.85 && el.offsetHeight >= window.innerHeight * 0.75) {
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
     * Unified Browser Hub Sheet (menu):
     * Tab 0 = Bookmarks
     * Tab 1 = History
     * Tab 2 = Account Data & Sign-In Vault (Instagram, Google/YouTube, Facebook, X, TikTok, Reddit, GitHub)
     * Tab 3 = Browser Tools (Find in Page, Copy/Share Link, Scan Page Links, Incognito Mode, Export Cookies, Clear Data)
     */
    private fun showBrowserHubSheet(initialTab: Int = 0) {
        val sheet = BottomSheetDialog(this)

        val stickyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(16), dp(8))
            background = roundedRect("#111B2A", 0)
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
            text = "Kestrel Browser Hub"
            textSize = 18f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#DADFE6"))
            setLeadingIcon(this, KestrelIcons.Brand.MIRROR_GLOBE, KestrelIcons.GOLD_BRIGHT, 17, 7)
        })
        titleCol.addView(TextView(this).apply {
            val incogLbl = if (browserIncognitoMode) " · Incognito ON" else ""
            text = "$adBlockedCountSession ads/trackers blocked$incogLbl"
            textSize = 11.5f
            setTextColor(Color.parseColor("#BE273D"))
            setPadding(0, dp(2), 0, 0)
            setLeadingIcon(this, KestrelIcons.Brand.SHIELD_ADBLOCK, "#BE273D", 13, 5)
        })
        val closeBtn = ImageView(this).apply {
            setImageDrawable(KestrelIcons.drawable(this@MainActivity, KestrelIcons.Brand.CANCEL_STOP, 16, "#D0D7DF"))
            background = roundedRect("#18253B", dp(999), "#28FFFFFF")
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { sheet.dismiss() }
        }
        hdrRow.addView(titleCol)
        hdrRow.addView(closeBtn)
        stickyHeader.addView(hdrRow)

        val tabStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedRect("#0D1420", dp(12), "#1FFFFFFF")
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        val tabSpecs = listOf(
            KestrelIcons.Brand.BOOKMARK to "Bookmarks",
            KestrelIcons.Brand.HISTORY to "History",
            KestrelIcons.Brand.ACCOUNT_SHIELD to "Accounts",
            KestrelIcons.Brand.STUDIO_TOOLS to "Tools"
        )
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
                            text = if (isStarred) "Remove Current Page Bookmark" else "Bookmark Current Page"
                            isAllCaps = false
                            textSize = 12.5f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(Color.parseColor("#090E17"))
                            background = horizontalGradient("#E01634", "#B5172F", dp(12))
                            setLeadingIcon(this, if (isStarred) KestrelIcons.Brand.STAR_FILLED else KestrelIcons.Brand.STAR_OUTLINE, "#090E17", 15, 6)
                            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
                            setOnClickListener {
                                toggleCurrentPageBookmark()
                                renderHubTab(0)
                            }
                        })
                    }
                    if (browserBookmarks.isEmpty()) {
                        bodyCol.addView(TextView(this).apply {
                            text = "No bookmarks yet. Tap the Star icon in the address bar on any site to save it here!"
                            textSize = 12.5f
                            setTextColor(Color.parseColor("#899BB1"))
                            setPadding(dp(6), dp(24), dp(6), dp(24))
                        })
                    } else {
                        browserBookmarks.forEach { bm ->
                            val row = LinearLayout(this).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                background = roundedRect("#0F1827", dp(13), "#22FFFFFF")
                                setPadding(dp(13), dp(10), dp(10), dp(10))
                                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                                setOnClickListener {
                                    sheet.dismiss()
                                    switchTab(Tab.BROWSER)
                                    navigateBrowserTo(bm.url)
                                }
                            }
                            row.addView(ImageView(this).apply {
                                val bmBrand = KestrelIcons.brandForKey(bm.url).let {
                                    if (it == KestrelIcons.Brand.MIRROR_GLOBE) KestrelIcons.Brand.STAR_FILLED else it
                                }
                                setImageDrawable(KestrelIcons.drawable(this@MainActivity, bmBrand, 18))
                                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
                            })
                            val info = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
                            }
                            info.addView(TextView(this).apply {
                                text = bm.title
                                textSize = 13f
                                typeface = Typeface.DEFAULT_BOLD
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setTextColor(Color.parseColor("#DADFE6"))
                            })
                            info.addView(TextView(this).apply {
                                text = bm.url
                                textSize = 11f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.MIDDLE
                                setTextColor(Color.parseColor("#7A8EA6"))
                            })
                            row.addView(info)
                            row.addView(smallActionBtn("Del", "#E30E2E", KestrelIcons.Brand.TRASH_DELETE) {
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
                            text = "Clear All Browsing History (${browserHistory.size})"
                            isAllCaps = false
                            textSize = 12f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(Color.parseColor("#E30E2E"))
                            background = roundedRect("#681824", dp(11), "#4DE30E2E")
                            setLeadingIcon(this, KestrelIcons.Brand.TRASH_DELETE, "#E30E2E", 15, 6)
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
                            text = if (browserIncognitoMode) "Incognito Mode is active — history is not recorded." else "Your browsing history is empty."
                            textSize = 12.5f
                            setTextColor(Color.parseColor("#899BB1"))
                            setPadding(dp(6), dp(24), dp(6), dp(24))
                        })
                    } else {
                        val sdf = java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US)
                        browserHistory.take(80).forEach { h ->
                            val row = LinearLayout(this).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                background = roundedRect("#0F1827", dp(13), "#1FFFFFFF")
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
                                setTextColor(Color.parseColor("#DADFE6"))
                            })
                            info.addView(TextView(this).apply {
                                text = "${sdf.format(java.util.Date(h.visitedAt))}  ·  ${h.url}"
                                textSize = 10.5f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setTextColor(Color.parseColor("#7A8EA6"))
                            })
                            row.addView(info)
                            row.addView(smallActionBtn("", "#899BB1", KestrelIcons.Brand.CANCEL_STOP) {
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
                        setTextColor(Color.parseColor("#9FADBF"))
                        background = roundedRect("#0E1622", dp(13), "#28BE273D")
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
                    })

                    val statuses = StandaloneEngine.getDetailedAccountStatuses(this)
                    statuses.forEach { st ->
                        val card = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            background = roundedRect("#0F1827", dp(14), if (st.connected) KestrelIcons.STROKE_GOLD else "#20FFFFFF")
                            setPadding(dp(13), dp(11), dp(13), dp(11))
                            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                        }
                        val top = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        top.addView(ImageView(this).apply {
                            setImageDrawable(KestrelIcons.drawable(this@MainActivity, brandForAccountId(st.id), 18))
                            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(9) }
                        })
                        top.addView(TextView(this).apply {
                            text = st.title
                            textSize = 13.5f
                            typeface = KestrelIcons.editorialSerifBold
                            setTextColor(Color.parseColor("#DADFE6"))
                            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                        })
                        top.addView(TextView(this).apply {
                            text = if (st.connected) "Connected" else "Not Signed In"
                            textSize = 11f
                            typeface = Typeface.DEFAULT_BOLD
                            val stHex = if (st.connected) KestrelIcons.EMERALD_OK else "#899BB1"
                            setTextColor(Color.parseColor(stHex))
                            if (st.connected) {
                                setLeadingIcon(this, KestrelIcons.Brand.CHECK_VERIFIED, stHex, 12, 4)
                            }
                        })
                        card.addView(top)
                        card.addView(TextView(this).apply {
                            text = st.detail
                            textSize = 11f
                            setTextColor(Color.parseColor("#A0AEBF"))
                            setPadding(0, dp(4), 0, dp(8))
                        })
                        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                        btnRow.addView(smallActionBtn(
                            if (st.connected) "Open ${st.title.substringBefore(' ')}" else "Connect Account",
                            KestrelIcons.GOLD_BRIGHT,
                            if (st.connected) KestrelIcons.Brand.PLAY_RESUME else KestrelIcons.Brand.LOCK_KEY
                        ) {
                            sheet.dismiss()
                            if (st.connected) {
                                switchTab(Tab.BROWSER)
                                navigateBrowserTo(st.homeUrl)
                            } else {
                                showSocialAccountsSheet(st.loginUrl)
                            }
                        })
                        if (st.connected) {
                            btnRow.addView(smallActionBtn("Sign Out", "#E30E2E", KestrelIcons.Brand.CANCEL_STOP) {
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
                        text = "Import cookies.txt"
                        isAllCaps = false
                        textSize = 12f
                        setTextColor(Color.parseColor("#DADFE6"))
                        background = roundedRect("#162338", dp(11), "#28FFFFFF")
                        setLeadingIcon(this, KestrelIcons.Brand.DOWNLOAD_IMPORT, "#DADFE6", 14, 5)
                        setOnClickListener {
                            sheet.dismiss()
                            pickCookiesLauncher.launch("*/*")
                        }
                    }
                    val exportBtn = Button(this).apply {
                        text = "Export cookies.txt"
                        isAllCaps = false
                        textSize = 12f
                        setTextColor(Color.parseColor("#BE273D"))
                        background = roundedRect("#111B2A", dp(11), "#33BE273D")
                        setLeadingIcon(this, KestrelIcons.Brand.UPLOAD_EXPORT, "#BE273D", 14, 5)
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
                        setTextColor(Color.parseColor("#090E17"))
                        background = horizontalGradient("#E01634", "#B5172F", dp(11))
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
                        "Incognito / Private Browsing",
                        "Pause browsing history & automatic cookie-vault saving during this session",
                        browserIncognitoMode,
                        KestrelIcons.Brand.INCOGNITO_MASK
                    ) {
                        browserIncognitoMode = it
                        Toast.makeText(this, if (it) "Incognito Mode ON" else "Incognito Mode OFF", Toast.LENGTH_SHORT).show()
                    })

                    val actions = listOf<Triple<KestrelIcons.Brand, String, () -> Unit>>(
                        Triple(KestrelIcons.Brand.REFRESH, "Reload Current Page") {
                            sheet.dismiss()
                            if (currentBrowserPageUrl.isBlank()) loadBrowserHomeStartPage() else browserWebView.reload()
                        },
                        Triple(KestrelIcons.Brand.UPLOAD_EXPORT, "Scroll Page Back to Top") {
                            sheet.dismiss()
                            browserWebView.scrollTo(0, 0)
                            browserWebView.evaluateJavascript("window.scrollTo({top:0,behavior:'smooth'});", null)
                        },
                        Triple(KestrelIcons.Brand.SHARE_SEND, "Copy & Share Current Page URL") {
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
                        Triple(KestrelIcons.Brand.TORRENT_MAGNET, "Scan Page for All Magnet / File / Mirror Links") {
                            sheet.dismiss()
                            scanWebpageForDownloadLinks()
                        },
                        Triple(KestrelIcons.Brand.DOWNLOAD, "Grab Video / Audio from Current Page") {
                            sheet.dismiss()
                            showGrabbedStreamsSheet()
                        },
                        Triple(KestrelIcons.Brand.TRASH_DELETE, "Clear WebView Cache (Keep Logins)") {
                            browserWebView.clearCache(true)
                            Toast.makeText(this, "Cleared Browser image & script cache (logins preserved)!", Toast.LENGTH_SHORT).show()
                            sheet.dismiss()
                        },
                        Triple(KestrelIcons.Brand.SETTINGS, "Open Full Kestrel App Settings") {
                            sheet.dismiss()
                            showRichSettingsSheet()
                        }
                    )
                    actions.forEach { (actBrand, lbl, act) ->
                        bodyCol.addView(Button(this).apply {
                            text = lbl
                            isAllCaps = false
                            gravity = Gravity.START or Gravity.CENTER_VERTICAL
                            textSize = 12.5f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(Color.parseColor("#DADFE6"))
                            background = roundedRect("#101A29", dp(12), "#22FFFFFF")
                            setPadding(dp(14), dp(11), dp(14), dp(11))
                            setLeadingIcon(this, actBrand, KestrelIcons.GOLD_PRIMARY, 16, 9)
                            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                            setOnClickListener { act() }
                        })
                    }
                }
            }
        }

        tabSpecs.forEachIndexed { idx, (brand, lbl) ->
            val tv = createNavTab(brand, lbl) { renderHubTab(idx) }.apply { textSize = 11f }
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
            "Download Media ($count)"
        } else {
            "Download Media"
        }
    }

    /**
     * Ensures Search Engine results pages (Google, DuckDuckGo, Brave, Bing, YouTube) NEVER lock
     * vertical scroll (`overflow: hidden` / `position: fixed` modal traps on body/html) AND
     * reports real-time inner scroll offset back to `KestrelIDM.onPageScrollY(...)` so
     * Pull-to-Refresh triggers ONLY at the genuine top of the page!
     */
    private fun injectScrollUnlockAndTrackerScript(view: WebView?) {
        if (view == null) return
        val js = """
            (function() {
              if (window.__kestrelScrollGuardActive) return;
              window.__kestrelScrollGuardActive = true;
              try {
                var host = (location.hostname || '').toLowerCase();
                var isSearch = host.indexOf('google.') !== -1 || host.indexOf('duckduckgo.') !== -1 ||
                               host.indexOf('brave.') !== -1 || host.indexOf('bing.') !== -1;
                if (isSearch) {
                  var st = document.createElement('style');
                  st.id = 'kestrel-serp-scroll-fix';
                  st.textContent = [
                    'html, body { overflow-y: auto !important; position: static !important;',
                    'height: auto !important; min-height: 100% !important;',
                    '-webkit-overflow-scrolling: touch !important; touch-action: pan-y pinch-zoom !important; }'
                  ].join(' ');
                  (document.head || document.documentElement).appendChild(st);
                  setInterval(function() {
                    if (document.body && document.body.style) {
                      if (document.body.style.overflow === 'hidden' || document.body.style.overflowY === 'hidden') {
                        document.body.style.overflow = 'visible';
                        document.body.style.overflowY = 'auto';
                      }
                      if (document.body.style.position === 'fixed') {
                        document.body.style.position = 'static';
                      }
                    }
                    if (document.documentElement && document.documentElement.style &&
                        document.documentElement.style.overflow === 'hidden') {
                      document.documentElement.style.overflow = 'visible';
                      document.documentElement.style.overflowY = 'auto';
                    }
                  }, 700);
                }
                function reportScroll(ev) {
                  var p = (location.pathname || '').toLowerCase();
                  var h = (location.hostname || '').toLowerCase();
                  if (p.indexOf('/reels') !== -1 || p.indexOf('/reel/') !== -1 ||
                      p.indexOf('/shorts') !== -1 || p.indexOf('/stories/') !== -1 ||
                      h.indexOf('tiktok.') !== -1) {
                    if (window.KestrelIDM && window.KestrelIDM.onPageScrollY) {
                      window.KestrelIDM.onPageScrollY(9999);
                    }
                    return;
                  }
                  var sy = window.pageYOffset || window.scrollY ||
                           (document.scrollingElement ? document.scrollingElement.scrollTop : 0) ||
                           (document.documentElement ? document.documentElement.scrollTop : 0) ||
                           (document.body ? document.body.scrollTop : 0) || 0;
                  if (ev && ev.target && ev.target.nodeType === 1) {
                    var el = ev.target;
                    while (el && el !== document.body && el !== document.documentElement) {
                      if (el.scrollTop && el.scrollTop > sy) sy = el.scrollTop;
                      el = el.parentElement;
                    }
                  }
                  if (window.KestrelIDM && window.KestrelIDM.onPageScrollY) {
                    window.KestrelIDM.onPageScrollY(Math.round(sy));
                  }
                }
                window.addEventListener('scroll', reportScroll, { passive: true, capture: true });
                window.addEventListener('touchstart', reportScroll, { passive: true });
                window.addEventListener('touchmove', reportScroll, { passive: true });
                reportScroll(null);

                var lastHref = location.href;
                setInterval(function() {
                  if (location.href !== lastHref) {
                    lastHref = location.href;
                    if (window.KestrelIDM && window.KestrelIDM.onSpaUrlChanged) {
                      window.KestrelIDM.onSpaUrlChanged(location.href, document.title || '');
                    }
                    reportScroll(null);
                  }
                }, 450);
              } catch (_) {}
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    /**
     * Injects the Windows IDM-style floating "Download Video" SVG overlay bar directly on top of
     * every HTML5 <video> player on the webpage — no link copying required!
     */
    private fun injectIdmOverlayScript(view: WebView?) {
        if (view == null) return
        val js = """
            (function() {
              if (window.__kestrelIdmActive) return;
              window.__kestrelIdmActive = true;

              function findCardPermalink(v) {
                var el = v;
                for (var d = 0; d < 12 && el && el !== document.body; d++) {
                  var links = el.querySelectorAll ? el.querySelectorAll('a[href]') : [];
                  for (var k = 0; k < links.length; k++) {
                    var href = links[k].href || '';
                    if (/\/(reel|reels|p|tv|shorts)\/[A-Za-z0-9_-]{5,}/.test(href) ||
                        /youtube\.com\/watch\?v=[A-Za-z0-9_-]{6,}/.test(href) ||
                        /tiktok\.com\/@[^/]+\/video\/\d+/.test(href) ||
                        /(x|twitter)\.com\/[^/]+\/status\/\d+/.test(href)) {
                      return href;
                    }
                  }
                  el = el.parentElement;
                }
                return '';
              }

              function bestVideoUrl(v) {
                var s = v.currentSrc || v.src || '';
                if (!s) {
                  var srcEl = v.querySelector('source');
                  if (srcEl && srcEl.src) s = srcEl.src;
                }
                var cardLink = findCardPermalink(v);
                if (!s || s.indexOf('blob:') === 0) {
                  return cardLink || location.href;
                }
                return s;
              }

              var badges = [];

              function attachOverlay(v) {
                if (v.__kestrelAttached) return;
                v.__kestrelAttached = true;

                var btn = document.createElement('div');
                btn.setAttribute('data-kestrel-idm', '1');
                btn.innerHTML = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="14" height="14" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:none;stroke:#090D15;stroke-width:2.4;stroke-linecap:round;stroke-linejoin:round" d="M12 3.5v11.5M7.5 10.8L12 15.3l4.5-4.5M4.5 19.5h15"/></svg><span>Download Video</span>';
                btn.style.cssText = [
                  'position:fixed',
                  'z-index:2147483647',
                  'background:linear-gradient(90deg,#E01634,#B5172F)',
                  'color:#090D15',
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
                  var specificPage = findCardPermalink(v) || location.href;
                  if (window.KestrelIDM && window.KestrelIDM.onIdmPopupClicked) {
                    window.KestrelIDM.onIdmPopupClicked(targetUrl, specificPage, document.title || '');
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
        fun onPageScrollY(scrollY: Int) {
            val clean = scrollY.coerceAtLeast(0)
            webPageJsScrollY = clean
            activeBrowserSession()?.jsScrollY = clean
        }

        @JavascriptInterface
        fun onSpaUrlChanged(newUrl: String, pageTitle: String) {
            if (!newUrl.startsWith("http", ignoreCase = true) || newUrl.startsWith("https://kestrel.local")) return
            runOnUiThread {
                val sess = activeBrowserSession()
                if (sess != null && sess.pageUrl != newUrl) {
                    sess.pageUrl = newUrl
                    if (pageTitle.isNotBlank()) sess.pageTitle = pageTitle
                    if (::browserUrlBar.isInitialized && !browserUrlBar.hasFocus()) {
                        browserUrlBar.setText(newUrl)
                    }
                    syncBookmarkStarIcon()
                    updateFloatingGrabberBadge()
                }
            }
        }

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
            val isGenericFeedRoot = pLower.endsWith("instagram.com/") ||
                pLower.endsWith("instagram.com/reels/") ||
                pLower.endsWith("instagram.com/reels") ||
                pLower.endsWith("youtube.com/") ||
                pLower.endsWith("youtube.com/shorts") ||
                pLower.endsWith("youtube.com/shorts/") ||
                pLower.endsWith("tiktok.com/") ||
                pLower.endsWith("x.com/home")
            if (isGenericFeedRoot && videoOrPageUrl.startsWith("http") && videoOrPageUrl != pageUrl) {
                return videoOrPageUrl
            }
            return if (StandaloneEngine.isYouTubeUrl(pageUrl)) StandaloneEngine.canonicalizeYouTubeUrl(pageUrl) else pageUrl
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
        val rawPageUrl = browserWebView.url ?: currentBrowserPageUrl
        if (rawPageUrl.isBlank() || rawPageUrl.startsWith("https://kestrel.local")) {
            Toast.makeText(this, "Open any website or video first", Toast.LENGTH_SHORT).show()
            return
        }
        val pageUrl = if (StandaloneEngine.isYouTubeUrl(rawPageUrl)) {
            StandaloneEngine.canonicalizeYouTubeUrl(rawPageUrl)
        } else {
            rawPageUrl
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
            background = gradientCard("#111B2C", "#0A1019", dp(26), "#33BE273D")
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
            setTextColor(Color.parseColor("#DADFE6"))
        })
        root.addView(TextView(this).apply {
            text = "Tap any detected video or stream below — no link copying needed"
            textSize = 12f
            setTextColor(Color.parseColor("#BE273D"))
            setPadding(0, dp(3), 0, dp(14))
        })

        // Primary Option: Extract Current Webpage Video (yt-dlp 8K/4K/MP3)
        val pageCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect("#101928", dp(16), "#4DBE273D")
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
            text = "Extract Video / Audio from Current Page (Up to 8K / 4K)"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E01634"))
            setLeadingIcon(this, KestrelIcons.Brand.VIDEO_FILM, "#E01634", 16, 7)
        })
        pageCard.addView(TextView(this).apply {
            text = pageTitle.ifBlank { pageUrl }
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#DADFE6"))
            setPadding(0, dp(4), 0, dp(2))
        })
        pageCard.addView(TextView(this).apply {
            text = "Best for YouTube, Instagram, TikTok, X, Vimeo, Reddit & 1,800+ video sites"
            textSize = 11f
            setTextColor(Color.parseColor("#899BB1"))
        })
        root.addView(pageCard)

        // Sniffed Raw Media Streams (.m3u8, .mp4, .mpd, .webm) for custom embedded players!
        root.addView(sectionHeader("DETECTED PLAYER STREAMS ON THIS PAGE (${detectedBrowserMedia.size})"))
        if (detectedBrowserMedia.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "Press Play on any embedded website video — Kestrel automatically sniffs hidden MP4 / HLS (.m3u8) streams and pops a 'Download Video' button right on top of the video!"
                textSize = 12f
                setTextColor(Color.parseColor("#899BB1"))
                background = roundedRect("#0D1522", dp(14), "#1FFFFFFF")
                setPadding(dp(14), dp(12), dp(14), dp(12))
            })
        } else {
            detectedBrowserMedia.forEachIndexed { idx, stream ->
                val sCard = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedRect("#0F1725", dp(14), "#24FFFFFF")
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
                    setTextColor(Color.parseColor("#DADFE6"))
                })
                infoCol.addView(TextView(this).apply {
                    text = stream.url
                    textSize = 10.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setTextColor(Color.parseColor("#7A8EA6"))
                    setPadding(0, dp(2), 0, 0)
                })

                val grabBtn = TextView(this).apply {
                    text = "Grab"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#090E17"))
                    background = horizontalGradient("#E01634", "#B5172F", dp(10))
                    setPadding(dp(13), dp(7), dp(13), dp(7))
                }

                sCard.addView(infoCol)
                sCard.addView(grabBtn)
                root.addView(sCard)
            }
        }

        // Page Link Sniffer: Scan current webpage DOM for all Magnet, .Torrent, and Direct File/Mirror Links!
        val scanPageLinksBtn = Button(this).apply {
            text = "Scan Page for Magnet, Torrent & Mirror File Links"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#DADFE6"))
            background = roundedRect("#131E30", dp(14), "#4DC2CBD7")
            setPadding(dp(14), dp(11), dp(14), dp(11))
            setLeadingIcon(this, KestrelIcons.Brand.TORRENT_MAGNET, "#DADFE6", 16, 7)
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
            background = gradientCard("#111B2C", "#0A1019", dp(26), "#33BE273D")
            setPadding(dp(20), dp(16), dp(20), dp(26))
        }
        root.addView(TextView(this).apply {
            text = "Found ${links.size} Links on Page"
            textSize = 17.5f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#DADFE6"))
            setLeadingIcon(this, KestrelIcons.Brand.TORRENT_MAGNET, KestrelIcons.GOLD_BRIGHT, 17, 7)
        })
        root.addView(TextView(this).apply {
            text = "Tap any Magnet / File link to download, or swarm multiple HTTP mirrors together"
            textSize = 12f
            setTextColor(Color.parseColor("#BE273D"))
            setPadding(0, dp(3), 0, dp(12))
        })

        // If 2+ HTTP file links exist on the page, offer 1-tap "Combine as Multi-Mirror Swarm" button!
        val httpLinks = links.map { it.first }.filter { it.startsWith("http", true) && !it.endsWith(".torrent", true) }
        if (httpLinks.size >= 2) {
            val swarmBtn = Button(this).apply {
                text = "Swarm Top ${httpLinks.size.coerceAtMost(8)} HTTP Links Together as Mirrors"
                isAllCaps = false
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#090E17"))
                background = horizontalGradient("#E01634", "#B5172F", dp(12))
                setLeadingIcon(this, KestrelIcons.Brand.BOLT_SPEED, "#090E17", 14, 6)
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
                background = roundedRect("#0F1725", dp(13), if (isMag) "#38C2CBD7" else "#24FFFFFF")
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
            val linkHex = if (isMag) "#DADFE6" else "#DADFE6"
            card.addView(TextView(this).apply {
                text = (if (isMag) "MAGNET · " else "FILE · ") +
                    (label.ifBlank { StandaloneEngine.guessTitleFromUrl(url) })
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.parseColor(linkHex))
                setLeadingIcon(
                    this,
                    if (isMag) KestrelIcons.Brand.TORRENT_MAGNET else KestrelIcons.Brand.APK_PACKAGE,
                    linkHex,
                    14,
                    6
                )
            })
            card.addView(TextView(this).apply {
                text = url
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setTextColor(Color.parseColor("#7A8EA6"))
                setPadding(0, dp(2), 0, 0)
            })
            root.addView(card)
        }

        attachScrollableSheet(sheet, root)
        sheet.show()
    }

    // =========================================================================
    // Sovereign Command Studio Tab (All Tools Organized: Torrents, Media, Browser,
    // Account Vault, Engine Maintenance, Storage & About Us)
    // =========================================================================

    private fun buildStudioHubPanel(): ScrollView {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            visibility = View.GONE
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(4), dp(15), dp(28))
        }

        // Studio Hero Crest Card
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#152134", "#0C131F", dp(22), KestrelIcons.STROKE_GOLD)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
        }
        hero.addView(TextView(this).apply {
            text = "Kestrel Command Studio"
            textSize = 11.5f
            typeface = KestrelIcons.calligraphicSerifItalic
            setTextColor(Color.parseColor(KestrelIcons.GOLD_PRIMARY))
            setLeadingIcon(this, KestrelIcons.Brand.SPARKLE, KestrelIcons.GOLD_PRIMARY, 13, 6)
        })
        hero.addView(TextView(this).apply {
            text = "All Download, Torrent, Browser & System Tools"
            KestrelIcons.applyCalligraphicHeading(this, 19f, KestrelIcons.GOLD_BRIGHT)
            setPadding(0, dp(3), 0, dp(4))
        })
        hero.addView(TextView(this).apply {
            val connectedCount = StandaloneEngine.getDetailedAccountStatuses(this@MainActivity).count { it.connected }
            text = "Active Queue: ${tasks.count { it.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING) }}  ·  " +
                "Torrents: ${tasks.count { it.kind == TaskKind.TORRENT }}  ·  " +
                "Connected Accounts: $connectedCount/7"
            textSize = 11.5f
            setTextColor(Color.parseColor("#BBC5D1"))
        })
        col.addView(hero)

        fun buildStudioCategoryCard(
            brand: KestrelIcons.Brand,
            title: String,
            subtitle: String,
            actions: List<Triple<KestrelIcons.Brand, String, () -> Unit>>
        ): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = gradientCard("#111B2C", "#0B111B", dp(19), "#2EA0AEC0")
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(11) }

                val hdr = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                hdr.addView(ImageView(this@MainActivity).apply {
                    setImageDrawable(KestrelIcons.drawable(this@MainActivity, brand, 20, KestrelIcons.GOLD_PRIMARY))
                    layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) }
                })
                val tCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                }
                tCol.addView(TextView(this@MainActivity).apply {
                    text = title
                    KestrelIcons.applyCalligraphicHeading(this, 16f, KestrelIcons.GOLD_BRIGHT)
                })
                tCol.addView(TextView(this@MainActivity).apply {
                    text = subtitle
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#9FADBF"))
                    setPadding(0, dp(2), 0, 0)
                })
                hdr.addView(tCol)
                addView(hdr)

                val grid = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(11), 0, 0)
                }
                actions.chunked(2).forEach { pair ->
                    val r = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(7) }
                    }
                    pair.forEachIndexed { i, (ico, lbl, act) ->
                        val chip = KestrelIcons.createIconChip(
                            this@MainActivity,
                            ico,
                            lbl,
                            textHex = "#DADFE6",
                            bgHex = "#152135",
                            strokeHex = KestrelIcons.STROKE_GOLD,
                            iconSizeDp = 15,
                            onClick = act
                        ).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(12), dp(10), dp(12), dp(10))
                            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                                if (i == 0 && pair.size > 1) marginEnd = dp(7)
                            }
                        }
                        r.addView(chip)
                    }
                    grid.addView(r)
                }
                addView(grid)
            }
        }

        // 0. VPN & Proxy Shield Suite
        col.addView(
            buildStudioCategoryCard(
                KestrelIcons.Brand.VPN_SHIELD,
                "VPN & Proxy Tunnel Shield",
                "Android System VPN integration · WebView ProxyController · Orbot Tor SOCKS5 · Kill-Switch Guard",
                listOf(
                    Triple(KestrelIcons.Brand.VPN_SHIELD, "VPN & Tunnel Hub") {
                        showVpnHubSheet()
                    },
                    Triple(KestrelIcons.Brand.SETTINGS, "Android VPN Settings") {
                        VpnProxyManager.openSystemVpnSettings(this)
                    },
                    Triple(KestrelIcons.Brand.TABS_STACK, "Browser Tabs (${browserTabs.size})") {
                        showBrowserTabsSheet()
                    },
                    Triple(KestrelIcons.Brand.PLUS_NEW, "New Private Tab") {
                        switchTab(Tab.BROWSER)
                        createNewBrowserTab(initialUrl = null, incognito = true, switchToIt = true)
                    }
                )
            )
        )

        // 1. Dedicated BitTorrent, Magnet & Multi-Mirror Suite
        col.addView(
            buildStudioCategoryCard(
                KestrelIcons.Brand.TORRENT_MAGNET,
                "BitTorrent, Magnet & DHT Suite",
                "Standalone Aria2c BitTorrent engine · 25 DHT trackers · WebSeed HTTP mirrors",
                listOf(
                    Triple(KestrelIcons.Brand.TORRENT_MAGNET, "Open .Torrent File") {
                        pickTorrentLauncher.launch("*/*")
                    },
                    Triple(KestrelIcons.Brand.SPARKLE, "Paste Magnet / Hash") {
                        val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val txt = clip.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
                        val norm = StandaloneEngine.normalizeMagnetOrUrl(txt)
                        if (norm.startsWith("magnet:?", true)) {
                            showDownloadConfirmSheet(norm)
                        } else {
                            switchTab(Tab.DOWNLOADS)
                            urlInput.requestFocus()
                            Toast.makeText(this, "Paste any magnet:? URI or 40-char InfoHash above", Toast.LENGTH_SHORT).show()
                        }
                    },
                    Triple(KestrelIcons.Brand.ARCHIVE, "Browse Legal Torrents") {
                        switchTab(Tab.BROWSER)
                        navigateBrowserTo("https://legittorrents.info")
                    },
                    Triple(KestrelIcons.Brand.SETTINGS, "DHT & Seed Settings") {
                        showRichSettingsSheet()
                    }
                )
            )
        )

        // 2. 8K Media, Batch & Stream Extraction Tools
        col.addView(
            buildStudioCategoryCard(
                KestrelIcons.Brand.YOUTUBE,
                "8K Media, Audio & Batch Grabber",
                "yt-dlp + FFmpeg · 1,800+ sites · SponsorBlock · Subtitles · Chapters · FLAC/WAV",
                listOf(
                    Triple(KestrelIcons.Brand.DOWNLOAD, "New URL Download") {
                        val raw = urlInput.text.toString().trim()
                        if (raw.isNotEmpty()) {
                            showDownloadConfirmSheet(StandaloneEngine.normalizeMagnetOrUrl(raw))
                        } else {
                            switchTab(Tab.DOWNLOADS)
                            urlInput.requestFocus()
                        }
                    },
                    Triple(KestrelIcons.Brand.BATCH_LAYERS, "Batch Link Grabber") {
                        showBatchDownloadSheet()
                    },
                    Triple(KestrelIcons.Brand.YOUTUBE, "Open YouTube") {
                        switchTab(Tab.BROWSER)
                        navigateBrowserTo("https://m.youtube.com")
                    },
                    Triple(KestrelIcons.Brand.GITHUB, "Open GitHub Releases") {
                        switchTab(Tab.BROWSER)
                        navigateBrowserTo("https://github.com/explore")
                    }
                )
            )
        )

        // 3. Sovereign Browser, Bookmarks, History & Unified Account Vault
        col.addView(
            buildStudioCategoryCard(
                KestrelIcons.Brand.ACCOUNT_SHIELD,
                "Account Vault & Browser Hub",
                "One-time sign-in synced across Kestrel Browser, yt-dlp & Aria2c · AdShield+",
                listOf(
                    Triple(KestrelIcons.Brand.ACCOUNT_SHIELD, "Account Sign-In Vault") {
                        showSocialAccountsSheet()
                    },
                    Triple(KestrelIcons.Brand.BOOKMARK, "Saved Bookmarks") {
                        showBrowserHubSheet(initialTab = 0)
                    },
                    Triple(KestrelIcons.Brand.HISTORY, "Browsing History") {
                        showBrowserHubSheet(initialTab = 1)
                    },
                    Triple(KestrelIcons.Brand.FOLDER, "Import cookies.txt") {
                        pickCookiesLauncher.launch("*/*")
                    }
                )
            )
        )

        // 4. Engine Maintenance, Background Service, PC/LAN & About Us
        col.addView(
            buildStudioCategoryCard(
                KestrelIcons.Brand.SETTINGS,
                "System, Updates & About Kestrel",
                "Nightly extractor updates · SHA-256 file vault · PC/LAN remote · Developer contacts",
                listOf(
                    Triple(KestrelIcons.Brand.REFRESH, "Update yt-dlp Nightly") {
                        Toast.makeText(this, "Updating yt-dlp to latest Nightly…", Toast.LENGTH_SHORT).show()
                        uiScope.launch {
                            val msg = runCatching { StandaloneEngine.updateExtractor(this@MainActivity, nightly = true) }
                                .getOrElse { "Update error: ${it.message}" }
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        }
                    },
                    Triple(KestrelIcons.Brand.DOWNLOAD_IMPORT, "Check APK Update") {
                        handleCheckForKestrelUpdate()
                    },
                    Triple(KestrelIcons.Brand.SETTINGS, "All App Settings") {
                        showRichSettingsSheet()
                    },
                    Triple(KestrelIcons.Brand.ABOUT_INFO, "About Us & Contacts") {
                        showAboutUsSheet()
                    }
                )
            )
        )

        // 5. v4.0 Sovereign Power Suite: FFmpeg Studio, Wi-Fi File Drop, Private Vault, Watchlist & Backup
        col.addView(
            buildStudioCategoryCard(
                KestrelIcons.Brand.SPARKLE,
                "Sovereign v4.0 Power Modules",
                "Wi-Fi Instant File Drop · Biometric/PIN Vault · Watchlist Sync · Userscripts · Full Backup",
                listOf(
                    Triple(KestrelIcons.Brand.WIFI_SIGNAL, "Wi-Fi File Drop") {
                        showWifiFileDropSheet()
                    },
                    Triple(KestrelIcons.Brand.FINGERPRINT_VAULT, "Private PIN Vault") {
                        showPrivateVaultSheet()
                    },
                    Triple(KestrelIcons.Brand.RSS_WATCHLIST, "Watchlist Sync") {
                        showWatchlistSyncSheet()
                    },
                    Triple(KestrelIcons.Brand.BACKUP_VAULT, "Backup & Restore") {
                        showBackupAndRestoreSheet()
                    },
                    Triple(KestrelIcons.Brand.CODE_SCRIPT, "Browser Userscripts") {
                        showUserscriptsAndSiteShieldSheet()
                    },
                    Triple(KestrelIcons.Brand.SCISSORS_TRIM, "FFmpeg Saved Files") {
                        switchTab(Tab.FILES)
                        Toast.makeText(this, "Tap 'Studio' on any saved video or audio file to convert, shrink, or trim!", Toast.LENGTH_SHORT).show()
                    }
                )
            )
        )

        scroll.addView(col)
        return scroll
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
            background = gradientCard("#121C2C", "#0B121D", dp(22), "#33BE273D")
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }

        card.addView(TextView(this).apply {
            text = "Kestrel PC / LAN Remote Server"
            textSize = 18f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#DADFE6"))
            setLeadingIcon(this, KestrelIcons.Brand.PC_LAN, KestrelIcons.GOLD_BRIGHT, 18, 7)
        })
        card.addView(TextView(this).apply {
            text = "Control Kestrel running on your Windows / macOS / Linux PC over Wi-Fi LAN, or run locally via Termux."
            textSize = 12f
            setTextColor(Color.parseColor("#899BB1"))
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
            Triple(KestrelIcons.Brand.HOME, "Local (127.0.0.1:8777)", "http://127.0.0.1:8777"),
            Triple(KestrelIcons.Brand.WIFI_SIGNAL, "192.168.1.x:8777", "http://192.168.1.100:8777"),
            Triple(KestrelIcons.Brand.WIFI_SIGNAL, "192.168.0.x:8777", "http://192.168.0.100:8777"),
            Triple(KestrelIcons.Brand.WIFI_SIGNAL, "Hotspot (192.168.43.x)", "http://192.168.43.1:8777")
        ).forEach { (presetBrand, lbl, presetUrl) ->
            presetsRow.addView(
                TextView(this).apply {
                    text = lbl
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#BE273D"))
                    background = roundedRect("#101A29", dp(999), "#33BE273D")
                    setPadding(dp(11), dp(6), dp(11), dp(6))
                    setLeadingIcon(this, presetBrand, "#BE273D", 12, 5)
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
            setTextColor(Color.parseColor("#9FADBF"))
            background = roundedRect("#0A1019", dp(12), "#1FFFFFFF")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        card.addView(pcStatusTv)

        val actRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val testBtn = Button(this).apply {
            text = "Test Ping"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#AAB7C7"))
            background = roundedRect("#131F31", dp(13), "#4DAAB7C7")
            setLeadingIcon(this, KestrelIcons.Brand.SEARCH, "#AAB7C7", 14, 5)
            setOnClickListener {
                val raw = normalizeServerUrl(pcServerInput.text.toString())
                pcServerInput.setText(raw)
                saveServerUrl(raw)
                pcStatusTv.text = "Pinging $raw/api/health …"
                pcStatusTv.setTextColor(Color.parseColor("#FFD580"))
                setLeadingIcon(pcStatusTv, KestrelIcons.Brand.CLOCK_WAIT, "#FFD580", 14, 6)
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
                        pcStatusTv.text = "Online (${res.second} ms) · yt-dlp $ver\nPC Folder: $dir"
                        pcStatusTv.setTextColor(Color.parseColor("#E01634"))
                        setLeadingIcon(pcStatusTv, KestrelIcons.Brand.CHECK_VERIFIED, "#E01634", 14, 6)
                    } else {
                        pcStatusTv.text = "Could not reach $raw — verify Kestrel is running on PC with --remote"
                        pcStatusTv.setTextColor(Color.parseColor("#E30E2E"))
                        setLeadingIcon(pcStatusTv, KestrelIcons.Brand.CANCEL_STOP, "#E30E2E", 14, 6)
                    }
                }
            }
        }
        val connectBtn = Button(this).apply {
            text = "Connect & Open Full-Screen"
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#090E17"))
            background = horizontalGradient("#E01634", "#B5172F", dp(13))
            setLeadingIcon(this, KestrelIcons.Brand.PLAY_RESUME, "#090E17", 14, 6)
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
            background = roundedRect("#0E1623", dp(18), "#1FFFFFFF")
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        guideCard.addView(TextView(this).apply {
            text = "How to Start Kestrel LAN Server on Your PC"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#DADFE6"))
            setLeadingIcon(this, KestrelIcons.Brand.BOLT_SPEED, KestrelIcons.GOLD_PRIMARY, 14, 6)
        })
        val cmdStr = "kestrel --host 0.0.0.0 --port 8777 --remote"
        guideCard.addView(TextView(this).apply {
            text = "1. On your PC (same Wi-Fi), run:\n   $cmdStr\n2. Enter http://<YOUR-PC-IP>:8777 above and tap Connect!\n(Tap this box to copy the command)"
            textSize = 11.5f
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(Color.parseColor("#BE273D"))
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
            setBackgroundColor(Color.parseColor("#06090F"))
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#06090F"))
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
            text = "PC Settings"
            isAllCaps = false
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#DADFE6"))
            background = roundedRect("#141F32", dp(999), "#38FFFFFF")
            setPadding(dp(13), dp(6), dp(13), dp(6))
            setLeadingIcon(this, KestrelIcons.Brand.ARROW_BACK, "#DADFE6", 13, 5)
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
            setTextColor(Color.parseColor("#090E17"))
            background = horizontalGradient("#E01634", "#B5172F", dp(999))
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
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor(KestrelIcons.GOLD_BRIGHT))
            setPadding(0, 0, 0, dp(6))
        }
    }

    private fun styledInput(initial: String, hintText: String): EditText {
        return EditText(this).apply {
            setText(initial)
            hint = hintText
            setHintTextColor(Color.parseColor("#607690"))
            setTextColor(Color.parseColor("#DADFE6"))
            textSize = 13.5f
            background = roundedRect("#070B11", dp(13), "#2EA0AEC0")
            setPadding(dp(13), dp(11), dp(13), dp(11))
        }
    }

    private fun setLeadingIcon(
        tv: TextView,
        brand: KestrelIcons.Brand?,
        hexColor: String,
        sizeDp: Int = 13,
        padDp: Int = 5
    ) {
        if (brand == null) {
            tv.setCompoundDrawablesWithIntrinsicBounds(null, null, null, null)
            return
        }
        val d = KestrelIcons.drawable(this, brand, sizeDp, hexColor)
        tv.compoundDrawablePadding = dp(padDp)
        tv.setCompoundDrawablesWithIntrinsicBounds(d, null, null, null)
    }

    private fun createChoiceChip(
        label: String,
        brand: KestrelIcons.Brand? = null,
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            if (brand != null) {
                setLeadingIcon(this, brand, KestrelIcons.GOLD_BRIGHT, 14, 5)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun styleChoiceChip(view: TextView, selected: Boolean) {
        if (selected) {
            view.setTextColor(Color.parseColor(KestrelIcons.GOLD_BRIGHT))
            view.background = roundedRect("#29A0AEC0", dp(12), KestrelIcons.GOLD_PRIMARY)
        } else {
            view.setTextColor(Color.parseColor("#AAB7C6"))
            view.background = roundedRect("#101A29", dp(12), "#22FFFFFF")
        }
    }

    private fun smallActionBtn(
        label: String,
        hexColor: String,
        brand: KestrelIcons.Brand? = null,
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(hexColor))
            background = roundedRect("#142033", dp(10), "#28A0AEC0")
            setPadding(dp(11), dp(7), dp(11), dp(7))
            if (brand != null) {
                if (label.isEmpty()) {
                    setCompoundDrawablesWithIntrinsicBounds(
                        KestrelIcons.drawable(this@MainActivity, brand, 14, hexColor),
                        null, null, null
                    )
                    compoundDrawablePadding = 0
                } else {
                    setLeadingIcon(this, brand, hexColor, 13, 5)
                }
            }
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

        if (sumSpeed > 0L) {
            liveMeterSpeedTv.text = "${StandaloneEngine.formatBytes(sumSpeed)}/s  ·  $pctPart"
            setLeadingIcon(liveMeterSpeedTv, KestrelIcons.Brand.DOWNLOAD, KestrelIcons.GOLD_BRIGHT, 14, 5)
        } else if (active.any { it.state == DownloadState.MERGING }) {
            liveMeterSpeedTv.text = "Merging FFmpeg…  ·  99.5%"
            setLeadingIcon(liveMeterSpeedTv, KestrelIcons.Brand.BOLT_SPEED, KestrelIcons.GOLD_BRIGHT, 14, 5)
        } else {
            liveMeterSpeedTv.text = "Connecting…  ·  $pctPart"
            setLeadingIcon(liveMeterSpeedTv, KestrelIcons.Brand.DOWNLOAD, KestrelIcons.GOLD_BRIGHT, 14, 5)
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
        clipboardBannerUrlTv.text = "Copied link: $found"
        setLeadingIcon(clipboardBannerUrlTv, KestrelIcons.Brand.LINK_CHAIN, "#D1D8E1", 14, 6)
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

    // =========================================================================
    // Kestrel v4.0 Sovereign Power Suite UI Sheets & Interactive Controllers
    // =========================================================================

    private fun computeScheduledEpochMs(mode: String): Long {
        val now = System.currentTimeMillis()
        return when (mode) {
            "1H" -> now + 3_600_000L
            "NIGHT_1AM" -> {
                val cal = java.util.Calendar.getInstance().apply {
                    timeInMillis = now
                    set(java.util.Calendar.HOUR_OF_DAY, 1)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    if (timeInMillis <= now) add(java.util.Calendar.DAY_OF_YEAR, 1)
                }
                cal.timeInMillis
            }
            else -> 0L
        }
    }

    /**
     * Selective Torrent File-Tree Picker Sheet (`aria2c --show-files=true` -> `--select-file=...`).
     */
    private fun showTorrentFilePickerDialog(
        entries: List<StandaloneEngine.TorrentEntryItem>,
        initialSelection: String?,
        onChosen: (String?) -> Unit
    ) {
        val sheet = BottomSheetDialog(this)
        val stickyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        stickyHeader.addView(TextView(this).apply {
            text = "Select Torrent Files (${entries.size} files)"
            KestrelIcons.applyCalligraphicHeading(this, 18f, KestrelIcons.GOLD_BRIGHT)
            setLeadingIcon(this, KestrelIcons.Brand.TORRENT_MAGNET, KestrelIcons.GOLD_BRIGHT, 18, 7)
        })
        val selectedSet = if (initialSelection.isNullOrBlank()) {
            entries.map { it.index }.toMutableSet()
        } else {
            val previous = initialSelection.split(",").mapNotNull { it.toIntOrNull() }.toSet()
            entries.map { it.index }.filter { it in previous }.toMutableSet()
        }
        val listCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(18))
        }
        val rowChecks = mutableMapOf<Int, TextView>()
        fun syncChecks() {
            rowChecks.forEach { (idx, tv) ->
                val on = idx in selectedSet
                tv.setTextColor(Color.parseColor(if (on) "#DA1E3A" else "#7A8EA6"))
                setLeadingIcon(
                    tv,
                    if (on) KestrelIcons.Brand.CHECK_VERIFIED else KestrelIcons.Brand.PLUS_NEW,
                    if (on) "#DA1E3A" else "#7A8EA6",
                    14,
                    6
                )
            }
        }
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        quickRow.addView(smallActionBtn("Select All", "#E01634", KestrelIcons.Brand.CHECK_VERIFIED) {
            selectedSet.addAll(entries.map { it.index })
            syncChecks()
        })
        quickRow.addView(smallActionBtn("Deselect All", "#E30E2E", KestrelIcons.Brand.CANCEL_STOP) {
            selectedSet.clear()
            syncChecks()
        })
        stickyHeader.addView(quickRow)
        stickyHeader.addView(TextView(this).apply {
            text = "Unselected files are skipped, not deleted. Shared pieces may require some extra data."
            textSize = 11f
            setTextColor(Color.parseColor("#AAB8C9"))
            setPadding(0, dp(6), 0, 0)
        })

        entries.forEach { item ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedRect("#101A29", dp(12), "#22FFFFFF")
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }
                setOnClickListener {
                    if (item.index in selectedSet) selectedSet.remove(item.index) else selectedSet.add(item.index)
                    syncChecks()
                }
            }
            val tv = TextView(this).apply {
                text = "#${item.index} · ${item.path}"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
            }
            rowChecks[item.index] = tv
            card.addView(tv)
            if (item.sizeText.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = item.sizeText
                    textSize = 11f
                    setTextColor(Color.parseColor("#BE273D"))
                    setPadding(dp(20), dp(2), 0, 0)
                })
            }
            listCol.addView(card)
        }
        syncChecks()

        val stickyFooter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(18))
        }
        stickyFooter.addView(Button(this).apply {
            text = "Confirm Selected Torrent Files"
            isAllCaps = false
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(14))
            setOnClickListener {
                if (selectedSet.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Select at least one file", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                onChosen(if (selectedSet.size == entries.size) null else selectedSet.sorted().joinToString(","))
                sheet.dismiss()
            }
        })
        attachScrollableSheet(sheet, listCol, stickyHeader = stickyHeader, stickyFooter = stickyFooter)
        sheet.show()
    }

    /**
     * Built-in Offline FFmpeg Studio Sheet for Saved Files:
     * Convert to MP3/M4A/FLAC/WAV, Compress Video for WhatsApp/Chat, Trim Clip, or Export Animated GIF!
     */
    private fun showFfmpegMediaStudioSheet(sourceFile: File) {
        if (!sourceFile.exists()) return
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "Kestrel FFmpeg Media Studio"
            KestrelIcons.applyCalligraphicHeading(this, 18.5f, KestrelIcons.GOLD_BRIGHT)
            setLeadingIcon(this, KestrelIcons.Brand.SCISSORS_TRIM, KestrelIcons.GOLD_BRIGHT, 18, 7)
        })
        root.addView(TextView(this).apply {
            text = "${sourceFile.name} (${StandaloneEngine.formatBytes(sourceFile.length())})"
            textSize = 12f
            setTextColor(Color.parseColor("#BE273D"))
            setPadding(0, dp(4), 0, dp(12))
        })

        root.addView(fieldLabel("Optional Trim Timestamps (Leave blank for full file)"))
        val trimRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
        }
        val startEdit = styledInput("", "Start (e.g. 00:10)").apply { setSingleLine(true) }
        val endEdit = styledInput("", "End (e.g. 00:25)").apply { setSingleLine(true) }
        trimRow.addView(startEdit, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        trimRow.addView(endEdit, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(trimRow)

        val statusTv = TextView(this).apply {
            text = "Tap any offline FFmpeg studio action below — zero re-downloading required."
            textSize = 12f
            setTextColor(Color.parseColor("#AEBAC9"))
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(statusTv)

        fun triggerTransform(mode: String) {
            statusTv.setTextColor(Color.parseColor(KestrelIcons.GOLD_BRIGHT))
            statusTv.text = "Starting embedded FFmpeg engine…"
            uiScope.launch {
                val (ok, outFile) = StandaloneEngine.runLocalFfmpegTransform(
                    context = this@MainActivity,
                    sourceFile = sourceFile,
                    mode = mode,
                    startSecText = startEdit.text.toString(),
                    endSecText = endEdit.text.toString()
                ) { st -> runOnUiThread { statusTv.text = st } }
                if (ok && outFile != null) {
                    statusTv.setTextColor(Color.parseColor("#DA1E3A"))
                    statusTv.text = "Saved: ${outFile.name} (${StandaloneEngine.formatBytes(outFile.length())})"
                    Toast.makeText(this@MainActivity, "Created ${outFile.name}!", Toast.LENGTH_LONG).show()
                    renderSavedFiles()
                } else {
                    statusTv.setTextColor(Color.parseColor("#E30E2E"))
                    statusTv.text = "FFmpeg transform failed — check start/end timestamp format."
                }
            }
        }

        val presets = listOf(
            Triple("mp3", "Extract 320kbps MP3 Audio", KestrelIcons.Brand.AUDIO_WAVE),
            Triple("m4a", "Extract AAC M4A Audio", KestrelIcons.Brand.AUDIO_WAVE),
            Triple("flac", "Convert to Lossless FLAC", KestrelIcons.Brand.AUDIO_WAVE),
            Triple("wav", "Convert to Studio WAV", KestrelIcons.Brand.AUDIO_WAVE),
            Triple("compress_720p", "Compress Video (720p Compact MP4)", KestrelIcons.Brand.COMPRESS_SHRINK),
            Triple("compress_480p", "WhatsApp / Chat Size Shrinker (480p)", KestrelIcons.Brand.COMPRESS_SHRINK),
            Triple("trim_clip", "Lossless Fast Cut / Trim Clip", KestrelIcons.Brand.SCISSORS_TRIM),
            Triple("gif_clip", "Convert Segment to Animated GIF", KestrelIcons.Brand.IMAGE_PIC)
        )
        presets.forEach { (mode, label, ico) ->
            root.addView(Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#DADFE6"))
                background = roundedRect("#131F31", dp(12), KestrelIcons.STROKE_GOLD)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setLeadingIcon(this, ico, KestrelIcons.GOLD_BRIGHT, 15, 7)
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(7) }
                setOnClickListener { triggerTransform(mode) }
            })
        }

        attachScrollableSheet(sheet, root)
        sheet.show()
    }

    /**
     * Built-in Mini Video & Background Audio Player Sheet for Saved Files (with PiP & Background Play!).
     */
    private fun showBuiltInMediaPlayerSheet(file: File, isVideo: Boolean) {
        if (!file.exists()) return
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(24))
        }
        root.addView(TextView(this).apply {
            text = file.name
            textSize = 15.5f
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#D1D8E1"))
            setLeadingIcon(this, if (isVideo) KestrelIcons.Brand.VIDEO_FILM else KestrelIcons.Brand.HEADPHONES_BG, KestrelIcons.GOLD_BRIGHT, 17, 7)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
        })

        if (isVideo) {
            val videoView = android.widget.VideoView(this).apply {
                setVideoURI(Uri.fromFile(file))
                val mc = android.widget.MediaController(this@MainActivity)
                mc.setAnchorView(this)
                setMediaController(mc)
                setOnPreparedListener { mp ->
                    mp.isLooping = false
                    start()
                }
            }
            val vFrame = FrameLayout(this).apply {
                background = roundedRect("#05080C", dp(14), KestrelIcons.STROKE_GOLD)
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(230)).apply { bottomMargin = dp(12) }
                addView(videoView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            }
            root.addView(vFrame)

            val ctrlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            ctrlRow.addView(smallActionBtn("Play / Pause", "#E01634", KestrelIcons.Brand.PLAY_RESUME) {
                if (videoView.isPlaying) videoView.pause() else videoView.start()
            })
            ctrlRow.addView(smallActionBtn("PiP Float", "#AAB7C7", KestrelIcons.Brand.PIP_WINDOW) {
                enterBrowserVideoPipMode()
            })
            ctrlRow.addView(smallActionBtn("External Player", KestrelIcons.GOLD_BRIGHT, KestrelIcons.Brand.FULLSCREEN) {
                videoView.stopPlayback()
                sheet.dismiss()
                openLocalFile(file)
            })
            root.addView(ctrlRow)
            sheet.setOnDismissListener { runCatching { videoView.stopPlayback() } }
        } else {
            runCatching {
                localAudioPlayer?.release()
                localAudioPlayer = android.media.MediaPlayer().apply {
                    setDataSource(file.absolutePath)
                    prepare()
                    start()
                }
                localAudioTitle = file.name
            }
            val stateTv = TextView(this).apply {
                text = "Playing in Kestrel Background Audio Engine (keeps playing even if you close this sheet!)"
                textSize = 12f
                setTextColor(Color.parseColor("#DA1E3A"))
                setPadding(0, 0, 0, dp(12))
            }
            root.addView(stateTv)
            val ctrlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            ctrlRow.addView(smallActionBtn("Pause / Resume", "#E01634", KestrelIcons.Brand.PAUSE) {
                val mp = localAudioPlayer ?: return@smallActionBtn
                if (mp.isPlaying) {
                    mp.pause()
                    stateTv.text = "Paused: ${file.name}"
                } else {
                    mp.start()
                    stateTv.text = "Playing in background: ${file.name}"
                }
            })
            ctrlRow.addView(smallActionBtn("Stop Audio", "#E30E2E", KestrelIcons.Brand.CANCEL_STOP) {
                runCatching { localAudioPlayer?.stop(); localAudioPlayer?.release() }
                localAudioPlayer = null
                sheet.dismiss()
            })
            ctrlRow.addView(smallActionBtn("Keep Playing & Close", KestrelIcons.GOLD_BRIGHT, KestrelIcons.Brand.HEADPHONES_BG) {
                sheet.dismiss()
            })
            root.addView(ctrlRow)
        }

        attachScrollableSheet(sheet, root)
        sheet.show()
    }

    /**
     * Toggles Browser Background Audio Mode so YouTube / Music / Lectures keep playing when
     * switching tabs or locking the screen.
     */
    private fun toggleBrowserBackgroundAudio() {
        browserBgAudioEnabled = !browserBgAudioEnabled
        if (browserBgAudioEnabled && ::browserWebView.isInitialized) {
            browserWebView.onResume()
            // Prevent page Visibility API from auto-pausing YouTube mobile when screen locks!
            val js = """
                (function(){
                  try {
                    Object.defineProperty(document, 'hidden', { get: function(){ return false; }, configurable: true });
                    Object.defineProperty(document, 'visibilityState', { get: function(){ return 'visible'; }, configurable: true });
                    document.addEventListener('visibilitychange', function(e){ e.stopImmediatePropagation(); }, true);
                  } catch(_){}
                })();
            """.trimIndent()
            browserWebView.evaluateJavascript(js, null)
        }
        Toast.makeText(
            this,
            if (browserBgAudioEnabled) "Background Audio ON · Web audio keeps playing across tabs & lock screen!"
            else "Background Audio OFF",
            Toast.LENGTH_LONG
        ).show()
    }

    /**
     * Enters Android Native Picture-in-Picture (PiP) floating mini-window mode!
     */
    private fun enterBrowserVideoPipMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Toast.makeText(this, "Picture-in-Picture requires Android 8.0+", Toast.LENGTH_SHORT).show()
            return
        }
        if (currentTab == Tab.BROWSER && ::browserWebView.isInitialized) {
            // Maximize active HTML5 <video> inside WebView viewport so PiP frame shows pure video!
            val js = """
                (function(){
                  var v = document.querySelector('video');
                  if (v) {
                    v.style.cssText = 'position:fixed !important;inset:0 !important;width:100vw !important;height:100vh !important;z-index:2147483647 !important;background:#000 !important;object-fit:contain !important;';
                    v.play();
                  }
                })();
            """.trimIndent()
            browserWebView.evaluateJavascript(js, null)
            setBrowserImmersiveMode(true)
        }
        runCatching {
            val params = android.app.PictureInPictureParams.Builder()
                .setAspectRatio(android.util.Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }.onFailure {
            Toast.makeText(this, "PiP unavailable on this device: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: android.content.res.Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (!isInPictureInPictureMode && currentTab == Tab.BROWSER && ::browserWebView.isInitialized) {
            setBrowserImmersiveMode(false)
            browserWebView.evaluateJavascript(
                "(function(){ var v=document.querySelector('video'); if(v){ v.style.cssText=''; } })();",
                null
            )
        }
    }

    /**
     * Webpage Image Gallery Bulk Grabber: Extracts all high-resolution images on the active page
     * and lets the user batch-download selected photos (never saving HTML wrappers!).
     */
    private fun showWebpageImageGallerySheet() {
        if (!::browserWebView.isInitialized || currentBrowserPageUrl.isBlank() ||
            currentBrowserPageUrl.startsWith("https://kestrel.local")
        ) {
            Toast.makeText(this, "Open a webpage first to scan high-res images", Toast.LENGTH_SHORT).show()
            return
        }
        val js = """
            (function(){
              var out = [];
              var seen = {};
              var imgs = document.querySelectorAll('img, [style*="background-image"]');
              for (var i = 0; i < imgs.length; i++) {
                var el = imgs[i];
                var u = el.currentSrc || el.src || el.getAttribute('data-src') || '';
                if (!u && el.style && el.style.backgroundImage) {
                  var m = el.style.backgroundImage.match(/url\(["']?([^"')]+)["']?\)/);
                  if (m) u = m[1];
                }
                if (!u || u.indexOf('data:') === 0 || seen[u]) continue;
                var w = el.naturalWidth || el.clientWidth || 0;
                var h = el.naturalHeight || el.clientHeight || 0;
                if (w > 0 && w < 90 && h > 0 && h < 90) continue;
                seen[u] = 1;
                out.push(u + '|||' + w + 'x' + h);
                if (out.length >= 40) break;
              }
              return JSON.stringify(out);
            })();
        """.trimIndent()

        browserWebView.evaluateJavascript(js) { rawJson ->
            val items = mutableListOf<Pair<String, String>>()
            runCatching {
                val unquoted = org.json.JSONTokener(rawJson).nextValue()?.toString().orEmpty()
                val arr = org.json.JSONArray(unquoted)
                for (i in 0 until arr.length()) {
                    val entry = arr.optString(i)
                    val u = entry.substringBefore("|||")
                    val dim = entry.substringAfter("|||", "")
                    if (u.startsWith("http", true)) items.add(u to dim)
                }
            }
            if (items.isEmpty()) {
                Toast.makeText(this, "No downloadable high-res images detected on this page", Toast.LENGTH_SHORT).show()
                return@evaluateJavascript
            }

            val sheet = BottomSheetDialog(this)
            val stickyHeader = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(14), dp(20), dp(10))
            }
            stickyHeader.addView(TextView(this).apply {
                text = "Image Gallery Grabber (${items.size} Photos)"
                KestrelIcons.applyCalligraphicHeading(this, 18f, KestrelIcons.GOLD_BRIGHT)
                setLeadingIcon(this, KestrelIcons.Brand.IMAGE_PIC, KestrelIcons.GOLD_BRIGHT, 18, 7)
            })
            val selectedUrls = items.map { it.first }.toMutableSet()
            val listCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(6), dp(20), dp(18))
            }
            items.forEachIndexed { idx, (imgUrl, dim) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedRect("#101A29", dp(13), "#24FFFFFF")
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(7) }
                }
                val thumb = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = roundedRect("#070B11", dp(8), KestrelIcons.STROKE_GOLD)
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(10) }
                }
                loadThumbnailInto(imgUrl, thumb, showWhenLoaded = false)
                row.addView(thumb)
                val labelTv = TextView(this).apply {
                    val tail = Uri.parse(imgUrl).lastPathSegment?.take(34).orEmpty().ifBlank { "Image_${idx + 1}" }
                    text = "$tail  ($dim)"
                    textSize = 12f
                    setTextColor(Color.parseColor("#DADFE6"))
                    setLeadingIcon(this, KestrelIcons.Brand.CHECK_VERIFIED, "#DA1E3A", 14, 5)
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                }
                row.setOnClickListener {
                    val on = if (imgUrl in selectedUrls) { selectedUrls.remove(imgUrl); false } else { selectedUrls.add(imgUrl); true }
                    setLeadingIcon(labelTv, if (on) KestrelIcons.Brand.CHECK_VERIFIED else KestrelIcons.Brand.PLUS_NEW, if (on) "#DA1E3A" else "#7A8EA6", 14, 5)
                }
                row.addView(labelTv)
                listCol.addView(row)
            }

            val stickyFooter = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(10), dp(20), dp(18))
            }
            stickyFooter.addView(Button(this).apply {
                text = "Batch Download Selected Images"
                isAllCaps = false
                typeface = KestrelIcons.editorialSerifBold
                setTextColor(Color.parseColor("#FFFFFF"))
                background = horizontalGradient("#A80F2B", "#780B20", dp(14))
                setOnClickListener {
                    if (selectedUrls.isEmpty()) {
                        Toast.makeText(this@MainActivity, "Select at least 1 image", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    val pageRef = currentBrowserPageUrl
                    val dir = getSavedDownloadDir()
                    selectedUrls.forEachIndexed { i, u ->
                        enqueueStandaloneDownload(
                            url = u,
                            title = Uri.parse(u).lastPathSegment?.substringBefore('?')?.takeIf { it.isNotBlank() } ?: "Gallery_Photo_${i + 1}.jpg",
                            kind = TaskKind.DIRECT,
                            quality = "best",
                            audioOnly = false,
                            downloadDir = dir,
                            refererUrl = pageRef,
                            customCookies = CookieManager.getInstance().getCookie(u)
                        )
                    }
                    sheet.dismiss()
                    Toast.makeText(this@MainActivity, "Queued ${selectedUrls.size} high-res images!", Toast.LENGTH_SHORT).show()
                }
            })
            attachScrollableSheet(sheet, listCol, stickyHeader = stickyHeader, stickyFooter = stickyFooter)
            sheet.show()
        }
    }

    /**
     * Userscript / Custom CSS Injector (Tampermonkey-Lite) & Per-Domain Privacy Shield Sheet.
     */
    private fun showUserscriptsAndSiteShieldSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "Userscripts & Per-Site Shield"
            KestrelIcons.applyCalligraphicHeading(this, 18.5f, KestrelIcons.GOLD_BRIGHT)
            setLeadingIcon(this, KestrelIcons.Brand.CODE_SCRIPT, "#DADFE6", 18, 7)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        })

        val curUrl = currentBrowserPageUrl
        val curHost = runCatching { Uri.parse(curUrl).host.orEmpty() }.getOrDefault("")
        if (curHost.isNotBlank() && !curHost.contains("kestrel.local")) {
            root.addView(sectionHeader("CURRENT DOMAIN SHIELD ($curHost)"))
            val jsDisabled = KestrelSuiteModules.isDomainJsDisabled(this, curUrl)
            root.addView(buildSettingsToggleRow(
                "Block JavaScript on $curHost",
                "Strict anti-script mode for paywalled or script-heavy pages on this domain",
                jsDisabled,
                KestrelIcons.Brand.SHIELD
            ) {
                KestrelSuiteModules.toggleDomainJsDisabled(this, curUrl)
                if (::browserWebView.isInitialized) browserWebView.reload()
            })
            root.addView(Button(this).apply {
                text = "Burn All Cookies & Site Data for $curHost"
                isAllCaps = false
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#FA2948"))
                background = roundedRect("#681824", dp(12), "#55E30E2E")
                setLeadingIcon(this, KestrelIcons.Brand.FLAME_BURN, "#E30E2E", 15, 6)
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
                setOnClickListener {
                    sheet.dismiss()
                    burnCurrentSiteDataNow()
                }
            })
        }

        root.addView(sectionHeader("BUILT-IN POWER USERSCRIPTS"))
        KestrelSuiteModules.builtInUserscripts.forEach { sp ->
            val cur = KestrelSuiteModules.isUserscriptEnabled(this, sp.key, sp.defaultOn)
            root.addView(buildSettingsToggleRow(sp.title, sp.subtitle, cur, KestrelIcons.Brand.CODE_SCRIPT) { enabled ->
                KestrelSuiteModules.setUserscriptEnabled(this, sp.key, enabled)
                if (::browserWebView.isInitialized && currentBrowserPageUrl.isNotBlank()) {
                    browserWebView.reload()
                }
            })
        }

        root.addView(fieldLabel("Custom JavaScript Snippet (Runs on every webpage)"))
        val customJsInput = styledInput(
            prefs().getString("uscript_custom_js", "").orEmpty(),
            "// e.g. document.querySelectorAll('.paywall').forEach(e => e.remove());"
        ).apply {
            minLines = 3
            maxLines = 6
        }
        root.addView(customJsInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        root.addView(Button(this).apply {
            text = "Save Custom Userscript & Reload"
            isAllCaps = false
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(14))
            setOnClickListener {
                prefs().edit().putString("uscript_custom_js", customJsInput.text.toString().trim()).apply()
                if (::browserWebView.isInitialized && currentBrowserPageUrl.isNotBlank()) browserWebView.reload()
                sheet.dismiss()
                Toast.makeText(this@MainActivity, "Saved Userscripts!", Toast.LENGTH_SHORT).show()
            }
        })

        attachScrollableSheet(sheet, root)
        sheet.show()
    }

    private fun burnCurrentSiteDataNow() {
        val cur = currentBrowserPageUrl
        if (cur.isBlank() || cur.startsWith("https://kestrel.local")) {
            Toast.makeText(this, "Open a website first to burn its cookies & cache", Toast.LENGTH_SHORT).show()
            return
        }
        val burnedHost = KestrelSuiteModules.burnSiteData(this, cur)
        if (::browserWebView.isInitialized) {
            browserWebView.evaluateJavascript("try{localStorage.clear();sessionStorage.clear();}catch(_){}", null)
            browserWebView.clearCache(true)
            browserWebView.reload()
        }
        Toast.makeText(this, "Attempted to clear cookies and storage for $burnedHost; some site data may remain.", Toast.LENGTH_SHORT).show()
    }

    /**
     * Wi-Fi Instant File Drop Sheet (Phone <-> PC / iPhone / Smart TV local HTTP server + QR badge).
     */
    private fun showWifiFileDropSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(16), dp(20), dp(26))
        }
        root.addView(TextView(this).apply {
            text = "Wi-Fi Instant File Drop"
            KestrelIcons.applyCalligraphicHeading(this, 19f, KestrelIcons.GOLD_BRIGHT)
            setLeadingIcon(this, KestrelIcons.Brand.WIFI_SIGNAL, "#E01634", 19, 7)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }
        })
        val subTv = TextView(this).apply {
            text = "Stream or download your Kestrel Saved Files on any PC, Mac, iPhone, or Smart TV on the same Wi-Fi — zero cables, zero cloud."
            textSize = 12f
            setTextColor(Color.parseColor("#9FADBF"))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        root.addView(subTv)

        val badgeImg = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(170), dp(170)).apply { bottomMargin = dp(12) }
        }
        val urlBoxTv = TextView(this).apply {
            textSize = 15f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#DA1E3A"))
            background = roundedRect("#0E1622", dp(12), KestrelIcons.STROKE_GOLD)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        val toggleBtn = Button(this).apply {
            isAllCaps = false
            textSize = 14f
            typeface = KestrelIcons.editorialSerifBold
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }

        fun refreshDropUi() {
            val running = KestrelSuiteModules.isWifiDropRunning()
            val url = KestrelSuiteModules.getWifiDropUrl()
            badgeImg.visibility = View.GONE // The decorative badge is not a scannable QR code.
            urlBoxTv.text = if (running) "LIVE ON WI-FI:\n$url" else "Server Offline · Tap Start Below\n($url)"
            toggleBtn.text = if (running) "Stop Wi-Fi File Drop Server" else "Start Wi-Fi File Drop Server"
            toggleBtn.setTextColor(Color.parseColor(if (running) "#FA2948" else "#070C13"))
            toggleBtn.background = if (running) roundedRect("#691925", dp(14), "#55E30E2E") else horizontalGradient("#C8D0DA", "#7F92A9", dp(14))
        }

        toggleBtn.setOnClickListener {
            if (KestrelSuiteModules.isWifiDropRunning()) {
                KestrelSuiteModules.stopWifiDropServer()
                Toast.makeText(this, "Stopped Wi-Fi File Drop server", Toast.LENGTH_SHORT).show()
            } else {
                val (ok, res) = KestrelSuiteModules.startWifiDropServer(File(getSavedDownloadDir()))
                Toast.makeText(this, if (ok) "Wi-Fi Drop Live at $res" else res, Toast.LENGTH_LONG).show()
            }
            refreshDropUi()
            if (currentTab == Tab.FILES) renderSavedFiles()
        }
        urlBoxTv.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Kestrel Wi-Fi Drop", KestrelSuiteModules.getWifiDropUrl()))
            Toast.makeText(this, "Copied Wi-Fi Drop URL!", Toast.LENGTH_SHORT).show()
        }
        refreshDropUi()

        root.addView(badgeImg)
        root.addView(urlBoxTv)
        root.addView(toggleBtn)
        attachScrollableSheet(sheet, root)
        sheet.show()
    }

    /**
     * Private PIN / Device-Credential Vault Sheet (`.KestrelVault` with `.nomedia` gallery shield).
     */
    private fun showPrivateVaultSheet() {
        if (!KestrelSuiteModules.hasVaultPin(this)) {
            val setupSheet = BottomSheetDialog(this)
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(18), dp(20), dp(24))
            }
            col.addView(TextView(this).apply {
                text = "Create Private Vault PIN"
                KestrelIcons.applyCalligraphicHeading(this, 18.5f, KestrelIcons.GOLD_BRIGHT)
                setLeadingIcon(this, KestrelIcons.Brand.FINGERPRINT_VAULT, "#DADFE6", 18, 7)
            })
            col.addView(TextView(this).apply {
                text = "Files are hidden from Gallery but are not encrypted; other apps with file access may read them. Do not use for sensitive files."
                textSize = 12f
                setTextColor(Color.parseColor("#9FADBF"))
                setPadding(0, dp(6), 0, dp(12))
            })
            val pinEdit = styledInput("", "Enter 4–8 digit Vault PIN").apply {
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            }
            col.addView(pinEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })
            col.addView(Button(this).apply {
                text = "Lock & Activate Private Vault"
                isAllCaps = false
                typeface = KestrelIcons.editorialSerifBold
                setTextColor(Color.parseColor("#FFFFFF"))
                background = horizontalGradient("#A80F2B", "#780B20", dp(14))
                setOnClickListener {
                    val p = pinEdit.text.toString().trim()
                    if (p.length < 4) {
                        Toast.makeText(this@MainActivity, "Enter at least 4 digits", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    KestrelSuiteModules.setVaultPin(this@MainActivity, p)
                    setupSheet.dismiss()
                    openUnlockedVaultContentsSheet()
                }
            })
            attachScrollableSheet(setupSheet, col)
            setupSheet.show()
            return
        }

        val unlockSheet = BottomSheetDialog(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }
        col.addView(TextView(this).apply {
            text = "Unlock Kestrel Private Vault"
            KestrelIcons.applyCalligraphicHeading(this, 18.5f, KestrelIcons.GOLD_BRIGHT)
            setLeadingIcon(this, KestrelIcons.Brand.FINGERPRINT_VAULT, "#DADFE6", 18, 7)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        })
        val pinEdit = styledInput("", "Enter Vault PIN").apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        col.addView(pinEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })
        col.addView(Button(this).apply {
            text = "Unlock Vault"
            isAllCaps = false
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(14))
            setOnClickListener {
                if (KestrelSuiteModules.verifyVaultPin(this@MainActivity, pinEdit.text.toString())) {
                    unlockSheet.dismiss()
                    openUnlockedVaultContentsSheet()
                } else {
                    Toast.makeText(this@MainActivity, "Incorrect Vault PIN", Toast.LENGTH_SHORT).show()
                }
            }
        })
        attachScrollableSheet(unlockSheet, col)
        unlockSheet.show()
    }

    private fun openUnlockedVaultContentsSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "Private Vault (Unlocked)"
            KestrelIcons.applyCalligraphicHeading(this, 18.5f, KestrelIcons.GOLD_BRIGHT)
            setLeadingIcon(this, KestrelIcons.Brand.LOCK_KEY, "#DA1E3A", 18, 7)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
        })
        val vaultDir = KestrelSuiteModules.vaultDirectory(getSavedDownloadDir())
        val vFiles = vaultDir.listFiles()?.filter { it.isFile && it.name != ".nomedia" }
            ?.sortedByDescending { it.lastModified() }.orEmpty()
        if (vFiles.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "Your Private Vault is empty.\nTap 'Vault' on any file in the Saved Files tab to hide & lock it here!"
                textSize = 12.5f
                setTextColor(Color.parseColor("#9FADBF"))
                setPadding(dp(4), dp(18), dp(4), dp(18))
            })
        } else {
            vFiles.forEach { vf ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedRect("#111B2C", dp(13), KestrelIcons.STROKE_GOLD)
                    setPadding(dp(13), dp(10), dp(13), dp(10))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                }
                row.addView(TextView(this).apply {
                    text = "${vf.name}  ·  ${StandaloneEngine.formatBytes(vf.length())}"
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#DADFE6"))
                })
                val act = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(7), 0, 0)
                }
                act.addView(smallActionBtn("Play / Open", "#E01634", KestrelIcons.Brand.PLAY_RESUME) {
                    val (cat, _) = classifySavedFileCategory(vf)
                    if (cat == "VIDEO" || cat == "AUDIO") showBuiltInMediaPlayerSheet(vf, cat == "VIDEO") else openLocalFile(vf)
                })
                act.addView(smallActionBtn("Restore Public", KestrelIcons.GOLD_BRIGHT, KestrelIcons.Brand.UPLOAD_EXPORT) {
                    KestrelSuiteModules.moveFileOutOfVault(vf, getSavedDownloadDir())
                    sheet.dismiss()
                    if (currentTab == Tab.FILES) renderSavedFiles()
                    openUnlockedVaultContentsSheet()
                })
                act.addView(smallActionBtn("Delete", "#E30E2E", KestrelIcons.Brand.TRASH_DELETE) {
                    vf.delete()
                    sheet.dismiss()
                    openUnlockedVaultContentsSheet()
                })
                row.addView(act)
                root.addView(row)
            }
        }
        attachScrollableSheet(sheet, root)
        sheet.show()
    }

    /**
     * Auto-Grabber Watchlist / Channel & Playlist Sync Sheet.
     */
    private fun showWatchlistSyncSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "Channel & Playlist Watchlist"
            KestrelIcons.applyCalligraphicHeading(this, 18.5f, KestrelIcons.GOLD_BRIGHT)
            setLeadingIcon(this, KestrelIcons.Brand.RSS_WATCHLIST, "#FFD580", 18, 7)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        })
        val nameIn = styledInput("", "Label (e.g. Marques Brownlee / Lectures)").apply { setSingleLine(true) }
        val urlIn = styledInput(
            currentBrowserPageUrl.takeIf { it.startsWith("http") }.orEmpty(),
            "https://www.youtube.com/@channel/videos  or  playlist URL"
        ).apply { setSingleLine(true) }
        root.addView(nameIn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        root.addView(urlIn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })

        val feedsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun renderWatchlistRows() {
            feedsBox.removeAllViews()
            val feeds = KestrelSuiteModules.getWatchlistFeeds(this)
            if (feeds.isEmpty()) {
                feedsBox.addView(TextView(this).apply {
                    text = "Add any YouTube channel, playlist, or media feed above to check new uploads in 1 tap."
                    textSize = 12f
                    setTextColor(Color.parseColor("#91A1B5"))
                    setPadding(0, dp(6), 0, dp(10))
                })
            } else {
                feeds.forEach { (nm, fUrl) ->
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = roundedRect("#111B2A", dp(12), "#24FFFFFF")
                        setPadding(dp(12), dp(9), dp(10), dp(9))
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }
                    }
                    card.addView(TextView(this).apply {
                        text = nm
                        textSize = 13f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.parseColor("#DADFE6"))
                        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    })
                    card.addView(smallActionBtn("Check Latest", "#E01634", KestrelIcons.Brand.REFRESH) {
                        resultsBox.removeAllViews()
                        resultsBox.addView(TextView(this@MainActivity).apply {
                            text = "Checking latest uploads from $nm…"
                            textSize = 12f
                            setTextColor(Color.parseColor(KestrelIcons.GOLD_BRIGHT))
                            setPadding(0, dp(8), 0, dp(8))
                        })
                        uiScope.launch {
                            val items = StandaloneEngine.fetchWatchlistLatestItems(this@MainActivity, fUrl, limit = 10)
                            resultsBox.removeAllViews()
                            if (items.isEmpty()) {
                                resultsBox.addView(TextView(this@MainActivity).apply {
                                    text = "No playlist/channel items returned — verify URL."
                                    setTextColor(Color.parseColor("#E30E2E"))
                                })
                            } else {
                                items.forEach { itItem ->
                                    val r = LinearLayout(this@MainActivity).apply {
                                        orientation = LinearLayout.HORIZONTAL
                                        gravity = Gravity.CENTER_VERTICAL
                                        background = roundedRect("#0E1622", dp(11), KestrelIcons.STROKE_GOLD)
                                        setPadding(dp(11), dp(8), dp(10), dp(8))
                                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }
                                    }
                                    r.addView(TextView(this@MainActivity).apply {
                                        text = itItem.title
                                        textSize = 12f
                                        maxLines = 2
                                        setTextColor(Color.parseColor("#DADFE6"))
                                        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
                                    })
                                    r.addView(smallActionBtn("Grab", KestrelIcons.GOLD_BRIGHT, KestrelIcons.Brand.DOWNLOAD) {
                                        sheet.dismiss()
                                        showDownloadConfirmSheet(itItem.videoUrl, suggestedTitle = itItem.title)
                                    })
                                    resultsBox.addView(r)
                                }
                            }
                        }
                    })
                    card.addView(smallActionBtn("", "#E30E2E", KestrelIcons.Brand.TRASH_DELETE) {
                        KestrelSuiteModules.removeWatchlistFeed(this@MainActivity, fUrl)
                        renderWatchlistRows()
                    })
                    feedsBox.addView(card)
                }
            }
        }

        root.addView(Button(this).apply {
            text = "Save Channel / Playlist to Watchlist"
            isAllCaps = false
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(13))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
            setOnClickListener {
                val u = urlIn.text.toString().trim()
                if (!u.startsWith("http", true)) {
                    Toast.makeText(this@MainActivity, "Enter a valid http/https channel or playlist URL", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                KestrelSuiteModules.addWatchlistFeed(
                    this@MainActivity,
                    nameIn.text.toString().trim().ifBlank { StandaloneEngine.guessTitleFromUrl(u) },
                    u
                )
                nameIn.setText("")
                renderWatchlistRows()
            }
        })
        renderWatchlistRows()
        root.addView(feedsBox)
        root.addView(resultsBox)

        attachScrollableSheet(sheet, root)
        sheet.show()
    }

    /**
     * Full Kestrel Backup & Restore Sheet (`.kestrel.json` portable archive).
     */
    private fun showBackupAndRestoreSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(26))
        }
        root.addView(TextView(this).apply {
            text = "Full Kestrel Backup & Restore"
            KestrelIcons.applyCalligraphicHeading(this, 18.5f, KestrelIcons.GOLD_BRIGHT)
            setLeadingIcon(this, KestrelIcons.Brand.BACKUP_VAULT, KestrelIcons.GOLD_BRIGHT, 18, 7)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
        })
        root.addView(TextView(this).apply {
            text = "Backup is unencrypted and may contain login cookies. Store and share it carefully. Some data may not be included."
            textSize = 12f
            setTextColor(Color.parseColor("#9FADBF"))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) }
        })

        root.addView(Button(this).apply {
            text = "Export Full Backup to Kestrel Folder"
            isAllCaps = false
            typeface = KestrelIcons.editorialSerifBold
            setTextColor(Color.parseColor("#FFFFFF"))
            background = horizontalGradient("#A80F2B", "#780B20", dp(14))
            setLeadingIcon(this, KestrelIcons.Brand.UPLOAD_EXPORT, "#070C13", 16, 7)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
            setOnClickListener {
                val out = KestrelSuiteModules.exportFullBackupToFile(this@MainActivity, File(getSavedDownloadDir()))
                if (out != null) {
                    Toast.makeText(this@MainActivity, "Saved backup: ${out.absolutePath}", Toast.LENGTH_LONG).show()
                    shareLocalFile(out)
                } else {
                    Toast.makeText(this@MainActivity, "Could not write backup file", Toast.LENGTH_SHORT).show()
                }
            }
        })

        root.addView(Button(this).apply {
            text = "Restore from .kestrel.json Backup File"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E01634"))
            background = roundedRect("#0F1827", dp(14), "#40E01634")
            setLeadingIcon(this, KestrelIcons.Brand.DOWNLOAD_IMPORT, "#E01634", 16, 7)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            setOnClickListener {
                sheet.dismiss()
                pickBackupFileLauncher.launch("*/*")
            }
        })

        attachScrollableSheet(sheet, root)
        sheet.show()
    }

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
