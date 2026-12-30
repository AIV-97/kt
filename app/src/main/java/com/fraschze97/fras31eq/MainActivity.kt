package com.fraschze97.fras31eq

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Outline
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    companion object {
        private const val GITHUB_API_LATEST_RELEASE =
            "https://api.github.com/repos/AIV-97/kt/releases/latest"
    }

    private lateinit var webView: WebView
    private var youtubeWebView: WebView? = null
    private var youtubeOverlayContainer: FrameLayout? = null
    private var rootContainerRef: FrameLayout? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var dspService: FrasDspService? = null
    private var isServiceBound = false
    private var downloadedApkFile: File? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? FrasDspService.LocalBinder
            dspService = localBinder?.getService()
            isServiceBound = true
            dspService?.setRtaListener { fftJson ->
                runOnUiThread {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript(
                            "if(window.updateNativeRta){window.updateNativeRta($fftJson);}",
                            null
                        )
                    }
                }
            }
            dspService?.initGlobalVisualizer()
            val isNativeSo = dspService?.isNativeSoLoaded() == true
            val appVer = getInstalledAppVersion()
            val dacInfo = try {
                HiResDacManager.inspectConnectedDac(this@MainActivity)
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (::webView.isInitialized) {
                    val dacJs = if (dacInfo != null) {
                        val safeName = dacInfo.detectedChipFamily.replace("'", "\\'")
                        val isHiResConnected = dacInfo.isUsbDacConnected || dacInfo.isBluetoothConnected
                        "if(window.onDacInfoUpdated){window.onDacInfoUpdated('$safeName', $isHiResConnected, ${dacInfo.maxSampleRateHz}, ${dacInfo.maxBitDepth});}"
                    } else {
                        ""
                    }
                    webView.evaluateJavascript(
                        "if(typeof syncNativeAndroidDsp==='function'){syncNativeAndroidDsp();}if(window.onNativeEngineStatus){window.onNativeEngineStatus($isNativeSo);}if(window.setInstalledAppVersion){window.setInstalledAppVersion('$appVer');}$dacJs",
                        null
                    )
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            dspService?.setRtaListener(null)
            dspService = null
            isServiceBound = false
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        val results: Array<Uri>? = if (result.resultCode == RESULT_OK && data != null) {
            data.data?.let { arrayOf(it) }
        } else {
            null
        }
        filePathCallback?.onReceiveValue(results)
        filePathCallback = null
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        startAndBindDspServiceSafely()
        if (permissions[Manifest.permission.RECORD_AUDIO] == true) {
            dspService?.initGlobalVisualizer()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        val darkBarStyle = SystemBarStyle.dark(Color.parseColor("#060811"))
        enableEdgeToEdge(
            statusBarStyle = darkBarStyle,
            navigationBarStyle = darkBarStyle
        )
        super.onCreate(savedInstanceState)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    youtubeWebView?.webChromeClient?.onHideCustomView()
                    webView.webChromeClient?.onHideCustomView()
                    return
                }
                if (youtubeOverlayContainer?.visibility == View.VISIBLE && youtubeWebView?.canGoBack() == true) {
                    youtubeWebView?.goBack()
                    return
                }
                if (::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        try {
            val rootContainer = FrameLayout(this).apply {
                setBackgroundColor(Color.parseColor("#060811"))
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }

            ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
                val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
                view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
                WindowInsetsCompat.CONSUMED
            }

            webView = WebView(this).apply {
                setBackgroundColor(Color.parseColor("#060811"))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            rootContainer.addView(webView)
            rootContainerRef = rootContainer
            setupYouTubeOverlay(rootContainer)
            setContentView(rootContainer)

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            }

            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val url = request?.url ?: return null
                    if (url.host == "fras31eq.studio.app" && url.path?.endsWith(".mp3", ignoreCase = true) == true) {
                        val fileName = url.lastPathSegment ?: "audio.mp3"
                        val assetFileName = try {
                            assets.open(fileName).close()
                            fileName
                        } catch (_: Exception) {
                            assets.list("")?.firstOrNull { it.endsWith(".mp3", ignoreCase = true) }
                        } ?: return null

                        return try {
                            val assetBytes = assets.open(assetFileName).use { it.readBytes() }
                            val totalLength = assetBytes.size
                            val rangeHeader = request.requestHeaders?.entries
                                ?.firstOrNull { it.key.equals("Range", ignoreCase = true) }
                                ?.value

                            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                                val parts = rangeHeader.removePrefix("bytes=").split("-")
                                val start = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, totalLength - 1) ?: 0
                                val end = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(start, totalLength - 1) ?: (totalLength - 1)
                                val chunkLength = end - start + 1
                                val slice = assetBytes.copyOfRange(start, end + 1)

                                val headers = mapOf(
                                    "Accept-Ranges" to "bytes",
                                    "Content-Length" to chunkLength.toString(),
                                    "Content-Range" to "bytes $start-$end/$totalLength"
                                )
                                WebResourceResponse(
                                    "audio/mpeg",
                                    "UTF-8",
                                    206,
                                    "Partial Content",
                                    headers,
                                    slice.inputStream()
                                )
                            } else {
                                val headers = mapOf(
                                    "Accept-Ranges" to "bytes",
                                    "Content-Length" to totalLength.toString()
                                )
                                WebResourceResponse(
                                    "audio/mpeg",
                                    "UTF-8",
                                    200,
                                    "OK",
                                    headers,
                                    assetBytes.inputStream()
                                )
                            }
                        } catch (_: Exception) {
                            null
                        }
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url?.toString() ?: return false
                    if (url.startsWith("https://t.me") || url.startsWith("https://www.tiktok.com")) {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        } catch (_: Exception) {
                        }
                        return true
                    }
                    return false
                }
            }

            webView.webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (customView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    customView = view
                    customViewCallback = callback
                    (window.decorView as? FrameLayout)?.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }

                override fun onHideCustomView() {
                    val view = customView ?: return
                    (window.decorView as? FrameLayout)?.removeView(view)
                    customView = null
                    customViewCallback?.onCustomViewHidden()
                    customViewCallback = null
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    runOnUiThread {
                        request?.grant(request.resources)
                    }
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback

                    val acceptTypes = fileChooserParams?.acceptTypes ?: emptyArray()
                    val isImagePicker = acceptTypes.any { it.contains("image", ignoreCase = true) }

                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (isImagePicker) "image/*" else "audio/*"
                    }
                    val chooserTitle = if (isImagePicker) "Pilih Wallpaper dari Galeri" else "Pilih File Audio"
                    fileChooserLauncher.launch(Intent.createChooser(intent, chooserTitle))
                    return true
                }
            }

            webView.addJavascriptInterface(AndroidDspBridge(), "AndroidDSP")
            val htmlContent = assets.open("index.html").bufferedReader().use { it.readText() }
            webView.loadDataWithBaseURL("https://fras31eq.studio.app/", htmlContent, "text/html", "UTF-8", null)
        } catch (e: Exception) {
            Toast.makeText(this, "WebView Error: ${e.message}", Toast.LENGTH_LONG).show()
        }

        HeadTrackingSpatialManager.setUiListener { yawDeg ->
            runOnUiThread {
                if (::webView.isInitialized) {
                    val yawRounded = kotlin.math.round(yawDeg).toInt()
                    webView.evaluateJavascript(
                        "if(window.onHeadYawUpdated){window.onHeadYawUpdated($yawRounded);}",
                        null
                    )
                }
                dspService?.updateHeadTrackingFromJs(true, yawDeg)
            }
        }

        requestRequiredPermissions()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupYouTubeOverlay(rootContainer: FrameLayout) {
        val density = resources.displayMetrics.density
        val radiusPx = 22f * density

        val container = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#0B0E17"))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                (430 * density).toInt()
            )
        }

        val ytView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
                userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: ""
                    if (scheme == "http" || scheme == "https") {
                        view?.loadUrl(uri.toString())
                        return true
                    }
                    if (scheme == "intent") {
                        val fallback = uri.getQueryParameter("browser_fallback_url")
                        if (!fallback.isNullOrBlank()) {
                            view?.loadUrl(fallback)
                        }
                        return true
                    }
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    transport.webView = this@MainActivity.youtubeWebView
                    resultMsg.sendToTarget()
                    return true
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (customView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    customView = view
                    customViewCallback = callback
                    (window.decorView as? FrameLayout)?.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }

                override fun onHideCustomView() {
                    val view = customView ?: return
                    (window.decorView as? FrameLayout)?.removeView(view)
                    customView = null
                    customViewCallback?.onCustomViewHidden()
                    customViewCallback = null
                }
            }
            loadUrl("https://m.youtube.com/")
        }

        container.addView(ytView)
        rootContainer.addView(container)
        youtubeOverlayContainer = container
        youtubeWebView = ytView
    }

    private fun setYouTubeOverlayVisible(visible: Boolean, urlToLoad: String? = null) {
        val container = youtubeOverlayContainer ?: return
        val ytView = youtubeWebView ?: return
        container.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible && !urlToLoad.isNullOrBlank()) {
            ytView.loadUrl(urlToLoad)
        }
    }

    private fun applyYouTubeSlotBounds(
        leftCss: Int,
        topCss: Int,
        widthCss: Int,
        heightCss: Int,
        visible: Boolean
    ) {
        val container = youtubeOverlayContainer ?: return
        val root = rootContainerRef ?: return
        if (!visible || widthCss <= 0 || heightCss <= 0) {
            container.visibility = View.GONE
            return
        }

        val scaleX = if (webView.width > 0) {
            webView.width.toFloat() / resources.displayMetrics.widthPixels.toFloat()
        } else {
            resources.displayMetrics.density
        }
        val rootLoc = IntArray(2)
        val webLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        webView.getLocationOnScreen(webLoc)

        val offsetX = webLoc[0] - rootLoc[0]
        val offsetY = webLoc[1] - rootLoc[1]

        val leftPx = (offsetX + leftCss * scaleX).toInt()
        val topPx = (offsetY + topCss * scaleX).toInt()
        val wPx = (widthCss * scaleX).toInt().coerceAtLeast(1)
        val hPx = (heightCss * scaleX).toInt().coerceAtLeast(1)

        val minTop = (110 * resources.displayMetrics.density).toInt()
        val maxBottom = (root.height - (86 * resources.displayMetrics.density)).toInt()
        val clampedTop = topPx.coerceAtLeast(minTop)
        val clampedBottom = (topPx + hPx).coerceAtMost(maxBottom)
        val clampedHeight = (clampedBottom - clampedTop).coerceAtLeast(0)

        if (clampedHeight < (40 * resources.displayMetrics.density).toInt()) {
            container.visibility = View.GONE
            return
        }

        val lp = (container.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(wPx, clampedHeight)
        lp.width = wPx
        lp.height = clampedHeight
        lp.leftMargin = leftPx
        lp.topMargin = clampedTop
        container.layoutParams = lp
        container.visibility = View.VISIBLE
    }

    private fun getInstalledAppVersion(): String {
        return try {
            val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            val raw = pInfo.versionName ?: "3.2.0"
            if (raw.startsWith("v", ignoreCase = true)) raw else "v$raw"
        } catch (_: Exception) {
            "v3.2.0"
        }
    }

    private fun startAndBindDspServiceSafely() {
        try {
            val serviceIntent = Intent(this, FrasDspService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            if (!isServiceBound) {
                bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
            }
        } catch (_: Exception) {
            try {
                val serviceIntent = Intent(this, FrasDspService::class.java)
                if (!isServiceBound) {
                    bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun requestRequiredPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            startAndBindDspServiceSafely()
            dspService?.initGlobalVisualizer()
        }
    }

    private fun isNewerVersion(latest: String, current: String): Boolean {
        val lParts = latest.removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val cParts = current.removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(lParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val l = lParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }

    inner class AndroidDspBridge {
        @JavascriptInterface
        fun isNativeCxxLoaded(): Boolean {
            return NativeDspEngine.isLoaded
        }

        @JavascriptInterface
        fun setYouTubeTabVisible(visible: Boolean) {
            runOnUiThread {
                setYouTubeOverlayVisible(visible, null)
            }
        }

        @JavascriptInterface
        fun loadYouTubeUrl(url: String) {
            if (url.isBlank()) return
            runOnUiThread {
                setYouTubeOverlayVisible(true, url)
            }
        }

        @JavascriptInterface
        fun setYouTubeSlotBounds(left: Int, top: Int, width: Int, height: Int, visible: Boolean) {
            runOnUiThread {
                applyYouTubeSlotBounds(left, top, width, height, visible)
            }
        }

        @JavascriptInterface
        fun getYouTubeUrl(): String {
            return youtubeWebView?.url ?: "https://m.youtube.com/"
        }

        @JavascriptInterface
        fun openExternalUrl(url: String) {
            if (url.isBlank()) return
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun getAppVersion(): String {
            return getInstalledAppVersion()
        }

        @JavascriptInterface
        fun syncGlobalDsp(
            enabled: Boolean,
            limiter: Boolean,
            masterDb: Float,
            clarity: Int,
            bass: Int,
            width: Int,
            ampDriveDb: Float,
            tubeWarmth: Int,
            compThresholdDb: Float,
            compRatio: Float,
            compMakeupDb: Float,
            bandsJson: String
        ) {
            try {
                val jsonArray = JSONArray(bandsJson)
                val bands = FloatArray(31) { idx ->
                    if (idx < jsonArray.length()) jsonArray.getDouble(idx).toFloat() else 0f
                }
                runOnUiThread {
                    dspService?.updateAllFromJs(
                        enabled = enabled,
                        limiter = limiter,
                        masterDb = masterDb,
                        clarity = clarity,
                        bass = bass,
                        width = width,
                        ampDriveDb = ampDriveDb,
                        tubeWarmth = tubeWarmth,
                        compThresholdDb = compThresholdDb,
                        compRatio = compRatio,
                        compMakeupDb = compMakeupDb,
                        bands = bands
                    )
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun syncAudiophileSuite(
            enableCrossfeed: Boolean,
            cfStrength: Double,
            enableDsee: Boolean,
            dseeStrength: Double,
            enableLoudness: Boolean,
            volumeNorm: Double,
            width3d: Double
        ) {
            runOnUiThread {
                HiResDacManager.updateAudiophileSuite(
                    enableCrossfeed = enableCrossfeed,
                    crossfeedStrength = cfStrength,
                    enableDsee = enableDsee,
                    dseeStrength = dseeStrength,
                    enableFletcherMunson = enableLoudness,
                    volumeNorm = volumeNorm,
                    spatial3dWidth = width3d
                )
                dspService?.updateAudiophileSuiteFromJs(
                    enableCrossfeed = enableCrossfeed,
                    cfStrength = cfStrength.toFloat(),
                    enableDsee = enableDsee,
                    dseeStrength = dseeStrength.toFloat(),
                    enableLoudness = enableLoudness,
                    width3d = width3d.toFloat()
                )
            }
        }

        @JavascriptInterface
        fun setHeadTrackingEnabled(enabled: Boolean) {
            runOnUiThread {
                if (enabled) {
                    HeadTrackingSpatialManager.startTracking(this@MainActivity)
                } else {
                    HeadTrackingSpatialManager.stopTracking()
                    dspService?.updateHeadTrackingFromJs(false, 0f)
                }
            }
        }

        @JavascriptInterface
        fun recenterHeadTracking() {
            runOnUiThread {
                HeadTrackingSpatialManager.recenter()
            }
        }

        @JavascriptInterface
        fun checkForUpdate(currentVersion: String) {
            Thread {
                try {
                    val conn = URL(GITHUB_API_LATEST_RELEASE).openConnection() as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.setRequestProperty("User-Agent", "Fras-31EQ-Android-App")
                    conn.connectTimeout = 8000
                    conn.readTimeout = 8000

                    val response = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(response)
                    val latestTag = json.getString("tag_name")
                    val assets = json.getJSONArray("assets")

                    var apkUrl = ""
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        if (asset.getString("name").endsWith(".apk", ignoreCase = true)) {
                            apkUrl = asset.getString("browser_download_url")
                            break
                        }
                    }

                    val hasUpdate = isNewerVersion(latestTag, currentVersion) && apkUrl.isNotEmpty()
                    runOnUiThread {
                        if (::webView.isInitialized) {
                            webView.evaluateJavascript(
                                "window.onUpdateCheckResult($hasUpdate, '$latestTag', '$apkUrl')",
                                null
                            )
                        }
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        if (::webView.isInitialized) {
                            webView.evaluateJavascript(
                                "window.onUpdateCheckResult(false, '$currentVersion', '')",
                                null
                            )
                        }
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun downloadUpdate(apkUrl: String) {
            if (apkUrl.isBlank()) return
            Thread {
                try {
                    val conn = URL(apkUrl).openConnection() as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.setRequestProperty("User-Agent", "Fras-31EQ-Android-App")
                    conn.instanceFollowRedirects = true
                    conn.connectTimeout = 15000
                    conn.readTimeout = 30000

                    val totalBytes = conn.contentLength.toLong().coerceAtLeast(1L)
                    val outDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: cacheDir
                    val outFile = File(outDir, "Fras-31EQ-update.apk")

                    conn.inputStream.use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buffer = ByteArray(8192)
                            var bytesRead: Int
                            var downloadedBytes = 0L
                            var lastPct = -1

                            while (input.read(buffer).also { bytesRead = it } != -1) {
                                output.write(buffer, 0, bytesRead)
                                downloadedBytes += bytesRead
                                val pct = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    runOnUiThread {
                                        if (::webView.isInitialized) {
                                            webView.evaluateJavascript("window.onUpdateDownloadProgress($pct)", null)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    downloadedApkFile = outFile
                    runOnUiThread {
                        if (::webView.isInitialized) {
                            webView.evaluateJavascript("window.onUpdateDownloadProgress(100)", null)
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Gagal mengunduh update: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun installDownloadedUpdate() {
            val apkFile = downloadedApkFile ?: return
            if (!apkFile.exists()) return
            runOnUiThread {
                try {
                    val apkUri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${packageName}.fileprovider",
                        apkFile
                    )
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(apkUri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Gagal membuka installer: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onDestroy() {
        dspService?.setRtaListener(null)
        try {
            youtubeWebView?.destroy()
        } catch (_: Exception) {
        }
        if (isServiceBound) {
            try {
                unbindService(serviceConnection)
            } catch (_: Exception) {
            }
            isServiceBound = false
        }
        super.onDestroy()
    }
}
