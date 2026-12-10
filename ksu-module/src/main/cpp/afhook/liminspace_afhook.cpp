// liminspace_afhook — shared voice processing for PCM on the AudioFlinger HAL-read path:
//
//     android::AudioStreamIn::read(void* buffer, size_t bytes, size_t* read)
//        resolved from already-loaded objects that export the supported ABI.
//
// This operates before per-track delivery. Paths that bypass this entry and
// streams without a supported format are not processed here.
//
// Format/rate/channels: AudioStreamIn's own getters aren't exported, but
//     android::AudioStreamIn::getAudioProperties() const   (exported)
// returns audio_config_base_t{sample_rate, channel_mask, format} by value.
//
// Reuses the proven liminspace::Engine (SoundTouch + the Phase-6 effect chain) and the self-checking
// liminspace_inlinehook.h (skips gracefully if a ROM's prologue isn't copy-safe — never crashes).
// Config comes from the liminspace.dsp.* system properties, same as the Zygisk hook.
//
// IMPORTANT: when this hook is active it pitches the shared HAL mic, so the Zygisk obtainBuffer
// hook MUST be disabled (else apps get double-pitched). This hook supersedes Zygisk.

#include <dlfcn.h>
#include <fcntl.h>
#include <link.h>
#include <pthread.h>
#include <sys/system_properties.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <array>
#include <atomic>
#include <cinttypes>
#include <climits>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include <android/log.h>

#include "liminspace_inlinehook.h"
#include "liminspace_engine.h"
#include "liminspace_paths.h"
#include "liminspace_config.h"   // DspConfig
#include "liminspace_af_backend.h"
#include "liminspace_capture_contract.h"
#include "liminspace_pcm24.h"
#include "liminspace_rvc_transport.h"

#define LOG_TAG "liminspaceaf"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

using liminspace::DspConfig;
using liminspace::Engine;

namespace {
namespace pcm = liminspace::capture_contract;
namespace rvc = liminspace::rvc;

std::mutex rvc_mutex;
rvc::SharedStream* rvc_stream = nullptr;

// Capture callbacks are serialized by rvc_mutex. The transport watcher is the
// sole consumer and logs outside the audio callback and its lock.
std::array<rvc::CaptureEvent, 64> rvc_events{};
std::atomic<uint32_t> rvc_events_written{0};
std::atomic<uint32_t> rvc_events_read{0};
std::atomic<uint32_t> rvc_events_lost{0};

void queue_rvc_event(const rvc::CaptureEvent& event) {
    const auto written = rvc_events_written.load(std::memory_order_relaxed);
    if (written - rvc_events_read.load(std::memory_order_acquire) == rvc_events.size()) {
        rvc_events_lost.fetch_add(1, std::memory_order_relaxed);
        return;
    }
    rvc_events[written % rvc_events.size()] = event;
    rvc_events_written.store(written + 1, std::memory_order_release);
}

const char* capture_reason_name(rvc::CaptureReason reason) {
    switch (reason) {
        case rvc::CaptureReason::start: return "start";
        case rvc::CaptureReason::owner_changed: return "owner_changed";
        case rvc::CaptureReason::rate_changed: return "rate_changed";
        case rvc::CaptureReason::capture_gap: return "capture_gap";
        case rvc::CaptureReason::input_overflow: return "input_overflow";
        case rvc::CaptureReason::heartbeat_timeout: return "heartbeat_timeout";
        case rvc::CaptureReason::output_underrun: return "output_underrun";
        case rvc::CaptureReason::output_recovered: return "output_recovered";
        case rvc::CaptureReason::output_stalled: return "output_stalled";
    }
    return "unknown";
}

void log_rvc_events() {
    const auto written = rvc_events_written.load(std::memory_order_acquire);
    auto read = rvc_events_read.load(std::memory_order_relaxed);
    for (; read != written; ++read) {
        const auto& e = rvc_events[read % rvc_events.size()];
        LOGI("RVC capture: reason=%s epoch=%u rate=%u->%u gap_ms=%" PRIu64
             " in=%u out=%u requested=%u missing=%u late_dropped=%u",
             capture_reason_name(e.reason), e.epoch, e.previous_rate, e.rate, e.gap_ms,
             e.input_pending, e.output_pending, e.requested, e.missing, e.late_dropped);
    }
    rvc_events_read.store(read, std::memory_order_release);
    const auto lost = rvc_events_lost.exchange(0, std::memory_order_relaxed);
    if (lost) LOGW("RVC capture: lost %u diagnostic events", lost);
}

rvc::Capture rvc_capture(queue_rvc_event);

void* watch_rvc_transport(void*) {
    int active = -1;
    for (;;) {
        log_rvc_events();
        int next = open(rvc::kPath, O_RDWR | O_CLOEXEC | O_NOFOLLOW);
        struct stat candidate{}, current{};
        if (next >= 0 && (fstat(next, &candidate) != 0 || !S_ISREG(candidate.st_mode) ||
                          candidate.st_size != sizeof(rvc::SharedStream))) {
            close(next);
            next = -1;
        }
        if (next >= 0 && active >= 0 && fstat(active, &current) == 0 &&
            current.st_dev == candidate.st_dev && current.st_ino == candidate.st_ino) {
            close(next);
        } else if (next >= 0 || active >= 0) {
            auto* mapping = next < 0 ? MAP_FAILED : mmap(nullptr, sizeof(rvc::SharedStream),
                                                        PROT_READ | PROT_WRITE, MAP_SHARED, next, 0);
            if (mapping == MAP_FAILED && next >= 0) {
                close(next);
                next = -1;
            }
            rvc::SharedStream* previous;
            {
                std::lock_guard<std::mutex> lock(rvc_mutex);
                previous = rvc_stream;
                rvc_stream = mapping == MAP_FAILED ? nullptr : static_cast<rvc::SharedStream*>(mapping);
                rvc_capture.reset();
                if (rvc_stream && rvc_stream->magic.load(std::memory_order_acquire) == rvc::kMagic) {
                    rvc_stream->attached.store(1, std::memory_order_release);
                }
            }
            if (previous) munmap(previous, sizeof(rvc::SharedStream));
            if (active >= 0) close(active);
            active = next;
        }
        usleep(100000);
    }
}

bool process_rvc(const void* owner, uint32_t rate, int16_t* audio, size_t frames, uint32_t channels) {
    if (frames > rvc::kCapacity) return false;
    std::unique_lock<std::mutex> lock(rvc_mutex, std::try_to_lock);
    if (!lock || !rvc_stream || rvc_stream->magic.load(std::memory_order_acquire) != rvc::kMagic) return false;
    return rvc_capture.process(*rvc_stream, reinterpret_cast<uintptr_t>(owner), rate, audio, frames, channels);
}

// ---- live config snapshot (mirrored from liminspace.dsp.* props), identical layout to the Zygisk hook ----
struct WireConfig {
    int32_t enabled;
    int32_t revision;
    double  pitch;
    double  formant;
    double  gain;
    int32_t preserve_formants;
    int32_t crispness;
    DspConfig fx{};
};

std::mutex g_cfg_mu;
WireConfig g_cfg = {0, -1, 0, 0, 0, 1, 5};

double prop_d(const char *key, double def) {
    char buf[48] = {0};
    if (__system_property_get(key, buf) <= 0) return def;
    return strtod(buf, nullptr);
}
int prop_i(const char *key, int def) {
    char buf[48] = {0};
    if (__system_property_get(key, buf) <= 0) return def;
    return (int)strtol(buf, nullptr, 10);
}
int prop_revision() { return prop_i("liminspace.config.revision", -1); }

int parse_csv(const char *key, double *out, int maxn) {
    char buf[PROP_VALUE_MAX] = {0};
    if (__system_property_get(key, buf) <= 0) return 0;
    const char *p = buf;
    int i = 0;
    while (i < maxn && *p) {
        char *end;
        double v = strtod(p, &end);
        if (end == p) break;
        out[i++] = v;
        p = end;
        if (*p == ',') p++;
    }
    return i;
}

// Parse the grouped liminspace.dsp.fx* CSV props into the effect sub-structs. Field order is the
// CONTRACT shared with the Kotlin packer (HalEngine.writeConfig) — kept identical to zygisk_liminspace.
void parse_fx_props(DspConfig &fx) {
    double a[8];
    int n;
    n = parse_csv("liminspace.dsp.fxgate", a, 4);
    if (n >= 4) { fx.gate = {a[0] != 0, a[1], a[2], a[3]}; }
    n = parse_csv("liminspace.dsp.fxeq", a, 5);
    if (n >= 4) { fx.eq = {a[0] != 0, a[1], a[2], a[3]}; }
    if (n >= 5) { fx.telephone.enabled = a[4] != 0; }
    n = parse_csv("liminspace.dsp.fxmod", a, 7);
    if (n >= 3) { fx.ringmod = {a[0] != 0, a[1], a[2]}; }
    if (n >= 7) { fx.tremolo = {a[3] != 0, a[4], a[5], static_cast<int>(a[6])}; }
    n = parse_csv("liminspace.dsp.fxdrive", a, 3);
    if (n >= 3) { fx.distortion = {a[0] != 0, a[1], a[2]}; }
    n = parse_csv("liminspace.dsp.fxtime", a, 4);
    if (n >= 4) { fx.echo = {a[0] != 0, a[1], a[2], a[3]}; }
    n = parse_csv("liminspace.dsp.fxverb", a, 5);
    if (n >= 5) { fx.reverb = {a[0] != 0, a[1], a[2], a[3], a[4]}; }
    n = parse_csv("liminspace.dsp.fxfilter", a, 4);
    if (n >= 4) { fx.filter = {a[0] != 0, a[1], a[2], a[3]}; }
    n = parse_csv("liminspace.dsp.fxmod2", a, 7);
    if (n >= 3) { fx.vibrato = {a[0] != 0, a[1], a[2]}; }
    if (n >= 7) { fx.chorus  = {a[3] != 0, a[4], a[5], a[6]}; }
    n = parse_csv("liminspace.dsp.fxflanger", a, 5);
    if (n >= 5) { fx.flanger = {a[0] != 0, a[1], a[2], a[3], a[4]}; }
    n = parse_csv("liminspace.dsp.fxphaser", a, 5);
    if (n >= 5) { fx.phaser = {a[0] != 0, a[1], a[2], a[3], a[4]}; }
    n = parse_csv("liminspace.dsp.fxwah", a, 5);
    if (n >= 5) { fx.autowah = {a[0] != 0, a[1], a[2], a[3], a[4]}; }
    n = parse_csv("liminspace.dsp.fxcrush", a, 4);
    if (n >= 4) { fx.bitcrush = {a[0] != 0, a[1], a[2], a[3]}; }
    n = parse_csv("liminspace.dsp.fxcomp", a, 6);
    if (n >= 6) { fx.compressor = {a[0] != 0, a[1], a[2], a[3], a[4], a[5]}; }
    n = parse_csv("liminspace.dsp.fxformant", a, 2);
    if (n >= 2) { fx.formant = {a[0] != 0, a[1]}; }
    n = parse_csv("liminspace.dsp.fxvocoder", a, 4);
    if (n >= 4) { fx.vocoder = {a[0] != 0, a[1], static_cast<int>(a[2]), a[3]}; }
    n = parse_csv("liminspace.dsp.fxwhisper", a, 2);
    if (n >= 2) { fx.whisper = {a[0] != 0, a[1]}; }
    n = parse_csv("liminspace.dsp.fxspectral", a, 6);
    if (n >= 6) { fx.spectral = {a[0] != 0, a[1] != 0, a[2] != 0, a[3] != 0, a[4], a[5]}; }
    n = parse_csv("liminspace.dsp.fxautotune", a, 2);
    if (n >= 2) { fx.autotune = {a[0] != 0, a[1]}; }
    n = parse_csv("liminspace.dsp.fxharmon", a, 4);
    if (n >= 4) { fx.harmonizer = {a[0] != 0, static_cast<int>(a[1]), static_cast<int>(a[2]), a[3]}; }
}

void refresh_config() {
    WireConfig wc{};
    wc.revision = prop_i("liminspace.config.revision", -1);
    wc.enabled  = prop_i("liminspace.dsp.enabled", 0);
    wc.pitch    = prop_d("liminspace.dsp.pitch", 0.0);
    wc.formant  = prop_d("liminspace.dsp.formant", 0.0);
    wc.gain     = prop_d("liminspace.dsp.gain", 0.0);
    wc.preserve_formants = prop_i("liminspace.dsp.preserve_formants", 1);
    wc.crispness = prop_i("liminspace.dsp.crispness", 5);
    parse_fx_props(wc.fx);
    wc.fx.bypass_voice = prop_i(liminspace::paths::kBypassVoiceProperty, 0) != 0;
    static int dbg = 0;
    if (dbg < 3) { LOGI("cfg from props: enabled=%d rev=%d pitch=%.1f formant=%.1f gain=%.1f",
                        wc.enabled, wc.revision, wc.pitch, wc.formant, wc.gain); dbg++; }
    std::lock_guard<std::mutex> lk(g_cfg_mu);
    g_cfg = wc;
}

WireConfig current_config() {
    std::lock_guard<std::mutex> lk(g_cfg_mu);
    return g_cfg;
}

void maybe_refresh_config() {
    static std::atomic<int> since{100000};
    int rev = prop_revision();
    WireConfig cur = current_config();
    if (cur.revision < 0 || (rev >= 0 && rev != cur.revision) || since.fetch_add(1) > 300) {
        refresh_config();
        since.store(0);
    }
}

// ---- format query: AudioStreamIn::getAudioProperties() const returns audio_config_base_t by value
// (sample_rate@0, channel_mask@4, format@8; 12 bytes → AAPCS64 returns it in x0:x1, no sret). ----
struct AfConfigBase { uint32_t sample_rate; uint32_t channel_mask; uint32_t format; };
using getprops_fn = AfConfigBase (*)(const void *);
getprops_fn g_getAudioProperties = nullptr;

uint32_t channels_from_mask(uint32_t mask) {
    uint32_t c = static_cast<uint32_t>(__builtin_popcount(mask & 0x3FFFFFu));
    return c >= 1 && c <= 8 ? c : 0;
}

// ---- one stream context on its reader thread ----
struct StreamCtx {
    const void* stream = nullptr;
    std::unique_ptr<Engine> engine;
    uint32_t rate = 0;
    uint32_t channels = 0;
    pcm::Sample sample = pcm::Sample::Unsupported;
    int64_t  applied_rev = -2;
    std::vector<int16_t> i16;   // scratch for float and packed PCM24
    bool logged_processed = false;
};

StreamCtx *ctx_for(const void *self) {
    // Record readers are recreated with their input. Don't carry a cached
    // format or DSP state into a new reader that reuses an old stream address.
    thread_local StreamCtx c;
    if (c.stream == self) return &c;
    c = {};
    c.stream = self;
    const AfConfigBase ac = g_getAudioProperties(self);
    c.rate = ac.sample_rate;
    c.channels = channels_from_mask(ac.channel_mask);
    c.sample = pcm::hal_sample(ac.format);
    if (c.rate >= 4000 && c.rate <= 192000 && c.channels && pcm::sample_bytes(c.sample))
        c.engine = std::make_unique<Engine>(c.rate, c.channels, /*soundboard=*/true);
    LOGI("stream %p props: rate=%u ch=%u fmt=0x%x %s", self, c.rate, c.channels,
         ac.format, c.engine ? "PITCHED" : "passthrough");
    return &c;
}

void apply_cfg(StreamCtx *c, const WireConfig &cfg) {
    if (c->applied_rev == cfg.revision) return;
    DspConfig dc = cfg.fx;
    dc.enabled           = true;
    dc.pitch_semitones   = cfg.pitch;
    dc.formant_semitones = cfg.formant;
    dc.time_ratio        = 1.0;
    dc.gain_db           = cfg.gain;
    dc.preserve_formants = cfg.preserve_formants != 0;
    dc.crispness         = cfg.crispness;
    dc.revision          = cfg.revision;
    c->engine->update(dc);
    c->applied_rev = cfg.revision;
}

void process_pcm(StreamCtx *c, void *raw, size_t frames) {
    if (c->sample == pcm::Sample::S16) {
        c->engine->process(static_cast<int16_t *>(raw), frames);
    } else if (c->sample == pcm::Sample::Packed24) {
        auto* packed = static_cast<uint8_t*>(raw);
        if (c->engine->voiceBypassed()) {
            c->engine->mixSoundPacked24(packed, frames);
            return;
        }
        const size_t n = frames * c->channels;
        if (c->i16.size() < n) c->i16.resize(n);
        for (size_t i = 0; i < n; ++i) c->i16[i] = liminspace::pcm24_to_s16(packed + i * 3);
        if (!c->engine->process(c->i16.data(), frames)) return;
        for (size_t i = 0; i < n; ++i) liminspace::s16_to_pcm24(c->i16[i], packed + i * 3);
    } else if (c->engine->voiceBypassed()) {
        c->engine->mixSound(static_cast<float*>(raw), frames);
    } else {  // float PCM
        const size_t n = frames * c->channels;
        if (c->i16.size() < n) c->i16.resize(n);
        float *fb = static_cast<float *>(raw);
        for (size_t i = 0; i < n; i++) {
            float v = fb[i] * 32768.0f;
            if (v > 32767.0f) v = 32767.0f;
            if (v < -32768.0f) v = -32768.0f;
            c->i16[i] = static_cast<int16_t>(lrintf(v));
        }
        c->engine->process(c->i16.data(), frames);
        for (size_t i = 0; i < n; i++) fb[i] = static_cast<float>(c->i16[i]) * (1.0f / 32768.0f);
    }
}

// ---- the hook: AudioStreamIn::read(void* buffer, size_t bytes, size_t* read) ----
using read_fn = int (*)(void * /*this*/, void * /*buffer*/, size_t /*bytes*/, size_t * /*read*/);
std::atomic<read_fn> orig_read{nullptr};

void publish_original_read(void *trampoline) {
    orig_read.store(reinterpret_cast<read_fn>(trampoline), std::memory_order_release);
}

int hooked_read(void *self, void *buffer, size_t bytes, size_t *read) {
    int st = orig_read.load(std::memory_order_acquire)(self, buffer, bytes, read);
    if (st != 0 || buffer == nullptr || read == nullptr) return st;  // data valid only on NO_ERROR(0)
    // An installed trampoline is pass-through until the claim is published.
    if (!liminspace::af_backend::claimed()) return st;
    size_t got = *read;
    if (got == 0 || got > bytes) return st;

    StreamCtx *c = ctx_for(self);
    if (!c->engine) return st;  // Unsupported format or failed query: leave the buffer intact.
    const size_t bps = pcm::sample_bytes(c->sample);
    const size_t frame_size = c->channels * bps;
    if (got % frame_size || (c->sample != pcm::Sample::Packed24 &&
                            reinterpret_cast<uintptr_t>(buffer) % bps)) return st;
    const size_t frames = got / frame_size;
    if (got / bps > UINT_MAX) return st; // The engine passes unsigned counts to SoundTouch.

    maybe_refresh_config();
    WireConfig cfg = current_config();
    if (c->sample == pcm::Sample::S16 && process_rvc(self, c->rate, static_cast<int16_t*>(buffer), frames, c->channels)) {
        if (cfg.enabled) c->engine->mixSound(static_cast<int16_t*>(buffer), frames);
        return st;
    }
    if (!cfg.enabled) return st;
    apply_cfg(c, cfg);
    process_pcm(c, buffer, frames);
    if (!c->logged_processed) {
        c->logged_processed = true;
        LOGI("AF PCM processed stream=%p frames=%zu ch=%u bps=%zu rev=%d",
             self, frames, c->channels, bps, cfg.revision);
    }
    return st;
}

// ---- hook installer ----
struct Candidate {
    void *handle;
    void *read;
    void *props;
};

bool try_install() {
    std::vector<std::string> paths;
    dl_iterate_phdr([](dl_phdr_info *info, size_t, void *out) -> int {
        if (info->dlpi_name && info->dlpi_name[0] == '/')
            static_cast<std::vector<std::string> *>(out)->emplace_back(info->dlpi_name);
        return 0;
    }, &paths);

    Candidate candidate{};
    for (const auto &path : paths) {
        void *h = dlopen(path.c_str(), RTLD_NOW | RTLD_NOLOAD | RTLD_LOCAL);
        if (!h) continue;
        void *read = dlsym(h, "_ZN7android13AudioStreamIn4readEPvmPm");
        void *props = dlsym(h, "_ZNK7android13AudioStreamIn18getAudioPropertiesEv");
        Dl_info rd{}, gp{};
        // dlsym may return a dependency's symbol. Require both entry points to
        // belong to this exact loaded object, not a pair assembled across libraries.
        if (!read || !props || !dladdr(read, &rd) || !dladdr(props, &gp) ||
            rd.dli_fbase != gp.dli_fbase || !rd.dli_fname || path != rd.dli_fname) {
            dlclose(h);
            continue;
        }
        if (candidate.handle && candidate.read != read) {
            dlclose(h);
            dlclose(candidate.handle);
            LOGW("AudioStreamIn hook skipped: multiple loaded ABI candidates");
            return true;
        }
        if (candidate.handle) dlclose(h);
        else candidate = {h, read, props};
    }
    if (!candidate.handle) return false;

    char pid[PROP_VALUE_MAX]{}, server_pid[PROP_VALUE_MAX]{};
    snprintf(pid, sizeof(pid), "%d", getpid());
    __system_property_get(liminspace::af_backend::kServerPid, server_pid);
    if (!liminspace::af_backend::claim_matches(pid, server_pid)) {
        dlclose(candidate.handle);
        LOGW("AudioStreamIn hook skipped: init audioserver PID unavailable or mismatched (self=%s init=%s)",
             pid, server_pid);
        return true;
    }

    void *addr = candidate.read;
    g_getAudioProperties = reinterpret_cast<getprops_fn>(candidate.props);
    refresh_config();
    int reason = 0;
    const char* detail = nullptr;
    void *tr = liminspace::liminspace_inline_hook(addr, (void *)hooked_read, &reason, &detail,
                                       publish_original_read, /*allow_pac=*/true);
    if (!tr) {
        dlclose(candidate.handle);
        LOGW("AudioStreamIn::read hook SKIPPED @%p reason=%d detail=%s",
             addr, reason, detail ? detail : "unavailable");
    } else if (__system_property_set(liminspace::af_backend::kProperty, pid) != 0) {
        LOGW("AudioStreamIn::read installed in pass-through: claim publication failed (pid=%s)", pid);
    } else {
        LOGI("inline-hooked AudioStreamIn::read @%p (getProps=%p, %s); exclusive backend claim pid=%s",
             addr, (void *)g_getAudioProperties, detail ? detail : "standard entry", pid);
        pthread_t watcher;
        if (pthread_create(&watcher, nullptr, watch_rvc_transport, nullptr) == 0) pthread_detach(watcher);
    }
    return true;
}

void *install_thread(void *) {
    for (int i = 0; i < 10; i++) {
        if (try_install()) return nullptr;
        usleep(500000);
    }
    LOGW("AudioStreamIn hook skipped: no unique compatible ABI visible in the linker namespace");
    return nullptr;
}

}  // namespace

// Runs when the injector dlopen's us into audioserver. Do the work off the linker lock (a detached
// thread) to avoid any dlopen/dlsym re-entrancy under the loader.
__attribute__((constructor)) static void liminspace_afhook_init() {
    LOGI("liminspace afhook loaded (pid=%d)", getpid());
    pthread_t t;
    if (pthread_create(&t, nullptr, install_thread, nullptr) == 0) pthread_detach(t);
}
