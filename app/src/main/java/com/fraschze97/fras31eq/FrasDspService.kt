package com.fraschze97.fras31eq

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.PresetReverb
import android.media.audiofx.Visualizer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow

class FrasDspService : Service() {

    companion object {
        private const val CHANNEL_ID = "fras_31eq_dsp_channel"
        private const val NOTIFICATION_ID = 3101
        const val ACTION_START_PITCH_CAPTURE = "com.fraschze97.fras31eq.START_PITCH_CAPTURE"
        const val ACTION_STOP_PITCH_CAPTURE = "com.fraschze97.fras31eq.STOP_PITCH_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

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

    private var dspEnabled = true
    private var limiterEnabled = true
    private var masterEqDb = 0f
    private var clarityPercent = 25
    private var bassBoostPercent = 20
    private var stereoWidthPercent = 100
    private var pitchSemitones = 0
    private val bandGains = FloatArray(31) { 0f }

    // Internal System / YouTube Audio Capture & Real-Time Pitch Shifter
    private var mediaProjection: MediaProjection? = null
    private var playbackCaptureRecord: AudioRecord? = null
    private var pitchAudioTrack: AudioTrack? = null
    @Volatile private var isPitchCaptureRunning = false
    private var pitchCaptureThread: Thread? = null
    private var captureStateCallback: ((Boolean) -> Unit)? = null
    private var nativeSoReady = false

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
        attachEffectsToSession(0)
        initGlobalVisualizer()
    }

    private fun getOptimalHardwareSampleRate(): Int {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val rateStr = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        return rateStr?.toIntOrNull()?.coerceIn(44100, 96000) ?: 48000
    }

    private fun initNativeSoEngine() {
        if (NativeDspEngine.isLoaded) {
            try {
                NativeDspEngine.nativeInit(getOptimalHardwareSampleRate())
                nativeSoReady = true
                syncNativeSoParameters()
            } catch (_: Exception) {
                nativeSoReady = false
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
                pitchSemitones,
                bandGains
            )
        } catch (_: Exception) {
        }
    }

    fun isNativeSoLoaded(): Boolean = nativeSoReady

    override fun onBind(intent: Intent?): IBinder = binder

    fun setRtaListener(listener: ((String) -> Unit)?) {
        rtaCallback = listener
        if (listener != null && audioVisualizer == null) {
            initGlobalVisualizer()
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
            vis.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}

                override fun onFftDataCapture(visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                    val cb = rtaCallback ?: return
                    if (fft == null || fft.size < 4) return

                    val bins = 64
                    val halfLen = fft.size / 2
                    val sb = StringBuilder("[")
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
            }, Visualizer.getMaxCaptureRate() / 2, false, true)
            vis.enabled = true
            audioVisualizer = vis
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_PITCH_CAPTURE -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startSystemAudioPitchCapture(resultCode, resultData)
                }
            }
            ACTION_STOP_PITCH_CAPTURE -> {
                stopSystemAudioPitchCapture()
            }
        }
        return START_STICKY
    }

    fun setCaptureStateListener(listener: ((Boolean) -> Unit)?) {
        captureStateCallback = listener
        listener?.invoke(isPitchCaptureRunning)
    }

    fun isSystemPitchCaptureActive(): Boolean = isPitchCaptureRunning

    /**
     * Tangkap audio internal YouTube/Media (Android 10+) dan geser nada (Pitch Shift) secara real-time
     */
    fun startSystemAudioPitchCapture(resultCode: Int, data: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        stopSystemAudioPitchCapture()

        try {
            // Upgrade Foreground Service ke mediaProjection + mediaPlayback
            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Fras-31EQ YouTube Pitch Shifter")
                .setContentText("Live YouTube & System Audio Key Shifter Aktif")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val serviceTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(NOTIFICATION_ID, notification, serviceTypes)
            }

            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, data) ?: return
            mediaProjection = projection

            val sampleRate = getOptimalHardwareSampleRate()
            if (nativeSoReady) {
                NativeDspEngine.nativeInit(sampleRate)
                syncNativeSoParameters()
            }

            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(2048)

            // Ukuran buffer ringkas untuk latensi ultra-rendah (~10-15ms)
            val lowLatencyBufBytes = (minBuf * 2).coerceAtMost(8192)

            val recorder = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(lowLatencyBufBytes)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            val playerBuilder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(lowLatencyBufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                playerBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            val player = playerBuilder.build()

            playbackCaptureRecord = recorder
            pitchAudioTrack = player
            isPitchCaptureRunning = true
            mainHandler.post { captureStateCallback?.invoke(true) }

            recorder.startRecording()
            player.play()

            // Attach Hardware DynamicsProcessing jika C++ .so tidak aktif
            if (!nativeSoReady) {
                attachEffectsToSession(player.audioSessionId)
            }

            pitchCaptureThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                if (nativeSoReady) {
                    processNativeCxxLowLatencyLoop(recorder, player, lowLatencyBufBytes / 2)
                } else {
                    processPitchShiftLoop(recorder, player, sampleRate, lowLatencyBufBytes / 2)
                }
            }, "FrasNativeCxxAudioThread").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        } catch (_: Exception) {
            stopSystemAudioPitchCapture()
        }
    }

    /**
     * Eksekusi DSP 64-bit Float langsung di dalam library C++ libfras_dsp_native.so
     * (31-Band ISO Biquad + WSOLA Pitch Shifter + M/S Widener + Brickwall Limiter)
     */
    private fun processNativeCxxLowLatencyLoop(
        recorder: AudioRecord,
        player: AudioTrack,
        chunkShorts: Int
    ) {
        val inShorts = ShortArray(chunkShorts)
        val outShorts = ShortArray(chunkShorts)

        while (isPitchCaptureRunning) {
            val readCount = try {
                recorder.read(inShorts, 0, inShorts.size, AudioRecord.READ_BLOCKING)
            } catch (_: Exception) {
                break
            }
            if (readCount <= 1) continue

            val frames = readCount / 2
            NativeDspEngine.nativeProcessPcm16(inShorts, outShorts, frames)

            try {
                player.write(outShorts, 0, frames * 2, AudioTrack.WRITE_BLOCKING)
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun processPitchShiftLoop(
        recorder: AudioRecord,
        player: AudioTrack,
        sampleRate: Int,
        chunkShorts: Int
    ) {
        val inShorts = ShortArray(chunkShorts)
        val outShorts = ShortArray(chunkShorts)
        val useNativeSo = NativeDspEngine.isLoaded

        if (useNativeSo) {
            NativeDspEngine.nativeInit(sampleRate)
            syncParamsToNativeEngine()
        }

        while (isPitchCaptureRunning) {
            val readCount = try {
                recorder.read(inShorts, 0, inShorts.size)
            } catch (_: Exception) {
                break
            }
            if (readCount <= 0) continue

            val frames = readCount / 2
            if (frames <= 0) continue

            if (useNativeSo) {
                // Eksekusi langsung melalui C++ libfras_dsp_native.so (31-Band EQ + WSOLA Pitch + M/S + Limiter)
                NativeDspEngine.nativeProcessPcm16(inShorts, outShorts, frames)
            } else {
                System.arraycopy(inShorts, 0, outShorts, 0, readCount)
            }

            try {
                player.write(outShorts, 0, frames * 2)
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun syncParamsToNativeEngine() {
        if (!NativeDspEngine.isLoaded) return
        NativeDspEngine.nativeUpdateParams(
            dspEnabled,
            limiterEnabled,
            masterEqDb,
            clarityPercent.toFloat(),
            bassBoostPercent.toFloat(),
            stereoWidthPercent.toFloat(),
            pitchSemitones,
            bandGains
        )
    }

    fun isNativeSoLoaded(): Boolean = NativeDspEngine.isLoaded

    fun getNativeEngineSignature(): String {
        return if (NativeDspEngine.isLoaded) {
            NativeDspEngine.nativeGetEngineInfo()
        } else {
            "JVM Fallback DSP Engine"
        }
    }

    fun stopSystemAudioPitchCapture() {
        isPitchCaptureRunning = false
        try { pitchCaptureThread?.join(250) } catch (_: Exception) {}
        pitchCaptureThread = null
        try { playbackCaptureRecord?.stop() } catch (_: Exception) {}
        try { playbackCaptureRecord?.release() } catch (_: Exception) {}
        playbackCaptureRecord = null
        try { pitchAudioTrack?.stop() } catch (_: Exception) {}
        try { pitchAudioTrack?.release() } catch (_: Exception) {}
        pitchAudioTrack = null
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
        mainHandler.post { captureStateCallback?.invoke(false) }
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Fras-31EQ Global DSP Engine",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "31-Band ISO Equalizer & Brickwall Limiter Service"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Fras-31EQ Studio Pro")
            .setContentText("31-Band ISO Global Audio Engine Aktif")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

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
            // Hindari ForegroundServiceStartNotAllowedException di Android 12-15+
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
        bands: FloatArray
    ) {
        dspEnabled = enabled
        limiterEnabled = limiter
        masterEqDb = masterDb.coerceIn(-12f, 12f)
        clarityPercent = clarity.coerceIn(0, 100)
        bassBoostPercent = bass.coerceIn(0, 100)
        stereoWidthPercent = width.coerceIn(0, 150)
        for (i in 0 until minOf(31, bands.size)) {
            bandGains[i] = bands[i].coerceIn(-12f, 12f)
        }

        syncNativeSoParameters()

        if (sessionEffectsMap.isEmpty()) {
            attachEffectsToSession(0)
        } else {
            sessionEffectsMap.values.forEach { applyParametersToSession(it) }
        }
    }

    fun updatePitchSemitones(semitones: Int) {
        pitchSemitones = semitones.coerceIn(-12, 12)
        if (nativeSoReady) {
            try {
                NativeDspEngine.nativeSetPitchSemitones(pitchSemitones)
            } catch (_: Exception) {
            }
        }
        if (sessionEffectsMap.isEmpty()) {
            attachEffectsToSession(0)
        } else {
            sessionEffectsMap.values.forEach { applyParametersToSession(it) }
        }
    }

    private fun attachEffectsToSession(sessionId: Int) {
        if (sessionEffectsMap.containsKey(sessionId)) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val config = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2,
                    true,
                    31,
                    false,
                    0,
                    true,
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

        // Fallback untuk Android 8.0 / 8.1 (tanpa Virtualizer deprecated)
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
                dp.enabled = dspEnabled
                val eq = DynamicsProcessing.Eq(true, true, 31)
                val stereoPresence = ((stereoWidthPercent - 100) / 50f) * 2.5f
                for (i in 0 until 31) {
                    val freq = ISO_FREQUENCIES[i]
                    val subBoost = if (freq <= 80f) (bassBoostPercent / 100f) * 6.5f else 0f
                    val airBoost = if (freq >= 5000f) (clarityPercent / 100f) * 6.5f else 0f
                    val spatialAir = if (freq in 2500f..12500f) stereoPresence else 0f
                    val totalGain = (bandGains[i] + masterEqDb + subBoost + airBoost + spatialAir).coerceIn(-15f, 15f)
                    val band = DynamicsProcessing.EqBand(true, freq, totalGain)
                    eq.setBand(i, band)
                }
                dp.setPreEqAllChannelsTo(eq)
                dp.setPostEqAllChannelsTo(eq)

                val limiter = DynamicsProcessing.Limiter(
                    true,
                    limiterEnabled,
                    0,
                    2.0f,
                    80.0f,
                    20.0f,
                    -1.5f,
                    0.0f
                )
                dp.setLimiterAllChannelsTo(limiter)
            } catch (_: Exception) {
            }
            return
        }

        // Fallback Legacy Equalizer Mapping
        try {
            effects.legacyEqualizer?.let { eq ->
                eq.enabled = dspEnabled
                val numBands = eq.numberOfBands.toInt()
                val range = eq.bandLevelRange
                val minLevel = range[0]
                val maxLevel = range[1]

                for (b in 0 until numBands) {
                    val centerHz = eq.getCenterFreq(b.toShort()) / 1000f
                    var nearestIdx = 0
                    var bestDiff = Float.MAX_VALUE
                    for (i in ISO_FREQUENCIES.indices) {
                        val diff = kotlin.math.abs(ISO_FREQUENCIES[i] - centerHz)
                        if (diff < bestDiff) {
                            bestDiff = diff
                            nearestIdx = i
                        }
                    }
                    val targetDb = (bandGains[nearestIdx] + masterEqDb).coerceIn(-12f, 12f)
                    val millibels = (targetDb * 100).toInt().coerceIn(minLevel.toInt(), maxLevel.toInt())
                    eq.setBandLevel(b.toShort(), millibels.toShort())
                }
            }

            effects.legacyBassBoost?.let { bb ->
                bb.enabled = dspEnabled && bassBoostPercent > 0
                if (bb.strengthSupported) {
                    bb.setStrength((bassBoostPercent * 10).toShort())
                }
            }

            effects.spatialReverb?.let { rev ->
                val wideEnabled = dspEnabled && stereoWidthPercent > 115
                rev.enabled = wideEnabled
                if (wideEnabled) {
                    rev.preset = if (stereoWidthPercent >= 135) {
                        PresetReverb.PRESET_MEDIUMHALL
                    } else {
                        PresetReverb.PRESET_SMALLROOM
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        stopSystemAudioPitchCapture()
        try {
            audioVisualizer?.enabled = false
            audioVisualizer?.release()
            audioVisualizer = null
        } catch (_: Exception) {
        }
        try {
            unregisterReceiver(sessionReceiver)
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && playbackCallback != null) {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.unregisterAudioPlaybackCallback(playbackCallback!!)
        }
        sessionEffectsMap.values.forEach { it.release() }
        sessionEffectsMap.clear()
        super.onDestroy()
    }
}