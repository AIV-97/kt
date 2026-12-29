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

        @Volatile
        var isDspActiveGlobal: Boolean = true
            private set

        @Volatile
        var activeDeviceProfile: String = "SPEAKER" // BLUETOOTH | WIRED | SPEAKER
            private set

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

    private val sessionEffectsMap = ConcurrentHashMap<Int, SessionEffects>()
    private var audioVisualizer: Visualizer? = null
    private var rtaCallback: ((String) -> Unit)? = null
    private var deviceProfileCallback: ((String) -> Unit)? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null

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

    // Sinkronisasi efek Audiophile Suite & Head-Tracking ke AudioEffect global
    private var crossfeedEnabled = true
    private var crossfeedStrength = 0.30f
    private var dseeEnabled = true
    private var dseeStrength = 0.25f
    private var loudnessEnabled = true
    private var spatial3dWidth = 1.08f
    private var headTrackingEnabled = false
    private var headYawDeg = 0.0f

    private var nativeSoReady = false
    private var broadcastSoReady = false
    private var activeDacInfo: HiResDacManager.DacHardwareInfo? = null

    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null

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
        val dacInfo = activeDacInfo ?: HiResDacManager.inspectConnectedDac(this).also {
            activeDacInfo = it
        }
        if (dacInfo.isUsbDacConnected && dacInfo.maxSampleRateHz >= 44100) {
            return dacInfo.maxSampleRateHz.coerceIn(44100, 384000)
        }
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val rateStr = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        return rateStr?.toIntOrNull()?.coerceIn(44100, 192000) ?: 48000
    }

    private fun initNativeSoEngine() {
        activeDacInfo = HiResDacManager.inspectConnectedDac(this)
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

    fun setDeviceProfileListener(listener: ((String) -> Unit)?) {
        deviceProfileCallback = listener
        listener?.invoke(activeDeviceProfile)
    }

    private fun registerAudioDeviceObserver() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioDeviceCallback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    detectAndNotifyOutputDevice(am)
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    detectAndNotifyOutputDevice(am)
                }
            }
            am.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            detectAndNotifyOutputDevice(am)
        }
    }

    private fun detectAndNotifyOutputDevice(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val dacInfo = HiResDacManager.inspectConnectedDac(this)
            activeDacInfo = dacInfo

            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val newProfile = when {
                dacInfo.isUsbDacConnected -> "USB_DAC"
                outputs.any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                } -> "BLUETOOTH"
                outputs.any {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE
                } -> "WIRED"
                else -> "SPEAKER"
            }

            if (newProfile != activeDeviceProfile || dacInfo.isUsbDacConnected) {
                activeDeviceProfile = newProfile
                // Re-sync sample rate engine ke kapasitas tertinggi chip DAC
                initNativeSoEngine()
                deviceProfileCallback?.invoke(newProfile)
                updateNotificationContent()
            }
        }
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
            vis.scalingMode = Visualizer.SCALING_MODE_NORMALIZED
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
        if (intent?.action == ACTION_TOGGLE_DSP) {
            dspEnabled = !dspEnabled
            isDspActiveGlobal = dspEnabled
            syncNativeSoParameters()
            syncBroadcastParameters()
            sessionEffectsMap.values.forEach { applyParametersToSession(it) }
            updateNotificationContent()
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val toggleIntent = Intent(this, FrasDspService::class.java).apply {
            action = ACTION_TOGGLE_DSP
        }
        val togglePendingIntent = PendingIntent.getService(
            this,
            0,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dacSummary = activeDacInfo?.let {
            if (it.isUsbDacConnected) {
                "${it.detectedChipFamily} • ${it.maxBitDepth}b/${it.maxSampleRateHz / 1000}kHz"
            } else {
                "31-Band ISO + Broadcast Engine"
            }
        } ?: "31-Band ISO + Broadcast Engine"

        val statusLabel = if (dspEnabled) "DSP AKTIF ($activeDeviceProfile)" else "DSP BYPASSED"
        val actionLabel = if (dspEnabled) "Matikan DSP" else "Aktifkan DSP"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Fras-31EQ Studio Pro")
            .setContentText("$statusLabel • $dacSummary")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(0, actionLabel, togglePendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotificationContent() {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
        }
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

        val notification: Notification = buildNotification()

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
        val statusChanged = (dspEnabled != enabled)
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
        dseeStrength = dseeStrength.coerceIn(0f, 0.85f)
        loudnessEnabled = enableLoudness
        spatial3dWidth = width3d.coerceIn(0.8f, 1.45f)

        attachEffectsToSession(0)
        sessionEffectsMap.values.forEach { applyParametersToSession(it) }
    }

    fun updateHeadTrackingFromJs(enabled: Boolean, yawDeg: Float) {
        headTrackingEnabled = enabled
        headYawDeg = yawDeg.coerceIn(-75f, 75f)

        attachEffectsToSession(0)
        sessionEffectsMap.values.forEach { applyParametersToSession(it) }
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
                var positiveSum = 0f
                for (g in bandGains) {
                    if (g > 0f) positiveSum += g
                }
                val avgBoost = positiveSum / 31f
                val fxTrim = ((bassBoostPercent / 100f) * 0.7f) + ((clarityPercent / 100f) * 0.6f)
                val unityCompensationDb = -minOf(3.5f, avgBoost * 0.42f + fxTrim)

                val eq = DynamicsProcessing.Eq(true, dspEnabled, 31)
                val stereoPresence = ((stereoWidthPercent - 100) / 50f) * 1.5f
                val warmthFactor = tubeWarmthPercent / 100f
                val compActive = dspEnabled && compRatio > 1.05f && compThresholdDb < -1.0f
                val compPunchFactor = if (compActive) ((compRatio - 1.0f) / 4.5f).coerceIn(0f, 1.2f) else 0f

                // Hitung kontur Audiophile Suite agar langsung terasa di output Android
                val cfContourDb = if (dspEnabled && crossfeedEnabled) crossfeedStrength * 2.2f else 0f
                val dseeAirDb = if (dspEnabled && dseeEnabled) dseeStrength * 5.2f else 0f
                val fmBassDb = if (dspEnabled && loudnessEnabled) 2.6f else 0f
                val spatialBoostDb = if (dspEnabled) ((spatial3dWidth - 1.0f) * 8.0f).coerceIn(-1.5f, 3.2f) else 0f

                for (i in 0 until 31) {
                    val freq = ISO_FREQUENCIES[i]
                    val extraLow = if (freq <= 80f) (bassBoostPercent / 100f) * 4.2f else 0f
                    val tubeBody = when {
                        freq in 40f..80f -> warmthFactor * 2.2f
                        freq in 100f..160f -> warmthFactor * 1.6f
                        freq in 250f..400f -> -warmthFactor * 0.8f
                        freq in 2500f..4000f -> -warmthFactor * 0.6f
                        freq in 8000f..16000f -> warmthFactor * 2.0f
                        else -> 0f
                    }
                    // Kontur punch harmonis saat Pro Mastering Compressor aktif
                    val compPunchContour = when {
                        freq in 40f..100f -> compPunchFactor * 2.8f
                        freq in 200f..315f -> -compPunchFactor * 1.8f
                        freq in 2000f..5000f -> compPunchFactor * 2.2f
                        else -> 0f
                    }
                    val extraHigh = if (freq >= 6300f) (clarityPercent / 100f) * 4.2f else 0f
                    val extraSpace = if (freq in 3150f..10000f) stereoPresence else 0f

                    // Gabungkan DSEE-HX (air >10kHz), Fletcher-Munson (sub-bass <=100Hz), Crossfeed (mid 400-1.6kHz)
                    val suiteContour = when {
                        freq <= 100f -> fmBassDb
                        freq in 400f..1600f -> cfContourDb * 0.45f
                        freq >= 10000f -> dseeAirDb + spatialBoostDb * 0.5f
                        else -> spatialBoostDb * 0.25f
                    }

                    val totalGain = (bandGains[i] + extraLow + tubeBody + compPunchContour + extraHigh + extraSpace + suiteContour).coerceIn(-12f, 12f)
                    eq.setBand(i, DynamicsProcessing.EqBand(true, freq, totalGain))
                }

                // Integrasi Mastering Compressor + Brickwall Limiter di tahap Limiter hardware dengan respon cepat & padat
                val activeDynamicStage = limiterEnabled || compActive
                val effectiveLimiterThreshold = when {
                    compActive && limiterEnabled -> (compThresholdDb * 0.72f).coerceIn(-18.0f, -2.5f)
                    compActive -> (compThresholdDb * 0.78f).coerceIn(-20.0f, -3.0f)
                    limiterEnabled -> -1.0f
                    else -> 0.0f
                }
                val effectiveLimiterRatio = when {
                    limiterEnabled && compActive -> (3.5f + compRatio * 1.8f).coerceIn(4.0f, 12.0f)
                    compActive -> compRatio.coerceIn(2.0f, 6.0f)
                    limiterEnabled -> 12.0f
                    else -> 1.0f
                }
                val effectivePostGain = if (compActive) {
                    (compMakeupDb * 0.90f).coerceIn(0f, 3.5f)
                } else {
                    0.0f
                }

                val limiter = DynamicsProcessing.Limiter(
                    true,
                    activeDynamicStage,
                    0,
                    3.0f,
                    140.0f,
                    effectiveLimiterRatio,
                    effectiveLimiterThreshold,
                    effectivePostGain
                )

                val effectivePreampDb = if (dspEnabled) {
                    (masterEqDb + unityCompensationDb + (ampDriveDb * 0.65f)).coerceIn(-12f, 6f)
                } else {
                    0f
                }

                dp.setInputGainAllChannelsTo(effectivePreampDb)
                dp.setPreEqAllChannelsTo(eq)

                // Terapkan Head-Tracking 3D (ILD / balance L-R) secara real-time saat aktif
                if (dspEnabled && headTrackingEnabled) {
                    val yawNorm = (headYawDeg / 75.0f).coerceIn(-1f, 1f)
                    val gainL = if (yawNorm > 0f) (1.0f - yawNorm * 0.35f) else 1.0f
                    val gainR = if (yawNorm < 0f) (1.0f + yawNorm * 0.35f) else 1.0f
                    val basePostDb = if (compActive) (compMakeupDb * 0.90f).coerceIn(0f, 3.5f) else 0f
                    val panDbL = (effectivePreampDb + basePostDb + (20f * kotlin.math.log10(gainL.coerceAtLeast(0.1f)))).coerceIn(-12f, 6f)
                    val panDbR = (effectivePreampDb + basePostDb + (20f * kotlin.math.log10(gainR.coerceAtLeast(0.1f)))).coerceIn(-12f, 6f)
                    dp.setInputGainByChannelIndex(0, panDbL)
                    dp.setInputGainByChannelIndex(1, panDbR)
                } else {
                    dp.setInputGainAllChannelsTo(effectivePreampDb)
                }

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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioDeviceCallback != null) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.unregisterAudioDeviceCallback(audioDeviceCallback)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && playbackCallback != null) {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.unregisterAudioPlaybackCallback(playbackCallback!!)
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
