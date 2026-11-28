package io.kestrel.downloader

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.net.URLEncoder

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var setupOverlay: ScrollView
    private lateinit var serverInput: EditText
    private lateinit var statusLabel: TextView

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingSharedTarget: String? = null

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

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0B11"))
        }

        webView = createWebView()
        setupOverlay = createSetupOverlay()

        // Floating server switcher pill (long-press or tap gear in corner when offline)
        val serverBtn = Button(this).apply {
            text = "Server"
            textSize = 11f
            setTextColor(Color.parseColor("#A7ADC0"))
            val bg = GradientDrawable().apply {
                setColor(Color.parseColor("#CC171A25"))
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
            background = bg
            setPadding(dp(12), dp(4), dp(12), dp(4))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { promptChangeServer() }
        }
        val btnParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            marginEnd = dp(14)
            bottomMargin = dp(14)
        }

        root.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(serverBtn, btnParams)
        root.addView(setupOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (setupOverlay.visibility == View.VISIBLE && getSavedServerUrl().isNotBlank()) {
                    setupOverlay.visibility = View.GONE
                } else if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        captureIncomingIntent(intent)
        openConfiguredServer()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (captureIncomingIntent(intent)) {
            openConfiguredServer()
        }
    }

    private fun captureIncomingIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val extracted = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }?.trim().orEmpty()

        if (extracted.isEmpty()) return false
        val urlRegex = Regex("""(https?://\S+|magnet:\?\S+)""", RegexOption.IGNORE_CASE)
        pendingSharedTarget = urlRegex.find(extracted)?.value ?: extracted
        return true
    }

    private fun openConfiguredServer() {
        val base = getSavedServerUrl().ifBlank { DEFAULT_URL }
        serverInput.setText(base)
        setupOverlay.visibility = View.GONE

        val shared = pendingSharedTarget
        pendingSharedTarget = null
        val fullUrl = if (!shared.isNullOrBlank()) {
            val encoded = URLEncoder.encode(shared, "UTF-8")
            "$base/?shared=$encoded&auto=1"
        } else {
            "$base/"
        }
        webView.loadUrl(fullUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        return WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0B11"))
            CookieManager.getInstance().setAcceptCookie(true)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                cacheMode = WebSettings.LOAD_DEFAULT
                setSupportZoom(false)
            }

            webViewClient = object : WebViewClient() {
                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (request.isForMainFrame) {
                        statusLabel.text =
                            "Cannot reach ${getSavedServerUrl().ifBlank { DEFAULT_URL }} (${error.description}).\n\n" +
                            "• On-device (Termux): start Kestrel with ./run.sh and use http://127.0.0.1:8777\n" +
                            "• Computer on Wi-Fi: run ./mobile.sh on your PC and enter the printed http://192.168.x.x:8777 URL."
                        setupOverlay.visibility = View.VISIBLE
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
                try {
                    val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    val req = DownloadManager.Request(Uri.parse(url)).apply {
                        setTitle(fileName)
                        setDescription("Saving from Kestrel")
                        setMimeType(mimeType)
                        addRequestHeader("User-Agent", userAgent)
                        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Kestrel/$fileName")
                    }
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.enqueue(req)
                    Toast.makeText(this@MainActivity, "Saving $fileName to Downloads/Kestrel", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            }
        }
    }

    private fun createSetupOverlay(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0B11"))
            visibility = View.GONE
            isFillViewport = true
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(26), dp(36), dp(26), dp(36))
        }

        val title = TextView(this).apply {
            text = "Connect to Kestrel"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF0F7"))
        }

        statusLabel = TextView(this).apply {
            text = "Point the app at your local Termux engine or your computer on the same Wi-Fi."
            textSize = 13.5f
            setTextColor(Color.parseColor("#A7ADC0"))
            setPadding(0, dp(10), 0, dp(20))
        }

        serverInput = EditText(this).apply {
            hint = "http://127.0.0.1:8777"
            setHintTextColor(Color.parseColor("#6F7688"))
            setTextColor(Color.parseColor("#EEF0F7"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            val box = GradientDrawable().apply {
                setColor(Color.parseColor("#12141D"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#2AFFFFFF"))
            }
            background = box
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val btnConnect = Button(this).apply {
            text = "Connect"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#08201C"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#84E6D0"))
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener {
                val normalized = normalizeServerUrl(serverInput.text.toString())
                if (normalized == null) {
                    Toast.makeText(this@MainActivity, "Enter a valid http:// or https:// address", Toast.LENGTH_SHORT).show()
                } else {
                    saveServerUrl(normalized)
                    openConfiguredServer()
                }
            }
        }

        val btnLocal = Button(this).apply {
            text = "Use On-Device Termux (127.0.0.1:8777)"
            isAllCaps = false
            setTextColor(Color.parseColor("#EEF0F7"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1D2130"))
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener {
                saveServerUrl(DEFAULT_URL)
                openConfiguredServer()
            }
        }

        val connectParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(14)
        }
        val localParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(10)
        }

        container.addView(title)
        container.addView(statusLabel)
        container.addView(serverInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        container.addView(btnConnect, connectParams)
        container.addView(btnLocal, localParams)
        scroll.addView(container)
        return scroll
    }

    private fun promptChangeServer() {
        val input = EditText(this).apply {
            setText(getSavedServerUrl().ifBlank { DEFAULT_URL })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Kestrel Server URL")
            .setMessage("Use http://127.0.0.1:8777 for on-device Termux, or http://<PC-IP>:8777 when running ./mobile.sh on your computer.")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val normalized = normalizeServerUrl(input.text.toString())
                if (normalized != null) {
                    saveServerUrl(normalized)
                    openConfiguredServer()
                } else {
                    Toast.makeText(this, "Invalid URL", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Reload") { _, _ -> webView.reload() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun normalizeServerUrl(raw: String): String? {
        var value = raw.trim().trimEnd('/')
        if (value.isEmpty()) return null
        if (!value.startsWith("http://", ignoreCase = true) &&
            !value.startsWith("https://", ignoreCase = true)
        ) {
            value = "http://$value"
        }
        val uri = Uri.parse(value)
        if (uri.host.isNullOrBlank()) return null
        return value
    }

    private fun getSavedServerUrl(): String {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SERVER_URL, DEFAULT_URL)
            .orEmpty()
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
        private const val DEFAULT_URL = "http://127.0.0.1:8777"
    }
}
