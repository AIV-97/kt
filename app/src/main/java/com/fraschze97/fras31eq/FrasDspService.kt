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
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.PresetReverb
import android.media.audiofx.Visualizer
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

class FrasDspService : Service() {

    companion object {
        private const val CHANNEL_ID = "fras_31eq_dsp_channel"
        private const val NOTIFICATION_ID = 3101
        const val ACTION_TOGGLE_DSP = "com.fraschze97.fras31eq.ACTION_TOGGLE_DSP"
        const val ACTION_YT_PLAY_PAUSE = "com.fraschze97.fras31eq.ACTION_YT_PLAY_PAUSE"
        const val ACTION_YT_STOP = "com.fraschze97.fras31eq.ACTION_YT_STOP"
        const val ACTION_YT_REMOTE_CMD = "com.fraschze97.fras31eq.ACTION_YT_REMOTE_CMD"
        const val EXTRA_YT_CMD = "yt_cmd"

        @Volatile
        var isDspActiveGlobal: Boolean = true

        val ISO_FREQUENCIES = floatArrayOf(
            20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
            200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
            2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f
        )
    }

    inner class LocalBinder : Binder() {
        fun getService(): FrasDspService = this@FrasDspService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class SessionEffects(
        val dynamicsProcessing: DynamicsProcessing? = null,
        val legacyEqualizer: Equalizer? = null,
        val legacyBassBoost: BassBoost? = null,
        val spatialReverb: PresetReverb? = null
    ) {
        fun release() {
            try { dynamicsProcessing?.release() } catch (_: Exception) {}
            try { legacyEqualizer?.release() } catch (_: Exception) {}
            try { legacyBassBoost?.release() } catch (_: Exception) {}
            try { spatialReverb?.release() } catch (_: Exception) {}
        }
    }

    private var sessionEffectsMap = ConcurrentHashMap<Int, SessionEffects>()
    private var audioVisualizer: Visualizer? = null
    private var rtaCallback: ((String) -> Unit)? = null
    private var playbackStateCallback: ((Boolean) -> Unit)? = null
    @Volatile
    var isExternalPlaybackActive: Boolean = false
        private set

    private var dspEnabled = true
    private var limiterEnabled = true
    private var masterEqDb = 0f
    private var clarityPercent = 20
    private var bassBoostPercent = 15
    private var stereoWidthPercent = 100
    private var ampDriveDb = 0.0f
    private var tubeWarmthPercent = 0
    private var compThresholdDb = 0.0f
    private var compRatio = 1.0f
    private var compMakeupDb = 0.0f
    private val bandGains = FloatArray(31) { 0f }

    // Audiophile Suite State
    private var crossfeedEnabled = true
    private var crossfeedStrength = 0.30f
    private var dseeEnabled = true
    private var dseeStrength = 0.25f
    private var loudnessEnabled = true
    private var spatial3dWidth = 1.08f

    // Head-Tracking 3D State (disimpan tanpa memicu reconfigure DynamicsProcessing agar bebas tremolo)
    private var headTrackingEnabled = false
    private var headYawDeg = 0f

    private var activeDeviceProfile = "SPEAKER"
    private var nativeSoReady = false
    private var broadcastSoReady = false

    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var isYoutubePlayingNotif: Boolean = false

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
            if (sessionId <= 0) return

            if (action == AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION) {
                attachEffectsToSession(sessionId)
            } else if (action == AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION) {
                sessionEffectsMap.remove(sessionId)?.release()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        initNativeSoEngine()
        startForegroundNotification()
        registerAudioSessionObserver()
        registerAudioDeviceObserver()
        attachEffectsToSession(0)
        initGlobalVisualizer()
    }

    private fun getOptimalHardwareSampleRate(): Int {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val rateStr = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        return rateStr?.toIntOrNull()?.coerceIn(44100, 96000) ?: 48000
    }

    private fun initNativeSoEngine() {
        val sampleRate = getOptimalHardwareSampleRate()
        if (NativeDspEngine.isLoaded) {
            try {
                NativeDspEngine.nativeInit(sampleRate)
                nativeSoReady = true
                syncNativeSoParameters()
            } catch (_: Exception) {
                nativeSoReady = false
            }
        }
        if (BroadcastDspEngine.isLoaded) {
            try {
                BroadcastDspEngine.initEngine(sampleRate.toFloat())
                broadcastSoReady = true
                syncBroadcastParameters()
            } catch (_: Exception) {
                broadcastSoReady = false
            }
        }
        try {
            HiResDacManager.inspectConnectedDac(this)
        } catch (_: Exception) {
        }
    }

    private fun syncNativeSoParameters() {
        if (!nativeSoReady) return
        try {
            NativeDspEngine.nativeUpdateParams(
                dspEnabled,
                limiterEnabled,
                masterEqDb,
                clarityPercent.toFloat(),
                bassBoostPercent.toFloat(),
                stereoWidthPercent.toFloat(),
                ampDriveDb,
                tubeWarmthPercent.toFloat(),
                compThresholdDb,
                compRatio,
                compMakeupDb,
                bandGains
            )
        } catch (_: Exception) {
        }
    }

    private fun syncBroadcastParameters() {
        if (!broadcastSoReady) return
        try {
            BroadcastDspEngine.configureForLiveStreaming(
                enableBroadcast = dspEnabled,
                enableNoiseGate = true,
                enableDeEsser = true,
                iosAirClarityDb = (clarityPercent / 100f) * 4.0f,
                subHarmonicDepth = (bassBoostPercent / 100f) * 0.45f,
                stereoWidth = (stereoWidthPercent / 100f).coerceIn(0.8f, 1.35f),
                broadcastLoudnessBoostDb = (compMakeupDb * 0.6f).coerceIn(0f, 3.0f)
            )
        } catch (_: Exception) {
        }
    }

    fun isNativeSoLoaded(): Boolean = nativeSoReady
    fun isBroadcastSoLoaded(): Boolean = broadcastSoReady

    override fun onBind(intent: Intent?): IBinder = binder

    fun setRtaListener(listener: ((String) -> Unit)?) {
        rtaCallback = listener
        if (listener != null && audioVisualizer == null) {
            initGlobalVisualizer()
        }
    }

    fun setPlaybackStateListener(listener: ((Boolean) -> Unit)?) {
        playbackStateCallback = listener
        listener?.invoke(isExternalPlaybackActive)
    }

    fun initGlobalVisualizer() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        try {
            audioVisualizer?.enabled = false
            audioVisualizer?.release()
            audioVisualizer = null

            val vis = Visualizer(0)
            vis.enabled = false
            val captureRange = Visualizer.getCaptureSizeRange()
            vis.captureSize = captureRange[1].coerceAtMost(1024)
            // Gunakan SCALING_MODE_NORMALIZED agar sinyal FFT tetap terbaca penuh
            // meskipun volume HP dikecilkan atau dimatikan (0%).
            vis.scalingMode = Visualizer.SCALING_MODE_NORMALIZED
            vis.measurementMode = Visualizer.MEASUREMENT_MODE_NONE
            vis.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}

                override fun onFftDataCapture(visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                    val cb = rtaCallback ?: return
                    if (fft == null || fft.size < 4) return

                    val bins = 64
                    val halfLen = fft.size / 2
                    val sb = StringBuilder(420)
                    sb.append('[')
                    for (i in 0 until bins) {
                        val norm = i.toFloat() / (bins - 1)
                        val binIdx = (1 + (halfLen.toDouble() - 1.0).pow(norm.toDouble()).toInt()).coerceIn(1, halfLen - 1)
                        val re = fft[binIdx * 2].toFloat()
                        val im = fft[binIdx * 2 + 1].toFloat()
                        val mag = hypot(re, im) / 128f
                        val scaled = (mag * (0.9f + norm * 1.65f)).coerceIn(0f, 1f)
                        if (i > 0) sb.append(',')
                        sb.append(String.format(Locale.US, "%.3f", scaled))
                    }
                    sb.append(']')
                    cb(sb.toString())
                }
            }, Visualizer.getMaxCaptureRate(), false, true)
            vis.enabled = true
            audioVisualizer = vis
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_DSP -> {
                dspEnabled = !dspEnabled
                isDspActiveGlobal = dspEnabled
                syncNativeSoParameters()
                syncBroadcastParameters()
                sessionEffectsMap.values.forEach { applyParametersToSession(it) }
                updateNotificationContent()
            }
            ACTION_YT_PLAY_PAUSE -> {
                sendBroadcast(Intent(ACTION_YT_REMOTE_CMD).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_YT_CMD, "PLAY_PAUSE")
                })
            }
            ACTION_YT_STOP -> {
                isYoutubePlayingNotif = false
                updateNotificationContent()
                sendBroadcast(Intent(ACTION_YT_REMOTE_CMD).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_YT_CMD, "STOP")
                })
            }
        }
        return START_STICKY
    }

    fun updateYoutubePlayingState(isPlaying: Boolean) {
        if (isYoutubePlayingNotif != isPlaying) {
            isYoutubePlayingNotif = isPlaying
            updateNotificationContent()
        }
    }

    private fun buildNotification(): Notification {
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        val togglePendingIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, FrasDspService::class.java).apply { action = ACTION_TOGGLE_DSP },
            pendingFlags
        )
        val ytPlayPausePendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FrasDspService::class.java).apply { action = ACTION_YT_PLAY_PAUSE },
            pendingFlags
        )
        val ytStopPendingIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FrasDspService::class.java).apply { action = ACTION_YT_STOP },
            pendingFlags
        )

        val statusLabel = if (dspEnabled) "DSP AKTIF • $activeDeviceProfile" else "DSP BYPASSED"
        val actionLabel = if (dspEnabled) "Matikan DSP" else "Aktifkan DSP"
        val ytPlayLabel = if (isYoutubePlayingNotif) "Pause YT" else "Play YT"
        val ytPlayIcon = if (isYoutubePlayingNotif) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Fras-31EQ Studio Pro")
            .setContentText(statusLabel)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .addAction(0, actionLabel, togglePendingIntent)
            .addAction(ytPlayIcon, ytPlayLabel, ytPlayPausePendingIntent)
            .addAction(android.R.drawable.ic_delete, "Stop YT", ytStopPendingIntent)
            .build()
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Fras-31EQ Global DSP Engine",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "31-Band ISO Equalizer, Tube Amp, Compressor & Broadcast Engine Service"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }

        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
        }
    }

    private fun updateNotificationContent() {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    private fun registerAudioSessionObserver() {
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
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            playbackCallback = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                    val activeNow = !configs.isNullOrEmpty()
                    if (isExternalPlaybackActive != activeNow) {
                        isExternalPlaybackActive = activeNow
                        playbackStateCallback?.invoke(activeNow)
                    }
                    attachEffectsToSession(0)
                    mainHandler.postDelayed({
                        if (audioVisualizer == null) {
                            initGlobalVisualizer()
                        }
                    }, 250)
                }
            }
            audioManager.registerAudioPlaybackCallback(playbackCallback!!, mainHandler)
        }
    }

    private fun registerAudioDeviceObserver() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioDeviceCallback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    detectAndUpdateActiveDevice(audioManager)
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    detectAndUpdateActiveDevice(audioManager)
                }
            }
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            detectAndUpdateActiveDevice(audioManager)
        }
    }

    private fun detectAndUpdateActiveDevice(audioManager: AudioManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        activeDeviceProfile = when {
            outputs.any { it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE } -> "USB_DAC"
            outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET } -> "BLUETOOTH"
            outputs.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES } -> "WIRED"
            else -> "SPEAKER"
        }
        try {
            HiResDacManager.inspectConnectedDac(this)
        } catch (_: Exception) {
        }
        updateNotificationContent()
    }

    fun updateAllFromJs(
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
        bands: FloatArray
    ) {
        val statusChanged = dspEnabled != enabled
        dspEnabled = enabled
        isDspActiveGlobal = enabled
        limiterEnabled = limiter
        masterEqDb = masterDb.coerceIn(-12f, 12f)
        clarityPercent = clarity.coerceIn(0, 100)
        bassBoostPercent = bass.coerceIn(0, 100)
        stereoWidthPercent = width.coerceIn(0, 150)
        this.ampDriveDb = ampDriveDb.coerceIn(0f, 12f)
        this.tubeWarmthPercent = tubeWarmth.coerceIn(0, 100)
        this.compThresholdDb = compThresholdDb.coerceIn(-36f, 0f)
        this.compRatio = compRatio.coerceIn(1f, 12f)
        this.compMakeupDb = compMakeupDb.coerceIn(0f, 10f)
        for (i in 0 until minOf(31, bands.size)) {
            bandGains[i] = bands[i].coerceIn(-12f, 12f)
        }

        syncNativeSoParameters()
        syncBroadcastParameters()
        if (statusChanged) {
            updateNotificationContent()
        }

        attachEffectsToSession(0)
        sessionEffectsMap.values.forEach { applyParametersToSession(it) }
    }

    fun updateAudiophileSuiteFromJs(
        enableCrossfeed: Boolean,
        cfStrength: Float,
        enableDsee: Boolean,
        dseeStrength: Float,
        enableLoudness: Boolean,
        width3d: Float
    ) {
        crossfeedEnabled = enableCrossfeed
        crossfeedStrength = cfStrength.coerceIn(0f, 0.65f)
        dseeEnabled = enableDsee
        this.dseeStrength = dseeStrength.coerceIn(0f, 0.85f)
        loudnessEnabled = enableLoudness
        spatial3dWidth = width3d.coerceIn(0.8f, 1.45f)

        attachEffectsToSession(0)
        sessionEffectsMap.values.forEach { applyParametersToSession(it) }
    }

    fun updateHeadTrackingFromJs(enabled: Boolean, yawDeg: Float) {
        headTrackingEnabled = enabled
        headYawDeg = yawDeg.coerceIn(-75f, 75f)
        // Tidak memanggil applyParametersToSession() berulang kali saat gyroscope bergerak
        // agar DynamicsProcessing tidak me-reconfigure blok audio (mencegah efek tremolo/pumping).
    }

    private fun attachEffectsToSession(sessionId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && sessionId != 0 && sessionEffectsMap.containsKey(0)) {
            return
        }
        if (sessionEffectsMap.containsKey(sessionId)) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val config = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2,
                    true,
                    31,
                    false,
                    1,
                    false,
                    31,
                    true
                ).build()

                val dp = DynamicsProcessing(0, sessionId, config)
                val effects = SessionEffects(dynamicsProcessing = dp)
                sessionEffectsMap[sessionId] = effects
                applyParametersToSession(effects)
                return
            } catch (_: Exception) {
            }
        }

        try {
            val eq = Equalizer(0, sessionId)
            val bass = BassBoost(0, sessionId)
            val reverb = PresetReverb(0, sessionId)
            val effects = SessionEffects(
                legacyEqualizer = eq,
                legacyBassBoost = bass,
                spatialReverb = reverb
            )
            sessionEffectsMap[sessionId] = effects
            applyParametersToSession(effects)
        } catch (_: Exception) {
        }
    }

    private fun applyParametersToSession(effects: SessionEffects) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && effects.dynamicsProcessing != null) {
            val dp = effects.dynamicsProcessing
            try {
                // 1. Hitung Headroom / Unity Gain Compensation yang Akurat (Anti-Clipping & Anti-Mendem)
                var peakPositiveBand = 0f
                var positiveSum = 0f
                for (g in bandGains) {
                    if (g > 0f) {
                        positiveSum += g
                        if (g > peakPositiveBand) peakPositiveBand = g
                    }
                }
                val avgBoost = positiveSum / 31f
                val fxHeadroom = ((bassBoostPercent / 100f) * 1.8f) + ((clarityPercent / 100f) * 1.4f)
                val unityCompensationDb = -minOf(7.5f, (peakPositiveBand * 0.45f) + (avgBoost * 0.35f) + fxHeadroom)

                // 2. PRE-EQ: Murni 31-Band ISO Graphic EQ + Sub-Bass & Clarity yang Presisi
                val preEq = DynamicsProcessing.Eq(true, dspEnabled, 31)
                val warmthFactor = tubeWarmthPercent / 100f
                val cfContourDb = if (dspEnabled && crossfeedEnabled) crossfeedStrength * 2.2f else 0f
                val dseeAirDb = if (dspEnabled && dseeEnabled) dseeStrength * 4.0f else 0f
                val fmBassDb = if (dspEnabled && loudnessEnabled) 2.6f else 0f
                val fmAirDb = if (dspEnabled && loudnessEnabled) 1.5f else 0f
                val spatialPresence = if (dspEnabled) ((stereoWidthPercent - 100) / 50f) * 1.8f else 0f

                for (i in 0 until 31) {
                    val freq = ISO_FREQUENCIES[i]
                    // Sub-Bass Punch fokus di 31.5Hz - 80Hz (tanpa membuat 200Hz mendem)
                    val subPunch = when {
                        freq in 31.5f..63f -> (bassBoostPercent / 100f) * 5.0f
                        freq == 80f -> (bassBoostPercent / 100f) * 2.8f
                        freq in 200f..315f -> -(bassBoostPercent / 100f) * 1.2f // De-mud otomatis
                        else -> 0f
                    }
                    // Class-A Tube Harmonic Contour (hangat di low-mid, halus di upper-mid, airy di 12k+)
                    val tubeTone = when {
                        freq in 63f..160f -> warmthFactor * 2.4f
                        freq in 250f..400f -> -warmthFactor * 0.9f
                        freq in 2500f..4000f -> -warmthFactor * 0.7f
                        freq in 10000f..16000f -> warmthFactor * 2.2f
                        else -> 0f
                    }
                    // Crystal Clarity Exciter fokus di 6.3kHz - 20kHz
                    val crystalAir = when {
                        freq in 6300f..10000f -> (clarityPercent / 100f) * 3.8f
                        freq >= 12500f -> (clarityPercent / 100f) * 4.8f
                        else -> 0f
                    }
                    // Audiophile Suite (Fletcher-Munson + Crossfeed + DSEE-HX + Spatial Air)
                    val suiteTone = when {
                        freq <= 80f -> fmBassDb
                        freq in 315f..1250f -> cfContourDb
                        freq in 4000f..6300f -> -cfContourDb * 0.3f
                        freq in 8000f..10000f -> dseeAirDb * 0.6f + spatialPresence * 0.6f
                        freq >= 12500f -> dseeAirDb + fmAirDb + spatialPresence * 0.8f
                        else -> 0f
                    }

                    val totalGain = (bandGains[i] + subPunch + tubeTone + crystalAir + suiteTone).coerceIn(-12f, 12f)
                    preEq.setBand(i, DynamicsProcessing.EqBand(true, freq, totalGain))
                }

                // 3. Soft-Knee Transparent Brickwall Limiter (-0.8 dBFS ceiling)
                val compActive = dspEnabled && compRatio > 1.05f && compThresholdDb < -1.0f
                val effectiveLimiterThreshold = when {
                    compActive && limiterEnabled -> (compThresholdDb * 0.55f).coerceIn(-14.0f, -1.5f)
                    compActive -> (compThresholdDb * 0.65f).coerceIn(-16.0f, -2.0f)
                    limiterEnabled -> -0.8f
                    else -> 0.0f
                }
                val effectiveLimiterRatio = when {
                    limiterEnabled && compActive -> (3.0f + compRatio * 1.4f).coerceIn(3.5f, 10.0f)
                    compActive -> compRatio.coerceIn(1.8f, 5.0f)
                    limiterEnabled -> 10.0f
                    else -> 1.0f
                }
                val effectivePostGain = if (compActive) {
                    (compMakeupDb * 0.95f).coerceIn(0f, 4.0f)
                } else {
                    0.0f
                }

                val limiter = DynamicsProcessing.Limiter(
                    true,
                    limiterEnabled || compActive,
                    0,
                    2.5f,   // Attack cepat tapi tetap transparan agar transient kick tidak hancur
                    110.0f, // Release musikal anti-pumping
                    effectiveLimiterRatio,
                    effectiveLimiterThreshold,
                    effectivePostGain
                )

                val effectivePreampDb = if (dspEnabled) {
                    (masterEqDb + unityCompensationDb + (ampDriveDb * 0.55f)).coerceIn(-12f, 4f)
                } else {
                    0f
                }

                dp.setInputGainAllChannelsTo(effectivePreampDb)
                dp.setPreEqAllChannelsTo(preEq)
                dp.setLimiterAllChannelsTo(limiter)
                dp.enabled = true
                return
            } catch (_: Exception) {
            }
        }

        effects.legacyEqualizer?.let { eq ->
            try {
                eq.enabled = dspEnabled
                val numBands = eq.numberOfBands.toInt()
                val range = eq.bandLevelRange
                val minLevel = range[0].toFloat()
                val maxLevel = range[1].toFloat()

                for (b in 0 until numBands) {
                    val centerHz = eq.getCenterFreq(b.toShort()) / 1000f
                    val mappedGainDb = findClosestIsoGain(centerHz) + (masterEqDb * 0.5f)
                    val normalized = (mappedGainDb / 15f).coerceIn(-1f, 1f)
                    val targetMb = if (normalized >= 0) {
                        (normalized * maxLevel).toInt().toShort()
                    } else {
                        (-normalized * minLevel).toInt().toShort()
                    }
                    eq.setBandLevel(b.toShort(), targetMb)
                }
            } catch (_: Exception) {
            }
        }

        effects.legacyBassBoost?.let { bass ->
            try {
                bass.enabled = dspEnabled && bassBoostPercent > 0
                if (bass.strengthSupported) {
                    bass.setStrength((bassBoostPercent * 10).coerceIn(0, 1000).toShort())
                }
            } catch (_: Exception) {
            }
        }

        effects.spatialReverb?.let { reverb ->
            try {
                val widen = dspEnabled && stereoWidthPercent > 110
                reverb.enabled = widen
                if (widen) {
                    reverb.preset = if (stereoWidthPercent > 130) {
                        PresetReverb.PRESET_LARGEHALL
                    } else {
                        PresetReverb.PRESET_SMALLROOM
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun findClosestIsoGain(targetHz: Float): Float {
        var bestIdx = 0
        var minDiff = Float.MAX_VALUE
        for (i in ISO_FREQUENCIES.indices) {
            val diff = abs(ISO_FREQUENCIES[i] - targetHz)
            if (diff < minDiff) {
                minDiff = diff
                bestIdx = i
            }
        }
        return bandGains[bestIdx]
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(sessionReceiver)
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && playbackCallback != null) {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.unregisterAudioPlaybackCallback(playbackCallback!!)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioDeviceCallback != null) {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        }
        try {
            audioVisualizer?.enabled = false
            audioVisualizer?.release()
            audioVisualizer = null
        } catch (_: Exception) {
        }
        sessionEffectsMap.values.forEach { it.release() }
        sessionEffectsMap.clear()
        super.onDestroy()
    }
}
