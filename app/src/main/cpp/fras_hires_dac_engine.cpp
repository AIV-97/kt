#include <jni.h>
#include <cmath>
#include <cstdint>
#include <algorithm>
#include <random>

/**
 * Fras-31EQ Direct Hi-Res DAC Precision Engine (64-Bit Double Precision)
 * Dioptimalkan untuk Musik & Live Streaming (TikTok) - Bebas Glitch & Zipper Noise
 */

namespace {
    constexpr double PI_D = 3.1415926535897932384626433832795;

    enum class DacChipProfile : int {
        GENERIC_INTERNAL = 0,
        CIRRUS_LOGIC_CS43131 = 1,
        ESS_SABRE_ES9038 = 2,
        AKM_VELVET_SOUND = 3
    };

    class HiResDacProcessor {
    public:
        double sampleRate = 48000.0;
        int bitDepth = 24;
        DacChipProfile activeProfile = DacChipProfile::CIRRUS_LOGIC_CS43131;
        bool bitPerfectBypass = false;
        double impedanceGainLinear = 1.0;

        // --- Flagship Audiophile Suite Parameters ---
        bool crossfeedEnabled = true;
        double crossfeedAmount = 0.30;
        bool dseeUpsamplerEnabled = true;
        double dseeAmount = 0.25;
        bool fletcherMunsonEnabled = true;
        double listeningVolumeNorm = 0.70;
        double spatial3dWidth = 1.08;

        // --- Dynamic Head-Tracked 3D Spatial Audio (Smooth Fractional ITD + ILD + Head Shadow) ---
        bool headTrackingEnabled = false;
        double headYawDegrees = 0.0;
        double smoothedYawNorm = 0.0; // Smoothing per-sample agar 0% zipper noise
        static constexpr int MAX_HT_DELAY = 256;
        double htBufL[MAX_HT_DELAY]{};
        double htBufR[MAX_HT_DELAY]{};
        int htWriteIdx = 0;
        double htShadowLpL = 0.0, htShadowLpR = 0.0;

        // Crossfeed micro-delay ring buffer (380us untuk kesan ruang studio yang nyata)
        static constexpr int MAX_CF_DELAY = 256;
        double cfBufL[MAX_CF_DELAY]{};
        double cfBufR[MAX_CF_DELAY]{};
        int cfWriteIdx = 0;
        int cfDelaySamples = 18;
        double cfLpL = 0.0, cfLpR = 0.0;
        double cfLpCoeff = 0.105;

        // DSEE-HX High-pass extractor state
        double dseeLpL = 0.0, dseeLpR = 0.0;
        double dseeLpCoeff = 0.55;

        // Fletcher-Munson low-shelf state
        double fmLpL = 0.0, fmLpR = 0.0;
        double fmLpCoeff = 0.014;

        // Double-precision Biquad state untuk DAC Harmonic & Phase Alignment
        double b0 = 1.0, b1 = 0.0, b2 = 0.0, a1 = 0.0, a2 = 0.0;
        double z1L = 0.0, z2L = 0.0, z1R = 0.0, z2R = 0.0;

        // Fast Xorshift64 PRNG untuk TPDF Dithering
        uint64_t rngState = 0x9E3779B97F4A7C15ULL;

        inline double nextUniform() {
            uint64_t x = rngState;
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            rngState = x;
            return (static_cast<double>(x >> 11) * (1.0 / 4503599627370496.0)) - 1.0;
        }

        inline double generateTpdfDither(int targetBits) {
            double lsb = 1.0 / static_cast<double>(1ULL << (std::clamp(targetBits, 16, 32) - 1));
            return (nextUniform() + nextUniform()) * 0.5 * lsb;
        }

        inline double readFractionalDelay(const double* buf, int writeIdx, double delaySamples) const {
            double readPos = static_cast<double>(writeIdx) - delaySamples;
            while (readPos < 0.0) readPos += static_cast<double>(MAX_HT_DELAY);
            int idx0 = static_cast<int>(readPos) % MAX_HT_DELAY;
            int idx1 = (idx0 + 1) % MAX_HT_DELAY;
            double frac = readPos - std::floor(readPos);
            return buf[idx0] * (1.0 - frac) + buf[idx1] * frac;
        }

        void configure(double sr, int bits, int profileId, bool bypass, int impedanceMode) {
            sampleRate = (sr >= 44100.0) ? sr : 48000.0;
            bitDepth = std::clamp(bits, 16, 32);
            activeProfile = static_cast<DacChipProfile>(std::clamp(profileId, 0, 3));
            bitPerfectBypass = bypass;
            impedanceGainLinear = whenImpedanceToLinear(impedanceMode);

            // Crossfeed 380us & 850Hz Low-Pass agar panggung depan terasa natural namun jelas
            cfDelaySamples = std::clamp(static_cast<int>(sampleRate * 0.00038), 6, MAX_CF_DELAY - 2);
            cfLpCoeff = std::clamp(1.0 - std::exp(-2.0 * PI_D * 850.0 / sampleRate), 0.005, 0.5);
            fmLpCoeff = std::clamp(1.0 - std::exp(-2.0 * PI_D * 100.0 / sampleRate), 0.001, 0.25);
            dseeLpCoeff = std::clamp(1.0 - std::exp(-2.0 * PI_D * 6800.0 / sampleRate), 0.1, 0.85);

            updateChipSignatureFilter();
        }

        void configureAudiophileSuite(
            bool enableCrossfeed,
            double cfStrength,
            bool enableDsee,
            double dseeStrength,
            bool enableLoudness,
            double volumeNorm,
            double width3d
        ) {
            if (!enableCrossfeed && crossfeedEnabled) {
                cfLpL = 0.0; cfLpR = 0.0;
                std::fill(std::begin(cfBufL), std::end(cfBufL), 0.0);
                std::fill(std::begin(cfBufR), std::end(cfBufR), 0.0);
            }
            if (!enableDsee && dseeUpsamplerEnabled) {
                dseeLpL = 0.0; dseeLpR = 0.0;
            }
            if (!enableLoudness && fletcherMunsonEnabled) {
                fmLpL = 0.0; fmLpR = 0.0;
            }
            crossfeedEnabled = enableCrossfeed;
            crossfeedAmount = std::clamp(cfStrength, 0.0, 0.65);
            dseeUpsamplerEnabled = enableDsee;
            dseeAmount = std::clamp(dseeStrength, 0.0, 0.85);
            fletcherMunsonEnabled = enableLoudness;
            listeningVolumeNorm = std::clamp(volumeNorm, 0.05, 1.0);
            spatial3dWidth = std::clamp(width3d, 0.8, 1.45);
        }

        void configureHeadTracking(bool enabled, double yawDegrees) {
            if (!enabled && headTrackingEnabled) {
                htShadowLpL = 0.0; htShadowLpR = 0.0;
                std::fill(std::begin(htBufL), std::end(htBufL), 0.0);
                std::fill(std::begin(htBufR), std::end(htBufR), 0.0);
            }
            headTrackingEnabled = enabled;
            headYawDegrees = std::clamp(yawDegrees, -75.0, 75.0);
        }

        double whenImpedanceToLinear(int mode) const {
            switch (mode) {
                case 1: return std::pow(10.0, 2.5 / 20.0);
                case 2: return std::pow(10.0, 5.5 / 20.0);
                default: return 1.0;
            }
        }

        void updateChipSignatureFilter() {
            double shelfFreq = 12000.0;
            double shelfGainDb = 0.0;

            switch (activeProfile) {
                case DacChipProfile::CIRRUS_LOGIC_CS43131:
                    shelfFreq = 11000.0;
                    shelfGainDb = 0.65;
                    break;
                case DacChipProfile::ESS_SABRE_ES9038:
                    shelfFreq = 14000.0;
                    shelfGainDb = -0.45;
                    break;
                case DacChipProfile::AKM_VELVET_SOUND:
                    shelfFreq = 9500.0;
                    shelfGainDb = 0.40;
                    break;
                default:
                    shelfFreq = 12000.0;
                    shelfGainDb = 0.0;
                    break;
            }

            double A = std::pow(10.0, shelfGainDb / 40.0);
            double w0 = 2.0 * PI_D * std::min(shelfFreq, sampleRate * 0.42) / sampleRate;
            double cosW0 = std::cos(w0);
            double sinW0 = std::sin(w0);
            double alpha = (sinW0 * 0.5) * std::sqrt((A + 1.0 / A) * (1.0 / 0.85 - 1.0) + 2.0);
            double twoSqrtAAlpha = 2.0 * std::sqrt(A) * alpha;

            double a0 = (A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha;
            b0 = (A * ((A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha)) / a0;
            b1 = (-2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0)) / a0;
            b2 = (A * ((A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha)) / a0;
            a1 = (2.0 * ((A - 1.0) - (A + 1.0) * cosW0)) / a0;
            a2 = ((A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha) / a0;
        }

        void process64BitStereo(float* interleavedBuffer, int frames) {
            if (!interleavedBuffer || frames <= 0) return;

            const double targetYawNorm = headTrackingEnabled ? (headYawDegrees / 75.0) : 0.0;
            const double maxItdSamples = std::clamp(sampleRate * 0.00068, 12.0, static_cast<double>(MAX_HT_DELAY - 8));
            const double yawSmoothCoeff = 0.0025; // Transisi sangat halus tanpa klik/glitch

            for (int i = 0; i < frames; ++i) {
                double inL = static_cast<double>(interleavedBuffer[i * 2]);
                double inR = static_cast<double>(interleavedBuffer[i * 2 + 1]);

                if (bitPerfectBypass) {
                    interleavedBuffer[i * 2] = static_cast<float>(std::clamp(inL, -1.0, 1.0));
                    interleavedBuffer[i * 2 + 1] = static_cast<float>(std::clamp(inR, -1.0, 1.0));
                    continue;
                }

                // 1. 64-Bit Chip Signature Filter
                double outL = b0 * inL + z1L;
                z1L = b1 * inL - a1 * outL + z2L;
                z2L = b2 * inL - a2 * outL;

                double outR = b0 * inR + z1R;
                z1R = b1 * inR - a1 * outR + z2R;
                z2R = b2 * inR - a2 * outR;

                // 2. Adaptive DAC Impedance Voltage Gain
                outL *= impedanceGainLinear;
                outR *= impedanceGainLinear;

                // 2A. DSEE-HX Harmonic Upsampler (High-shelf extractor > 6.8kHz yang jernih & tidak kasar)
                if (dseeUpsamplerEnabled && dseeAmount > 0.01) {
                    dseeLpL += dseeLpCoeff * (outL - dseeLpL);
                    dseeLpR += dseeLpCoeff * (outR - dseeLpR);
                    double hpL = outL - dseeLpL;
                    double hpR = outR - dseeLpR;
                    double harmL = std::tanh(hpL * 2.6) * (dseeAmount * 0.34);
                    double harmR = std::tanh(hpR * 2.6) * (dseeAmount * 0.34);
                    outL += harmL;
                    outR += harmR;
                }

                // 2B. Fletcher-Munson Dynamic Equal-Loudness (Sub-bass hangat saat volume kecil)
                if (fletcherMunsonEnabled) {
                    double compFactor = (1.0 - listeningVolumeNorm) * 0.72;
                    fmLpL += fmLpCoeff * (outL - fmLpL);
                    fmLpR += fmLpCoeff * (outR - fmLpR);
                    outL += fmLpL * compFactor;
                    outR += fmLpR * compFactor;
                }

                // 2C. Binaural Natural Crossfeed (Meier / Bauer Matrix - terasa lega namun tidak over)
                if (crossfeedEnabled && crossfeedAmount > 0.01) {
                    cfBufL[cfWriteIdx] = outL;
                    cfBufR[cfWriteIdx] = outR;
                    int readIdx = (cfWriteIdx - cfDelaySamples + MAX_CF_DELAY) % MAX_CF_DELAY;
                    double delL = cfBufL[readIdx];
                    double delR = cfBufR[readIdx];
                    cfWriteIdx = (cfWriteIdx + 1) % MAX_CF_DELAY;

                    cfLpL += cfLpCoeff * (delL - cfLpL);
                    cfLpR += cfLpCoeff * (delR - cfLpR);

                    double mix = crossfeedAmount * 0.92;
                    double mixedL = outL * (1.0 - mix * 0.18) + cfLpR * mix;
                    double mixedR = outR * (1.0 - mix * 0.18) + cfLpL * mix;
                    outL = mixedL;
                    outR = mixedR;
                }

                // 2D. 3D Spatial Soundstage Widener
                if (std::abs(spatial3dWidth - 1.0) > 0.01) {
                    double mid = (outL + outR) * 0.5;
                    double side = (outL - outR) * 0.5 * spatial3dWidth;
                    outL = mid + side;
                    outR = mid - side;
                }

                // 2E. Dynamic Head-Tracked 3D Spatial Audio (Fractional ITD + ILD + Head-Shadow Filter)
                smoothedYawNorm += yawSmoothCoeff * (targetYawNorm - smoothedYawNorm);
                if (headTrackingEnabled || std::abs(smoothedYawNorm) > 0.002) {
                    htBufL[htWriteIdx] = outL;
                    htBufR[htWriteIdx] = outR;

                    double delayL = (smoothedYawNorm > 0.0) ? (smoothedYawNorm * maxItdSamples) : 0.0;
                    double delayR = (smoothedYawNorm < 0.0) ? (-smoothedYawNorm * maxItdSamples) : 0.0;

                    double delOutL = readFractionalDelay(htBufL, htWriteIdx, delayL);
                    double delOutR = readFractionalDelay(htBufR, htWriteIdx, delayR);
                    htWriteIdx = (htWriteIdx + 1) % MAX_HT_DELAY;

                    // Head-Shadowing halus: telinga yang menjauh dari panggung sedikit meredam treble
                    htShadowLpL += 0.28 * (delOutL - htShadowLpL);
                    htShadowLpR += 0.28 * (delOutR - htShadowLpR);
                    double shadowMixL = (smoothedYawNorm > 0.0) ? (smoothedYawNorm * 0.38) : 0.0;
                    double shadowMixR = (smoothedYawNorm < 0.0) ? (-smoothedYawNorm * 0.38) : 0.0;
                    double filtL = delOutL * (1.0 - shadowMixL) + htShadowLpL * shadowMixL;
                    double filtR = delOutR * (1.0 - shadowMixR) + htShadowLpR * shadowMixR;

                    // Interaural Level Difference (terasa jelas, maksimal ~ -3.5 dB di sisi terjauh)
                    double gainL = (smoothedYawNorm > 0.0) ? (1.0 - smoothedYawNorm * 0.34) : (1.0 + (-smoothedYawNorm) * 0.12);
                    double gainR = (smoothedYawNorm < 0.0) ? (1.0 - (-smoothedYawNorm) * 0.34) : (1.0 + smoothedYawNorm * 0.12);

                    outL = filtL * gainL;
                    outR = filtR * gainR;
                }

                // 3. Soft-Knee Analog Saturation Guard (-0.2 dBFS)
                if (std::abs(outL) > 0.977) {
                    outL = std::tanh(outL);
                }
                if (std::abs(outR) > 0.977) {
                    outR = std::tanh(outR);
                }

                // 4. TPDF Dithering sebelum kuantisasi ke DAC 24-bit / 32-bit
                outL += generateTpdfDither(bitDepth);
                outR += generateTpdfDither(bitDepth);

                interleavedBuffer[i * 2] = static_cast<float>(std::clamp(outL, -0.9999, 0.9999));
                interleavedBuffer[i * 2 + 1] = static_cast<float>(std::clamp(outR, -0.9999, 0.9999));
            }
        }
    };

    HiResDacProcessor gHiResDac;
}

extern "C" {

JNIEXPORT void JNICALL
Java_com_fraschze97_fras31eq_HiResDacManager_nativeConfigureDac(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jdouble sampleRate,
    jint bitDepth,
    jint chipProfileId,
    jboolean bitPerfectBypass,
    jint impedanceMode
) {
    gHiResDac.configure(
        sampleRate,
        bitDepth,
        chipProfileId,
        bitPerfectBypass == JNI_TRUE,
        impedanceMode
    );
}

JNIEXPORT void JNICALL
Java_com_fraschze97_fras31eq_HiResDacManager_nativeConfigureAudiophileSuite(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jboolean enableCrossfeed,
    jdouble cfStrength,
    jboolean enableDsee,
    jdouble dseeStrength,
    jboolean enableLoudness,
    jdouble volumeNorm,
    jdouble width3d
) {
    gHiResDac.configureAudiophileSuite(
        enableCrossfeed == JNI_TRUE,
        cfStrength,
        enableDsee == JNI_TRUE,
        dseeStrength,
        enableLoudness == JNI_TRUE,
        volumeNorm,
        width3d
    );
}

JNIEXPORT void JNICALL
Java_com_fraschze97_fras31eq_HiResDacManager_nativeConfigureHeadTracking(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jboolean enabled,
    jdouble yawDegrees
) {
    gHiResDac.configureHeadTracking(enabled == JNI_TRUE, yawDegrees);
}

JNIEXPORT void JNICALL
Java_com_fraschze97_fras31eq_HiResDacManager_nativeProcessDacBuffer(
    JNIEnv* env,
    jobject /* thiz */,
    jfloatArray stereoBuffer,
    jint frames
) {
    if (!stereoBuffer || frames <= 0) return;
    jfloat* ptr = env->GetFloatArrayElements(stereoBuffer, nullptr);
    if (!ptr) return;

    gHiResDac.process64BitStereo(ptr, frames);

    env->ReleaseFloatArrayElements(stereoBuffer, ptr, 0);
}

} // extern "C"