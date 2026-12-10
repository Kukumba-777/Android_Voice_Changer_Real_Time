#include <SoundTouch.h>
#include <algorithm>
#include <array>
#include <jni.h>
#include <memory>
#include <vector>

extern "C" JNIEXPORT jlong JNICALL
Java_dev_liminspace_engine_rvc_meanvc2_MeanVc2Pitch_create(JNIEnv*, jobject, jint rate, jint semitones) {
    try {
        auto pitch = std::make_unique<soundtouch::SoundTouch>();
        pitch->setSampleRate(static_cast<unsigned>(rate));
        pitch->setChannels(1);
        pitch->setPitchSemiTones(semitones);
        pitch->setSetting(SETTING_USE_QUICKSEEK, 1);
        return reinterpret_cast<jlong>(pitch.release());
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_dev_liminspace_engine_rvc_meanvc2_MeanVc2Pitch_process(JNIEnv* env, jobject, jlong handle,
                                                       jfloatArray input, jboolean end) {
    auto* pitch = reinterpret_cast<soundtouch::SoundTouch*>(handle);
    try {
        std::array<float, 4096> block{};
        const auto length = env->GetArrayLength(input);
        for (jsize offset = 0; offset < length;) {
            const jsize count = std::min<jsize>(length - offset, block.size());
            env->GetFloatArrayRegion(input, offset, count, block.data());
            if (env->ExceptionCheck()) return nullptr;
            pitch->putSamples(block.data(), static_cast<unsigned>(count));
            offset += count;
        }
        if (end) pitch->flush();
        std::vector<float> output(pitch->numSamples());
        const auto count = output.empty() ? 0 : pitch->receiveSamples(output.data(), output.size());
        auto result = env->NewFloatArray(static_cast<jsize>(count));
        if (result && count) env->SetFloatArrayRegion(result, 0, count, output.data());
        return result;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_liminspace_engine_rvc_meanvc2_MeanVc2Pitch_destroy(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<soundtouch::SoundTouch*>(handle);
}
