package com.fraschze97.fras31eq

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.audiofx.Visualizer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import org.json.JSONArray
import kotlin.math.hypot

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var dspService: FrasDspService? = null
    private var isServiceBound = false
    private var visualizer: Visualizer? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? FrasDspService.LocalBinder
            dspService = localBinder?.getService()
            isServiceBound = true
            runOnUiThread {
                if (::webView.isInitialized) {
                    webView.evaluateJavascript("if(typeof syncNativeAndroidDsp==='function'){syncNativeAndroidDsp();}", null)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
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
            setupGlobalRtaVisualizer()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.statusBarColor = Color.parseColor("#060811")
        window.navigationBarColor = Color.parseColor("#060811")

        try {
            val rootContainer = FrameLayout(this).apply {
                setBackgroundColor(Color.parseColor("#060811"))
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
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
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }

            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    if (url != null && (url.startsWith("https://t.me") || url.startsWith("https://www.tiktok.com"))) {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        } catch (_: Exception) {
                        }
                        return true
                    }
                    // Izinkan embed YouTube Karaoke dimuat di dalam WebView agar audio melewati DSP Pitch Shifter
                    return false
                }
            }

            webView.webChromeClient = object : WebChromeClient() {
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
            webView.loadUrl("file:///android_asset/index.html")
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
            setupGlobalRtaVisualizer()
        }
    }

    private fun setupGlobalRtaVisualizer() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        try {
            visualizer?.release()
            visualizer = Visualizer(0).apply {
                captureSize = Visualizer.getCaptureSizeRange()[1]
                setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}

                    override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        if (fft == null || fft.size < 4) return
                        val binCount = 64
                        val step = (fft.size / 2) / binCount
                        val normalized = FloatArray(binCount)
                        for (i in 0 until binCount) {
                            val idx = (i * step * 2).coerceAtMost(fft.size - 2)
                            val real = fft[idx].toFloat()
                            val imag = fft[idx + 1].toFloat()
                            val mag = hypot(real, imag) / 128f
                            normalized[i] = mag.coerceIn(0f, 1f)
                        }
                        val jsonBins = normalized.joinToString(prefix = "[", postfix = "]")
                        if (::webView.isInitialized) {
                            webView.post {
                                webView.evaluateJavascript("if(window.updateNativeRta){window.updateNativeRta($jsonBins);}", null)
                            }
                        }
                    }
                }, Visualizer.getMaxCaptureRate() / 2, false, true)
                enabled = true
            }
        } catch (_: Exception) {
        }
    }

    inner class AndroidDspBridge {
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
                val arr = JSONArray(bandsJson)
                val bands = FloatArray(31) { i ->
                    if (i < arr.length()) arr.getDouble(i).toFloat() else 0f
                }
                runOnUiThread {
                    dspService?.updateAllFromJs(enabled, limiter, masterDb, clarity, bass, width, bands)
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
    }

    override fun onDestroy() {
        try {
            visualizer?.enabled = false
            visualizer?.release()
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

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }
}
