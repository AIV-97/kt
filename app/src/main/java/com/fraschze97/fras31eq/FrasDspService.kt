package com.fraschze97.fras31eq

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

class FrasDspService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): FrasDspService = this@FrasDspService
    }

    private val binder = LocalBinder()

    private val isoFrequencies = floatArrayOf(
        20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
        200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
        2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f
    )

    private var dynamicsProcessing: DynamicsProcessing? = null
    private var legacyEqualizer: Equalizer? = null
    private var legacyBassBoost: BassBoost? = null
    private var legacyVirtualizer: Virtualizer? = null

    private var dspEnabled = true
    private var limiterEnabled = true
    private var masterEqGain = 0f
    private var clarityPercent = 25
    private var bassBoostPercent = 20
    private var stereoWidthPercent = 100
    private val bandGains = FloatArray(31) { 0f }

    override fun onCreate() {
        super.onCreate()
        startForegroundServiceWithNotification()
        initGlobalAudioEffects()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundServiceWithNotification()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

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

    private fun initGlobalAudioEffects() {
        releaseEffects()
        // audioSessionId = 0 menargetkan seluruh output audio global Android (YouTube, Spotify, TikTok, dll.)
        val globalSessionId = 0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val config = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2, // Stereo
                    true, // PreEQ
                    31, // 31-Band ISO PreEQ
                    false, 0, // MBC
                    true, // PostEQ
                    31, // 31-Band PostEQ
                    true // Brickwall Limiter
                ).build()

                dynamicsProcessing = DynamicsProcessing(Int.MAX_VALUE, globalSessionId, config).apply {
                    enabled = dspEnabled
                }
                applyAllParameters()
                return
            } catch (_: Exception) {
                // Fallback ke Legacy Equalizer jika perangkat membatasi DynamicsProcessing pada session 0
            }
        }

        try {
            legacyEqualizer = Equalizer(Int.MAX_VALUE, globalSessionId).apply {
                enabled = dspEnabled
            }
            legacyBassBoost = BassBoost(Int.MAX_VALUE, globalSessionId).apply {
                enabled = dspEnabled
            }
            legacyVirtualizer = Virtualizer(Int.MAX_VALUE, globalSessionId).apply {
                enabled = dspEnabled
            }
            applyAllParameters()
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
        applyAllParameters()
    }

    private fun applyAllParameters() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dynamicsProcessing != null) {
            try {
                val dp = dynamicsProcessing ?: return
                dp.enabled = dspEnabled
                dp.setInputGainAllChannelsTo(if (dspEnabled) masterEqGain else 0f)

                val subBoostDb = (bassBoostPercent / 100f) * 6.5f
                val airBoostDb = (clarityPercent / 100f) * 6.5f

                for (i in 0 until 31) {
                    val freq = isoFrequencies[i]
                    val lowCutoff = if (i == 0) 20f else (isoFrequencies[i - 1] + freq) * 0.5f
                    val highCutoff = if (i == 30) 20000f else (freq + isoFrequencies[i + 1]) * 0.5f

                    var extraDb = 0f
                    if (freq <= 80f) extraDb += subBoostDb * (1f - (freq / 100f))
                    if (freq >= 4000f) extraDb += airBoostDb * ((freq - 3000f) / 17000f).coerceIn(0f, 1f)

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
                return
            } catch (_: Exception) {
            }
        }

        // Fallback untuk perangkat Android 7-8 atau ROM khusus
        try {
            legacyEqualizer?.let { eq ->
                eq.enabled = dspEnabled
                val numBands = eq.numberOfBands.toInt()
                val range = eq.bandLevelRange
                val minMb = range[0].toFloat()
                val maxMb = range[1].toFloat()

                for (b in 0 until numBands) {
                    val centerHz = eq.getCenterFreq(b.toShort()) / 1000f
                    val nearestIdx = isoFrequencies.indices.minByOrNull { kotlin.math.abs(isoFrequencies[it] - centerHz) } ?: 0
                    val targetDb = (bandGains[nearestIdx] + masterEqGain).coerceIn(-12f, 12f)
                    val targetMb = ((targetDb / 12f) * maxMb).coerceIn(minMb, maxMb).toInt().toShort()
                    eq.setBandLevel(b.toShort(), targetMb)
                }
            }
            legacyBassBoost?.let { bb ->
                bb.enabled = dspEnabled
                if (bb.strengthSupported) {
                    bb.setStrength((bassBoostPercent * 10).coerceIn(0, 1000).toShort())
                }
            }
            legacyVirtualizer?.let { virt ->
                virt.enabled = dspEnabled
                if (virt.strengthSupported) {
                    val virtStrength = (((stereoWidthPercent - 100).coerceAtLeast(0)) * 20).coerceIn(0, 1000).toShort()
                    virt.setStrength(virtStrength)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseEffects() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dynamicsProcessing?.release()
                dynamicsProcessing = null
            }
            legacyEqualizer?.release()
            legacyEqualizer = null
            legacyBassBoost?.release()
            legacyBassBoost = null
            legacyVirtualizer?.release()
            legacyVirtualizer = null
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        releaseEffects()
        super.onDestroy()
    }
}
