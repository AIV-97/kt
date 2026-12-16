#include <jni.h>
#include <cmath>
#include <cstring>
#include <algorithm>
#include <atomic>
#include <mutex>

// Konstanta standar matematika & ISO 31-Band Frequencies
static constexpr double PI = 3.14159265358979323846;
static constexpr int NUM_BANDS = 31;
static constexpr double ISO_FREQS[NUM_BANDS] = {
    20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0,
    200.0, 250.0, 315.0, 400.0, 500.0, 630.0, 800.0, 1000.0, 1250.0, 1600.0,
    2000.0, 2500.0, 3150.0, 4000.0, 5000.0, 6300.0, 8000.0, 10000.0, 12500.0, 16000.0, 20000.0
};

/**
 * Filter Biquad Stereo 64-bit Double Precision (Transposed Direct Form II)
 */
struct StereoBiquad {
    double b0 = 1.0, b1 = 0.0, b2 = 0.0;
    double a1 = 0.0, a2 = 0.0;
    double z1L = 0.0, z2L = 0.0;
    double z1R = 0.0, z2R = 0.0;

    void reset() {
        z1L = z2L = z1R = z2R = 0.0;
    }

    void setPeaking(double sampleRate, double freq, double q, double gainDb) {
        if (freq >= sampleRate * 0.49 || std::abs(gainDb) < 0.01) {
            b0 = 1.0; b1 = 0.0; b2 = 0.0; a1 = 0.0; a2 = 0.0;
            return;
        }
        const double A = std::pow(10.0, gainDb / 40.0);
        const double w0 = 2.0 * PI * freq / sampleRate;
        const double cosW0 = std::cos(w0);
        const double sinW0 = std::sin(w0);
        const double alpha = sinW0 / (2.0 * q);

        const double a0 = 1.0 + alpha / A;
        b0 = (1.0 + alpha * A) / a0;
        b1 = (-2.0 * cosW0) / a0;
        b2 = (1.0 - alpha * A) / a0;
        a1 = (-2.0 * cosW0) / a0;
        a2 = (1.0 - alpha / A) / a0;
    }

    void setLowShelf(double sampleRate, double freq, double slope, double gainDb) {
        if (std::abs(gainDb) < 0.01) {
            b0 = 1.0; b1 = 0.0; b2 = 0.0; a1 = 0.0; a2 = 0.0;
            return;
        }
        const double A = std::pow(10.0, gainDb / 40.0);
        const double w0 = 2.0 * PI * freq / sampleRate;
        const double cosW0 = std::cos(w0);
        const double sinW0 = std::sin(w0);
        const double alpha = sinW0 / 2.0 * std::sqrt((A + 1.0 / A) * (1.0 / slope - 1.0) + 2.0);
        const double twoSqrtAAlpha = 2.0 * std::sqrt(A) * alpha;

        const double a0 = (A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha;
        b0 = (A * ((A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha)) / a0;
        b1 = (2.0 * A * ((A - 1.0) - (A + 1.0) * cosW0)) / a0;
        b2 = (A * ((A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha)) / a0;
        a1 = (-2.0 * ((A - 1.0) + (A + 1.0) * cosW0)) / a0;
        a2 = ((A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha) / a0;
    }

    void setHighShelf(double sampleRate, double freq, double slope, double gainDb) {
        if (std::abs(gainDb) < 0.01) {
            b0 = 1.0; b1 = 0.0; b2 = 0.0; a1 = 0.0; a2 = 0.0;
            return;
        }
        const double clampedFreq = std::min(freq, sampleRate * 0.45);
        const double A = std::pow(10.0, gainDb / 40.0);
        const double w0 = 2.0 * PI * clampedFreq / sampleRate;
        const double cosW0 = std::cos(w0);
        const double sinW0 = std::sin(w0);
        const double alpha = sinW0 / 2.0 * std::sqrt((A + 1.0 / A) * (1.0 / slope - 1.0) + 2.0);
        const double twoSqrtAAlpha = 2.0 * std::sqrt(A) * alpha;

        const double a0 = (A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha;
        b0 = (A * ((A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha)) / a0;
        b1 = (-2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0)) / a0;
        b2 = (A * ((A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha)) / a0;
        a1 = (2.0 * ((A - 1.0) - (A + 1.0) * cosW0)) / a0;
        a2 = ((A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha) / a0;
    }

    inline void processStereo(double& inL, double& inR) {
        const double outL = b0 * inL + z1L;
        z1L = b1 * inL - a1 * outL + z2L;
        z2L = b2 * inL - a2 * outL;
        inL = outL;

        const double outR = b0 * inR + z1R;
        z1R = b1 * inR - a1 * outR + z2R;
        z2R = b2 * inR - a2 * outR;
        inR = outR;
    }
};

/**
 * Class-A Vacuum Tube Harmonic Saturator (Kalibrasi Triode Transparan)
 * Menambahkan harmonik ke-2 yang hangat tanpa distorsi pecah atau mendem.
 */
class TubeHarmonicAmplifier {
public:
    inline void processStereo(double& L, double& R, double driveLinear, double warmthPct) const {
        L *= driveLinear;
        R *= driveLinear;
        if (warmthPct <= 0.5) return;

        const double w = warmthPct / 100.0;
        const double drive = 1.0 + w * 1.45;
        const double norm = 1.0 / std::tanh(drive);
        const double wet = w * 0.32;
        const double dry = 1.0 - w * 0.30;

        const double asymL = L + (0.08 * w) * (L * L);
        const double asymR = R + (0.08 * w) * (R * R);

        const double satL = std::tanh(asymL * drive) * norm;
        const double satR = std::tanh(asymR * drive) * norm;

        L = L * dry + satL * wet;
        R = R * dry + satR * wet;
    }
};

/**
 * Pro Mastering Punch Compressor (Soft-Knee + Anti-Tremolo Envelope)
 * Menggunakan Attack 35ms & Release 280ms agar musik YouTube/Streaming tidak berdenyut.
 */
class MasteringCompressor {
public:
    void init(double sr) {
        sampleRate = sr;
        envDb = -96.0;
        attackCoeff = std::exp(-1.0 / (0.035 * sr));
        releaseCoeff = std::exp(-1.0 / (0.280 * sr));
    }

    inline void processStereo(double& L, double& R, double thresholdDb, double ratio, double makeupLinear) {
        if (ratio <= 1.02) {
            L *= makeupLinear;
            R *= makeupLinear;
            return;
        }

        const double safeRatio = std::min(ratio, 4.5);
        const double peak = std::max(std::abs(L), std::abs(R)) + 1e-12;
        const double inDb = 20.0 * std::log10(peak);

        if (inDb > envDb) {
            envDb = attackCoeff * envDb + (1.0 - attackCoeff) * inDb;
        } else {
            envDb = releaseCoeff * envDb + (1.0 - releaseCoeff) * inDb;
        }

        // Soft-Knee 10 dB untuk mencegah pumping/tremolo mendadak pada threshold
        constexpr double kneeWidth = 10.0;
        const double halfKnee = kneeWidth * 0.5;
        const double diff = envDb - thresholdDb;

        double gainReductionDb = 0.0;
        if (diff <= -halfKnee) {
            gainReductionDb = 0.0;
        } else if (diff >= halfKnee) {
            gainReductionDb = -diff * (1.0 - 1.0 / safeRatio);
        } else {
            const double kneeFactor = (diff + halfKnee);
            gainReductionDb = -(1.0 - 1.0 / safeRatio) * (kneeFactor * kneeFactor) / (2.0 * kneeWidth);
        }

        const double gainLinear = std::pow(10.0, gainReductionDb / 20.0) * makeupLinear;
        L *= gainLinear;
        R *= gainLinear;
    }

private:
    double sampleRate = 48000.0;
    double envDb = -96.0;
    double attackCoeff = 0.99;
    double releaseCoeff = 0.999;
};

/**
 * Brickwall Lookahead/Envelope Speaker Limiter (-1.0 dBFS Ceiling)
 */
class BrickwallLimiter {
public:
    void init(double sr) {
        sampleRate = sr;
        envelope = 0.0;
        attackCoeff = std::exp(-1.0 / (0.002 * sr));
        releaseCoeff = std::exp(-1.0 / (0.140 * sr));
    }

    inline void processStereo(double& L, double& R, bool enabled) {
        if (!enabled) {
            L = std::clamp(L, -1.0, 1.0);
            R = std::clamp(R, -1.0, 1.0);
            return;
        }

        const double ceiling = 0.89125; // -1.0 dBFS
        const double peak = std::max(std::abs(L), std::abs(R));

        if (peak > envelope) {
            envelope = attackCoeff * envelope + (1.0 - attackCoeff) * peak;
        } else {
            envelope = releaseCoeff * envelope + (1.0 - releaseCoeff) * peak;
        }

        double gain = 1.0;
        if (envelope > ceiling) {
            gain = ceiling / envelope;
        }

        L = std::clamp(L * gain, -0.98, 0.98);
        R = std::clamp(R * gain, -0.98, 0.98);
    }

private:
    double sampleRate = 48000.0;
    double envelope = 0.0;
    double attackCoeff = 0.98;
    double releaseCoeff = 0.999;
};

/**
 * State Global Engine DSP C++
 */
struct FrasDspContext {
    std::mutex paramMutex;
    double sampleRate = 48000.0;

    std::atomic<bool> dspEnabled{true};
    std::atomic<bool> limiterEnabled{true};

    double masterPreampLinear = 1.0;
    double sideWidthFactor = 1.0;
    double ampDriveLinear = 1.0;
    double tubeWarmthPct = 25.0;
    double compThresholdDb = -14.0;
    double compRatio = 2.0;
    double compMakeupLinear = 1.0;

    TubeHarmonicAmplifier tubeAmp;
    StereoBiquad eqBands[NUM_BANDS];
    StereoBiquad bassShelf;
    StereoBiquad clarityShelf;
    MasteringCompressor compressor;
    BrickwallLimiter limiter;

    void initialize(int sr) {
        std::lock_guard<std::mutex> lock(paramMutex);
        sampleRate = static_cast<double>(std::clamp(sr, 22050, 192000));
        for (int i = 0; i < NUM_BANDS; ++i) {
            eqBands[i].reset();
            eqBands[i].setPeaking(sampleRate, ISO_FREQS[i], 4.32, 0.0);
        }
        bassShelf.reset();
        bassShelf.setLowShelf(sampleRate, 65.0, 0.707, 0.0);
        clarityShelf.reset();
        clarityShelf.setHighShelf(sampleRate, 6500.0, 0.707, 0.0);
        compressor.init(sampleRate);
        limiter.init(sampleRate);
    }

    void updateParameters(
        bool enabled,
        bool limiterOn,
        float masterDb,
        float clarityPct,
        float bassPct,
        float widthPct,
        float ampDriveDb,
        float tubeWarmth,
        float compThresh,
        float compRat,
        float compMakeup,
        const float* bands31
    ) {
        std::lock_guard<std::mutex> lock(paramMutex);
        dspEnabled.store(enabled, std::memory_order_relaxed);
        limiterEnabled.store(limiterOn, std::memory_order_relaxed);

        const double clampedMaster = std::clamp(static_cast<double>(masterDb), -12.0, 12.0);
        masterPreampLinear = std::pow(10.0, clampedMaster / 20.0);
        sideWidthFactor = std::clamp(static_cast<double>(widthPct) / 100.0, 0.0, 1.5);

        const double clampedDrive = std::clamp(static_cast<double>(ampDriveDb), 0.0, 6.0);
        ampDriveLinear = std::pow(10.0, clampedDrive / 20.0);
        tubeWarmthPct = std::clamp(static_cast<double>(tubeWarmth), 0.0, 100.0);

        compThresholdDb = std::clamp(static_cast<double>(compThresh), -26.0, 0.0);
        compRatio = std::clamp(static_cast<double>(compRat), 1.0, 6.0);
        const double clampedMakeup = std::clamp(static_cast<double>(compMakeup), 0.0, 4.0);
        compMakeupLinear = std::pow(10.0, clampedMakeup / 20.0);

        for (int i = 0; i < NUM_BANDS; ++i) {
            double g = std::clamp(static_cast<double>(bands31[i]), -12.0, 12.0);
            eqBands[i].setPeaking(sampleRate, ISO_FREQS[i], 4.32, g);
        }

        const double bassGainDb = (std::clamp(static_cast<double>(bassPct), 0.0, 100.0) / 100.0) * 4.5;
        bassShelf.setLowShelf(sampleRate, 65.0, 0.707, bassGainDb);

        const double clarityGainDb = (std::clamp(static_cast<double>(clarityPct), 0.0, 100.0) / 100.0) * 4.5;
        clarityShelf.setHighShelf(sampleRate, 6500.0, 0.707, clarityGainDb);
    }
};

static FrasDspContext gDsp;

extern "C" {

JNIEXPORT void JNICALL
Java_com_fraschze97_fras31eq_NativeDspEngine_nativeInit(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint sampleRate
) {
    gDsp.initialize(sampleRate);
}

JNIEXPORT void JNICALL
Java_com_fraschze97_fras31eq_NativeDspEngine_nativeUpdateParams(
    JNIEnv* env,
    jobject /*thiz*/,
    jboolean enabled,
    jboolean limiter,
    jfloat masterDb,
    jfloat clarity,
    jfloat bass,
    jfloat width,
    jfloat ampDriveDb,
    jfloat tubeWarmth,
    jfloat compThresholdDb,
    jfloat compRatio,
    jfloat compMakeupDb,
    jfloatArray bandsArray
) {
    float localBands[NUM_BANDS] = {0.0f};
    if (bandsArray != nullptr) {
        jsize len = env->GetArrayLength(bandsArray);
        jsize count = std::min(len, static_cast<jsize>(NUM_BANDS));
        env->GetFloatArrayRegion(bandsArray, 0, count, localBands);
    }

    gDsp.updateParameters(
        enabled == JNI_TRUE,
        limiter == JNI_TRUE,
        masterDb,
        clarity,
        bass,
        width,
        ampDriveDb,
        tubeWarmth,
        compThresholdDb,
        compRatio,
        compMakeupDb,
        localBands
    );
}

JNIEXPORT void JNICALL
Java_com_fraschze97_fras31eq_NativeDspEngine_nativeProcessPcm16(
    JNIEnv* env,
    jobject /*thiz*/,
    jshortArray inShorts,
    jshortArray outShorts,
    jint numFrames
) {
    if (inShorts == nullptr || outShorts == nullptr || numFrames <= 0) return;

    jboolean isCopyIn = JNI_FALSE;
    jboolean isCopyOut = JNI_FALSE;

    jshort* inPtr = static_cast<jshort*>(env->GetPrimitiveArrayCritical(inShorts, &isCopyIn));
    jshort* outPtr = static_cast<jshort*>(env->GetPrimitiveArrayCritical(outShorts, &isCopyOut));

    if (inPtr == nullptr || outPtr == nullptr) {
        if (inPtr) env->ReleasePrimitiveArrayCritical(inShorts, inPtr, JNI_ABORT);
        if (outPtr) env->ReleasePrimitiveArrayCritical(outShorts, outPtr, JNI_ABORT);
        return;
    }

    const bool active = gDsp.dspEnabled.load(std::memory_order_relaxed);
    const bool useLimiter = gDsp.limiterEnabled.load(std::memory_order_relaxed);

    std::unique_lock<std::mutex> lock(gDsp.paramMutex, std::try_to_lock);
    const bool hasLock = lock.owns_lock();

    for (int f = 0; f < numFrames; ++f) {
        const int idxL = f * 2;
        const int idxR = idxL + 1;

        double procL = static_cast<double>(inPtr[idxL]) / 32768.0;
        double procR = static_cast<double>(inPtr[idxR]) / 32768.0;

        if (active && hasLock) {
            // 1. Class-A Tube Harmonic Amplifier
            gDsp.tubeAmp.processStereo(procL, procR, gDsp.ampDriveLinear, gDsp.tubeWarmthPct);

            // 2. Master EQ Preamp Gain
            procL *= gDsp.masterPreampLinear;
            procR *= gDsp.masterPreampLinear;

            // 3. 31-Band ISO Peaking Biquad Cascade
            for (int b = 0; b < NUM_BANDS; ++b) {
                gDsp.eqBands[b].processStereo(procL, procR);
            }

            // 4. Sub-Bass Punch & Crystal Clarity Shelves
            gDsp.bassShelf.processStereo(procL, procR);
            gDsp.clarityShelf.processStereo(procL, procR);

            // 5. Mid-Side (M/S) 3D Stereo Widener
            const double mid = (procL + procR) * 0.5;
            const double side = (procL - procR) * 0.5 * gDsp.sideWidthFactor;
            procL = mid + side;
            procR = mid - side;

            // 6. Pro Mastering Punch Compressor
            gDsp.compressor.processStereo(procL, procR, gDsp.compThresholdDb, gDsp.compRatio, gDsp.compMakeupLinear);
        }

        // 7. Brickwall Speaker Limiter (-1.0 dBFS)
        if (hasLock) {
            gDsp.limiter.processStereo(procL, procR, useLimiter);
        } else {
            procL = std::clamp(procL, -1.0, 1.0);
            procR = std::clamp(procR, -1.0, 1.0);
        }

        outPtr[idxL] = static_cast<jshort>(std::lrint(procL * 32767.0));
        outPtr[idxR] = static_cast<jshort>(std::lrint(procR * 32767.0));
    }

    env->ReleasePrimitiveArrayCritical(inShorts, inPtr, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(outShorts, outPtr, 0);
}

JNIEXPORT jstring JNICALL
Java_com_fraschze97_fras31eq_NativeDspEngine_nativeGetEngineInfo(
    JNIEnv* env,
    jobject /*thiz*/
) {
    return env->NewStringUTF("Fras-31EQ C++17 64-Bit Float Native DSP Engine (Tube Amp + 31-Band ISO + Soft-Knee Mastering Compressor + Brickwall Limiter)");
}

} // extern "C"