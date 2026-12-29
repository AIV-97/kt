package com.fraschze97.fras31eq

/**
 * Jembatan JNI untuk libfras_broadcast_engine.so
 * Memberikan karakter suara jernih, padat, dan dinamis setara CoreAudio iPhone
 * serta aman dari distorsi/noise saat digunakan untuk Live Streaming.
 */
object BroadcastDspEngine {

    var isLoaded: Boolean = false
        private set

    init {
        isLoaded = try {
            System.loadLibrary("fras_broadcast_engine")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun initEngine(sampleRate: Float = 48000f) {
        if (!isLoaded) return
        nativeInit(sampleRate)
    }

    fun configureForLiveStreaming(
        enableBroadcast: Boolean = true,
        enableNoiseGate: Boolean = true,
        enableDeEsser: Boolean = true,
        iosAirClarityDb: Float = 2.5f,
        subHarmonicDepth: Float = 0.28f,
        stereoWidth: Float = 1.08f,
        broadcastLoudnessBoostDb: Float = 1.5f
    ) {
        if (!isLoaded) return
        nativeUpdateParams(
            enableBroadcast = enableBroadcast,
            enableGate = enableNoiseGate,
            enableDeEsser = enableDeEsser,
            clarityDb = iosAirClarityDb,
            subHarmonic = subHarmonicDepth,
            width = stereoWidth,
            loudnessBoostDb = broadcastLoudnessBoostDb
        )
    }

    fun processStereoBuffer(pcmStereoBuffer: FloatArray, frameCount: Int) {
        if (!isLoaded || frameCount <= 0) return
        nativeProcessStereoFloatArray(pcmStereoBuffer, frameCount)
    }

    private external fun nativeInit(sampleRate: Float)

    private external fun nativeUpdateParams(
        enableBroadcast: Boolean,
        enableGate: Boolean,
        enableDeEsser: Boolean,
        clarityDb: Float,
        subHarmonic: Float,
        width: Float,
        loudnessBoostDb: Float
    )

    private external fun nativeProcessStereoFloatArray(
        pcmStereoBuffer: FloatArray,
        frameCount: Int
    )
}
