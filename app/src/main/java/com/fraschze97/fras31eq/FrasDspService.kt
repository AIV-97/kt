package com.fraschze97.fras31eq

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.media.audiofx.Visualizer
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap

class FrasDspService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): FrasDspService = this@FrasDspService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val isoFrequencies = floatArrayOf(
        20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
        200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
        2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f
    )

    // Menyimpan efek DSP untuk sesi global (0) maupun setiap sesi audio aplikasi lain (YouTube, Spotify, dll.)
    private data class SessionEffects(
        var dp: DynamicsProcessing? = null,
        var eq: Equalizer? = null,
        var bb: BassBoost? = null,
        var virt: Virtualizer? = null
    )

    private val sessionEffectsMap = ConcurrentHashMap<Int, SessionEffects>()
    private var audioVisualizer: Visualizer? = null
    private var rtaCallback: ((String) -> Unit)? = null

    private var dspEnabled = true
    private var limiterEnabled = true
    private var masterEqGain = 0f
    private var clarityPercent = 25
    private var bassBoostPercent = 20
    private var stereoWidthPercent = 100
    private val bandGains = FloatArray(31) { 0f }

    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
            if (sessionId <= 0) return

            if (action == AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION) {
                attachEffectsToSession(sessionId)
            } else if (action == AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION) {
                releaseSessionEffects(sessionId)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundServiceWithNotification()
        registerAudioSessionListeners()
        // Pasang efek pada global output mix (session 0)
        attachEffectsToSession(0)
        initGlobalVisualizer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundServiceWithNotification()
        if (!sessionEffectsMap.containsKey(0)) {
            attachEffectsToSession(0)
        }
        if (audioVisualizer == null) {
            initGlobalVisualizer()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun setRtaListener(listener: ((String) -> Unit)?) {
        rtaCallback = listener
        if (listener != null && audioVisualizer == null) {
            initGlobalVisualizer()
        }
    }

    private fun startForegroundServiceWithNotification() {
        val channelId = "fras_31eq_global_dsp_channel"
        val manager = getSystemService(NotificationManager::class.java)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Fras-31EQ Global Audio DSP",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Menjaga 31-Band Equalizer aktif di YouTube & pemutar musik"
                setShowBadge(false)
            }
            manager?.createNotificationChannel(channel)
        }

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Fras-31EQ Studio Pro • Global DSP Aktif")
            .setContentText("Memproses audio sistem (YouTube, Musik & Streaming)")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        startForeground(1031, notification)
    }

    private fun registerAudioSessionListeners() {
        try {
            val filter = IntentFilter().apply {
                addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(sessionReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(sessionReceiver, filter)
            }
        } catch (_: Exception) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                playbackCallback = object : AudioManager.AudioPlaybackCallback() {
                    override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                        super.onPlaybackConfigChanged(configs)
                        // Pastikan efek tetap aktif saat aplikasi lain mulai memutar audio
                        attachEffectsToSession(0)
                    }
                }
                audioManager?.registerAudioPlaybackCallback(playbackCallback!!, mainHandler)
            } catch (_: Exception) {
            }
        }
    }

    private fun attachEffectsToSession(sessionId: Int) {
        if (sessionEffectsMap.containsKey(sessionId)) {
            applyParametersToSession(sessionEffectsMap[sessionId]!!)
            return
        }

        val effects = SessionEffects()
        var attached = false

        // 1. Coba DynamicsProcessing 31-Band (Android 9+ / API 28+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val config = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2, // Stereo
                    true, // PreEQ aktif
                    31, // 31-Band ISO
                    false, 0, // MBC nonaktif agar ringan & bebas konflik
                    false, 0, // PostEQ nonaktif agar tidak ditolak HAL audio
                    true // Brickwall Limiter aktif
                ).build()

                val dp = DynamicsProcessing(Int.MAX_VALUE, sessionId, config)
                dp.enabled = dspEnabled
                effects.dp = dp
                attached = true
            } catch (_: Exception) {
                effects.dp = null
            }
        }

        // 2. Fallback Equalizer jika DynamicsProcessing tidak didukung
        if (!attached) {
            try {
                effects.eq = Equalizer(Int.MAX_VALUE, sessionId).apply { enabled = dspEnabled }
                attached = true
            } catch (_: Exception) {
            }
        }

        // 3. Selalu pasang BassBoost & Virtualizer (3D Stereo Widener) agar tab Clarity & FX terasa maksimal
        try {
            effects.bb = BassBoost(Int.MAX_VALUE, sessionId).apply { enabled = dspEnabled }
            attached = true
        } catch (_: Exception) {
        }
        try {
            effects.virt = Virtualizer(Int.MAX_VALUE, sessionId).apply { enabled = dspEnabled }
            attached = true
        } catch (_: Exception) {
        }

        if (attached) {
            sessionEffectsMap[sessionId] = effects
            applyParametersToSession(effects)
        }
    }

    fun initGlobalVisualizer() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        try {
            audioVisualizer?.release()
            val vis = Visualizer(0)
            vis.enabled = false
            val captureRange = Visualizer.getCaptureSizeRange()
            vis.captureSize = captureRange[1].coerceAtMost(1024)
            vis.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}

                override fun onFftDataCapture(visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                    val cb = rtaCallback ?: return
                    if (fft == null || fft.size < 4) return

                    // Hitung 64 titik magnitudo spektrum logaritmik untuk dikirim ke RTA Canvas
                    val bins = 64
                    val sb = StringBuilder("[")
                    val halfLen = fft.size / 2
                    for (i in 0 until bins) {
                        val norm = i.toFloat() / (bins - 1)
                        val binIdx = (1 + (Math.pow(halfLen.toDouble() - 1.0, norm.toDouble())).toInt()).coerceIn(1, halfLen - 1)
                        val re = fft[binIdx * 2].toFloat()
                        val im = fft[binIdx * 2 + 1].toFloat()
                        val mag = kotlin.math.hypot(re, im) / 128f
                        val scaled = (mag * (0.85f + norm * 1.4f)).coerceIn(0f, 1f)
                        if (i > 0) sb.append(',')
                        sb.append(String.format(java.util.Locale.US, "%.3f", scaled))
                    }
                    sb.append(']')
                    cb(sb.toString())
                }
            }, Visualizer.getMaxCaptureRate() / 2, false, true)
            vis.enabled = true
            audioVisualizer = vis
        } catch (_: Exception) {
        }
    }

    fun updateAllFromJs(
        enabled: Boolean,
        limiter: Boolean,
        masterDb: Float,
        clarity: Int,
        bass: Int,
        width: Int,
        bands: FloatArray
    ) {
        dspEnabled = enabled
        limiterEnabled = limiter
        masterEqGain = masterDb
        clarityPercent = clarity
        bassBoostPercent = bass
        stereoWidthPercent = width
        for (i in 0 until minOf(31, bands.size)) {
            bandGains[i] = bands[i]
        }

        if (sessionEffectsMap.isEmpty()) {
            attachEffectsToSession(0)
        } else {
            sessionEffectsMap.values.forEach { applyParametersToSession(it) }
        }
    }

    private fun applyParametersToSession(effects: SessionEffects) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && effects.dp != null) {
            try {
                val dp = effects.dp ?: return
                dp.enabled = dspEnabled
                dp.setInputGainAllChannelsTo(if (dspEnabled) masterEqGain else 0f)

                val subBoostDb = (bassBoostPercent / 100f) * 9.5f
                val airBoostDb = (clarityPercent / 100f) * 11.0f

                for (i in 0 until 31) {
                    val freq = isoFrequencies[i]
                    val highCutoff = if (i == 30) 20000f else (freq + isoFrequencies[i + 1]) * 0.5f

                    var extraDb = 0f
                    if (freq <= 100f) {
                        extraDb += subBoostDb * (1f - (freq / 120f)).coerceIn(0f, 1f)
                    }
                    if (freq >= 2500f) {
                        extraDb += airBoostDb * ((freq - 2000f) / 14000f).coerceIn(0f, 1f)
                    }

                    val totalGain = (bandGains[i] + extraDb).coerceIn(-15f, 15f)
                    val band = DynamicsProcessing.EqBand(true, highCutoff, totalGain)
                    dp.setPreEqBandAllChannelsTo(i, band)
                }

                val limiter = DynamicsProcessing.Limiter(
                    true,
                    limiterEnabled,
                    0,
                    2f,
                    60f,
                    if (limiterEnabled) 10f else 1f,
                    if (limiterEnabled) -1.0f else 0f,
                    0f
                )
                dp.setLimiterAllChannelsTo(limiter)
            } catch (_: Exception) {
            }
        } else {
            // Fallback Equalizer jika DynamicsProcessing tidak tersedia
            try {
                effects.eq?.let { eq ->
                    eq.enabled = dspEnabled
                    val numBands = eq.numberOfBands.toInt()
                    val range = eq.bandLevelRange
                    val minMb = range[0].toFloat()
                    val maxMb = range[1].toFloat()

                    for (b in 0 until numBands) {
                        val centerHz = eq.getCenterFreq(b.toShort()) / 1000f
                        val nearestIdx = isoFrequencies.indices.minByOrNull { kotlin.math.abs(isoFrequencies[it] - centerHz) } ?: 0
                        var extraDb = 0f
                        if (centerHz <= 120f) extraDb += (bassBoostPercent / 100f) * 6f
                        if (centerHz >= 3000f) extraDb += (clarityPercent / 100f) * 7f
                        val targetDb = (bandGains[nearestIdx] + masterEqGain + extraDb).coerceIn(-12f, 12f)
                        val targetMb = ((targetDb / 12f) * maxMb).coerceIn(minMb, maxMb).toInt().toShort()
                        eq.setBandLevel(b.toShort(), targetMb)
                    }
                }
            } catch (_: Exception) {
            }
        }

        // Terapkan Native BassBoost & 3D Stereo Virtualizer secara paralel untuk efek Sub-Bass & Stereo Width
        try {
            effects.bb?.let { bb ->
                bb.enabled = dspEnabled && bassBoostPercent > 0
                if (bb.strengthSupported) {
                    bb.setStrength((bassBoostPercent * 10).coerceIn(0, 1000).toShort())
                }
            }
        } catch (_: Exception) {
        }
        try {
            effects.virt?.let { virt ->
                virt.enabled = dspEnabled && stereoWidthPercent != 100
                if (virt.strengthSupported) {
                    val virtStrength = (((stereoWidthPercent - 100).coerceAtLeast(0)) * 20).coerceIn(0, 1000).toShort()
                    virt.setStrength(virtStrength)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseSessionEffects(sessionId: Int) {
        val effects = sessionEffectsMap.remove(sessionId) ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                effects.dp?.release()
            }
            effects.eq?.release()
            effects.bb?.release()
            effects.virt?.release()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(sessionReceiver)
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && playbackCallback != null) {
            try {
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                audioManager?.unregisterAudioPlaybackCallback(playbackCallback!!)
            } catch (_: Exception) {
            }
        }
        try {
            audioVisualizer?.release()
            audioVisualizer = null
        } catch (_: Exception) {
        }
        sessionEffectsMap.keys.toList().forEach { releaseSessionEffects(it) }
        super.onDestroy()
    }
}
