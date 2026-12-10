#include <algorithm>
#include <arm_neon.h>
#include <cstdlib>
#include <jni.h>
#include <string>
#include <vector>

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_liminspace_engine_rvc_RvcNative_configureDspSearch(JNIEnv* env, jobject, jstring directory) {
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return JNI_FALSE;
    std::string search(path);
    env->ReleaseStringUTFChars(directory, path);
    if (const char* existing = std::getenv("ADSP_LIBRARY_PATH"); existing && *existing) {
        const std::string old(existing);
        if (old == search || old.rfind(search + ';', 0) == 0) return JNI_TRUE;
        search += ';' + old;
    }
    return setenv("ADSP_LIBRARY_PATH", search.c_str(), 1) == 0;
}

namespace {
constexpr int kRate = 16000;
constexpr int kHop = 160;
constexpr int kMaxLag = 320;
constexpr int kMinLag = kRate / 1100;

void estimate(const float* audio, int size, float* output, int frames) {
    const int window = std::min(kMaxLag, size / 2);
    // Padding permits a branch-free, vectorized difference function at the right edge.
    std::vector<float> padded(size + 2 * window);
    std::copy_n(audio, size, padded.data());
    std::vector<float> raw(frames);
    float cmnd[kMaxLag + 1];
    for (int frame = 0; frame < frames; ++frame) {
        const float* first = padded.data() + std::min(size, std::max(0, frame * kHop - window / 2));
        float running = 0;
        int candidate = 0;
        for (int lag = 1; lag <= window; ++lag) {
            const float* second = first + lag;
            float32x4_t sums[4] = {vdupq_n_f32(0), vdupq_n_f32(0), vdupq_n_f32(0), vdupq_n_f32(0)};
            int i = 0;
            for (; i + 16 <= window; i += 16) {
                for (int lane = 0; lane < 4; ++lane) {
                    const int offset = i + 4 * lane;
                    const auto diff = vsubq_f32(vld1q_f32(first + offset), vld1q_f32(second + offset));
                    sums[lane] = vfmaq_f32(sums[lane], diff, diff);
                }
            }
            float sum = vaddvq_f32(vaddq_f32(vaddq_f32(sums[0], sums[1]), vaddq_f32(sums[2], sums[3])));
            for (; i < window; ++i) {
                const float diff = first[i] - second[i];
                sum += diff * diff;
            }
            running += sum;
            cmnd[lag] = running > 0 ? sum * lag / running : 1;
            // YIN uses the first dip below the threshold. Once its right neighbor
            // is known, later scores cannot change the selected period.
            if (candidate != 0) {
                if (!(cmnd[lag] < cmnd[candidate])) break;
                candidate = lag;
            } else if (lag >= kMinLag && cmnd[lag] < 0.15f) {
                candidate = lag;
            }
        }
        if (candidate == 0) continue;
        float refined = candidate;
        if (candidate > kMinLag && candidate < window) {
            const float left = cmnd[candidate - 1];
            const float right = cmnd[candidate + 1];
            const float denominator = left + right - 2 * cmnd[candidate];
            if (denominator != 0) {
                refined += std::clamp(0.5f * (left - right) / denominator, -1.f, 1.f);
            }
        }
        raw[frame] = kRate / refined;
    }
    for (int frame = 0; frame < frames; ++frame) {
        const float a = raw[std::max(0, frame - 1)];
        const float b = raw[frame];
        const float c = raw[std::min(frames - 1, frame + 1)];
        output[frame] = std::max(std::min(a, b), std::min(std::max(a, b), c));
    }
}
}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_dev_liminspace_engine_rvc_RvcNative_estimateF0(JNIEnv* env, jobject, jfloatArray audio, jfloatArray pitch) {
    const int samples = env->GetArrayLength(audio);
    const int frames = env->GetArrayLength(pitch);
    if (samples < 256 || frames == 0) return;
    const float* signal = env->GetFloatArrayElements(audio, nullptr);
    if (!signal) return;
    std::vector<float> result(frames);
    estimate(signal, samples, result.data(), frames);
    env->ReleaseFloatArrayElements(audio, const_cast<float*>(signal), JNI_ABORT);
    env->SetFloatArrayRegion(pitch, 0, frames, result.data());
}
