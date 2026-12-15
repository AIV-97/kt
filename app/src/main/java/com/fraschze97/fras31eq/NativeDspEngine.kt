package com.fraschze97.fras31eq

/**
 * JNI Bridge untuk libfras_dsp_native.so (64-bit Float C++ Audio Engine)
 * Menyediakan pemrosesan Class-A Tube Amp, 31-Band ISO EQ, Punch Compressor & Limiter.
 */
object NativeDspEngine {

    var isLoaded: Boolean = false
        private set

    init {
        try {
            System.loadLibrary("fras_dsp_native")
            isLoaded = true
        } catch (_: UnsatisfiedLinkError) {
            isLoaded = false
        }
    }

    external fun nativeInit(sampleRate: Int)

    external fun nativeUpdateParams(
        enabled: Boolean,
        limiter: Boolean,
        masterDb: Float,
        clarity: Float,
        bass: Float,
        width: Float,
        ampDriveDb: Float,
        tubeWarmth: Float,
        compThresholdDb: Float,
        compRatio: Float,
        compMakeupDb: Float,
        bandsArray: FloatArray
    )

    external fun nativeProcessPcm16(
        inShorts: ShortArray,
        outShorts: ShortArray,
        numFrames: Int
    )

    external fun nativeGetEngineInfo(): String
}