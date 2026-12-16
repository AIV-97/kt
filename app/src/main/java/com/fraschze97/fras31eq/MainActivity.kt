package com.fraschze97.fras31eq

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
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
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var dspService: FrasDspService? = null
    private var isServiceBound = false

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
            dspService?.initGlobalVisualizer()
            val isNativeSo = dspService?.isNativeSoLoaded() == true
            runOnUiThread {
                if (::webView.isInitialized) {
                    webView.evaluateJavascript(
                        "if(typeof syncNativeAndroidDsp==='function'){syncNativeAndroidDsp();}if(window.onNativeEngineStatus){window.onNativeEngineStatus($isNativeSo);}",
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
        // Modern Edge-to-Edge System Bar styling (menggantikan statusBarColor & navigationBarColor yang deprecated)
        val darkBarStyle = SystemBarStyle.dark(Color.parseColor("#060811"))
        enableEdgeToEdge(
            statusBarStyle = darkBarStyle,
            navigationBarStyle = darkBarStyle
        )
        super.onCreate(savedInstanceState)

        // Modern OnBackPressedDispatcher (menggantikan onBackPressed() yang deprecated)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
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
            setContentView(rootContainer)

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            }

            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val url = request?.url ?: return null
                    if (url.host == "fras31eq.studio.app" && url.path?.endsWith(".mp3", ignoreCase = true) == true) {
                        val fileName = url.lastPathSegment ?: "ausio.mp3"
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

        requestRequiredPermissions()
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

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            startAndBindDspServiceSafely()
            dspService?.initGlobalVisualizer()
        }
    }

    inner class AndroidDspBridge {
        @JavascriptInterface
        fun isNativeCxxLoaded(): Boolean {
            return NativeDspEngine.isLoaded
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
    }

    override fun onDestroy() {
        dspService?.setRtaListener(null)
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
