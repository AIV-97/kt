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
import android.media.projection.MediaProjectionManager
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
            dspService?.setCaptureStateListener { active ->
                runOnUiThread {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript("if(window.onNativePitchCaptureState){window.onNativePitchCaptureState($active);}", null)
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
            dspService?.setCaptureStateListener(null)
            dspService = null
            isServiceBound = false
        }
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, FrasDspService::class.java).apply {
                action = FrasDspService.ACTION_START_PITCH_CAPTURE
                putExtra(FrasDspService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(FrasDspService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(this, "YouTube Live Pitch Capture Aktif!", Toast.LENGTH_SHORT).show()
        } else {
            runOnUiThread {
                if (::webView.isInitialized) {
                    webView.evaluateJavascript("if(window.onNativePitchCaptureState){window.onNativePitchCaptureState(false);}", null)
                }
            }
            Toast.makeText(this, "Izin tangkap audio sistem dibatalkan", Toast.LENGTH_SHORT).show()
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

                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "audio/*"
                    }
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Pilih File Audio"))
                    return true
                }
            }

            webView.addJavascriptInterface(AndroidDspBridge(), "AndroidDSP")
            // Muat index.html dengan HTTPS Origin agar YouTube Embed tidak terkena Error 153 (missing Referer)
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
                        bands = bands
                    )
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun setPitchSemitones(semitones: Int) {
            runOnUiThread {
                dspService?.updatePitchSemitones(semitones)
            }
        }

        @JavascriptInterface
        fun toggleSystemPitchCapture() {
            runOnUiThread {
                if (dspService?.isSystemPitchCaptureActive() == true) {
                    val stopIntent = Intent(this@MainActivity, FrasDspService::class.java).apply {
                        action = FrasDspService.ACTION_STOP_PITCH_CAPTURE
                    }
                    startService(stopIntent)
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
                    } else {
                        Toast.makeText(this@MainActivity, "Membutuhkan Android 10+ untuk tangkap audio YouTube", Toast.LENGTH_LONG).show()
                    }
                }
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