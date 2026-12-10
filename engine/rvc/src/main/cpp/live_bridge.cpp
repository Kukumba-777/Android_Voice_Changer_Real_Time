#include "liminspace_rvc_transport.h"

#include <fcntl.h>
#include <jni.h>
#include <new>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

namespace rvc = liminspace::rvc;

extern "C" JNIEXPORT jstring JNICALL
Java_dev_liminspace_engine_rvc_live_LiveBridge_layout(JNIEnv* env, jobject) {
    const std::string layout = std::string(rvc::kPath) + ":" + std::to_string(sizeof(rvc::SharedStream));
    return env->NewStringUTF(layout.c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_liminspace_engine_rvc_live_LiveBridge_open(JNIEnv*, jobject) {
    const int fd = open(rvc::kStagingPath, O_RDWR | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return 0;
    struct stat st{};
    void* map = MAP_FAILED;
    if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size == sizeof(rvc::SharedStream)) {
        map = mmap(nullptr, sizeof(rvc::SharedStream), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    }
    close(fd);
    if (map == MAP_FAILED) return 0;
    auto* stream = new (map) rvc::SharedStream;
    stream->heartbeat.store(rvc::now_ms(), std::memory_order_relaxed);
    stream->magic.store(rvc::kMagic, std::memory_order_release);
    return reinterpret_cast<jlong>(stream);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_liminspace_engine_rvc_live_LiveBridge_attached(JNIEnv*, jobject, jlong handle) {
    auto& stream = *reinterpret_cast<rvc::SharedStream*>(handle);
    stream.heartbeat.store(rvc::now_ms(), std::memory_order_release);
    return stream.attached.load(std::memory_order_acquire) != 0;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_liminspace_engine_rvc_live_LiveBridge_status(JNIEnv*, jobject, jlong handle) {
    auto& stream = *reinterpret_cast<rvc::SharedStream*>(handle);
    stream.heartbeat.store(rvc::now_ms(), std::memory_order_release);
    const uint32_t epoch = stream.input_epoch.load(std::memory_order_acquire);
    const auto at = stream.capture_at.load(std::memory_order_acquire);
    const auto now = rvc::now_ms();
    const uint32_t rate = at && now - std::min(now, at) <= rvc::kCaptureIdleMs
        ? stream.rate.load(std::memory_order_relaxed) : 0;
    return static_cast<jlong>((static_cast<uint64_t>(epoch) << 32) | rate);
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_liminspace_engine_rvc_live_LiveBridge_queueDepth(JNIEnv*, jobject, jlong handle) {
    const auto& stream = *reinterpret_cast<rvc::SharedStream*>(handle);
    return static_cast<jlong>((static_cast<uint64_t>(stream.input.available()) << 32) |
                              stream.output.available());
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_liminspace_engine_rvc_live_LiveBridge_read(JNIEnv* env, jobject, jlong handle, jshortArray input, jint epoch) {
    auto& stream = *reinterpret_cast<rvc::SharedStream*>(handle);
    const auto count = env->GetArrayLength(input);
    if (stream.input_epoch.load(std::memory_order_acquire) != static_cast<uint32_t>(epoch) ||
        stream.input.available() < static_cast<uint32_t>(count)) return 0;
    auto* pcm = env->GetShortArrayElements(input, nullptr);
    if (!pcm) return 0;
    const bool ok = stream.input.pop(count, [&](uint32_t i, int16_t value) { pcm[i] = value; });
    env->ReleaseShortArrayElements(input, pcm, 0);
    return ok && stream.input_epoch.load(std::memory_order_acquire) == static_cast<uint32_t>(epoch) ? count : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_liminspace_engine_rvc_live_LiveBridge_reset(JNIEnv*, jobject, jlong handle) {
    reinterpret_cast<rvc::SharedStream*>(handle)->input.discard();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_liminspace_engine_rvc_live_LiveBridge_write(JNIEnv* env, jobject, jlong handle, jshortArray output, jint epoch) {
    auto& stream = *reinterpret_cast<rvc::SharedStream*>(handle);
    const uint32_t current = static_cast<uint32_t>(epoch);
    if (stream.input_epoch.load(std::memory_order_acquire) != current) return JNI_FALSE;
    const auto count = env->GetArrayLength(output);
    auto* pcm = env->GetShortArrayElements(output, nullptr);
    if (!pcm) return JNI_FALSE;
    const auto start = stream.output.written.load(std::memory_order_relaxed);
    const bool ok = stream.output.push(count, [&](uint32_t i) { return pcm[i]; });
    env->ReleaseShortArrayElements(output, pcm, JNI_ABORT);
    if (ok && stream.output_epoch.load(std::memory_order_relaxed) != current) {
        stream.output_start.store(start, std::memory_order_relaxed);
        stream.output_epoch.store(current, std::memory_order_release);
    }
    return ok;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_liminspace_engine_rvc_live_LiveBridge_close(JNIEnv*, jobject, jlong handle) {
    auto* stream = reinterpret_cast<rvc::SharedStream*>(handle);
    stream->heartbeat.store(0, std::memory_order_release);
    munmap(stream, sizeof(*stream));
}
