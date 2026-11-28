package io.kestrel.downloader

import android.Manifest
import android.annotation.SuppressLint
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
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val tasks = CopyOnWriteArrayList<DownloadTask>()
    private var currentTab: Tab = Tab.DOWNLOADS

    private lateinit var standaloneView: View
    private lateinit var remoteContainer: FrameLayout
    private lateinit var webView: WebView

    private lateinit var urlInput: EditText
    private lateinit var engineBadge: TextView
    private lateinit var tabDownloadsBtn: TextView
    private lateinit var tabFilesBtn: TextView
    private lateinit var tabRemoteBtn: TextView

    private lateinit var downloadsScroll: ScrollView
    private lateinit var tasksListLayout: LinearLayout
    private lateinit var filesScroll: ScrollView
    private lateinit var filesListLayout: LinearLayout

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var lastRenderMs: Long = 0L

    private enum class Tab { DOWNLOADS, FILES, REMOTE }

    private val qualityOptions = listOf(
        "best" to "Best (Max)",
        "4320" to "8K (4320p)",
        "2160" to "4K (2160p)",
        "1440" to "2K (1440p)",
        "1080" to "1080p FHD",
        "720" to "720p HD",
        "480" to "480p SD",
        "360" to "360p"
    )

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* Storage / Notification permissions handled gracefully */ }

    private val pickFileLauncher = registerForActivityResult(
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestRuntimePermissionsIfNeeded()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0B11"))
        }

        standaloneView = buildStandaloneUi()
        remoteContainer = buildRemoteWebViewContainer()

        root.addView(standaloneView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(remoteContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)

        switchTab(Tab.DOWNLOADS)

        // Pre-warm embedded yt-dlp + FFmpeg + Aria2c immediately in the background so
        // downloads start instantly with zero cold-start lag!
        uiScope.launch {
            val ok = StandaloneEngine.ensureInitialized(this@MainActivity)
            engineBadge.text = if (ok) {
                "Standalone Engine Ready · 8K / 4K FFmpeg"
            } else {
                "Engine warning: tap ⚙ to check"
            }
            engineBadge.setTextColor(
                Color.parseColor(if (ok) "#84E6D0" else "#F5C97A")
            )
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
        val raw = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }?.trim().orEmpty()
        if (raw.isEmpty()) return

        val extracted = Regex("""(https?://\S+|magnet:\?\S+)""", RegexOption.IGNORE_CASE)
            .find(raw)?.value ?: raw

        if (extracted.startsWith("magnet:", ignoreCase = true)) {
            Toast.makeText(
                this,
                "Magnet link detected — switching to Remote Server tab for BitTorrent",
                Toast.LENGTH_LONG
            ).show()
            switchTab(Tab.REMOTE)
            val base = getSavedServerUrl()
            webView.loadUrl("$base/?shared=${URLEncoder.encode(extracted, "UTF-8")}")
            return
        }

        switchTab(Tab.DOWNLOADS)
        urlInput.setText(extracted)
        showDownloadConfirmSheet(extracted)
    }

    // =========================================================================
    // Modern Native Standalone UI (No Termux Required!)
    // =========================================================================

    private fun buildStandaloneUi(): View {
        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A0B11"))
        }

        // 1. Header Bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(16), dp(12))
        }

        val logoMark = TextView(this).apply {
            text = "↓"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#08201C"))
            background = roundedRect("#84E6D0", dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                marginEnd = dp(12)
            }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        val appTitle = TextView(this).apply {
            text = "Kestrel"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF0F7"))
        }
        engineBadge = TextView(this).apply {
            text = "Initializing built-in engine…"
            textSize = 11.5f
            setTextColor(Color.parseColor("#A7ADC0"))
        }
        titleCol.addView(appTitle)
        titleCol.addView(engineBadge)

        val settingsBtn = TextView(this).apply {
            text = "⚙"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#EEF0F7"))
            background = roundedRect("#171A25", dp(11), "#26FFFFFF")
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener { showEngineSettingsDialog() }
        }

        header.addView(logoMark)
        header.addView(titleCol)
        header.addView(settingsBtn)
        mainCol.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 2. Hero Paste & Download Card
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect("#131621", dp(20), "#24FFFFFF")
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val heroParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(12)
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        urlInput = EditText(this).apply {
            hint = "Paste YouTube, Instagram, TikTok, 4K/8K or file URL…"
            setHintTextColor(Color.parseColor("#6F7688"))
            setTextColor(Color.parseColor("#EEF0F7"))
            textSize = 14.5f
            maxLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = roundedRect("#0C0E16", dp(13), "#1FFFFFFF")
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
            background = roundedRect("#1E2333", dp(12), "#26FFFFFF")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener {
                val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val txt = clip.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()?.trim()
                if (!txt.isNullOrEmpty()) {
                    val found = Regex("""(https?://\S+)""", RegexOption.IGNORE_CASE).find(txt)?.value ?: txt
                    urlInput.setText(found)
                    urlInput.setSelection(found.length)
                } else {
                    Toast.makeText(this@MainActivity, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                }
            }
        }

        inputRow.addView(urlInput)
        inputRow.addView(pasteBtn)

        val actionBtn = Button(this).apply {
            text = "Fetch Info & Choose Quality"
            isAllCaps = false
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#08201C"))
            background = roundedRect("#84E6D0", dp(14))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener {
                val raw = urlInput.text.toString().trim()
                if (raw.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Paste a video or file link first", Toast.LENGTH_SHORT).show()
                } else {
                    showDownloadConfirmSheet(raw)
                }
            }
        }
        val actionParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(12)
        }

        val dirHint = TextView(this).apply {
            text = "Saves directly to: ${getSavedDownloadDir()}"
            textSize = 11f
            setTextColor(Color.parseColor("#6F7688"))
            setPadding(dp(2), dp(10), dp(2), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setOnClickListener { showEngineSettingsDialog() }
        }

        heroCard.addView(inputRow)
        heroCard.addView(actionBtn, actionParams)
        heroCard.addView(dirHint)
        mainCol.addView(heroCard, heroParams)

        // 3. Navigation Pill Bar (Downloads | Saved Files | PC Server)
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedRect("#12141D", dp(14), "#1AFFFFFF")
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val navParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(10)
        }

        tabDownloadsBtn = createNavTab("Downloads") { switchTab(Tab.DOWNLOADS) }
        tabFilesBtn = createNavTab("Saved Files") { switchTab(Tab.FILES) }
        tabRemoteBtn = createNavTab("PC / LAN Server") { switchTab(Tab.REMOTE) }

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
            view.setTextColor(Color.parseColor("#08201C"))
            view.background = roundedRect("#84E6D0", dp(10))
        } else {
            view.setTextColor(Color.parseColor("#A7ADC0"))
            view.background = null
        }
    }

    // =========================================================================
    // Confirmation Popup Sheet (Quality 8K/4K, Video vs Audio, Filename & Dir)
    // =========================================================================

    private fun showDownloadConfirmSheet(rawUrl: String) {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect("#12141D", dp(24), "#28FFFFFF")
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }

        // Drag handle
        val handle = View(this).apply {
            background = roundedRect("#38FFFFFF", dp(99))
        }
        root.addView(
            handle,
            LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        )

        val headerTitle = TextView(this).apply {
            text = "Confirm Download"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF0F7"))
        }
        val probeStatus = TextView(this).apply {
            text = "Fetching video / file info…"
            textSize = 12.5f
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(0, dp(4), 0, dp(12))
        }
        root.addView(headerTitle)
        root.addView(probeStatus)

        // Editable File Name
        val nameLabel = fieldLabel("Save File Name As")
        val nameInput = styledInput(StandaloneEngine.guessTitleFromUrl(rawUrl), "File title…")
        var userEditedName = false
        nameInput.setOnKeyListener { _, _, _ ->
            userEditedName = true
            false
        }
        root.addView(nameLabel)
        root.addView(nameInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })

        // Format Mode: Video vs Audio Only
        val modeLabel = fieldLabel("Format Type")
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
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
        root.addView(modeLabel)
        root.addView(modeRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) })

        // Quality Picker (All visible: Best, 8K, 4K, 2K, 1080p, 720p, 480p, 360p)
        qualitySection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        qualitySection.addView(fieldLabel("Download Quality (8K / 4K Supported)"))

        var selectedQuality = getSavedDefaultQuality()
        val qualityChipViews = mutableMapOf<String, TextView>()

        fun refreshQualitySelection() {
            qualityChipViews.forEach { (code, view) ->
                styleChoiceChip(view, code == selectedQuality)
            }
        }

        // 2x4 clean grid so 8K and 4K are ALWAYS prominently visible without hidden dropdowns!
        for (rowIdx in 0 until 2) {
            val qRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val slice = qualityOptions.subList(rowIdx * 4, (rowIdx + 1) * 4)
            slice.forEachIndexed { idx, (qCode, qLabel) ->
                val chip = TextView(this).apply {
                    text = qLabel
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dp(6), dp(10), dp(6), dp(10))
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
            qualitySection.addView(
                qRow,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
            )
        }
        refreshQualitySelection()
        root.addView(qualitySection, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })

        // Download Directory input (defaults to /storage/emulated/0/Download/Kestrel)
        root.addView(fieldLabel("Download Directory"))
        val dirInput = styledInput(getSavedDownloadDir(), StandaloneEngine.defaultDownloadDir)
        root.addView(dirInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(18) })

        updateModeUi()

        // Action buttons
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cancelBtn = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            setTextColor(Color.parseColor("#A7ADC0"))
            background = roundedRect("#1D2130", dp(13))
            setOnClickListener { sheet.dismiss() }
        }
        val startBtn = Button(this).apply {
            text = "Download Now"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#08201C"))
            background = roundedRect("#84E6D0", dp(13))
        }

        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        btnRow.addView(startBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 2f))
        root.addView(btnRow)

        val scrollWrapper = ScrollView(this).apply {
            addView(root)
        }
        sheet.setContentView(scrollWrapper)

        // Background metadata fetch — user does NOT have to wait for it to click Download Now!
        val probeJob: Job = uiScope.launch {
            runCatching {
                StandaloneEngine.probeInfo(this@MainActivity, rawUrl)
            }.onSuccess { info ->
                if (!userEditedName && info.title.isNotBlank()) {
                    nameInput.setText(info.title)
                }
                val details = buildList {
                    if (!info.uploader.isNullOrBlank()) add(info.uploader)
                    if (info.maxHeight > 0) add("Up to ${info.maxHeight}p")
                    if (info.approxBytes > 0) add("~${StandaloneEngine.formatBytes(info.approxBytes)}")
                    if (info.isDirectFile) add("Direct File") else add("Media Stream")
                }.joinToString(" · ")
                probeStatus.text = if (details.isNotBlank()) "✓ $details" else "✓ Info fetched — ready"
            }.onFailure {
                probeStatus.text = "Ready to download (title will resolve automatically)"
                probeStatus.setTextColor(Color.parseColor("#A7ADC0"))
            }
        }

        sheet.setOnDismissListener { probeJob.cancel() }

        startBtn.setOnClickListener {
            probeJob.cancel()
            val chosenDir = dirInput.text.toString().trim().ifBlank { StandaloneEngine.defaultDownloadDir }
            saveDownloadDir(chosenDir)
            val chosenTitle = nameInput.text.toString().trim().ifBlank { StandaloneEngine.guessTitleFromUrl(rawUrl) }
            urlInput.setText("")
            sheet.dismiss()
            enqueueStandaloneDownload(
                url = rawUrl,
                title = chosenTitle,
                quality = selectedQuality,
                audioOnly = isAudioOnly,
                downloadDir = chosenDir
            )
        }

        sheet.show()
    }

    private fun enqueueStandaloneDownload(
        url: String,
        title: String,
        quality: String,
        audioOnly: Boolean,
        downloadDir: String
    ) {
        val task = DownloadTask(
            url = url,
            title = title,
            quality = quality,
            audioOnly = audioOnly,
            playlist = false,
            downloadDir = downloadDir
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
    // Task & Saved File Cards Rendering
    // =========================================================================

    private fun renderTasks(force: Boolean = false) {
        if (!force && currentTab != Tab.DOWNLOADS) return
        tasksListLayout.removeAllViews()

        if (tasks.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(48), dp(24), dp(48))
            }
            emptyCard.addView(TextView(this).apply {
                text = "Ready to Download Anything"
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#EEF0F7"))
            })
            emptyCard.addView(TextView(this).apply {
                text = "Paste any YouTube, Instagram, TikTok, X/Twitter, or direct file link above — or share directly from any Android app using the Share Sheet.\n\nNo Termux or external server needed!"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#6F7688"))
                setPadding(0, dp(8), 0, 0)
            })
            tasksListLayout.addView(emptyCard)
            return
        }

        for (task in tasks) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedRect("#12141D", dp(16), "#1FFFFFFF")
                setPadding(dp(15), dp(14), dp(15), dp(14))
            }
            val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }

            // Title + Quality Badge Row
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(this).apply {
                text = task.title
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#EEF0F7"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            }
            val badgeLabel = when {
                task.audioOnly -> "MP3"
                task.quality == "4320" -> "8K"
                task.quality == "2160" -> "4K"
                task.quality == "1440" -> "2K"
                task.quality == "best" -> "MAX"
                else -> "${task.quality}P"
            }
            val badgeTv = TextView(this).apply {
                text = badgeLabel
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#84E6D0"))
                background = roundedRect("#1F84E6D0", dp(6))
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }
            topRow.addView(titleTv)
            topRow.addView(badgeTv)
            card.addView(topRow)

            // Status + Speed + ETA line
            val metaParts = mutableListOf<String>()
            when (task.state) {
                DownloadState.QUEUED, DownloadState.FETCHING -> metaParts.add("Starting…")
                DownloadState.DOWNLOADING -> {
                    metaParts.add("${"%.1f".format(task.progress)}%")
                    if (task.speedText.isNotBlank()) metaParts.add(task.speedText)
                    if (task.etaSeconds > 0) metaParts.add("ETA ${task.etaSeconds}s")
                }
                DownloadState.MERGING -> metaParts.add("Merging 4K/8K video & audio…")
                DownloadState.COMPLETE -> metaParts.add("Completed · Saved to Kestrel")
                DownloadState.ERROR -> metaParts.add("Error: ${task.errorMessage ?: "Failed"}")
                DownloadState.CANCELED -> metaParts.add("Canceled")
            }

            val metaTv = TextView(this).apply {
                text = metaParts.joinToString("  ·  ")
                textSize = 12f
                setTextColor(
                    when (task.state) {
                        DownloadState.ERROR -> Color.parseColor("#F88BA0")
                        DownloadState.COMPLETE -> Color.parseColor("#B6E88A")
                        else -> Color.parseColor("#A7ADC0")
                    }
                )
                setPadding(0, dp(6), 0, dp(8))
            }
            card.addView(metaTv)

            // Progress Bar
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
            if (task.state in setOf(DownloadState.ERROR, DownloadState.CANCELED)) {
                actRow.addView(smallActionBtn("Retry", "#84E6D0") {
                    tasks.remove(task)
                    enqueueStandaloneDownload(task.url, task.title, task.quality, task.audioOnly, task.downloadDir)
                })
            }
            if (task.state in setOf(DownloadState.COMPLETE, DownloadState.ERROR, DownloadState.CANCELED)) {
                actRow.addView(smallActionBtn("Remove", "#A7ADC0") {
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
        val files = dir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

        val folderBanner = TextView(this).apply {
            text = "Folder: ${dir.absolutePath}"
            textSize = 11.5f
            setTextColor(Color.parseColor("#84E6D0"))
            setPadding(dp(4), dp(2), dp(4), dp(12))
        }
        filesListLayout.addView(folderBanner)

        if (files.isEmpty()) {
            filesListLayout.addView(TextView(this).apply {
                text = "No files in ${dir.absolutePath} yet."
                textSize = 13.5f
                setTextColor(Color.parseColor("#6F7688"))
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(40), dp(20), dp(40))
            })
            return
        }

        for (file in files) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedRect("#12141D", dp(14), "#1AFFFFFF")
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
                setTextColor(Color.parseColor("#EEF0F7"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            infoCol.addView(TextView(this).apply {
                text = StandaloneEngine.formatBytes(file.length())
                textSize = 11.5f
                setTextColor(Color.parseColor("#6F7688"))
            })

            val openBtn = smallActionBtn("Open", "#84E6D0") { openLocalFile(file) }
            val delBtn = smallActionBtn("Delete", "#F88BA0") {
                file.delete()
                renderSavedFiles()
            }
            row.addView(infoCol)
            row.addView(openBtn)
            row.addView(delBtn)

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
        } catch (e: Exception) {
            Toast.makeText(this, "Saved at: ${file.absolutePath}", Toast.LENGTH_LONG).show()
        }
    }

    // =========================================================================
    // Settings & Optional PC / LAN Remote WebView Tab
    // =========================================================================

    private fun showEngineSettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val dirEdit = EditText(this).apply {
            setText(getSavedDownloadDir())
            hint = StandaloneEngine.defaultDownloadDir
        }
        val remoteEdit = EditText(this).apply {
            setText(getSavedServerUrl())
            hint = "http://192.168.1.x:8777"
        }
        box.addView(TextView(this).apply { text = "Default Download Directory:" })
        box.addView(dirEdit)
        box.addView(TextView(this).apply {
            text = "\nOptional PC / LAN Kestrel Server URL:"
        })
        box.addView(remoteEdit)

        AlertDialog.Builder(this)
            .setTitle("Kestrel Settings")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val d = dirEdit.text.toString().trim().ifBlank { StandaloneEngine.defaultDownloadDir }
                saveDownloadDir(d)
                val r = remoteEdit.text.toString().trim().ifBlank { DEFAULT_URL }
                saveServerUrl(r)
                recreate()
            }
            .setNeutralButton("Update yt-dlp") { _, _ ->
                Toast.makeText(this, "Updating built-in yt-dlp extractor…", Toast.LENGTH_SHORT).show()
                uiScope.launch {
                    val msg = runCatching { StandaloneEngine.updateExtractor(this@MainActivity) }
                        .getOrElse { "Update failed: ${it.message}" }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildRemoteWebViewContainer(): FrameLayout {
        val frame = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#0A0B11"))
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0B11"))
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
                            "PC Server unreachable — use the built-in Downloads tab for standalone phone downloads!",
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
                    pickFileLauncher.launch(chooser)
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
            text = "← Built-in Phone Mode"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.parseColor("#08201C"))
            background = roundedRect("#84E6D0", dp(999))
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { switchTab(Tab.DOWNLOADS) }
        }
        val pillLp = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            marginStart = dp(14)
            bottomMargin = dp(14)
        }

        frame.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frame.addView(backPill, pillLp)
        return frame
    }

    // =========================================================================
    // Styling & Preferences Helpers
    // =========================================================================

    private fun fieldLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#A7ADC0"))
            setPadding(0, 0, 0, dp(6))
        }
    }

    private fun styledInput(initial: String, hintText: String): EditText {
        return EditText(this).apply {
            setText(initial)
            hint = hintText
            setHintTextColor(Color.parseColor("#6F7688"))
            setTextColor(Color.parseColor("#EEF0F7"))
            textSize = 13.5f
            background = roundedRect("#0C0E16", dp(12), "#26FFFFFF")
            setPadding(dp(13), dp(11), dp(13), dp(11))
        }
    }

    private fun createChoiceChip(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(11), dp(12), dp(11))
            setOnClickListener { onClick() }
        }
    }

    private fun styleChoiceChip(view: TextView, selected: Boolean) {
        if (selected) {
            view.setTextColor(Color.parseColor("#84E6D0"))
            view.background = roundedRect("#2284E6D0", dp(11), "#84E6D0")
        } else {
            view.setTextColor(Color.parseColor("#A7ADC0"))
            view.background = roundedRect("#171A25", dp(11), "#22FFFFFF")
        }
    }

    private fun smallActionBtn(label: String, hexColor: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(hexColor))
            background = roundedRect("#1B1F2E", dp(9), "#22FFFFFF")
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
            if (strokeHex != null) {
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
        }
    }

    private fun getSavedDownloadDir(): String {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DOWNLOAD_DIR, StandaloneEngine.defaultDownloadDir)
            ?.takeIf { it.isNotBlank() }
            ?: StandaloneEngine.defaultDownloadDir
    }

    private fun saveDownloadDir(path: String) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DOWNLOAD_DIR, path)
            .apply()
    }

    private fun getSavedDefaultQuality(): String {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_QUALITY, "best") ?: "best"
    }

    private fun saveDefaultQuality(q: String) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_QUALITY, q)
            .apply()
    }

    private fun getSavedServerUrl(): String {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SERVER_URL, DEFAULT_URL)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_URL
    }

    private fun saveServerUrl(url: String) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER_URL, url)
            .apply()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val PREFS = "kestrel_android"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DOWNLOAD_DIR = "download_dir"
        private const val KEY_QUALITY = "default_quality"
        private const val DEFAULT_URL = "http://127.0.0.1:8777"
    }
}
