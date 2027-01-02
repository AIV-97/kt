package com.fraschze97.fras31eq

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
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
import androidx.core.view.WindowInsetsControllerCompat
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
    private lateinit var youtubeOverlay: LinearLayout
    private lateinit var youtubeWebView: WebView
    private lateinit var fullscreenContainer: FrameLayout
    private var customVideoView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var isYoutubeLoaded = false

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var dspService: FrasDspService? = null
    private var isServiceBound = false
    private var downloadedApkFile: File? = null
    private var bgWakeLock: PowerManager.WakeLock? = null

    private val ytRemoteCmdReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != FrasDspService.ACTION_YT_REMOTE_CMD) return
            when (intent.getStringExtra(FrasDspService.EXTRA_YT_CMD)) {
                "PLAY_PAUSE" -> executeYoutubePlayPause()
                "STOP" -> executeYoutubeStop()
            }
        }
    }

    /**
     * Subclass WebView agar YouTube tetap memutar audio saat layar mati atau app di-minimize
     */
    private class BackgroundWebView(context: Context) : WebView(context) {
        override fun onWindowVisibilityChanged(visibility: Int) {
            if (visibility != View.GONE && visibility != View.INVISIBLE) {
                super.onWindowVisibilityChanged(visibility)
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? FrasDspService.LocalBinder
            dspService = localBinder?.getService()
            isServiceBound = true
            dspService?.setRtaListener { fftJson ->
                runOnUiThread {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript("if(window.updateNativeRta){window.updateNativeRta($fftJson);}", null)
                    }
                }
            }
            dspService?.setPlaybackStateListener { isPlaying ->
                runOnUiThread {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript("if(window.onExternalPlaybackState){window.onExternalPlaybackState($isPlaying);}", null)
                    }
                }
            }
            dspService?.setDeviceProfileListener { profile ->
                runOnUiThread {
                    if (::webView.isInitialized) {
                        val safeProfile = profile.replace("'", "\\'")
                        webView.evaluateJavascript("if(window.onAudioDeviceProfileChanged){window.onAudioDeviceProfileChanged('$safeProfile');}", null)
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
            dspService?.setPlaybackStateListener(null)
            dspService?.setDeviceProfileListener(null)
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
        // Izinkan rotasi layar penuh (Portrait & Landscape)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR

        val transparentBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(
            statusBarStyle = transparentBarStyle,
            navigationBarStyle = transparentBarStyle
        )
        super.onCreate(savedInstanceState)

        // Acquire Partial WakeLock agar pemutaran audio YouTube tidak berhenti saat layar mati
        acquireBackgroundWakeLock()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customVideoView != null) {
                    hideYoutubeFullscreen()
                } else if (::youtubeOverlay.isInitialized && youtubeOverlay.visibility == View.VISIBLE) {
                    if (youtubeWebView.canGoBack()) {
                        youtubeWebView.goBack()
                    } else {
                        youtubeOverlay.visibility = View.GONE
                    }
                } else if (::webView.isInitialized && webView.canGoBack()) {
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
                // Biarkan atas (status bar) transparan penuh tanpa padding gelap solid
                view.setPadding(insets.left, 0, insets.right, insets.bottom)
                if (::youtubeOverlay.isInitialized && youtubeOverlay.childCount > 0) {
                    val ytBar = youtubeOverlay.getChildAt(0)
                    ytBar?.setPadding(24, insets.top + 16, 24, 16)
                }
                WindowInsetsCompat.CONSUMED
            }

            // 1. Main DSP WebView
            webView = WebView(this).apply {
                setBackgroundColor(Color.parseColor("#060811"))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            rootContainer.addView(webView)

            // 2. Native Embedded YouTube Overlay (No iframe restrictions!)
            youtubeOverlay = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#0A0D16"))
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }

            val ytTopBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(24, 16, 24, 16)
                setBackgroundColor(Color.parseColor("#111624"))
            }

            val ytSearchInput = EditText(this).apply {
                hint = "Cari lagu di YouTube..."
                setHintTextColor(Color.parseColor("#8892A8"))
                setTextColor(Color.WHITE)
                textSize = 13f
                setSingleLine(true)
                setBackgroundColor(Color.parseColor("#1C2338"))
                setPadding(28, 18, 28, 18)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = 14
                }
            }

            val ytSearchBtn = Button(this).apply {
                text = "Cari"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#FF3B30"))
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = 10
                }
                setOnClickListener {
                    val q = ytSearchInput.text.toString().trim()
                    if (q.isNotEmpty()) {
                        isYoutubeLoaded = true
                        youtubeWebView.loadUrl("https://m.youtube.com/results?search_query=${Uri.encode(q)}")
                    }
                }
            }

            val ytCloseBtn = Button(this).apply {
                text = "Atur EQ"
                setTextColor(Color.parseColor("#5AC8FA"))
                setBackgroundColor(Color.parseColor("#1D2A44"))
                textSize = 12f
                setOnClickListener {
                    youtubeOverlay.visibility = View.GONE
                    webView.evaluateJavascript("if(typeof showToast==='function'){showToast('YouTube berjalan di latar belakang • Atur EQ');}", null)
                }
            }

            ytTopBar.addView(ytSearchInput)
            ytTopBar.addView(ytSearchBtn)
            ytTopBar.addView(ytCloseBtn)
            youtubeOverlay.addView(ytTopBar)

            youtubeWebView = BackgroundWebView(this).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
                addJavascriptInterface(object {
                    @JavascriptInterface
                    fun onYtPlaybackState(isPlaying: Boolean) {
                        runOnUiThread {
                            dspService?.updateYoutubePlayingState(isPlaying)
                            if (::webView.isInitialized) {
                                webView.evaluateJavascript(
                                    "if(window.onYtControlState){window.onYtControlState($isPlaying);}",
                                    null
                                )
                            }
                        }
                    }
                }, "AndroidYT")
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                settings.userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                webViewClient = object : WebViewClient() {
                    private val adHosts = listOf(
                        "doubleclick.net",
                        "googlesyndication.com",
                        "googleadservices.com",
                        "adservice.google.com",
                        "pagead2.googlesyndication.com",
                        "youtube.com/pagead",
                        "youtube.com/api/stats/ads"
                    )

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val urlStr = request?.url?.toString()?.lowercase() ?: return super.shouldInterceptRequest(view, request)
                        if (adHosts.any { urlStr.contains(it) }) {
                            return WebResourceResponse("text/plain", "UTF-8", "".byteInputStream())
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val adBlockJs = """
                            (function(){
                                if(window.__frasYtAdBlock) return;
                                window.__frasYtAdBlock = true;
                                try {
                                    Object.defineProperty(document, 'hidden', { get: function(){ return false; } });
                                    Object.defineProperty(document, 'visibilityState', { get: function(){ return 'visible'; } });
                                    document.addEventListener('visibilitychange', function(e){ e.stopImmediatePropagation(); }, true);
                                } catch(_) {}
                                var style = document.createElement('style');
                                style.textContent = 'ytm-promoted-sparkles-web-renderer,ytm-companion-ad-renderer,ytm-promoted-video-renderer,.ad-showing .video-ads,ytm-statement-banner-renderer{display:none!important;}';
                                document.head && document.head.appendChild(style);
                                setInterval(function(){
                                    var skip = document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button');
                                    if(skip) skip.click();
                                    var adOverlay = document.querySelector('.ad-showing video');
                                    if(adOverlay && isFinite(adOverlay.duration) && adOverlay.duration > 0){
                                        adOverlay.currentTime = adOverlay.duration;
                                    }
                                    var v = document.querySelector('video');
                                    if(v && !v.__frasStateHooked){
                                        v.__frasStateHooked = true;
                                        var report = function(){
                                            if(window.AndroidYT && window.AndroidYT.onYtPlaybackState){
                                                window.AndroidYT.onYtPlaybackState(!v.paused && !v.ended);
                                            }
                                        };
                                        v.addEventListener('play', report);
                                        v.addEventListener('playing', report);
                                        v.addEventListener('pause', report);
                                        v.addEventListener('ended', report);
                                        report();
                                    }
                                }, 400);
                            })();
                        """.trimIndent()
                        view?.evaluateJavascript(adBlockJs, null)
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest?) {
                        runOnUiThread { request?.grant(request.resources) }
                    }

                    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                        if (view == null) return
                        if (customVideoView != null) {
                            callback?.onCustomViewHidden()
                            return
                        }
                        customVideoView = view
                        customViewCallback = callback
                        fullscreenContainer.addView(
                            view,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT
                            )
                        )
                        fullscreenContainer.visibility = View.VISIBLE
                        youtubeOverlay.visibility = View.GONE
                        WindowInsetsControllerCompat(window, fullscreenContainer).let { controller ->
                            controller.hide(WindowInsetsCompat.Type.systemBars())
                            controller.systemBarsBehavior =
                                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        }
                    }

                    override fun onHideCustomView() {
                        hideYoutubeFullscreen()
                    }
                }
            }
            youtubeOverlay.addView(youtubeWebView)
            rootContainer.addView(youtubeOverlay)

            // 3. Container Fullscreen Video YouTube (Immersive Landscape/Portrait)
            fullscreenContainer = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            rootContainer.addView(fullscreenContainer)

            setContentView(rootContainer)

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }

            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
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
                                    "Content-Range" to "bytes $start-$end/$totalLength",
                                    "Access-Control-Allow-Origin" to "*",
                                    "Access-Control-Allow-Headers" to "Range"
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
                                    "Content-Length" to totalLength.toString(),
                                    "Access-Control-Allow-Origin" to "*",
                                    "Access-Control-Allow-Headers" to "Range"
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

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val appVer = getInstalledAppVersion()
                    webView.evaluateJavascript(
                        "if(window.setInstalledAppVersion){window.setInstalledAppVersion('$appVer');}",
                        null
                    )
                    if (isServiceBound) {
                        val isNativeSo = dspService?.isNativeSoLoaded() == true
                        webView.evaluateJavascript(
                            "if(typeof syncNativeAndroidDsp==='function'){syncNativeAndroidDsp();}if(window.onNativeEngineStatus){window.onNativeEngineStatus($isNativeSo);}",
                            null
                        )
                    }
                }
            }

            webView.webChromeClient = object : WebChromeClient() {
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

                    val mimeTypes = fileChooserParams?.acceptTypes?.filter { !it.isNullOrBlank() } ?: emptyList()
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (mimeTypes.any { it.startsWith("image") }) "image/*" else "audio/*"
                    }
                    try {
                        fileChooserLauncher.launch(intent)
                    } catch (_: Exception) {
                        this@MainActivity.filePathCallback = null
                        return false
                    }
                    return true
                }
            }

            webView.addJavascriptInterface(DspJsBridge(), "AndroidDSP")
            webView.loadUrl("file:///android_asset/index.html")

            HeadTrackingSpatialManager.setUiListener { yawDeg ->
                dspService?.updateHeadTrackingFromJs(true, yawDeg)
                val rounded = yawDeg.toInt()
                runOnUiThread {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript(
                            "if(window.onHeadYawUpdated){window.onHeadYawUpdated($rounded);}",
                            null
                        )
                    }
                }
            }

            val filter = IntentFilter(FrasDspService.ACTION_YT_REMOTE_CMD)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(ytRemoteCmdReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(ytRemoteCmdReceiver, filter)
            }

            requestAppPermissions()
            startAndBindDspServiceSafely()
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal memuat tampilan: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        acquireBackgroundWakeLock()
        if (::webView.isInitialized) {
            webView.onResume()
        }
        if (::youtubeWebView.isInitialized) {
            youtubeWebView.onResume()
        }
        if (!isServiceBound) {
            startAndBindDspServiceSafely()
        } else {
            dspService?.initGlobalVisualizer()
        }
    }

    override fun onPause() {
        super.onPause()
        // Jangan pause youtubeWebView agar audio tetap jalan di background
        if (::webView.isInitialized) {
            webView.evaluateJavascript(
                "if(typeof syncNativeAndroidDsp==='function'){syncNativeAndroidDsp();}",
                null
            )
        }
    }

    private fun acquireBackgroundWakeLock() {
        try {
            if (bgWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                bgWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Fras31EQ::BackgroundAudioLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (bgWakeLock?.isHeld == false) {
                bgWakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun hideYoutubeFullscreen() {
        runOnUiThread {
            if (customVideoView == null) return@runOnUiThread
            fullscreenContainer.removeView(customVideoView)
            fullscreenContainer.visibility = View.GONE
            customVideoView = null
            customViewCallback?.onCustomViewHidden()
            customViewCallback = null
            youtubeOverlay.visibility = View.VISIBLE
            WindowInsetsControllerCompat(window, fullscreenContainer).show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun executeYoutubePlayPause() {
        runOnUiThread {
            if (::youtubeWebView.isInitialized && isYoutubeLoaded) {
                val js = "(function(){var v=document.querySelector('video');if(v){if(v.paused){v.play();return 'PLAY';}else{v.pause();return 'PAUSE';}}return 'NONE';})();"
                youtubeWebView.evaluateJavascript(js) { res ->
                    val state = res?.replace("\"", "") ?: "NONE"
                    if (state == "PLAY" || state == "PAUSE") {
                        val isPlaying = state == "PLAY"
                        dspService?.updateYoutubePlayingState(isPlaying)
                        webView.evaluateJavascript("if(window.onYtControlState){window.onYtControlState($isPlaying);}", null)
                    }
                }
            }
        }
    }

    private fun executeYoutubeStop() {
        runOnUiThread {
            if (::youtubeWebView.isInitialized && isYoutubeLoaded) {
                youtubeWebView.evaluateJavascript(
                    "(function(){var v=document.querySelector('video');if(v){v.pause();v.currentTime=0;}})();",
                    null
                )
                dspService?.updateYoutubePlayingState(false)
                webView.evaluateJavascript("if(window.onYtControlState){window.onYtControlState(false);}", null)
            }
        }
    }

    private fun getInstalledAppVersion(): String {
        return try {
            val pInfo = packageManager.getPackageInfo(packageName, 0)
            pInfo.versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
    }

    private fun normalizeVersionParts(ver: String): List<Int> {
        return ver.trim()
            .removePrefix("v")
            .removePrefix("V")
            .split(".", "-", "_")
            .mapNotNull { it.toIntOrNull() }
    }

    private fun isRemoteVersionNewer(remoteVer: String, localVer: String): Boolean {
        val rParts = normalizeVersionParts(remoteVer)
        val lParts = normalizeVersionParts(localVer)
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }

    private fun requestAppPermissions() {
        val permsToRequest = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                permsToRequest.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permsToRequest.add(Manifest.permission.RECORD_AUDIO)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            permsToRequest.add(Manifest.permission.CAMERA)
        }
        if (permsToRequest.isNotEmpty()) {
            permissionLauncher.launch(permsToRequest.toTypedArray())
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
        }
    }

    inner class DspJsBridge {
        @JavascriptInterface
        fun openNativeYoutube() {
            runOnUiThread {
                youtubeOverlay.visibility = View.VISIBLE
                if (!isYoutubeLoaded) {
                    isYoutubeLoaded = true
                    youtubeWebView.loadUrl("https://m.youtube.com/results?search_query=audio+bass+boosted+flac+hq")
                }
            }
        }

        @JavascriptInterface
        fun youtubePlayPause() {
            executeYoutubePlayPause()
        }

        @JavascriptInterface
        fun youtubeStop() {
            executeYoutubeStop()
        }

        @JavascriptInterface
        fun isNativeCxxLoaded(): Boolean {
            return dspService?.isNativeSoLoaded() == true
        }

        @JavascriptInterface
        fun getAppVersion(): String {
            return getInstalledAppVersion()
        }

        @JavascriptInterface
        fun checkForUpdate(currentVersion: String) {
            Thread {
                try {
                    val conn = (URL(GITHUB_API_LATEST_RELEASE).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 10000
                        setRequestProperty("Accept", "application/vnd.github.v3+json")
                        setRequestProperty("User-Agent", "Fras31EQ-Studio-Updater")
                    }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        val errMsg = "HTTP $code dari GitHub"
                        runOnUiThread {
                            webView.evaluateJavascript("if(window.onUpdateCheckResult){window.onUpdateCheckResult(false,'','$errMsg');}", null)
                        }
                        return@Thread
                    }
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    val latestTag = json.optString("tag_name", "").trim()
                    val assets = json.optJSONArray("assets")
                    var apkDownloadUrl = ""
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val assetName = asset.optString("name", "")
                            if (assetName.endsWith(".apk", ignoreCase = true)) {
                                apkDownloadUrl = asset.optString("browser_download_url", "")
                                break
                            }
                        }
                    }

                    val localVer = getInstalledAppVersion()
                    val effectiveLocal = if (currentVersion.isNotBlank() && isRemoteVersionNewer(currentVersion, localVer)) {
                        localVer
                    } else {
                        localVer
                    }
                    val hasUpdate = latestTag.isNotEmpty() && isRemoteVersionNewer(latestTag, effectiveLocal)
                    val safeTag = latestTag.replace("'", "\\'")
                    val safeUrl = apkDownloadUrl.replace("'", "\\'")
                    runOnUiThread {
                        webView.evaluateJavascript(
                            "if(window.onUpdateCheckResult){window.onUpdateCheckResult($hasUpdate,'$safeTag','$safeUrl');}",
                            null
                        )
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        webView.evaluateJavascript("if(window.onUpdateCheckResult){window.onUpdateCheckResult(false,'','');}", null)
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun downloadUpdate(apkUrl: String) {
            if (apkUrl.isBlank()) return
            Thread {
                try {
                    val outDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: cacheDir
                    if (!outDir.exists()) outDir.mkdirs()
                    val outFile = File(outDir, "fras31eq-update.apk")
                    if (outFile.exists()) outFile.delete()

                    val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 15000
                        readTimeout = 30000
                        setRequestProperty("User-Agent", "Fras31EQ-Studio-Updater")
                    }
                    val totalSize = conn.contentLength.toLong()
                    conn.inputStream.use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buffer = ByteArray(8192)
                            var bytesRead: Int
                            var downloaded = 0L
                            var lastPct = -1
                            while (input.read(buffer).also { bytesRead = it } != -1) {
                                output.write(buffer, 0, bytesRead)
                                downloaded += bytesRead
                                if (totalSize > 0L) {
                                    val pct = ((downloaded * 100L) / totalSize).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        runOnUiThread {
                                            webView.evaluateJavascript(
                                                "if(window.onUpdateDownloadProgress){window.onUpdateDownloadProgress($pct);}",
                                                null
                                            )
                                        }
                                    }
                                }
                            }
                            output.flush()
                        }
                    }

                    downloadedApkFile = outFile
                    runOnUiThread {
                        webView.evaluateJavascript(
                            "if(window.onUpdateDownloadProgress){window.onUpdateDownloadProgress(100);}",
                            null
                        )
                        installApkFile(outFile)
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Gagal unduh update: ${e.message}", Toast.LENGTH_SHORT).show()
                        webView.evaluateJavascript("if(window.onUpdateCheckResult){window.onUpdateCheckResult(false,'','');}", null)
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun installDownloadedUpdate() {
            val file = downloadedApkFile
                ?: File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: cacheDir, "fras31eq-update.apk")
            if (file.exists()) {
                runOnUiThread { installApkFile(file) }
            }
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
            gainsJson: String
        ) {
            try {
                val arr = JSONArray(gainsJson)
                val bands = FloatArray(31)
                for (i in 0 until minOf(31, arr.length())) {
                    bands[i] = arr.optDouble(i, 0.0).toFloat()
                }
                dspService?.updateAllFromJs(
                    enabled,
                    limiter,
                    masterDb,
                    clarity,
                    bass,
                    width,
                    ampDriveDb,
                    tubeWarmth,
                    compThresholdDb,
                    compRatio,
                    compMakeupDb,
                    bands
                )
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun syncAudiophileSuite(
            enableCrossfeed: Boolean,
            cfStrength: Float,
            enableDsee: Boolean,
            dseeStrength: Float,
            enableLoudness: Boolean,
            volumeNorm: Float,
            width3d: Float
        ) {
            try {
                HiResDacManager.updateAudiophileSuite(
                    enableCrossfeed = enableCrossfeed,
                    crossfeedStrength = cfStrength.toDouble(),
                    enableDsee = enableDsee,
                    dseeStrength = dseeStrength.toDouble(),
                    enableFletcherMunson = enableLoudness,
                    volumeNorm = volumeNorm.toDouble(),
                    spatial3dWidth = width3d.toDouble()
                )
                dspService?.updateAudiophileSuiteFromJs(
                    enableCrossfeed = enableCrossfeed,
                    cfStrength = cfStrength,
                    enableDsee = enableDsee,
                    dseeStrength = dseeStrength,
                    enableLoudness = enableLoudness,
                    width3d = width3d
                )
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun syncFlagshipSuite(
            subHarmEnabled: Boolean,
            subHarmPercent: Int,
            dynEqEnabled: Boolean,
            dynEqThreshDb: Int,
            xoverEnabled: Boolean,
            xoverFreqHz: Int,
            xoverDelayMs: Float,
            xoverPhaseInverted: Boolean
        ) {
            try {
                dspService?.updateFlagshipSuiteFromJs(
                    subHarmEnabled = subHarmEnabled,
                    subHarmPercent = subHarmPercent,
                    dynEqEnabled = dynEqEnabled,
                    dynEqThreshDb = dynEqThreshDb,
                    xoverEnabled = xoverEnabled,
                    xoverFreqHz = xoverFreqHz,
                    xoverDelayMs = xoverDelayMs,
                    xoverPhaseInverted = xoverPhaseInverted
                )
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun getDacHardwareStatus(): String {
            return try {
                val info = HiResDacManager.inspectConnectedDac(this@MainActivity)
                JSONObject().apply {
                    put("chipFamily", info.detectedChipFamily)
                    put("deviceName", info.deviceName)
                    put("activeCodec", info.activeCodecName)
                    put("isUsbConnected", info.isUsbDacConnected)
                    put("isBtConnected", info.isBluetoothConnected)
                    put("sampleRate", info.maxSampleRateHz)
                    put("bitDepth", info.maxBitDepth)
                    put("bitPerfect", info.isBitPerfectSupported)
                }.toString()
            } catch (_: Exception) {
                "{}"
            }
        }

        @JavascriptInterface
        fun setHeadTrackingEnabled(enabled: Boolean) {
            runOnUiThread {
                if (enabled) {
                    val ok = HeadTrackingSpatialManager.startTracking(this@MainActivity)
                    dspService?.updateHeadTrackingFromJs(ok, 0f)
                    if (!ok) {
                        Toast.makeText(
                            this@MainActivity,
                            "Sensor Gyroscope/Rotation tidak tersedia di perangkat ini",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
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
                dspService?.updateHeadTrackingFromJs(true, 0f)
            }
        }

        @JavascriptInterface
        fun isDspActive(): Boolean = isServiceBound
    }

    private fun installApkFile(apkFile: File) {
        try {
            val apkUri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (e: Exception) {
            Toast.makeText(this, "Tidak bisa memasang APK: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(ytRemoteCmdReceiver)
        } catch (_: Exception) {
        }
        try {
            if (bgWakeLock?.isHeld == true) bgWakeLock?.release()
        } catch (_: Exception) {
        }
        HeadTrackingSpatialManager.stopTracking()
        if (isServiceBound) {
            dspService?.setRtaListener(null)
            dspService?.setPlaybackStateListener(null)
            dspService?.setDeviceProfileListener(null)
            try {
                unbindService(serviceConnection)
            } catch (_: Exception) {
            }
            isServiceBound = false
        }
        super.onDestroy()
    }
}