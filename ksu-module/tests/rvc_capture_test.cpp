#include "liminspace_rvc_transport.h"

#include <array>
#include <cassert>
#include <cstdio>
#include <limits>
#include <vector>

using namespace liminspace::rvc;

static std::vector<CaptureEvent> events;

static void collect_event(const CaptureEvent& event) { events.push_back(event); }

static void rvc_recovers_without_replaying_late_output(uint32_t rate) {
    const uint32_t slice = rate / 50;
    const uint32_t prefill = slice * 8;
    const uint32_t missing = slice / 2;
    SharedStream stream;
    Capture capture(collect_event);
    std::array<int16_t, 960> audio{};
    events.clear();
    uint64_t now = 1000;
    const auto tick = [&] {
        audio.fill(42);
        stream.heartbeat.store(now);
        assert(capture.process(stream, 1, rate, audio.data(), slice, 1, now));
        now += 20;
    };
    tick();
    const auto epoch = stream.input_epoch.load();
    assert(stream.output.push(prefill + missing, [](uint32_t) { return int16_t{1000}; }));
    stream.output_epoch.store(epoch);
    tick();  // Initial jitter margin.
    for (int i = 0; i < 8; ++i) tick();
    assert(audio[slice - 1] == 1000);

    const auto input_before = stream.input.available();
    tick();  // Half a slice on time, then fade to zero without touching the input epoch.
    assert(events.size() == 2);
    const auto& underrun = events.back();
    assert(underrun.reason == CaptureReason::output_underrun && underrun.epoch == epoch);
    assert(underrun.requested == slice && underrun.missing == missing && underrun.output_pending == missing);
    assert(stream.input_epoch.load() == epoch);
    assert(stream.input.available() == input_before + slice);
    assert(audio[missing - 1] == 1000 && audio[missing] > 900 && audio[slice - 1] == 0);

    assert(stream.output.push(missing + slice, [&](uint32_t i) { return i < missing ? -3000 : 2000; }));
    tick();
    assert(stream.input_epoch.load() == epoch);
    assert(stream.output.available() == 0);
    assert(audio[0] > 0 && audio[0] < 100 && audio[slice - 1] == 2000);
    assert(std::all_of(audio.begin(), audio.begin() + slice, [](int16_t value) { return value > 0; }));
    assert(events.size() == 3);
    assert(events.back().reason == CaptureReason::output_recovered);
    assert(events.back().missing == missing && events.back().late_dropped == missing);

    for (int i = 0; i < 3; ++i) {
        tick();
        assert(stream.input_epoch.load() == epoch);
    }
    // These samples are entirely behind the capture cursor, so receiving them
    // does not clear the stall or let them leak into the recording.
    assert(stream.output.push(slice, [](uint32_t) { return int16_t{-3000}; }));
    tick();
    assert(stream.input_epoch.load() != epoch);
    assert(std::all_of(audio.begin(), audio.begin() + slice, [](int16_t value) { return value == 0; }));
    assert(events.size() == 5);
    assert(events.back().reason == CaptureReason::output_stalled);
    assert(events.back().epoch == epoch && events.back().missing == 4 * slice);
    assert(events.back().late_dropped == slice);
}

static void meanvc2_bursts_do_not_restart_capture() {
    constexpr uint32_t rate = 48000;
    constexpr uint32_t slice = rate / 50;
    SharedStream stream;
    Capture capture;
    std::array<int16_t, slice> audio{};
    uint32_t first_epoch = 0;
    bool started = false;
    for (uint32_t ms = 0; ms < 2400; ms += 20) {
        const auto now = 1000 + ms;
        stream.heartbeat.store(now);
        // The worker coalesces 100+120+120 ms before publishing, then emits
        // 240/120/120 ms in rotation for a fixed 160 ms input stride.
        if (ms >= 700 && (ms - 700) % 160 == 0) {
            const auto chunk = (ms - 700) / 160;
            const auto duration = chunk == 0 ? 340 : chunk % 3 == 1 ? 240 : 120;
            const auto cursor = stream.output.written.load();
            assert(stream.output.push(rate * duration / 1000, [](uint32_t) { return int16_t{1234}; }));
            if (chunk == 0) {
                stream.output_start.store(cursor);
                stream.output_epoch.store(first_epoch);
            }
        }
        assert(capture.process(stream, 1, rate, audio.data(), slice, 1, now));
        if (ms == 0) first_epoch = stream.input_epoch.load();
        assert(stream.input_epoch.load() == first_epoch);
        stream.input.discard();
        if (audio[0] == 1234) started = true;
        if (started) assert(audio[0] == 1234);
    }
    assert(started);
}

// Replay the same publication schedule with and without the service's one-time
// lead-in. Recorder uses 888-frame callbacks at 44.1 kHz, not exactly 20 ms.
static void output_reserve_absorbs_jitter(uint32_t rate, uint32_t callback_frames) {
    constexpr uint32_t output_reserve_ms = 120;
    struct Result {
        uint32_t first_audio = 0;
        uint32_t underruns = 0;
        uint32_t missing = 0;
    };
    const auto replay = [&](uint32_t reserve_ms) {
        SharedStream stream;
        Capture capture(collect_event);
        std::array<int16_t, 960> audio{};
        const uint32_t block = rate * 160 / 1000;
        const uint32_t reserve = rate * reserve_ms / 1000;
        constexpr std::array<uint32_t, 8> jitter_ms{0, 44, 9, 66, 31, 55, 18, 39};
        uint32_t published = 0;
        Result result;
        events.clear();
        for (uint32_t cursor = 0; cursor < rate * 30; cursor += callback_frames) {
            const uint64_t now = 1000 + uint64_t{cursor} * 1000 / rate;
            const auto publish_at = 1240 + published * 160 + jitter_ms[published % jitter_ms.size()];
            if (now >= publish_at) {
                const auto leading = published == 0 ? reserve : 0;
                assert(stream.output.push(leading + block, [&](uint32_t index) {
                    return static_cast<int16_t>(index < leading ? 0 : 1000);
                }));
                if (published++ == 0) stream.output_epoch.store(stream.input_epoch.load());
            }
            stream.heartbeat.store(now);
            assert(capture.process(stream, 1, rate, audio.data(), callback_frames, 1, now));
            stream.input.discard();
            assert(stream.input_epoch.load() == 1);
            const auto first = std::find_if(audio.begin(), audio.begin() + callback_frames,
                                            [](int16_t sample) { return sample != 0; });
            if (!result.first_audio && first != audio.begin() + callback_frames) {
                result.first_audio = cursor + static_cast<uint32_t>(first - audio.begin());
            }
        }
        for (const auto& event : events) {
            if (event.reason == CaptureReason::output_underrun) ++result.underruns;
            if (event.reason == CaptureReason::output_recovered) result.missing += event.missing;
        }
        return result;
    };
    const auto baseline = replay(0);
    const auto buffered = replay(output_reserve_ms);
    assert(baseline.first_audio && buffered.first_audio);
    assert(baseline.underruns > 0 && baseline.missing > 0);
    assert(buffered.underruns == 0 && buffered.missing == 0);
    assert(buffered.first_audio - baseline.first_audio == rate * output_reserve_ms / 1000);
    std::printf("%u Hz, 30 s synthetic transport replay: underruns %u -> %u, missing %u -> %u samples, first audio +%u ms\n",
                rate, baseline.underruns, buffered.underruns, baseline.missing, buffered.missing, output_reserve_ms);
}

int main() {
    meanvc2_bursts_do_not_restart_capture();
    rvc_recovers_without_replaying_late_output(44100);
    rvc_recovers_without_replaying_late_output(48000);
    output_reserve_absorbs_jitter(44100, 888);
    output_reserve_absorbs_jitter(48000, 960);
    Ring ring;
    constexpr auto start = std::numeric_limits<uint32_t>::max() - 2;
    ring.read.store(start);
    ring.written.store(start);
    assert(ring.push(kCapacity, [](uint32_t i) { return static_cast<int16_t>(i); }));
    assert(!ring.push(1, [](uint32_t) { return int16_t{0}; }));
    assert(ring.pop(kCapacity, [](uint32_t i, int16_t pcm) { assert(i == static_cast<uint32_t>(pcm)); }));
    assert(ring.available() == 0);

    SharedStream stream;
    Capture capture(collect_event);
    events.clear();
    std::array<int16_t, 4> audio{20, 40, 60, 80};
    stream.heartbeat.store(1000);
    assert(capture.process(stream, 1, 48000, audio.data(), 2, 2, 1000));
    assert((audio == std::array<int16_t, 4>{0, 0, 0, 0}));
    assert(stream.input.pop(2, [](uint32_t i, int16_t pcm) { assert(pcm == (i == 0 ? 30 : 70)); }));

    audio.fill(123);
    assert(!capture.process(stream, 2, 48000, audio.data(), 2, 2, 1001));
    assert(audio[0] == 123);

    // Output from an older epoch may arrive late. It must never be played in the new one.
    const auto first_epoch = stream.input_epoch.load();
    assert(capture.process(stream, 1, 44100, audio.data(), 2, 2, 1002));
    assert(stream.input_epoch.load() != first_epoch);
    assert(events.back().reason == CaptureReason::rate_changed);
    assert(events.back().previous_rate == 48000 && events.back().rate == 44100);
    assert(stream.output.push(3, [](uint32_t) { return int16_t{666}; }));
    stream.output_epoch.store(first_epoch);
    assert(capture.process(stream, 1, 44100, audio.data(), 2, 2, 1010));
    assert(audio[0] == 0);
    stream.output_start.store(stream.output.written.load());
    assert(stream.output.push(44100 * 160 / 1000, [](uint32_t) { return int16_t{1234}; }));
    stream.output_epoch.store(stream.input_epoch.load());
    assert(capture.process(stream, 1, 44100, audio.data(), 2, 2, 1020));
    assert(audio[0] == 0);
    assert(capture.process(stream, 1, 44100, audio.data(), 2, 2, 1040));
    assert((audio == std::array<int16_t, 4>{1234, 1234, 1234, 1234}));

    const uint64_t resume = 1040 + kCaptureIdleMs + 1;
    stream.heartbeat.store(resume);
    assert(capture.process(stream, 1, 44100, audio.data(), 2, 2, resume));
    assert(events.back().reason == CaptureReason::capture_gap);
    assert(events.back().gap_ms == kCaptureIdleMs + 1 && events.back().output_pending > 0);
    const uint64_t change_owner = resume + kCaptureIdleMs + 1;
    stream.heartbeat.store(change_owner);
    assert(capture.process(stream, 2, 44100, audio.data(), 2, 2, change_owner));
    assert(events.back().reason == CaptureReason::owner_changed);

    stream.input.discard();
    assert(stream.input.push(kCapacity - 1, [](uint32_t) { return int16_t{0}; }));
    assert(capture.process(stream, 2, 44100, audio.data(), 2, 2, change_owner + 20));
    assert(events.back().reason == CaptureReason::input_overflow);
    assert(events.back().input_pending == kCapacity - 1 && events.back().missing == 1);

    audio.fill(4321);
    assert(!capture.process(stream, 2, 44100, audio.data(), 2, 2, change_owner + kTimeoutMs + 1));
    assert(events.back().reason == CaptureReason::heartbeat_timeout);
    assert(audio[0] == 4321);
}
