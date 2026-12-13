package com.fraschze97.fras31eq


import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.util.concurrent.ConcurrentHashMap

class FrasDspService : Service() {

    companion object {
        private const val CHANNEL_ID = "fras_31eq_dsp_channel"
        private const val NOTIFICATION_ID = 3101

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

    private data class SessionEffects(
        val dynamicsProcessing: DynamicsProcessing? = null,
        val legacyEqualizer: Equalizer? = null,
        val legacyBassBoost: BassBoost? = null,
        val legacyVirtualizer: Virtualizer? = null
    ) {
        fun release() {
            try { dynamicsProcessing?.release() } catch (_: Exception) {}
            try { legacyEqualizer?.release() } catch (_: Exception) {}
            try { legacyBassBoost?.release() } catch (_: Exception) {}
            try { legacyVirtualizer?.release() } catch (_: Exception) {}
        }
    }

    private val sessionEffectsMap = ConcurrentHashMap<Int, SessionEffects>()

    private var dspEnabled = true
    private var limiterEnabled = true
    private var masterEqDb = 0f
    private var clarityPercent = 25
    private var bassBoostPercent = 20
    private var stereoWidthPercent = 100
    private var pitchSemitones = 0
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
                sessionEffectsMap.remove(sessionId)?.release()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        registerAudioSessionObserver()
        attachEffectsToSession(0)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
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
                }
            }
            audioManager.registerAudioPlaybackCallback(playbackCallback!!, null)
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

        if (sessionEffectsMap.isEmpty()) {
            attachEffectsToSession(0)
        } else {
            sessionEffectsMap.values.forEach { applyParametersToSession(it) }
        }
    }

    fun updatePitchSemitones(semitones: Int) {
        pitchSemitones = semitones.coerceIn(-12, 12)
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

        // Fallback for Android 8.0 / 8.1
        try {
            val eq = Equalizer(0, sessionId)
            val bass = BassBoost(0, sessionId)
            val virt = Virtualizer(0, sessionId)
            val effects = SessionEffects(
                legacyEqualizer = eq,
                legacyBassBoost = bass,
                legacyVirtualizer = virt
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
                for (i in 0 until 31) {
                    val freq = ISO_FREQUENCIES[i]
                    val subBoost = if (freq <= 80f) (bassBoostPercent / 100f) * 6.5f else 0f
                    val airBoost = if (freq >= 5000f) (clarityPercent / 100f) * 6.5f else 0f
                    val totalGain = (bandGains[i] + masterEqDb + subBoost + airBoost).coerceIn(-15f, 15f)
                    val band = DynamicsProcessing.EqBand(true, freq, totalGain)
                    eq.setBand(i, band)
                }
                dp.setPreEqAllChannelsTo(eq)
                dp.setPostEqAllChannelsTo(eq)

                val limiter = DynamicsProcessing.Limiter(
                    limiterEnabled,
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

            effects.legacyVirtualizer?.let { virt ->
                virt.enabled = dspEnabled && stereoWidthPercent > 100
                if (virt.strengthSupported) {
                    val strength = ((stereoWidthPercent - 100) * 20).coerceIn(0, 1000)
                    virt.setStrength(strength.toShort())
                }
            }
        } catch (_: Exception) {
        }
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
        sessionEffectsMap.values.forEach { it.release() }
        sessionEffectsMap.clear()
        super.onDestroy()
    }
}
