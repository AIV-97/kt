package com.fraschze97.fras31eq

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build

/**
 * Pengelola Integrasi Chip DAC Eksternal (USB Type-C DAC) & Internal Hi-Res DAC.
 * Mendukung Android 14+ Bit-Perfect Audio Mixer Bypass dan deteksi otomatis
 * chipset ESS Sabre, Cirrus Logic CS43131, dan AKM Velvet Sound.
 */
object HiResDacManager {

    data class DacHardwareInfo(
        val isUsbDacConnected: Boolean,
        val deviceName: String,
        val detectedChipFamily: String,
        val chipProfileId: Int,
        val maxSampleRateHz: Int,
        val maxBitDepth: Int,
        val isBitPerfectSupported: Boolean
    )

    var isNativeLoaded: Boolean = false
        private set

    init {
        isNativeLoaded = try {
            System.loadLibrary("fras_hires_dac_engine")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    /**
     * Memindai hardware DAC yang terhubung ke HP (USB DAC maupun Internal Hi-Res Audio)
     */
    fun inspectConnectedDac(context: Context): DacHardwareInfo {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager

        // 1. Cek USB Audio Class Device yang sedang tertancap di port Type-C
        var usbAudioDevice: UsbDevice? = null
        usbManager?.deviceList?.values?.forEach { device ->
            for (i in 0 until device.interfaceCount) {
                if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_AUDIO) {
                    usbAudioDevice = device
                    break
                }
            }
        }

        // 2. Cek kapabilitas AudioDeviceInfo dari Android Audio HAL
        var maxRate = 48000
        var maxBits = 24
        var halDeviceName = "Internal SoC Hi-Fi DAC"
        var hasUsbOutput = false
        var bitPerfectReady = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val usbOut = outputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE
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

                // Android 14 (API 34+): Aktifkan Bit-Perfect USB Mixer (Bypass OS Resampler)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    bitPerfectReady = enableAndroid14BitPerfectMixer(audioManager, usbOut, maxRate)
                }
            } else {
                val hwRate = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
                if (hwRate != null && hwRate > maxRate) maxRate = hwRate
            }
        }

        // 3. Identifikasi arsitektur chip DAC berdasarkan nama produk / Vendor ID
        val fullIdentifier = "${halDeviceName} ${usbAudioDevice?.manufacturerName ?: ""}".lowercase()
        val (chipFamily, profileId) = when {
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
            deviceName = halDeviceName,
            detectedChipFamily = chipFamily,
            chipProfileId = profileId,
            maxSampleRateHz = maxRate,
            maxBitDepth = maxBits,
            isBitPerfectSupported = bitPerfectReady
        )

        // Otomatis sinkronkan konfigurasi ke mesin C++ 64-Bit
        if (isNativeLoaded) {
            try {
                nativeConfigureDac(
                    sampleRate = info.maxSampleRateHz.toDouble(),
                    bitDepth = info.maxBitDepth,
                    chipProfileId = info.chipProfileId,
                    bitPerfectBypass = false,
                    impedanceMode = 0
                )
            } catch (_: UnsatisfiedLinkError) {
                isNativeLoaded = false
            } catch (_: Exception) {
            }
        }

        return info
    }

    /**
     * Mengaktifkan jalur Bit-Perfect di Android 14+ (API 34) agar OS tidak melakukan
     * downsampling/mixing pada USB DAC eksternal.
     */
    private fun enableAndroid14BitPerfectMixer(
        audioManager: AudioManager,
        usbDevice: AudioDeviceInfo,
        targetSampleRate: Int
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

    /**
     * Mengaktifkan paket teknologi audio flagship di mesin C++ 64-Bit:
     * Binaural Crossfeed + DSEE-HX Upsampler + Fletcher-Munson Loudness + 3D Spatial.
     */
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

    /**
     * Memperbarui sudut kepala (Yaw) secara real-time untuk Dynamic Head-Tracked 3D Audio.
     */
    fun updateHeadTracking(enabled: Boolean, yawDegrees: Double) {
        if (!isNativeLoaded) return
        try {
            nativeConfigureHeadTracking(enabled, yawDegrees)
        } catch (_: UnsatisfiedLinkError) {
            isNativeLoaded = false
        } catch (_: Exception) {
        }
    }

    /**
     * Mengaktifkan paket teknologi audio flagship di mesin C++ 64-Bit:
     * Binaural Crossfeed + DSEE-HX Upsampler + Fletcher-Munson Loudness + 3D Spatial.
     */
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
        nativeConfigureAudiophileSuite(
            enableCrossfeed,
            crossfeedStrength,
            enableDsee,
            dseeStrength,
            enableFletcherMunson,
            volumeNorm,
            spatial3dWidth
        )
    }

    /**
     * Memperbarui sudut kepala (Yaw) secara real-time untuk Dynamic Head-Tracked 3D Audio.
     */
    fun updateHeadTracking(enabled: Boolean, yawDegrees: Double) {
        if (!isNativeLoaded) return
        nativeConfigureHeadTracking(enabled, yawDegrees)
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

    external fun nativeProcessDacBuffer(
        stereoBuffer: FloatArray,
        frames: Int
    )
}