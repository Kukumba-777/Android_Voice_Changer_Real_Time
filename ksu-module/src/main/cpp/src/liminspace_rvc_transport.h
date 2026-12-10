#pragma once

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <ctime>

namespace liminspace::rvc {

inline constexpr char kPath[] = "/data/liminspace_rvc/stream-v1";
inline constexpr char kStagingPath[] = "/data/liminspace_rvc/.pending-v1";
inline constexpr uint32_t kCapacity = 32768;
inline constexpr uint64_t kTimeoutMs = 1500;
inline constexpr uint64_t kCaptureIdleMs = 450;
inline constexpr uint32_t kMagic = 0x31564352;

inline uint64_t now_ms() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

// Mapped into two ARM64 processes. Each cursor has exactly one writer.
static_assert(std::atomic<uint32_t>::is_always_lock_free);
static_assert(std::atomic<uint64_t>::is_always_lock_free);
struct Ring {
    std::atomic<uint32_t> written{0};
    std::atomic<uint32_t> read{0};
    int16_t pcm[kCapacity]{};

    uint32_t available() const {
        return std::min(kCapacity, written.load(std::memory_order_acquire) - read.load(std::memory_order_acquire));
    }

    template<class ReadSample>
    bool push(uint32_t count, ReadSample sample, uint32_t* pending_on_failure = nullptr) {
        const uint32_t start = written.load(std::memory_order_relaxed);
        const uint32_t pending = available();
        if (count > kCapacity - pending) {
            if (pending_on_failure) *pending_on_failure = pending;
            return false;
        }
        for (uint32_t i = 0; i < count; ++i) pcm[(start + i) % kCapacity] = sample(i);
        written.store(start + count, std::memory_order_release);
        return true;
    }

    template<class WriteSample>
    bool pop(uint32_t count, WriteSample sample) {
        const uint32_t start = read.load(std::memory_order_relaxed);
        if (available() < count) return false;
        for (uint32_t i = 0; i < count; ++i) sample(i, pcm[(start + i) % kCapacity]);
        read.store(start + count, std::memory_order_release);
        return true;
    }

    void discard() { read.store(written.load(std::memory_order_acquire), std::memory_order_release); }
};

struct SharedStream {
    std::atomic<uint32_t> magic{0};
    std::atomic<uint32_t> rate{0};
    std::atomic<uint32_t> input_epoch{0};
    std::atomic<uint32_t> output_epoch{0};
    std::atomic<uint32_t> output_start{0};
    std::atomic<uint32_t> attached{0};
    std::atomic<uint64_t> heartbeat{0};
    std::atomic<uint64_t> capture_at{0};
    Ring input;
    Ring output;
};

enum class CaptureReason {
    start, owner_changed, rate_changed, capture_gap, input_overflow, heartbeat_timeout,
    output_underrun, output_recovered, output_stalled,
};

struct CaptureEvent {
    CaptureReason reason;
    uint32_t epoch;
    uint32_t previous_rate;
    uint32_t rate;
    uint64_t gap_ms;
    uint32_t input_pending;
    uint32_t output_pending;
    uint32_t requested;
    uint32_t missing;
    uint32_t late_dropped;
};

// A capture thread owns the producer side while it is active. All calls on this
// object are serialized by the capture adapter, including changes of mapping.
class Capture {
public:
    using Report = void (*)(const CaptureEvent&);

    explicit Capture(Report report = nullptr) : report_(report) {}

    void reset() { *this = Capture{report_}; }

    bool process(SharedStream& stream, uintptr_t owner, uint32_t rate, int16_t* audio,
                 uint32_t frames, uint32_t channels, uint64_t now = now_ms()) {
        const uint64_t beat = stream.heartbeat.load(std::memory_order_acquire);
        if (!beat || now - std::min(beat, now) > kTimeoutMs) {
            if (last_read_) {
                report(stream, CaptureReason::heartbeat_timeout, rate_, now - last_read_, frames);
            }
            reset();
            return false;
        }
        if (!frames || frames > kCapacity || rate < 8000 || rate > 48000 || rate % 50 || !channels) return false;

        const uint64_t gap = last_read_ ? now - last_read_ : 0;
        if (owner != owner_ && last_read_ && gap <= kCaptureIdleMs) return false;
        if (!last_read_ || owner != owner_ || rate != rate_ || gap > kCaptureIdleMs) {
            const auto reason = !last_read_ ? CaptureReason::start
                : owner != owner_ ? CaptureReason::owner_changed
                : rate != rate_ ? CaptureReason::rate_changed
                : CaptureReason::capture_gap;
            report(stream, reason, rate, gap, frames);
            owner_ = owner;
            rate_ = rate;
            restart(stream);
        }
        last_read_ = now;
        stream.capture_at.store(now, std::memory_order_release);

        uint32_t input_pending;
        if (!stream.input.push(frames, [&](uint32_t frame) {
                int32_t sum = 0;
                for (uint32_t ch = 0; ch < channels; ++ch) sum += audio[frame * channels + ch];
                return static_cast<int16_t>(sum / static_cast<int32_t>(channels));
            }, &input_pending)) {
            report(stream, CaptureReason::input_overflow, rate, gap, frames,
                   frames - (kCapacity - input_pending), 0, input_pending, stream.output.available());
            restart(stream);
        } else {
            const auto epoch = stream.input_epoch.load(std::memory_order_relaxed);
            if (stream.output_epoch.load(std::memory_order_acquire) == epoch) {
                if (play(stream, epoch, audio, frames, channels, now, gap)) return true;
            }
        }
        std::fill_n(audio, static_cast<size_t>(frames) * channels, int16_t{0});
        return true;
    }

private:
    static constexpr uint32_t kPrefillMs = 160;
    static constexpr uint64_t kJitterMarginMs = 20;
    static constexpr uint32_t kMaxRecoveryMs = 80;
    static constexpr uint32_t kFadeMs = 5;

    bool play(SharedStream& stream, uint32_t epoch, int16_t* audio, uint32_t frames,
              uint32_t channels, uint64_t now, uint64_t gap) {
        if (output_epoch_ != epoch) {
            stream.output.read.store(stream.output_start.load(std::memory_order_relaxed), std::memory_order_release);
            output_epoch_ = epoch;
            output_ready_at_ = now;
        }
        if (!playing_) {
            playing_ = now - output_ready_at_ >= kJitterMarginMs &&
                stream.output.available() >= std::max(frames, rate_ * kPrefillMs / 1000);
            if (!playing_) return false;
        }

        // Capture time advances through silence. Drop the corresponding late output
        // before rendering the current slice, so recovery does not add latency.
        const uint32_t pending = stream.output.available();
        if (pending >= frames && !recovery_frames_ && !fade_remaining_) {
            stream.output.pop(frames, [&](uint32_t index, int16_t value) {
                std::fill_n(audio + index * channels, channels, value);
            });
            last_sample_ = audio[(frames - 1) * channels];
            return true;
        }
        const uint32_t dropped = std::min(pending, late_frames_);
        const uint32_t ready = std::min(frames, pending - dropped);
        const uint32_t missing = frames - ready;
        if (missing && !recovery_frames_) {
            report(stream, CaptureReason::output_underrun, rate_, gap, frames, missing, 0,
                   stream.input.available(), pending);
        }
        if (dropped + ready) {
            stream.output.pop(dropped + ready, [&](uint32_t index, int16_t value) {
                if (index >= dropped) render(audio + (index - dropped) * channels, channels, value, false);
            });
        }
        for (uint32_t index = ready; index < frames; ++index) {
            render(audio + index * channels, channels, 0, true);
        }
        late_frames_ = late_frames_ - dropped + missing;
        recovery_dropped_ += dropped;
        if (missing) {
            // Count the span since the first missing sample. A few samples
            // arriving on time in a later slice don't end an ongoing stall.
            recovery_frames_ += recovery_frames_ ? frames : missing;
            recovery_missing_ += missing;
            if (recovery_frames_ >= rate_ * kMaxRecoveryMs / 1000) {
                report(stream, CaptureReason::output_stalled, rate_, gap, frames, recovery_missing_,
                       recovery_dropped_, stream.input.available(), pending);
                restart(stream);
            }
        } else if (recovery_frames_) {
            report(stream, CaptureReason::output_recovered, rate_, gap, frames, recovery_missing_,
                   recovery_dropped_, stream.input.available(), pending);
            recovery_frames_ = recovery_missing_ = recovery_dropped_ = 0;
        }
        return true;
    }

    void render(int16_t* frame, uint32_t channels, int16_t value, bool missing) {
        const auto fade = static_cast<int32_t>(rate_ * kFadeMs / 1000);
        if (missing) {
            if (!fading_out_) {
                fading_out_ = true;
                fade_from_ = last_sample_;
                fade_remaining_ = fade;
            }
        } else if (fading_out_) {
            fading_out_ = false;
            fade_from_ = last_sample_;
            fade_remaining_ = fade;
        }
        if (fade_remaining_) {
            --fade_remaining_;
            value = static_cast<int16_t>((fade_from_ * fade_remaining_ + value * (fade - fade_remaining_)) / fade);
        }
        last_sample_ = value;
        std::fill_n(frame, channels, value);
    }

    void report(const SharedStream& stream, CaptureReason reason, uint32_t rate, uint64_t gap,
                uint32_t frames, uint32_t missing, uint32_t dropped, uint32_t input, uint32_t output) const {
        if (report_) report_({reason, stream.input_epoch.load(std::memory_order_relaxed),
                              rate_, rate, gap, input, output, frames, missing, dropped});
    }

    void report(const SharedStream& stream, CaptureReason reason, uint32_t rate, uint64_t gap,
                uint32_t frames, uint32_t missing = 0, uint32_t dropped = 0) const {
        report(stream, reason, rate, gap, frames, missing, dropped,
               stream.input.available(), stream.output.available());
    }

    void restart(SharedStream& stream) {
        playing_ = false;
        late_frames_ = recovery_frames_ = recovery_missing_ = recovery_dropped_ = 0;
        last_sample_ = fade_from_ = 0;
        fade_remaining_ = 0;
        fading_out_ = false;
        stream.rate.store(rate_, std::memory_order_relaxed);
        stream.output.discard();
        stream.input_epoch.fetch_add(1, std::memory_order_release);
    }

    uintptr_t owner_ = 0;
    uint64_t last_read_ = 0;
    uint32_t rate_ = 0;
    uint32_t output_epoch_ = 0;
    uint64_t output_ready_at_ = 0;
    bool playing_ = false;
    Report report_;
    uint32_t late_frames_ = 0;
    uint32_t recovery_frames_ = 0;
    uint32_t recovery_missing_ = 0;
    uint32_t recovery_dropped_ = 0;
    int16_t last_sample_ = 0;
    int16_t fade_from_ = 0;
    int32_t fade_remaining_ = 0;
    bool fading_out_ = false;
};

}  // namespace liminspace::rvc
