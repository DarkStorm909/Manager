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
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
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
import java.io.File
import java.io.FileOutputStream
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
    private lateinit var tabFilesBtn: TextView
    private lateinit var tabRemoteBtn: TextView

    private lateinit var downloadsScroll: ScrollView
    private lateinit var tasksListLayout: LinearLayout
    private lateinit var filesScroll: ScrollView
    private lateinit var filesListLayout: LinearLayout

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingRetryTask: DownloadTask? = null
    private var lastRenderMs: Long = 0L

    private enum class Tab { DOWNLOADS, FILES, REMOTE }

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
            remoteContainer.setPadding(0, sysBars.top, 0, sysBars.bottom)
            insets
        }

        switchTab(Tab.DOWNLOADS)

        // Pre-warm embedded yt-dlp + FFmpeg + Aria2c engine
        uiScope.launch {
            val ok = StandaloneEngine.ensureInitialized(this@MainActivity)
            updateHeaderEngineBadge(ok)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab == Tab.REMOTE && webView.canGoBack()) {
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

    private fun updateHeaderEngineBadge(ok: Boolean = true) {
        val hasIg = StandaloneEngine.hasSavedCookies(this, "instagram")
        engineBadge.text = when {
            !ok -> "Engine warning · Tap ⚙"
            hasIg -> "Media · Direct · Torrent · IG Connected"
            else -> "All-in-One · 8K Media · Direct · Torrent"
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

        val extracted = Regex("""(https?://\S+|magnet:\?\S+)""", RegexOption.IGNORE_CASE)
            .find(raw)?.value ?: raw

        // Now ALL links — including magnet:? torrents, direct files, Instagram, YouTube — run natively on-phone!
        switchTab(Tab.DOWNLOADS)
        urlInput.setText(extracted)
        showDownloadConfirmSheet(extracted)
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
        headerBar.addView(settingsBtn)
        mainCol.addView(headerBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 2. Flagship Glass Hero Composer Card
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientCard("#141B2D", "#0E1320", dp(22), "#2E84E6D0")
            setPadding(dp(16), dp(16), dp(16), dp(15))
        }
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
        capsRow.addView(miniCapBadge("⚡ 16× Direct", "#7CC4F5", "#1A7CC4F5"))
        capsRow.addView(miniCapBadge("🧲 Magnet & .Torrent", "#B49AFF", "#1AB49AFF"))
        heroCard.addView(capsRow)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        urlInput = EditText(this).apply {
            hint = "Paste Video, Direct File, or Magnet link…"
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
                    val found = Regex("""(https?://\S+|magnet:\?\S+)""", RegexOption.IGNORE_CASE)
                        .find(txt)?.value ?: txt
                    urlInput.setText(found)
                    urlInput.setSelection(found.length)
                } else {
                    Toast.makeText(this@MainActivity, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                }
            }
        }

        inputRow.addView(urlInput)
        inputRow.addView(pasteBtn)
        heroCard.addView(inputRow)

        // Primary CTA + .Torrent File Picker Row
        val ctaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }

        val actionBtn = Button(this).apply {
            text = "Download  ·  Quality & Options"
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(14))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val raw = urlInput.text.toString().trim()
                if (raw.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Paste any video, file, or magnet link first", Toast.LENGTH_SHORT).show()
                } else {
                    showDownloadConfirmSheet(raw)
                }
            }
        }

        val torrentBtn = Button(this).apply {
            text = "+ .Torrent"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#D6C6FF"))
            background = roundedRect("#1B1833", dp(14), "#4DB49AFF")
            setPadding(dp(13), dp(12), dp(13), dp(12))
            minWidth = 0
            minimumWidth = 0
            setOnClickListener {
                pickTorrentLauncher.launch("*/*")
            }
        }

        ctaRow.addView(actionBtn)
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
        mainCol.addView(heroCard, heroParams)

        // 3. Segmented Navigation Bar (Queue | Saved Files | PC / LAN)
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
        tabFilesBtn = createNavTab("Saved Files") { switchTab(Tab.FILES) }
        tabRemoteBtn = createNavTab("PC / LAN") { switchTab(Tab.REMOTE) }

        navRow.addView(tabDownloadsBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        navRow.addView(tabFilesBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        navRow.addView(tabRemoteBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        mainCol.addView(navRow, navParams)

        // 4. Content Lists
        val bodyFrame = FrameLayout(this)

        tasksListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(28))
        }
        downloadsScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(tasksListLayout)
        }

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
        downloadsScroll.visibility = if (tab == Tab.DOWNLOADS) View.VISIBLE else View.GONE
        filesScroll.visibility = if (tab == Tab.FILES) View.VISIBLE else View.GONE

        styleNavTab(tabDownloadsBtn, tab == Tab.DOWNLOADS)
        styleNavTab(tabFilesBtn, tab == Tab.FILES)
        styleNavTab(tabRemoteBtn, false)

        if (tab == Tab.FILES) {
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

    private fun showDownloadConfirmSheet(rawUrl: String, localTorrentPath: String? = null) {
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
            text = "Fetching file metadata & resolutions…"
            textSize = 12.5f
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(0, dp(4), 0, dp(12))
        }
        root.addView(headerTitle)
        root.addView(probeStatus)

        // Editable File Name
        root.addView(fieldLabel("Save File Name As"))
        val initialTitle = if (!localTorrentPath.isNullOrBlank()) {
            File(localTorrentPath).nameWithoutExtension
        } else {
            StandaloneEngine.guessTitleFromUrl(rawUrl)
        }
        val nameInput = styledInput(initialTitle, "File name…")
        var userEditedName = false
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
        lateinit var btnVideoMode: TextView
        lateinit var btnAudioMode: TextView
        lateinit var qualitySection: LinearLayout

        fun updateModeUi() {
            styleChoiceChip(btnVideoMode, !isAudioOnly)
            styleChoiceChip(btnAudioMode, isAudioOnly)
            qualitySection.visibility = if (isAudioOnly) View.GONE else View.VISIBLE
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
        var selectedQuality = getSavedDefaultQuality()
        val qualityChipViews = mutableMapOf<String, TextView>()

        fun refreshQualitySelection() {
            qualityChipViews.forEach { (code, view) -> styleChoiceChip(view, code == selectedQuality) }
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
        updateModeUi()
        root.addView(mediaOptionsContainer)

        // Engine switcher pill when user pasted a URL (allows forcing Direct Aria2 vs Media yt-dlp)
        var forceDirectMode = (detectedKind == TaskKind.DIRECT)
        if (detectedKind != TaskKind.TORRENT) {
            val engineToggle = TextView(this).apply {
                text = if (forceDirectMode) {
                    "⚡ Engine: Direct Multi-Connection (${getSavedConnections()}× Aria2c) — tap to switch to Video Extractor"
                } else {
                    "🎬 Engine: Smart Media Extractor (yt-dlp + FFmpeg) — tap to force Direct File Download"
                }
                textSize = 11.5f
                setTextColor(Color.parseColor("#7CC4F5"))
                setPadding(0, dp(4), 0, dp(12))
                setOnClickListener {
                    forceDirectMode = !forceDirectMode
                    detectedKind = if (forceDirectMode) TaskKind.DIRECT else TaskKind.MEDIA
                    mediaOptionsContainer.visibility = if (forceDirectMode) View.GONE else View.VISIBLE
                    this.text = if (forceDirectMode) {
                        "⚡ Engine: Direct Multi-Connection (${getSavedConnections()}× Aria2c) — tap to switch to Video Extractor"
                    } else {
                        "🎬 Engine: Smart Media Extractor (yt-dlp + FFmpeg) — tap to force Direct File Download"
                    }
                }
            }
            root.addView(engineToggle)
        }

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
                val details = buildList {
                    if (!info.uploader.isNullOrBlank()) add(info.uploader)
                    if (info.maxHeight > 0) add("Up to ${info.maxHeight}p")
                    if (info.approxBytes > 0) add("~${StandaloneEngine.formatBytes(info.approxBytes)}")
                    when (info.kind) {
                        TaskKind.TORRENT -> add("BitTorrent / DHT")
                        TaskKind.DIRECT -> add("Direct File")
                        TaskKind.MEDIA -> add("Media Stream")
                    }
                }.joinToString(" · ")
                probeStatus.text = "✓ $details"
            }.onFailure {
                val hint = if (StandaloneEngine.isInstagramUrl(rawUrl) && !StandaloneEngine.hasSavedCookies(this@MainActivity, "instagram")) {
                    "Ready · Tip: tap 🔑 if Instagram asks for login"
                } else {
                    "Ready to download (filename resolves automatically)"
                }
                probeStatus.text = hint
                probeStatus.setTextColor(Color.parseColor("#A7ADC0"))
            }
        }

        sheet.setOnDismissListener { probeJob.cancel() }

        startBtn.setOnClickListener {
            probeJob.cancel()
            val chosenDir = dirInput.text.toString().trim().ifBlank { StandaloneEngine.defaultDownloadDir }
            saveDownloadDir(chosenDir)
            dirHintLabel.text = "📁 $chosenDir"
            val chosenTitle = nameInput.text.toString().trim().ifBlank { initialTitle }
            urlInput.setText("")
            sheet.dismiss()
            enqueueStandaloneDownload(
                url = rawUrl,
                title = chosenTitle,
                kind = detectedKind,
                quality = selectedQuality,
                audioOnly = isAudioOnly && detectedKind == TaskKind.MEDIA,
                downloadDir = chosenDir,
                localTorrentPath = localTorrentPath
            )
        }

        sheet.show()
    }

    private fun enqueueStandaloneDownload(
        url: String,
        title: String,
        kind: TaskKind,
        quality: String,
        audioOnly: Boolean,
        downloadDir: String,
        localTorrentPath: String? = null
    ) {
        val task = DownloadTask(
            url = url,
            title = title,
            kind = kind,
            quality = quality,
            audioOnly = audioOnly,
            playlist = false,
            container = getSavedContainer(),
            connections = getSavedConnections(),
            speedLimit = getSavedSpeedLimit(),
            downloadDir = downloadDir,
            localTorrentPath = localTorrentPath
        )
        tasks.add(0, task)
        switchTab(Tab.DOWNLOADS)
        renderTasks(force = true)

        uiScope.launch {
            StandaloneEngine.runDownload(this@MainActivity, task) {
                val now = System.currentTimeMillis()
                if (now - lastRenderMs >= 250 ||
                    task.state in setOf(DownloadState.COMPLETE, DownloadState.ERROR, DownloadState.CANCELED)
                ) {
                    lastRenderMs = now
                    runOnUiThread { renderTasks(force = true) }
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

        // Section 1: Social Login & Cookies (Fixes Instagram / YouTube Age-Gate / X)
        root.addView(sectionHeader("SOCIAL ACCOUNTS & COOKIES (INSTAGRAM / YOUTUBE / X)"))
        val cookieStatus = StandaloneEngine.hasSavedCookies(this)
        val socialCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect("#101625", dp(15), "#2684E6D0")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) }
        }
        socialCard.addView(TextView(this).apply {
            text = if (cookieStatus) "✓ Social session cookies active (Instagram & age-restricted videos unlocked)"
            else "Sign in once if Instagram or YouTube asks for login / rate-limit verification."
            textSize = 12f
            setTextColor(Color.parseColor(if (cookieStatus) "#84E6D0" else "#B8C1DA"))
            setPadding(0, 0, 0, dp(10))
        })
        val socialBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val loginIgBtn = Button(this).apply {
            text = "Connect Instagram / Social"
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

        root.addView(fieldLabel("Optional PC / LAN Server URL (for PC / LAN tab)"))
        val remoteEdit = styledInput(getSavedServerUrl(), DEFAULT_URL)
        root.addView(remoteEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(20) })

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
     * One-Tap In-App Social Login Dialog (Instagram, YouTube, X/Twitter, TikTok).
     * Logs in inside a private WebView and exports session cookies (including HttpOnly sessionid)
     * directly to Kestrel's yt-dlp cookies.txt — permanently eliminating Instagram rate-limit/login errors!
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun showSocialAccountsSheet(initialSiteUrl: String = "https://www.instagram.com/accounts/login/") {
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
            setPadding(dp(14), dp(38), dp(14), dp(12))
        }

        lateinit var loginWeb: WebView

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Connect Social Account"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F7FF"))
        })
        titleCol.addView(TextView(this).apply {
            text = "Sign in once, then tap 'Save Session' on the right"
            textSize = 11f
            setTextColor(Color.parseColor("#84E6D0"))
        })

        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(Color.parseColor("#A7ADC0"))
            setPadding(dp(10), dp(6), dp(12), dp(6))
            setOnClickListener { dialog.dismiss() }
        }

        val saveCookiesBtn = Button(this).apply {
            text = "Save Session"
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#061C18"))
            background = horizontalGradient("#9AF5E1", "#4DC7E8", dp(11))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                val count = StandaloneEngine.exportWebViewCookiesToFile(this@MainActivity)
                updateHeaderEngineBadge(true)
                Toast.makeText(
                    this@MainActivity,
                    "Saved $count login cookies! Instagram & restricted videos are now unlocked.",
                    Toast.LENGTH_LONG
                ).show()
                dialog.dismiss()
                // Automatically retry the failed Instagram download if the user came from a card!
                pendingRetryTask?.let { failed ->
                    pendingRetryTask = null
                    tasks.remove(failed)
                    enqueueStandaloneDownload(
                        url = failed.url,
                        title = failed.title,
                        kind = failed.kind,
                        quality = failed.quality,
                        audioOnly = failed.audioOnly,
                        downloadDir = failed.downloadDir
                    )
                }
            }
        }

        topBar.addView(closeBtn)
        topBar.addView(titleCol)
        topBar.addView(saveCookiesBtn)
        container.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Site switcher bar
        val siteBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0E1320"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        listOf(
            "Instagram" to "https://www.instagram.com/accounts/login/",
            "YouTube" to "https://accounts.google.com/ServiceLogin?service=youtube",
            "TikTok" to "https://www.tiktok.com/login",
            "X / Twitter" to "https://x.com/i/flow/login"
        ).forEach { (name, url) ->
            siteBar.addView(
                smallActionBtn(name, "#84E6D0") { loginWeb.loadUrl(url) },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
            )
        }
        container.addView(siteBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        loginWeb = WebView(this).apply {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                // Clean Chrome mobile UA (without '; wv') so Instagram and Google sign-in work smoothly
                userAgentString = StandaloneEngine.MOBILE_UA
            }
            webViewClient = WebViewClient()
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
                text = "• 8K / 4K Videos & MP3 Audio (YouTube, Instagram, TikTok, X)\n" +
                    "• 16× Multi-Connection Direct Files (ZIP, APK, ISO, PDF, MP4)\n" +
                    "• Standalone BitTorrent (Magnet links & + .Torrent files)"
                textSize = 12.5f
                gravity = Gravity.CENTER
                setLineSpacing(dp(3).toFloat(), 1f)
                setTextColor(Color.parseColor("#7D87A3"))
                setPadding(0, dp(10), 0, 0)
            })
            tasksListLayout.addView(emptyCard)
            return
        }

        for (task in tasks) {
            val borderHex = when (task.state) {
                DownloadState.ERROR -> "#4DF88BA0"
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

            // Status + Speed + Peers + ETA
            val metaParts = mutableListOf<String>()
            when (task.state) {
                DownloadState.QUEUED, DownloadState.FETCHING -> metaParts.add("Starting…")
                DownloadState.DOWNLOADING -> {
                    metaParts.add("${"%.1f".format(task.progress)}%")
                    if (task.speedText.isNotBlank()) metaParts.add(task.speedText)
                    if (task.peersText.isNotBlank()) metaParts.add(task.peersText)
                    if (task.etaSeconds > 0) metaParts.add("ETA ${task.etaSeconds}s")
                }
                DownloadState.MERGING -> metaParts.add(task.statusLine)
                DownloadState.COMPLETE -> metaParts.add("✓ Saved to Kestrel")
                DownloadState.ERROR -> metaParts.add(task.errorMessage ?: "Download failed")
                DownloadState.CANCELED -> metaParts.add("Canceled")
            }

            val metaTv = TextView(this).apply {
                text = metaParts.joinToString("  ·  ")
                textSize = 12f
                setTextColor(
                    when (task.state) {
                        DownloadState.ERROR -> Color.parseColor("#F88BA0")
                        DownloadState.COMPLETE -> Color.parseColor("#9AF5E1")
                        else -> Color.parseColor("#9AA5C4")
                    }
                )
                setPadding(0, dp(6), 0, dp(8))
            }
            card.addView(metaTv)

            if (task.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING)) {
                val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    isIndeterminate = task.progress <= 0f || task.state == DownloadState.MERGING
                    progress = (task.progress * 10).toInt()
                    progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#84E6D0"))
                }
                card.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(6)).apply { bottomMargin = dp(8) })
            }

            // Action Buttons
            val actRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            if (task.state in setOf(DownloadState.QUEUED, DownloadState.FETCHING, DownloadState.DOWNLOADING, DownloadState.MERGING)) {
                actRow.addView(smallActionBtn("Cancel", "#F88BA0") {
                    StandaloneEngine.cancelDownload(task.id)
                })
            }
            if (task.state == DownloadState.COMPLETE && !task.outputPath.isNullOrBlank()) {
                actRow.addView(smallActionBtn("Open File", "#84E6D0") {
                    openLocalFile(File(task.outputPath!!))
                })
            }
            // One-tap Connect Instagram button right on the card if Instagram asked for login!
            if (task.state == DownloadState.ERROR && StandaloneEngine.isInstagramUrl(task.url)) {
                actRow.addView(smallActionBtn("🔑 Connect Instagram", "#9AF5E1") {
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
                        localTorrentPath = task.localTorrentPath
                    )
                })
            }
            if (task.state in setOf(DownloadState.COMPLETE, DownloadState.ERROR, DownloadState.CANCELED)) {
                actRow.addView(smallActionBtn("Remove", "#8A94B0") {
                    tasks.remove(task)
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
            row.addView(smallActionBtn("Delete", "#F88BA0") {
                file.delete()
                renderSavedFiles()
            })

            filesListLayout.addView(
                row,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
            )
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
        private const val DEFAULT_URL = "http://127.0.0.1:8777"
    }
}
