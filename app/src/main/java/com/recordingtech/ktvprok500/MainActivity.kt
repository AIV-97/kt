package com.recordingtech.ktvprok500

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.EnvironmentalReverb
import android.media.audiofx.Virtualizer
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

// ============================================================================
// 3. MODEL DATA & STATE GLOBAL DSP KTV PRO K500
// ============================================================================
data class ParametricBand(
    val id: Int,
    val cutoffFreq: Float, // Frekuensi atas band (Hz) untuk DynamicsProcessing
    val centerFreq: Float, // Frekuensi tengah tampilan kurva (Hz)
    val gainDb: Float,     // -15.0 dB s/d +15.0 dB
    val qWidth: Float      // 0.4 s/d 10.0
)

object KtvDspState {
    var isDspEnabled by mutableStateOf(true)
    var isLimiterEnabled by mutableStateOf(true)
    var activePreset by mutableStateOf("U1: KTV MUSIC")
    var activeBank by mutableStateOf(0) // 0 = Bank A (B1-B7), 1 = Bank B (B8-B14)

    // 3 Kenop Utama
    var subBoostDb by mutableStateOf(4.5f)     // 0 .. 15 dB
    var stereoWide by mutableStateOf(55f)      // 0 .. 100 %
    var musicPreGainDb by mutableStateOf(0f)   // -12 .. +12 dB

    // Trimmer Sub & KTV Room Space
    var subFreqHz by mutableStateOf(65f)       // 35 .. 120 Hz
    var punchRatio by mutableStateOf(45f)      // 0 .. 100 %
    var clarityDb by mutableStateOf(3.0f)      // 0 .. 12 dB
    var roomSpace by mutableStateOf(15f)       // 0 .. 100 %
    var reverbDecayMs by mutableStateOf(1500f) // 500 .. 3500 ms

    // 14-Band Parametric EQ (TERURUT NAIK SECARA KETAT 45Hz -> 18000Hz AGAR DITERIMA ANDROID DSP)
    val bands = mutableStateListOf(
        // Bank A (B1 - B7: Low & Low-Mid)
        ParametricBand(1, 55f, 40f, 3.5f, 0.8f),
        ParametricBand(2, 95f, 75f, 2.5f, 1.0f),
        ParametricBand(3, 160f, 125f, 1.0f, 1.2f),
        ParametricBand(4, 280f, 220f, -2.0f, 1.4f),
        ParametricBand(5, 500f, 380f, -1.5f, 1.3f),
        ParametricBand(6, 900f, 680f, -0.5f, 1.2f),
        ParametricBand(7, 1600f, 1200f, 1.0f, 1.2f),
        // Bank B (B8 - B14: High-Mid & Treble Air)
        ParametricBand(8, 2600f, 2100f, 1.5f, 1.3f),
        ParametricBand(9, 4000f, 3300f, 2.5f, 1.3f),
        ParametricBand(10, 6000f, 5000f, 2.0f, 1.4f),
        ParametricBand(11, 8800f, 7400f, 2.5f, 1.4f),
        ParametricBand(12, 12000f, 10200f, 3.0f, 1.2f),
        ParametricBand(13, 15500f, 13800f, 2.5f, 1.0f),
        ParametricBand(14, 20000f, 17500f, 2.0f, 0.9f)
    )

    // Panel Tuner Presisi Saat Kenop Diketuk
    var selectedTunerTitle by mutableStateOf<String?>(null)
    var selectedTunerValue by mutableStateOf(0f)
    var selectedTunerRange by mutableStateOf(-15f..15f)
    var onTunerValueChanged: ((Float) -> Unit)? = null
}

// ============================================================================
// 4. MESIN GLOBAL AUDIO DSP ENGINE (SESSION 0 -> YOUTUBE, SPOTIFY, DLL)
// ============================================================================
class GlobalKtvAudioEngine {
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var virtualizer: Virtualizer? = null

    fun startGlobalSession() {
        try {
            release()
            val bandCount = 14
            // Konfigurasi DynamicsProcessing bersih tanpa EnvironmentalReverb (mencegah suara menjerit)
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,       // Stereo (L & R)
                false,   // Pre-EQ nonaktif (fokus ke 14-Band Post-EQ)
                bandCount,
                true,    // Multi-Band Compressor (MBC) untuk Punch
                bandCount,
                true,    // Post-EQ aktif (14-Band Parametric)
                bandCount,
                true     // Output Limiter aktif
            ).build()

            // Priority tinggi (Int.MAX_VALUE / 2) agar tidak dikalahkan EQ bawaan HP
            dynamicsProcessing = DynamicsProcessing(1000, 0, config).apply {
                enabled = KtvDspState.isDspEnabled
            }

            // Stereo Widener Global (Session 0)
            virtualizer = Virtualizer(1000, 0).apply {
                enabled = KtvDspState.isDspEnabled
            }

            updateAllParameters()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun updateAllParameters() {
        val dp = dynamicsProcessing ?: return
        try {
            dp.enabled = KtvDspState.isDspEnabled
            // Pre-gain dikompensasi sedikit agar tidak clipping saat bass dinaikkan
            val safeInputGain = (KtvDspState.musicPreGainDb - (KtvDspState.subBoostDb * 0.25f)).coerceIn(-15f, 12f)
            dp.setInputGainAllChannelsTo(safeInputGain)

            // Terapkan 14-Band Post-EQ (cutoffFrequency sudah terurut naik ketat B1..B14)
            KtvDspState.bands.forEachIndexed { index, band ->
                var finalGain = band.gainDb
                if (band.centerFreq <= KtvDspState.subFreqHz + 30f) {
                    finalGain += KtvDspState.subBoostDb * 0.75f
                }
                if (band.centerFreq in 2000f..5200f) {
                    finalGain += KtvDspState.clarityDb * 0.55f
                }
                // Tambah kehangatan mid-bass halus jika Space dinaikkan
                if (band.centerFreq in 180f..400f && KtvDspState.roomSpace > 0f) {
                    finalGain += (KtvDspState.roomSpace / 100f) * 2.0f
                }
                finalGain = finalGain.coerceIn(-15f, 15f)

                val eqBand = DynamicsProcessing.EqBand(true, band.cutoffFreq, finalGain)
                dp.setPostEqBandAllChannelsTo(index, eqBand)

                // Multi-band Punch Compressor (postGain = 0f agar tidak menjerit/distorsi!)
                val punchActive = KtvDspState.punchRatio > 5f
                val ratio = 1.0f + (KtvDspState.punchRatio / 100f) * 3.0f
                val mbcBand = DynamicsProcessing.MbcBand(
                    punchActive,
                    band.cutoffFreq,
                    10f,
                    120f,
                    ratio,
                    -16f,
                    8f,
                    0f,   // PreGain 0dB
                    0f,   // PostGain 0dB (PENTING: mencegah suara melengking/clipping)
                    0f,
                    0f
                )
                dp.setMbcBandAllChannelsTo(index, mbcBand)
            }

            // Output Limiter Anti-Distorsi & Anti-Clipping
            val limiter = DynamicsProcessing.Limiter(
                true,
                KtvDspState.isLimiterEnabled,
                0,
                1f,
                60f,
                if (KtvDspState.isLimiterEnabled) 20f else 1f,
                -1.5f,
                0f
            )
            dp.setLimiterAllChannelsTo(limiter)

            // Stereo Widener (maksimal 75% agar fase stereo tetap bersih & tidak melengking)
            virtualizer?.let { virt ->
                virt.enabled = KtvDspState.isDspEnabled && KtvDspState.stereoWide > 0f
                if (virt.strengthSupported) {
                    val safeStrength = (KtvDspState.stereoWide * 7.5f).toInt().coerceIn(0, 750).toShort()
                    virt.setStrength(safeStrength)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun release() {
        try {
            dynamicsProcessing?.release()
            virtualizer?.release()
        } catch (_: Exception) {
        }
        dynamicsProcessing = null
        virtualizer = null
    }
}

// ============================================================================
// 5. FOREGROUND SERVICE (BERJALAN PERMANEN DI LATAR BELAKANG)
// ============================================================================
class KtvDspForegroundService : Service() {
    companion object {
        const val CHANNEL_ID = "ktv_pro_k500_dsp_channel"
        const val ACTION_UPDATE = "ACTION_UPDATE_DSP"
        var engine: GlobalKtvAudioEngine? = null
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(1001, buildNotification())
        engine = GlobalKtvAudioEngine().apply { startGlobalSession() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_UPDATE) {
            engine?.updateAllParameters()
        }
        return START_STICKY // Otomatis hidup kembali jika dibersihkan sistem Android
    }

    override fun onDestroy() {
        engine?.release()
        engine = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "KTV PRO K500 Global Equalizer",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Memproses audio YouTube & aplikasi musik di latar belakang"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("RECORDING TECH KTV PRO K500")
            .setContentText("Global 14-Band Parametric EQ Aktif (YouTube / Sistem)")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}

// ============================================================================
// 6. MAIN ACTIVITY & ANTARMUKA PORTRAIT KTV PRO K500 (JETPACK COMPOSE)
// ============================================================================
class MainActivity : ComponentActivity() {
    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { startDspService() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startDspService()
        }

        setContent {
            KtvProK500PortraitScreen(
                onSyncDsp = {
                    val intent = Intent(this, KtvDspForegroundService::class.java).apply {
                        action = KtvDspForegroundService.ACTION_UPDATE
                    }
                    startService(intent)
                }
            )
        }
    }

    private fun startDspService() {
        val serviceIntent = Intent(this, KtvDspForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }
}

@Composable
fun KtvProK500PortraitScreen(onSyncDsp: () -> Unit) {
    val context = LocalContext.current
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090A0D))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 1. HEADER STATUS GLOBAL DSP (OTOMATIS MEMPROSES YOUTUBE & SEMUA APLIKASI)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF12151B), RoundedCornerShape(10.dp))
                    .border(1.dp, Color(0xFF282E3A), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "RECORDING TECH KTV PRO K500",
                        color = Color(0xFFFFAA00),
                        fontWeight = FontWeight.Black,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "GLOBAL ANDROID DSP • YOUTUBE & ALL APPS",
                        color = Color(0xFF00F0FF),
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Button(
                    onClick = {
                        KtvDspState.isDspEnabled = !KtvDspState.isDspEnabled
                        onSyncDsp()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (KtvDspState.isDspEnabled) Color(0xFF00C853) else Color(0xFF374151)
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text(
                        text = if (KtvDspState.isDspEnabled) "DSP: ON" else "DSP: OFF",
                        color = Color.Black,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 11.sp
                    )
                }
            }

            // 2. UNIT RAK HARDWARE KTV PRO K500 (LCD + PRESET + 3 KENOP BESAR + TRIMMER)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(listOf(Color(0xFF232730), Color(0xFF13161B))),
                        RoundedCornerShape(12.dp)
                    )
                    .border(1.dp, Color(0xFF3A404C), RoundedCornerShape(12.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Baris LCD & Preset U1-U3
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Tombol Preset U1, U2, U3
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(
                            "U1" to "U1: KTV MUSIC",
                            "U2" to "U2: CLUB SUB",
                            "U3" to "U3: HI-FI FLAT"
                        ).forEach { (code, fullName) ->
                            val isSelected = KtvDspState.activePreset == fullName
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (isSelected) Color(0xFF00F0FF) else Color(0xFF1E222A))
                                    .border(1.dp, Color(0xFF3E4552), RoundedCornerShape(6.dp))
                                    .clickable {
                                        applyPreset(code)
                                        onSyncDsp()
                                    }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = code,
                                    color = if (isSelected) Color.Black else Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }

                    // Layar LCD Warna KTV PRO K500
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .background(Color(0xFF051322), RoundedCornerShape(8.dp))
                            .border(2.dp, Color(0xFF0A0D12), RoundedCornerShape(8.dp))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("SESSION: GLOBAL (0)", color = Color(0xFF00F0FF), fontSize = 8.sp, fontFamily = FontFamily.Monospace)
                            Text(
                                if (KtvDspState.isLimiterEnabled) "LIM:ON" else "LIM:OFF",
                                color = Color(0xFFFFAA00),
                                fontSize = 8.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        // Bar Level Visual
                        VuBarRow("MUS L", 0.78f)
                        VuBarRow("MUS R", 0.74f)
                        VuBarRow("SUB", (KtvDspState.subBoostDb / 15f).coerceIn(0.2f, 1f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(KtvDspState.activePreset, color = Color(0xFFFFAA00), fontSize = 9.sp, fontWeight = FontWeight.Bold)
                            Text("SUB:+${KtvDspState.subBoostDb.toInt()}dB", color = Color.White, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                        }
                    }

                    // Tombol Limiter & Reset
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        HardwareSmallButton(
                            label = "LIMITER",
                            active = KtvDspState.isLimiterEnabled,
                            onClick = {
                                KtvDspState.isLimiterEnabled = !KtvDspState.isLimiterEnabled
                                onSyncDsp()
                            }
                        )
                        HardwareSmallButton(
                            label = "FLAT 0",
                            active = false,
                            onClick = {
                                KtvDspState.bands.indices.forEach { i ->
                                    KtvDspState.bands[i] = KtvDspState.bands[i].copy(gainDb = 0f)
                                }
                                KtvDspState.subBoostDb = 0f
                                KtvDspState.activePreset = "FLAT 0dB"
                                onSyncDsp()
                            }
                        )
                    }
                }

                // 3 Kenop Besar Utama: SUB BASS | STEREO WIDE | MEDIA VOL
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF14171D), RoundedCornerShape(8.dp))
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    RotaryHardwareKnob(
                        label = "SUB BASS",
                        value = KtvDspState.subBoostDb,
                        range = 0f..15f,
                        size = 48.dp,
                        isTrimmer = false,
                        accentColor = Color(0xFFFFAA00),
                        displayText = "+${KtvDspState.subBoostDb.toInt()}dB",
                        onValueChange = {
                            KtvDspState.subBoostDb = it
                            onSyncDsp()
                        }
                    )
                    RotaryHardwareKnob(
                        label = "STEREO WIDE",
                        value = KtvDspState.stereoWide,
                        range = 0f..100f,
                        size = 48.dp,
                        isTrimmer = false,
                        accentColor = Color(0xFF00F0FF),
                        displayText = "${KtvDspState.stereoWide.toInt()}%",
                        onValueChange = {
                            KtvDspState.stereoWide = it
                            onSyncDsp()
                        }
                    )
                    RotaryHardwareKnob(
                        label = "PRE-GAIN",
                        value = KtvDspState.musicPreGainDb,
                        range = -10f..10f,
                        size = 48.dp,
                        isTrimmer = false,
                        accentColor = Color(0xFF00FF66),
                        displayText = "${if (KtvDspState.musicPreGainDb > 0) "+" else ""}${KtvDspState.musicPreGainDb.toInt()}dB",
                        onValueChange = {
                            KtvDspState.musicPreGainDb = it
                            onSyncDsp()
                        }
                    )
                }

                // Trimmer Sekrup Obeng: SUB & PUNCH + KTV ROOM SPACE
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Trimmer Sub & Punch
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .background(Color(0xFF161920), RoundedCornerShape(8.dp))
                            .padding(6.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        RotaryHardwareKnob(
                            label = "SubHz",
                            value = KtvDspState.subFreqHz,
                            range = 35f..120f,
                            size = 28.dp,
                            isTrimmer = true,
                            accentColor = Color(0xFFFFAA00),
                            displayText = "${KtvDspState.subFreqHz.toInt()}",
                            onValueChange = { KtvDspState.subFreqHz = it; onSyncDsp() }
                        )
                        RotaryHardwareKnob(
                            label = "Punch",
                            value = KtvDspState.punchRatio,
                            range = 0f..100f,
                            size = 28.dp,
                            isTrimmer = true,
                            accentColor = Color(0xFFFFAA00),
                            displayText = "${KtvDspState.punchRatio.toInt()}",
                            onValueChange = { KtvDspState.punchRatio = it; onSyncDsp() }
                        )
                        RotaryHardwareKnob(
                            label = "Clarity",
                            value = KtvDspState.clarityDb,
                            range = 0f..12f,
                            size = 28.dp,
                            isTrimmer = true,
                            accentColor = Color(0xFFFFAA00),
                            displayText = "+${KtvDspState.clarityDb.toInt()}",
                            onValueChange = { KtvDspState.clarityDb = it; onSyncDsp() }
                        )
                    }

                    // Trimmer KTV Room Ambience
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .background(Color(0xFF161920), RoundedCornerShape(8.dp))
                            .padding(6.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        RotaryHardwareKnob(
                            label = "Space",
                            value = KtvDspState.roomSpace,
                            range = 0f..100f,
                            size = 28.dp,
                            isTrimmer = true,
                            accentColor = Color(0xFFC084FC),
                            displayText = "${KtvDspState.roomSpace.toInt()}",
                            onValueChange = { KtvDspState.roomSpace = it; onSyncDsp() }
                        )
                        RotaryHardwareKnob(
                            label = "Decay",
                            value = KtvDspState.reverbDecayMs,
                            range = 500f..3500f,
                            size = 28.dp,
                            isTrimmer = true,
                            accentColor = Color(0xFFC084FC),
                            displayText = String.format("%.1fs", KtvDspState.reverbDecayMs / 1000f),
                            onValueChange = { KtvDspState.reverbDecayMs = it; onSyncDsp() }
                        )
                    }
                }
            }

            // 3. KONSOL 14-BAND PARAMETRIC EQUALIZER (BANK A B1-B7 & BANK B B8-B14)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color(0xFF12151B), RoundedCornerShape(12.dp))
                    .border(1.dp, Color(0xFF282E3A), RoundedCornerShape(12.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Tab Bank A (B1-B7) & Bank B (B8-B14)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0 to "BANK A (B1–B7)", 1 to "BANK B (B8–B14)").forEach { (idx, title) ->
                        val active = KtvDspState.activeBank == idx
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) Color(0xFFD97706) else Color(0xFF1F242E))
                                .clickable { KtvDspState.activeBank = idx }
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = title,
                                color = if (active) Color.White else Color(0xFF94A3B8),
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                // Grafik Kurva Respons Frekuensi 14-Band Real-Time
                ParametricCurveCanvas(
                    bands = KtvDspState.bands,
                    subBoost = KtvDspState.subBoostDb,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(95.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF060C14))
                        .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(8.dp))
                )

                // Grid 7 Band Trimmer Sekrup Obeng per Bank
                val startIdx = KtvDspState.activeBank * 7
                val visibleBands = KtvDspState.bands.subList(startIdx, startIdx + 7)

                LazyVerticalGrid(
                    columns = GridCells.Fixed(4),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(visibleBands.size) { localIdx ->
                        val globalIdx = startIdx + localIdx
                        val band = KtvDspState.bands[globalIdx]
                        BandTrimmerCard(
                            band = band,
                            onGainChange = { newGain ->
                                KtvDspState.bands[globalIdx] = band.copy(gainDb = newGain)
                                onSyncDsp()
                            }
                        )
                    }
                }
            }
        }

        // 4. PANEL TUNER PRESISI BAWAH (MUNCUL SAAT KENOP DIKETUK)
        KtvDspState.selectedTunerTitle?.let { title ->
            EasyTunerBottomSheet(
                title = title,
                value = KtvDspState.selectedTunerValue,
                range = KtvDspState.selectedTunerRange,
                onValueChange = { newVal ->
                    KtvDspState.selectedTunerValue = newVal
                    KtvDspState.onTunerValueChanged?.invoke(newVal)
                    onSyncDsp()
                },
                onClose = { KtvDspState.selectedTunerTitle = null }
            )
        }
    }
}

// ============================================================================
// KOMPONEN UI HARDWARE (KENOP OBENG TRIMMER, KURVA EQ, VU METER, TUNER)
// ============================================================================
@Composable
fun RotaryHardwareKnob(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    size: Dp,
    isTrimmer: Boolean,
    accentColor: Color,
    displayText: String,
    onValueChange: (Float) -> Unit
) {
    val pct = ((value - range.start) / (range.endInclusive - range.start)).coerceIn(0f, 1f)
    val angle = -135f + pct * 270f

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = Color(0xFF94A3B8), fontSize = 8.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(3.dp))
        Box(
            modifier = Modifier
                .size(size)
                .rotate(angle)
                .clip(CircleShape)
                .background(if (isTrimmer) Color(0xFF0E1014) else Color(0xFF282D37))
                .border(2.dp, if (isTrimmer) Color(0xFF475569) else accentColor, CircleShape)
                .clickable {
                    KtvDspState.selectedTunerTitle = label
                    KtvDspState.selectedTunerValue = value
                    KtvDspState.selectedTunerRange = range
                    KtvDspState.onTunerValueChanged = onValueChange
                }
                .pointerInput(range) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        val delta = (-dragAmount.y + dragAmount.x) / 140f
                        val span = range.endInclusive - range.start
                        val next = (value + delta * span).coerceIn(range.start, range.endInclusive)
                        onValueChange(next)
                    }
                },
            contentAlignment = Alignment.TopCenter
        ) {
            if (isTrimmer) {
                // Celah Obeng Minus di tengah Trimmer Potentiometer
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .width(3.dp)
                        .height(size * 0.72f)
                        .background(Color(0xFFCBD5E1), RoundedCornerShape(1.dp))
                )
            }
            // Titik Indikator Arah Jam
            Box(
                modifier = Modifier
                    .padding(top = 3.dp)
                    .size(4.dp)
                    .background(accentColor, CircleShape)
            )
        }
        Spacer(modifier = Modifier.height(2.dp))
        Text(displayText, color = accentColor, fontSize = 9.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun BandTrimmerCard(band: ParametricBand, onGainChange: (Float) -> Unit) {
    val freqLabel = if (band.centerFreq >= 1000f) String.format("%.1fk", band.centerFreq / 1000f) else "${band.centerFreq.toInt()}Hz"
    Column(
        modifier = Modifier
            .background(Color(0xFF181C24), RoundedCornerShape(8.dp))
            .border(1.dp, Color(0xFF2B313E), RoundedCornerShape(8.dp))
            .padding(vertical = 6.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("B${band.id} • $freqLabel", color = Color(0xFF00F0FF), fontSize = 8.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(4.dp))
        RotaryHardwareKnob(
            label = "GAIN",
            value = band.gainDb,
            range = -15f..15f,
            size = 32.dp,
            isTrimmer = true,
            accentColor = Color(0xFFFFAA00),
            displayText = String.format("%+.1fdB", band.gainDb),
            onValueChange = onGainChange
        )
    }
}

@Composable
fun ParametricCurveCanvas(bands: List<ParametricBand>, subBoost: Float, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val midY = h / 2f

        // Garis 0 dB
        drawLine(
            color = Color(0x3300F0FF),
            start = Offset(0f, midY),
            end = Offset(w, midY),
            strokeWidth = 1.5f
        )

        val path = Path()
        val steps = 120
        for (i in 0..steps) {
            val px = (i.toFloat() / steps) * w
            val freq = 20f * (20000f / 20f).pow(i.toFloat() / steps)
            var totalDb = subBoost / (1f + exp(ln((freq / 65f).toDouble()).toFloat() * 2.5f))

            bands.forEach { b ->
                val octaves = log10(freq / b.centerFreq) / log10(2f)
                val bw = 1f / max(0.4f, b.qWidth)
                totalDb += b.gainDb * exp(-(octaves * octaves) / (2f * bw * bw))
            }

            val clamped = totalDb.coerceIn(-16f, 16f)
            val py = midY - (clamped / 16f) * (h * 0.42f)
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }

        drawPath(
            path = path,
            color = Color(0xFFFFAA00),
            style = Stroke(width = 3f, cap = StrokeCap.Round)
        )
    }
}

@Composable
fun VuBarRow(label: String, level: Float) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = Color(0xFF94A3B8), fontSize = 7.sp, modifier = Modifier.width(26.dp))
        Row(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            val active = (level * 14).toInt()
            for (i in 0 until 14) {
                val color = when {
                    i >= active -> Color(0xFF1E293B)
                    i < 9 -> Color(0xFF00FF66)
                    i < 12 -> Color(0xFFFFCC00)
                    else -> Color(0xFFFF2A55)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(5.dp)
                        .background(color, RoundedCornerShape(1.dp))
                )
            }
        }
    }
}

@Composable
fun HardwareSmallButton(label: String, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) Color(0xFF0284C7) else Color(0xFF1E222A))
            .border(1.dp, Color(0xFF3E4552), RoundedCornerShape(6.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
}

@Composable
fun EasyTunerBottomSheet(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onClose: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xF0181D26), RoundedCornerShape(14.dp))
                .border(1.dp, Color(0xFF00F0FF), RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.width(68.dp)) {
                Text(title, color = Color(0xFF94A3B8), fontSize = 9.sp, fontWeight = FontWeight.Bold)
                Text(String.format("%.1f", value), color = Color(0xFF00F0FF), fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
            Slider(
                value = value,
                onValueChange = onValueChange,
                valueRange = range,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onClose) {
                Text("OK", color = Color(0xFFFFAA00), fontWeight = FontWeight.Bold)
            }
        }
    }
}

fun applyPreset(code: String) {
    when (code) {
        "U1" -> {
            KtvDspState.activePreset = "U1: KTV MUSIC"
            KtvDspState.subBoostDb = 4.5f
            KtvDspState.stereoWide = 50f
            KtvDspState.clarityDb = 3.0f
            val gains = listOf(3.5f, 2.5f, 1.0f, -2.0f, -1.5f, -0.5f, 1.0f, 1.5f, 2.5f, 2.0f, 2.5f, 3.0f, 2.5f, 2.0f)
            gains.forEachIndexed { i, g -> KtvDspState.bands[i] = KtvDspState.bands[i].copy(gainDb = g) }
        }
        "U2" -> {
            KtvDspState.activePreset = "U2: CLUB SUB"
            KtvDspState.subBoostDb = 8.5f
            KtvDspState.stereoWide = 65f
            KtvDspState.clarityDb = 4.0f
            val gains = listOf(7.0f, 5.5f, 3.0f, -3.0f, -2.0f, -1.0f, 0.5f, 1.5f, 3.5f, 3.0f, 3.5f, 4.5f, 4.0f, 3.0f)
            gains.forEachIndexed { i, g -> KtvDspState.bands[i] = KtvDspState.bands[i].copy(gainDb = g) }
        }
        "U3" -> {
            KtvDspState.activePreset = "U3: HI-FI FLAT"
            KtvDspState.subBoostDb = 1.5f
            KtvDspState.stereoWide = 30f
            KtvDspState.clarityDb = 1.5f
            val gains = listOf(1.5f, 1.0f, 0.5f, -0.5f, 0.0f, 0.0f, 0.5f, 0.5f, 1.0f, 1.0f, 1.5f, 2.0f, 1.5f, 1.0f)
            gains.forEachIndexed { i, g -> KtvDspState.bands[i] = KtvDspState.bands[i].copy(gainDb = g) }
        }
    }
}
