package com.fraschze97.fras31eq

import android.Manifest
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Pengelola Integrasi Chip DAC Eksternal (USB Type-C DAC), Bluetooth Hi-Res Codec
 * (LDAC, aptX Adaptive/Lossless, LHDC, LC3 LE Audio, AAC), dan Internal Hi-Res DAC.
 */
object HiResDacManager {

    data class DacHardwareInfo(
        val isUsbDacConnected: Boolean,
        val isBluetoothConnected: Boolean,
        val deviceName: String,
        val detectedChipFamily: String,
        val activeCodecName: String,
        val chipProfileId: Int,
        val maxSampleRateHz: Int,
        val maxBitDepth: Int,
        val isBitPerfectSupported: Boolean
    )

    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    private var cachedBtCodecName: String = "AAC / SBC"

    @Volatile
    private var cachedBtSampleRate: Int = 48000

    @Volatile
    private var cachedBtBits: Int = 24

    init {
        isNativeLoaded = try {
            System.loadLibrary("fras_hires_dac_engine")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    /**
     * Memindai hardware DAC maupun Bluetooth Audio Codec aktif secara real-time
     */
    fun inspectConnectedDac(context: Context): DacHardwareInfo {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager

        // 1. Cek USB Audio Class Device yang tertancap di port Type-C
        var usbAudioDevice: UsbDevice? = null
        usbManager?.deviceList?.values?.forEach { device ->
            for (i in 0 until device.interfaceCount) {
                if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_AUDIO) {
                    usbAudioDevice = device
                    break
                }
            }
        }

        var maxRate = 48000
        var maxBits = 24
        var halDeviceName = "Internal SoC Hi-Fi DAC"
        var hasUsbOutput = false
        var hasBtOutput = false
        var isLeAudio = false
        var bitPerfectReady = false
        var activeCodec = "PCM Lossless"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val usbOut = outputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE
            }
            val btOut = outputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }

            if (usbOut != null) {
                hasUsbOutput = true
                halDeviceName = usbOut.productName?.toString()?.takeIf { it.isNotBlank() }
                    ?: usbAudioDevice?.productName
                    ?: "External USB Hi-Res DAC"

                maxRate = usbOut.sampleRates.maxOrNull() ?: 96000
                maxBits = when {
                    usbOut.encodings.contains(AudioFormat.ENCODING_PCM_32BIT) ||
                    usbOut.encodings.contains(AudioFormat.ENCODING_PCM_FLOAT) -> 32
                    usbOut.encodings.contains(AudioFormat.ENCODING_PCM_24BIT_PACKED) -> 24
                    else -> 24
                }
                activeCodec = "USB Direct PCM"

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    bitPerfectReady = enableAndroid14BitPerfectMixer(audioManager, usbOut)
                }
            } else if (btOut != null) {
                hasBtOutput = true
                halDeviceName = btOut.productName?.toString()?.takeIf { it.isNotBlank() }
                    ?: "Bluetooth Wireless Audio"

                isLeAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    btOut.type == AudioDeviceInfo.TYPE_BLE_HEADSET

                if (isLeAudio) {
                    activeCodec = "LC3 (LE Audio Next-Gen)"
                    maxRate = btOut.sampleRates.maxOrNull() ?: 48000
                    maxBits = 24
                } else {
                    queryActiveBluetoothA2dpCodec(context)
                    activeCodec = cachedBtCodecName
                    maxRate = btOut.sampleRates.maxOrNull()?.coerceAtLeast(cachedBtSampleRate) ?: cachedBtSampleRate
                    maxBits = cachedBtBits
                }
            } else {
                val hwRate = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
                if (hwRate != null && hwRate > maxRate) maxRate = hwRate
            }
        }

        val fullIdentifier = "${halDeviceName} ${usbAudioDevice?.manufacturerName ?: ""}".lowercase()
        val (chipFamily, profileId) = when {
            hasBtOutput -> "BT $activeCodec" to 1

            fullIdentifier.contains("ess") || fullIdentifier.contains("sabre") ||
            fullIdentifier.contains("9038") || fullIdentifier.contains("9281") ||
            fullIdentifier.contains("shanling") || fullIdentifier.contains("hidizs") ->
                "ESS Sabre Pro Architecture" to 2

            fullIdentifier.contains("akm") || fullIdentifier.contains("4493") ||
            fullIdentifier.contains("4499") || fullIdentifier.contains("fiio") ||
            fullIdentifier.contains("ka13") || fullIdentifier.contains("ka17") ->
                "AKM Velvet Sound Architecture" to 3

            hasUsbOutput || fullIdentifier.contains("cirrus") || fullIdentifier.contains("cs43131") ||
            fullIdentifier.contains("cs43198") || fullIdentifier.contains("apple") ||
            fullIdentifier.contains("moondrop") || fullIdentifier.contains("ibasso") ->
                "Cirrus Logic MasterHIFI CS43131/198" to 1

            else ->
                "Internal 24-Bit Lossless DAC" to 0
        }

        val info = DacHardwareInfo(
            isUsbDacConnected = hasUsbOutput || usbAudioDevice != null,
            isBluetoothConnected = hasBtOutput,
            deviceName = halDeviceName,
            detectedChipFamily = chipFamily,
            activeCodecName = activeCodec,
            chipProfileId = profileId,
            maxSampleRateHz = maxRate,
            maxBitDepth = maxBits,
            isBitPerfectSupported = bitPerfectReady
        )

        updateDacSettings(
            sampleRateHz = info.maxSampleRateHz.toDouble(),
            bitDepth = info.maxBitDepth,
            chipProfileId = info.chipProfileId,
            bitPerfectBypass = false,
            impedanceMode = 0
        )

        return info
    }

    /**
     * Membaca codec Bluetooth A2DP aktif dari BluetoothCodecStatus (LDAC, aptX HD/Adaptive, LHDC, AAC, SBC)
     */
    @Suppress("DEPRECATION")
    private fun queryActiveBluetoothA2dpCodec(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            cachedBtCodecName = "AAC / Hi-Res BT"
            return
        }

        try {
            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter: BluetoothAdapter = btManager?.adapter ?: return
            if (!adapter.isEnabled) return

            adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                    try {
                        val a2dp = proxy as? BluetoothA2dp ?: return
                        val activeDev = a2dp.connectedDevices.firstOrNull() ?: return

                        // Gunakan Reflection karena getCodecStatus() dan field BluetoothCodecConfig berstatus @hide di Android SDK
                        val getCodecStatusMethod = a2dp.javaClass.getMethod("getCodecStatus", android.bluetooth.BluetoothDevice::class.java)
                        val codecStatus = getCodecStatusMethod.invoke(a2dp, activeDev) ?: return

                        val getCodecConfigMethod = codecStatus.javaClass.getMethod("getCodecConfig")
                        val config = getCodecConfigMethod.invoke(codecStatus) ?: return

                        val codecType = config.javaClass.getMethod("getCodecType").invoke(config) as? Int ?: -1
                        val sampleRate = config.javaClass.getMethod("getSampleRate").invoke(config) as? Int ?: 0
                        val bitsPerSample = config.javaClass.getMethod("getBitsPerSample").invoke(config) as? Int ?: 0

                        cachedBtCodecName = resolveCodecTypeName(codecType)
                        cachedBtSampleRate = when (sampleRate) {
                            BluetoothCodecConfig.SAMPLE_RATE_96000 -> 96000
                            BluetoothCodecConfig.SAMPLE_RATE_88200 -> 88200
                            BluetoothCodecConfig.SAMPLE_RATE_48000 -> 48000
                            BluetoothCodecConfig.SAMPLE_RATE_44100 -> 44100
                            else -> 48000
                        }
                        cachedBtBits = when (bitsPerSample) {
                            BluetoothCodecConfig.BITS_PER_SAMPLE_32 -> 32
                            BluetoothCodecConfig.BITS_PER_SAMPLE_24 -> 24
                            else -> 16
                        }
                    } catch (_: Exception) {
                    } finally {
                        adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    }
                }

                override fun onServiceDisconnected(profile: Int) {}
            }, BluetoothProfile.A2DP)
        } catch (_: Exception) {
        }
    }

    private fun resolveCodecTypeName(codecType: Int): String {
        return when (codecType) {
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC -> "LDAC 990kbps (Hi-Res)"
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX_HD -> "aptX HD 24-Bit"
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX -> "aptX"
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC -> "AAC (Apple/Studio)"
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC -> "SBC"
            5 -> "aptX Adaptive / Lossless"
            6 -> "LHDC / LLAC Hi-Res"
            7 -> "LC3 (LE Audio)"
            else -> "AAC / Hi-Res BT"
        }
    }

    private fun enableAndroid14BitPerfectMixer(
        audioManager: AudioManager,
        usbDevice: AudioDeviceInfo
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()

            val supportedMixers = audioManager.getSupportedMixerAttributes(usbDevice)
            val bitPerfectAttr = supportedMixers.firstOrNull {
                it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
            } ?: return false

            audioManager.setPreferredMixerAttributes(attrs, usbDevice, bitPerfectAttr)
        } catch (_: Exception) {
            false
        }
    }

    fun updateDacSettings(
        sampleRateHz: Double,
        bitDepth: Int,
        chipProfileId: Int,
        bitPerfectBypass: Boolean,
        impedanceMode: Int
    ) {
        if (!isNativeLoaded) return
        try {
            nativeConfigureDac(sampleRateHz, bitDepth, chipProfileId, bitPerfectBypass, impedanceMode)
        } catch (_: UnsatisfiedLinkError) {
            isNativeLoaded = false
        } catch (_: Exception) {
        }
    }

    fun updateAudiophileSuite(
        enableCrossfeed: Boolean = true,
        crossfeedStrength: Double = 0.30,
        enableDsee: Boolean = true,
        dseeStrength: Double = 0.25,
        enableFletcherMunson: Boolean = true,
        volumeNorm: Double = 0.70,
        spatial3dWidth: Double = 1.08
    ) {
        if (!isNativeLoaded) return
        try {
            nativeConfigureAudiophileSuite(
                enableCrossfeed,
                crossfeedStrength,
                enableDsee,
                dseeStrength,
                enableFletcherMunson,
                volumeNorm,
                spatial3dWidth
            )
        } catch (_: UnsatisfiedLinkError) {
            isNativeLoaded = false
        } catch (_: Exception) {
        }
    }

    fun updateHeadTracking(enabled: Boolean, yawDegrees: Double) {
        if (!isNativeLoaded) return
        try {
            nativeConfigureHeadTracking(enabled, yawDegrees)
        } catch (_: UnsatisfiedLinkError) {
            isNativeLoaded = false
        } catch (_: Exception) {
        }
    }

    fun processDacBuffer(stereoBuffer: FloatArray, frames: Int) {
        if (!isNativeLoaded || frames <= 0) return
        try {
            nativeProcessDacBuffer(stereoBuffer, frames)
        } catch (_: UnsatisfiedLinkError) {
            isNativeLoaded = false
        } catch (_: Exception) {
        }
    }

    private external fun nativeConfigureDac(
        sampleRate: Double,
        bitDepth: Int,
        chipProfileId: Int,
        bitPerfectBypass: Boolean,
        impedanceMode: Int
    )

    private external fun nativeConfigureAudiophileSuite(
        enableCrossfeed: Boolean,
        cfStrength: Double,
        enableDsee: Boolean,
        dseeStrength: Double,
        enableLoudness: Boolean,
        volumeNorm: Double,
        width3d: Double
    )

    private external fun nativeConfigureHeadTracking(
        enabled: Boolean,
        yawDegrees: Double
    )

    private external fun nativeProcessDacBuffer(
        stereoBuffer: FloatArray,
        frames: Int
    )
}
