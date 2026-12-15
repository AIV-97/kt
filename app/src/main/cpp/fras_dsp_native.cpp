#include <jni.h>
#include <cmath>
#include <cstring>
#include <algorithm>
#include <atomic>
#include <vector>
#include <mutex>

// Konstanta standar matematika & ISO 31-Band Frequencies
static constexpr double PI = 3.14159265358979323846;
static constexpr int NUM_BANDS = 31;
static constexpr double ISO_FREQUENCIES[NUM_BANDS] = {
    20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0,
    200.0, 250.0, 315.0, 400.0, 500.0, 630.0, 800.0, 1000.0, 1250.0, 1600.0,
    2000.0, 2500.0, 3150.0, 4000.0, 5000.0, 6300.0, 8000.0, 10000.0, 12500.0, 16000.0, 20000.0
};

/**
 * Filter Biquad Stereo 64-bit Double Precision (Direct Form I / Transposed Direct Form II)
 * Menghindari quantization noise pada frekuensi sub-bass rendah (20Hz - 80Hz).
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
        if (freq >= sampleRate * 0.49) {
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
        const double A = std::pow(10.0, gainDb / 40.0);
        const double w0 = 2.0 * PI * freq / sampleRate;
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
 * Mesin WSOLA (Waveform Similarity Overlap-Add) + Cubic Hermite Pitch Shifter
 * Menjaga kejernihan vokal karaoke tanpa artefak tremolo/phaser.
 */
class WsolaPitchShifter {
public:
    void init(int sr) {
        sampleRate = std::max(8000, sr);
        grainSize = static_cast<int>(sampleRate * 0.046); // ~46ms grain
        if (grainSize % 2 != 0) grainSize++;
        halfGrain = grainSize / 2;
        searchRadius = static_cast<int>(sampleRate * 0.014); // ±14ms search radius
        delayLen = sampleRate * 2;

        bufL.assign(delayLen, 0.0);
        bufR.assign(delayLen, 0.0);
        hannWin.resize(grainSize);
        for (int i = 0; i < grainSize; ++i) {
            hannWin[i] = 0.5 * (1.0 - std::cos((2.0 * PI * i) / (grainSize - 1)));
        }

        writeIdx = 0;
        grainPosA = 0;
        grainReadA = 0.0;
        grainPosB = halfGrain;
        grainReadB = 0.0;
        initialized = false;
        smoothedSemitones = 0.0;
    }

    void processSample(double inL, double inR, double targetSemitones, double& outL, double& outR) {
        if (delayLen <= 0 || grainSize <= 0) {
            outL = inL;
            outR = inR;
            return;
        }

        bufL[writeIdx] = inL;
        bufR[writeIdx] = inR;

        smoothedSemitones += (targetSemitones - smoothedSemitones) * 0.0025;
        const bool isBypass = std::abs(smoothedSemitones) < 0.015;

        if (!initialized && writeIdx > grainSize * 2) {
            grainReadA = static_cast<double>((writeIdx - grainSize + delayLen) % delayLen);
            grainReadB = grainReadA;
            initialized = true;
        }

        if (isBypass || !initialized) {
            outL = inL;
            outR = inR;
            grainReadA = static_cast<double>((writeIdx - grainSize + delayLen) % delayLen);
            grainReadB = grainReadA;
        } else {
            const double pitchRatio = std::pow(2.0, smoothedSemitones / 12.0);

            if (grainPosA >= grainSize) {
                grainPosA = 0;
                double tailL[128], tailR[128];
                for (int k = 0; k < 128; ++k) {
                    tailL[k] = readCubic(bufL, grainReadB + k);
                    tailR[k] = readCubic(bufR, grainReadB + k);
                }
                const double nominalStart = static_cast<double>(writeIdx) - grainSize * 1.35;
                const int bestOff = findBestPhaseOffset(nominalStart, tailL, tailR, 128);
                grainReadA = wrapPos(nominalStart + bestOff);
            }

            if (grainPosB >= grainSize) {
                grainPosB = 0;
                double tailL[128], tailR[128];
                for (int k = 0; k < 128; ++k) {
                    tailL[k] = readCubic(bufL, grainReadA + k);
                    tailR[k] = readCubic(bufR, grainReadA + k);
                }
                const double nominalStart = static_cast<double>(writeIdx) - grainSize * 1.35;
                const int bestOff = findBestPhaseOffset(nominalStart, tailL, tailR, 128);
                grainReadB = wrapPos(nominalStart + bestOff);
            }

            const double winA = hannWin[grainPosA];
            const double winB = hannWin[grainPosB];
            const double norm = 1.0 / std::max(0.5, winA + winB);

            const double sAL = readCubic(bufL, grainReadA);
            const double sAR = readCubic(bufR, grainReadA);
            const double sBL = readCubic(bufL, grainReadB);
            const double sBR = readCubic(bufR, grainReadB);

            outL = (sAL * winA + sBL * winB) * norm;
            outR = (sAR * winA + sBR * winB) * norm;

            grainReadA = wrapPos(grainReadA + pitchRatio);
            grainReadB = wrapPos(grainReadB + pitchRatio);

            grainPosA++;
            grainPosB++;
        }

        writeIdx = (writeIdx + 1) % delayLen;
    }

private:
    int sampleRate = 48000;
    int grainSize = 2208;
    int halfGrain = 1104;
    int searchRadius = 672;
    int delayLen = 96000;

    std::vector<double> bufL;
    std::vector<double> bufR;
    std::vector<double> hannWin;

    int writeIdx = 0;
    int grainPosA = 0;
    double grainReadA = 0.0;
    int grainPosB = 1104;
    double grainReadB = 0.0;
    bool initialized = false;
    double smoothedSemitones = 0.0;

    inline double wrapPos(double pos) const {
        double p = std::fmod(pos, static_cast<double>(delayLen));
        if (p < 0.0) p += delayLen;
        return p;
    }

    inline double readCubic(const std::vector<double>& buf, double pos) const {
        double wrapped = wrapPos(pos);
        int idx = static_cast<int>(wrapped);
        double frac = wrapped - idx;

        int im1 = (idx - 1 + delayLen) % delayLen;
        int i1 = (idx + 1) % delayLen;
        int i2 = (idx + 2) % delayLen;

        double y0 = buf[im1];
        double y1 = buf[idx];
        double y2 = buf[i1];
        double y3 = buf[i2];

        double c0 = y1;
        double c1 = 0.5 * (y2 - y0);
        double c2 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
        double c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2);

        return ((c3 * frac + c2) * frac + c1) * frac + c0;
    }

    int findBestPhaseOffset(double basePos, const double* targetL, const double* targetR, int corrLen) const {
        int bestOffset = 0;
        double maxCorr = -1e18;
        for (int off = -searchRadius; off <= searchRadius; off += 3) {
            double corr = 0.0;
            for (int k = 0; k < corrLen; k += 2) {
                int p = static_cast<int>(wrapPos(basePos + off + k));
                double sig = (bufL[p] + bufR[p]) * 0.5;
                double ref = (targetL[k] + targetR[k]) * 0.5;
                corr += sig * ref;
            }
            if (corr > maxCorr) {
                maxCorr = corr;
                bestOffset = off;
            }
        }
        return bestOffset;
    }
};

/**
 * Brickwall Lookahead/Envelope Speaker Limiter (-1.0 dBFS Ceiling)
 */
class BrickwallLimiter {
public:
    void init(double sr) {
        sampleRate = sr;
        envelope = 0.0;
        attackCoeff = std::exp(-1.0 / (0.0015 * sr)); // 1.5 ms fast attack
        releaseCoeff = std::exp(-1.0 / (0.085 * sr)); // 85 ms smooth release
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
    std::atomic<int> pitchSemitones{0};

    double masterPreampLinear = 1.0;
    double sideWidthFactor = 1.0;

    StereoBiquad eqBands[NUM_BANDS];
    StereoBiquad bassShelf;
    StereoBiquad clarityShelf;
    WsolaPitchShifter pitchShifter;
    BrickwallLimiter limiter;

    void initialize(int sr) {
        std::lock_guard<std::mutex> lock(paramMutex);
        sampleRate = static_cast<double>(std::clamp(sr, 22050, 192000));
        for (int i = 0; i < NUM_BANDS; ++i) {
            eqBands[i].reset();
            eqBands[i].setPeaking(sampleRate, ISO_FREQUENCIES[i], 4.32, 0.0);
        }
        bassShelf.reset();
        bassShelf.setLowShelf(sampleRate, 65.0, 0.707, 0.0);
        clarityShelf.reset();
        clarityShelf.setHighShelf(sampleRate, 6500.0, 0.707, 0.0);
        pitchShifter.init(static_cast<int>(sampleRate));
        limiter.init(sampleRate);
    }

    void updateParameters(
        bool enabled,
        bool limiterOn,
        float masterDb,
        float clarityPct,
        float bassPct,
        float widthPct,
        int pitchSt,
        const float* bands31
    ) {
        std::lock_guard<std::mutex> lock(paramMutex);
        dspEnabled.store(enabled, std::memory_order_relaxed);
        limiterEnabled.store(limiterOn, std::memory_order_relaxed);
        pitchSemitones.store(std::clamp(pitchSt, -12, 12), std::memory_order_relaxed);

        const double clampedMaster = std::clamp(static_cast<double>(masterDb), -12.0, 12.0);
        masterPreampLinear = std::pow(10.0, clampedMaster / 20.0);
        sideWidthFactor = std::clamp(static_cast<double>(widthPct) / 100.0, 0.0, 1.5);

        for (int i = 0; i < NUM_BANDS; ++i) {
            double g = std::clamp(static_cast<double>(bands31[i]), -12.0, 12.0);
            eqBands[i].setPeaking(sampleRate, ISO_FREQUENCIES[i], 4.32, g);
        }

        const double bassGainDb = (std::clamp(static_cast<double>(bassPct), 0.0, 100.0) / 100.0) * 8.0;
        bassShelf.setLowShelf(sampleRate, 65.0, 0.707, bassGainDb);

        const double clarityGainDb = (std::clamp(static_cast<double>(clarityPct), 0.0, 100.0) / 100.0) * 8.5;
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
    jint pitchSemitones,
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
        pitchSemitones,
        localBands
    );
}

JNIEXPORT void JNICALL
Java_com_fraschze97_fras31eq_NativeDspEngine_nativeSetPitchSemitones(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint semitones
) {
    gDsp.pitchSemitones.store(std::clamp(static_cast<int>(semitones), -12, 12), std::memory_order_relaxed);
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

    const int totalSamples = numFrames * 2;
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
    const double targetPitch = active ? static_cast<double>(gDsp.pitchSemitones.load(std::memory_order_relaxed)) : 0.0;

    std::unique_lock<std::mutex> lock(gDsp.paramMutex, std::try_to_lock);
    const bool hasLock = lock.owns_lock();

    for (int f = 0; f < numFrames; ++f) {
        const int idxL = f * 2;
        const int idxR = idxL + 1;

        double rawL = static_cast<double>(inPtr[idxL]) / 32768.0;
        double rawR = static_cast<double>(inPtr[idxR]) / 32768.0;

        // 1. WSOLA Real-Time Pitch Shifter
        double pitchedL = rawL;
        double pitchedR = rawR;
        if (hasLock) {
            gDsp.pitchShifter.processSample(rawL, rawR, targetPitch, pitchedL, pitchedR);
        }

        double procL = pitchedL;
        double procR = pitchedR;

        if (active && hasLock) {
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
        }

        // 6. Brickwall Speaker Limiter (-1.0 dBFS)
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
    return env->NewStringUTF("Fras-31EQ C++17 64-Bit Float Native DSP Engine (31-Band ISO + WSOLA Pitch + M/S + Brickwall Limiter)");
}

} // extern "C"