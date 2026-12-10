// liminspaced — LiminSpace cellular voice-changer service (clean replace).
//
// A persistent root daemon. It watches the engine on/off + preset (via ConfigStore,
// the same active_preset.json + liminspace.config.revision the app already writes) and the
// live cellular-call state. It prefers the legacy route below. On other cards
// a separate worker can try VA/AGM with leased mute and best-effort routing.
//
// Mechanism (fully adaptive — no hardcoded session/decimator/port):
//   * The kernel "AVCRT Dec Mute" kcontrol (tx-macro.c patch) mutes, at the codec, the
//     decimators that feed the call's modem uplink -> real voice removed.
//   * A spare FREE decimator (unmuted) taps the same mic -> a free capture port -> the
//     daemon reads the LOUD real voice, pitches it (liminspace::Engine), and injects it via
//     incall_music into the call's CVS -> far end hears only the processed voice.
//
// Self-managing: engages when (engine on && call up), disengages + fully restores when
// the call ends or the engine is turned off. Run as root, persistently.

#include <tinyalsa/asoundlib.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <charconv>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <csignal>
#include <ctime>
#include <dirent.h>
#include <pthread.h>
#include <fcntl.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <sys/wait.h>
#include <unistd.h>
#include <vector>
#include <string>
#include <string_view>
#include <spawn.h>
#include <sound/asound.h>

#include "liminspace_engine.h"
#include "liminspace_config.h"
#include "liminspace_agm.h"
#include "liminspace_cellular_backend.h"
#include "liminspace_lpass_probe.h"
#include "liminspace_capture_probe.h"
#include "liminspace_codec_mixer.h"

using liminspace::ConfigStore;
using liminspace::DspConfig;
using liminspace::Engine;
namespace codec = liminspace::codec_mixer;
extern char** environ;

namespace {

// Select a card by its exposed voice routing capabilities, never by card order.
int            g_card      = -1;
int            g_usb_card  = -1;       // USB headset sound card index (can be 0!); -1 = none
int g_cap_device = -1;
int g_inj_device = -1;
int g_usb_cap_device = -1;
constexpr unsigned kRate      = 16000;
constexpr unsigned kChannels  = 1;
constexpr unsigned kPeriod    = 256;
constexpr unsigned kPeriods   = 4;
constexpr unsigned kUsbRateDefault = 48000;
constexpr unsigned kUsbPeriodMax = 768;
unsigned g_usb_rate = kUsbRateDefault;
unsigned g_usb_period = kUsbPeriodMax;
constexpr int      kIdlePollMs = 400;  // how often we look for a call while idle
constexpr int      kAgmWatchMs = 100; // reap a worker promptly without changing legacy polling
constexpr int      kAgmHandoffPollMs = 50; // only around an observed AGM call/route

// Capture/engage mode for the current call.
//  MODE_BT = a Bluetooth (HFP/SCO) headset call — the uplink sources from INT_BT_SCO_TX
//  (the BT chip <-> ADSP SCO bridge), handled like MODE_HEADSET (reroute to bolero + capture
//  the freed mic + incall_music inject), but the BT mic is on the voice card (not a USB card).
enum Mode { MODE_NONE = 0, MODE_BUILTIN = 1, MODE_HEADSET = 2, MODE_BT = 3 };

// The incall_music inject path is structurally quieter than the real mic leg, so
// we add a fixed compensation on top of the preset's artistic gain to land the
// processed voice at roughly original loudness on the far end. Empirically ~+22 dB.
constexpr double   kInjectGainCompDb = 22.0;

const char* kDecMuteCtl = "AVCRT Dec Mute";
// In-kernel surgical vocproc (CVP/CVS) rebuild for the live call — flushes a stale CVP Tx-device
// latch WITHOUT restarting audioserver (no USB re-enumeration flicker). Replaces the "hammer" for
// every accessory transition when the LiminSpace unified kernel patch is flashed. Default-off kcontrol.
const char* kCvpRebuildCtl = "AVCRT CVP Rebuild";

std::atomic<bool> g_run{true};
struct mixer*     g_mixer = nullptr;
bool              g_patch_present = false;   // "AVCRT Dec Mute" kcontrol exists (LiminSpace kernel)
bool              g_cvp_rebuild_present = false;   // "AVCRT CVP Rebuild" kcontrol exists (unified patch)

void on_signal(int) { g_run.store(false); }

void sleep_ms(int ms) {
    struct timespec ts { ms / 1000, (long)(ms % 1000) * 1000000L };
    nanosleep(&ts, nullptr);
}

// Resolve a named front end (or a unique USB capture endpoint) with the required direction.
int find_pcm(int card, const char* fe, bool capture) {
    FILE* f = fopen("/proc/asound/pcm", "re");
    if (!f) return -1;
    char line[512];
    int found = -1;
    while (fgets(line, sizeof(line), f)) {
        int c, d, n = 0;
        if (sscanf(line, "%d-%d: %n", &c, &d, &n) != 2 || !n || c != card) continue;
        const char* end = strchr(line + n, ':');
        // The first colon can introduce a direction directly when the
        // driver omits the optional PCM subname field.
        if (!end || !strstr(end, capture ? ": capture " : ": playback ")) continue;
        if (fe) {
            const size_t len = strlen(fe);
            if (strncmp(line + n, fe, len) || (line[n + len] != ' ' && line[n + len] != ':')) continue;
        }
        if (found >= 0) { found = -1; break; }
        found = d;
    }
    fclose(f);
    return found;
}

int find_voice_card(bool report = false) {
    constexpr const char* required_controls[] = {
        "MultiMedia1 Mixer TX_CDC_DMA_TX_3",
        "MultiMedia1 Mixer TX_CDC_DMA_TX_4",
        "Incall_Music Audio Mixer MultiMedia9",
        "VoiceMMode1_Tx Mixer TX_CDC_DMA_TX_3_MMode1",
    };
    FILE* f = fopen("/proc/asound/cards", "re");
    if (!f) {
        if (report) perror("/proc/asound/cards");
        return -1;
    }
    char line[256];
    int found = -1;
    while (fgets(line, sizeof(line), f)) {
        int n, consumed = 0;
        if (sscanf(line, " %d [%n", &n, &consumed) != 1 || !consumed || n < 0) continue;
        const int capture = find_pcm(n, "MultiMedia1", true);
        const int playback = find_pcm(n, "MultiMedia9", false);
        if (report) {
            printf("%s", line);
            printf("  PCM: MultiMedia1 capture=%d, MultiMedia9 playback=%d (-1: unavailable or ambiguous)\n",
                   capture, playback);
        }
        if (capture < 0 || playback < 0) continue;
        mixer* m = mixer_open(n);
        if (!m) {
            if (report) puts("  Cannot open mixer");
            continue;
        }
        bool compatible = true;
        for (const auto* control : required_controls) {
            if (mixer_get_ctl_by_name(m, control)) continue;
            compatible = false;
            if (report) printf("  Missing control: %s\n", control);
        }
        if (report && compatible) {
            printf("  Matching voice schema; %s=%s, %s=%s\n",
                   kDecMuteCtl, mixer_get_ctl_by_name(m, kDecMuteCtl) ? "present" : "absent",
                   kCvpRebuildCtl, mixer_get_ctl_by_name(m, kCvpRebuildCtl) ? "present" : "absent");
        }
        mixer_close(m);
        if (!compatible) continue;
        if (found >= 0) {
            if (report) printf("Voice card not selected: multiple matches (%d and %d)\n", found, n);
            fclose(f);
            return -1;
        }
        found = n;
    }
    fclose(f);
    if (report) {
        if (found >= 0) printf("Selected voice card %d; live call routing not tested\n", found);
        else puts("Voice card not selected: no matching PCM and mixer schema");
    }
    return found;
}

// No PCM opens, ELEM_WRITE ioctls, or mixer plugins. The kernel inventory does
// not include private AGM graphs, so none of these matches enables routing.
bool route_control(const std::string& name) {
    constexpr const char* tokens[] = {
        "TX_AIF", "TX DEC", "TX DMIC", "TX SMIC", "ADC", "SWR_MIC",
        "VA_AIF", "VA DEC", "VA DMIC", "VA SMIC",
        "CODEC_DMA", "Voice", "Incall", "INCALL", "Telephony", "AVCRT ",
    };
    for (const char* token : tokens)
        if (name.find(token) != std::string::npos) return true;
    return false;
}

void print_alsa_control(int fd, const snd_ctl_elem_id& id) {
    const auto* raw = reinterpret_cast<const char*>(id.name);
    const std::string name(raw, strnlen(raw, sizeof(id.name)));
    printf("    #%u %s", id.numid, name.c_str());
    if (!route_control(name)) { putchar('\n'); return; }

    snd_ctl_elem_info info{};
    info.id = id;
    if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_INFO, &info) < 0) {
        printf(" [info: %s]\n", strerror(errno));
        return;
    }
    printf(" type=%d count=%u", info.type, info.count);
    if (!(info.access & SNDRV_CTL_ELEM_ACCESS_READ) ||
        (info.type != SNDRV_CTL_ELEM_TYPE_BOOLEAN && info.type != SNDRV_CTL_ELEM_TYPE_INTEGER &&
         info.type != SNDRV_CTL_ELEM_TYPE_ENUMERATED)) {
        putchar('\n');
        return;
    }

    snd_ctl_elem_value value{};
    value.id = id;
    if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &value) < 0) {
        printf(" [read: %s]\n", strerror(errno));
        return;
    }
    printf(" current=");
    constexpr unsigned kMaxValues = 8;
    for (unsigned i = 0; i < info.count && i < kMaxValues; ++i) {
        if (i) putchar(',');
        if (info.type != SNDRV_CTL_ELEM_TYPE_ENUMERATED) {
            printf("%ld", value.value.integer.value[i]);
            continue;
        }
        snd_ctl_elem_info item{};
        item.id = id;
        item.value.enumerated.item = value.value.enumerated.item[i];
        if (item.value.enumerated.item < info.value.enumerated.items &&
            ioctl(fd, SNDRV_CTL_IOCTL_ELEM_INFO, &item) == 0) {
            printf("%.*s", static_cast<int>(sizeof(item.value.enumerated.name)), item.value.enumerated.name);
        } else {
            printf("%u (?)", value.value.enumerated.item[i]);
        }
    }
    if (info.count > kMaxValues) printf(",...");
    putchar('\n');
}

// LPASS control-name schema, not a mapping to a particular board or DSP graph.
struct LpassDecRoutes {
    struct Edge {
        unsigned aif, dec;
        snd_ctl_elem_id id;
    };
    std::vector<Edge> edges;

    static bool number(std::string_view& text, unsigned& value) {
        if (text.empty()) return false;
        const auto result = std::from_chars(text.data(), text.data() + text.size(), value);
        if (result.ec != std::errc{}) return false;
        text.remove_prefix(result.ptr - text.data());
        return true;
    }

    void observe(const snd_ctl_elem_id& id) {
        if (id.iface != SNDRV_CTL_ELEM_IFACE_MIXER) return;
        const auto* raw = reinterpret_cast<const char*>(id.name);
        std::string_view name(raw, strnlen(raw, sizeof(id.name)));
        constexpr std::string_view prefix = "TX_AIF", infix = "_CAP Mixer DEC";
        if (name.substr(0, prefix.size()) != prefix) return;
        name.remove_prefix(prefix.size());
        unsigned aif, dec;
        if (!number(name, aif) || name.substr(0, infix.size()) != infix) return;
        name.remove_prefix(infix.size());
        if (number(name, dec) && name.empty()) edges.push_back({aif, dec, id});
    }

    static bool read_scalar(int fd, const snd_ctl_elem_id& id, long& current) {
        snd_ctl_elem_info info{};
        info.id = id;
        if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_INFO, &info) < 0 || info.count != 1 ||
            !(info.access & SNDRV_CTL_ELEM_ACCESS_READ) ||
            (info.type != SNDRV_CTL_ELEM_TYPE_BOOLEAN && info.type != SNDRV_CTL_ELEM_TYPE_INTEGER))
            return false;
        snd_ctl_elem_value value{};
        value.id = id;
        if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &value) < 0) return false;
        current = value.value.integer.value[0];
        return true;
    }

    template <typename ReadSnapshot>
    void report(int fd, const liminspace::lpass::Snapshot& snapshot, ReadSnapshot read_snapshot) {
        using liminspace::lpass::Status;
        if (snapshot.status != Status::Present) return;
        const long mask = snapshot.power;
        if (edges.empty()) {
            puts("  LPASS DEC -> TX_AIF: unknown (no recognized mixer switches)");
            return;
        }
        std::sort(edges.begin(), edges.end(), [](const Edge& a, const Edge& b) {
            return a.aif != b.aif ? a.aif < b.aif : a.dec < b.dec;
        });
        unsigned long observed = 0;
        std::vector<const Edge*> enabled;
        for (size_t i = 0; i < edges.size(); ++i) {
            const auto& edge = edges[i];
            if (edge.dec >= std::numeric_limits<long>::digits ||
                (i && edges[i - 1].aif == edge.aif && edges[i - 1].dec == edge.dec)) {
                puts("  LPASS DEC -> TX_AIF: unknown (ambiguous or incompatible mixer schema)");
                return;
            }
            const auto bit = 1UL << edge.dec; // DEC Power bit positions are DEC indices.
            observed |= bit;
            if (!(static_cast<unsigned long>(mask) & bit)) continue;
            long on;
            if (!read_scalar(fd, edge.id, on) || (on != 0 && on != 1)) {
                puts("  LPASS DEC -> TX_AIF: unknown (could not read a powered DEC mixer switch)");
                return;
            }
            if (on) enabled.push_back(&edge);
        }
        const auto after = read_snapshot();
        if (after.status != Status::Present || mask != after.power || snapshot.mute != after.mute ||
            snapshot.test_mute != after.test_mute || snapshot.supported != after.supported) {
            puts("  LPASS DEC -> TX_AIF: unknown (LPASS controls unreadable or changed; retry)");
            return;
        }
        puts("  LPASS DEC -> TX_AIF (ALSA snapshot: powered DEC + enabled switch, not modem routing):");
        for (const auto* edge : enabled) printf("    DEC%u -> TX_AIF%u\n", edge->dec, edge->aif);
        if (enabled.empty()) puts("    No enabled links from powered DECs among recognized switches");
        if (static_cast<unsigned long>(mask) & ~observed)
            puts("    Some powered DECs have no recognized mixer switches");
    }
};

bool read_lpass_control(int fd, const snd_ctl_elem_id& id, liminspace::lpass::Control& control) {
    snd_ctl_elem_info info{};
    info.id = id;
    if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_INFO, &info) < 0) return false;
    if (memcmp(&info.id, &id, sizeof(id)) != 0) return false;
    control.integer_scalar = info.type == SNDRV_CTL_ELEM_TYPE_INTEGER && info.count == 1;
    control.readable = info.access & SNDRV_CTL_ELEM_ACCESS_READ;
    control.writable = info.access & SNDRV_CTL_ELEM_ACCESS_WRITE;
    if (!control.integer_scalar || !control.readable) return true;
    control.min = info.value.integer.min;
    control.max = info.value.integer.max;
    snd_ctl_elem_value value{};
    value.id = id;
    if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &value) < 0) return false;
    control.value = value.value.integer.value[0];
    return true;
}

#ifdef LIMINSPACE_AGM_LAB
// Only used by the explicit SPF experiment; never clear somebody else's mute.
bool agm_stock_mic() {
    DIR* dir = opendir("/dev/snd");
    if (!dir) return false;
    unsigned candidates = 0;
    bool clean = true;
    while (const dirent* entry = readdir(dir)) {
        unsigned card;
        int end = 0;
        if (sscanf(entry->d_name, "controlC%u%n", &card, &end) != 1 || !end || entry->d_name[end]) continue;
        const std::string path = "/dev/snd/" + std::string(entry->d_name);
        const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) { clean = false; break; }
        liminspace::lpass::Probe<snd_ctl_elem_id> probe;
        snd_ctl_elem_id ids[32];
        snd_ctl_elem_list list{};
        list.space = sizeof(ids) / sizeof(ids[0]);
        list.pids = ids;
        do {
            if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_LIST, &list) < 0 || list.used > list.space ||
                (!list.used && list.offset < list.count) || list.count > 8192) {
                clean = false;
                break;
            }
            for (unsigned i = 0; i < list.used; ++i) {
                if (ids[i].iface != SNDRV_CTL_ELEM_IFACE_MIXER) continue;
                const auto* raw = reinterpret_cast<const char*>(ids[i].name);
                probe.observe(std::string_view(raw, strnlen(raw, sizeof(ids[i].name))), ids[i]);
            }
            list.offset += list.used;
        } while (list.offset < list.count);
        const auto s = probe.snapshot([fd](const auto& id, auto& ctl) { return read_lpass_control(fd, id, ctl); });
        close(fd);
        if (!clean) break;
        if (s.status == liminspace::lpass::Status::Absent) continue;
        if (s.status != liminspace::lpass::Status::Present || s.mute || s.test_mute || !s.power) {
            clean = false;
            break;
        }
        ++candidates;
    }
    closedir(dir);
    return clean && candidates == 1;
}
#endif

void report_lpass_capability(const liminspace::lpass::Snapshot& snapshot) {
    using liminspace::lpass::Status;
    switch (snapshot.status) {
    case Status::Absent: return;
    case Status::Incomplete: puts("  LPASS DEC capability: incomplete control set"); return;
    case Status::Ambiguous: puts("  LPASS DEC capability: ambiguous controls"); return;
    case Status::Unreadable: puts("  LPASS DEC capability: controls unreadable"); return;
    case Status::Incompatible: puts("  LPASS DEC capability: incompatible control schema or values"); return;
    case Status::Changed: puts("  LPASS DEC capability: controls changed during probe; retry"); return;
    case Status::Present:
        printf("  LPASS DEC capability: present (mask=%#lx power=%#lx test_mute=%#lx mute=%#lx; no DSP route verified)\n",
               static_cast<unsigned long>(snapshot.supported), static_cast<unsigned long>(snapshot.power),
               static_cast<unsigned long>(snapshot.test_mute), static_cast<unsigned long>(snapshot.mute));
    }
}

void report_lpass_lease(const liminspace::lpass::Lease& lease) {
    using liminspace::lpass::Status;
    switch (lease.status) {
    case Status::Absent: puts("  LPASS DEC mute lease: not advertised"); break;
    case Status::Incomplete: puts("  LPASS DEC mute lease: incomplete DEC control set"); break;
    case Status::Ambiguous: puts("  LPASS DEC mute lease: ambiguous controls"); break;
    case Status::Unreadable: puts("  LPASS DEC mute lease: controls unreadable"); break;
    case Status::Incompatible: puts("  LPASS DEC mute lease: incompatible control schema or value"); break;
    case Status::Changed: puts("  LPASS DEC mute lease: controls changed during probe; retry"); break;
    case Status::Present: printf("  LPASS DEC mute lease: %ld ms (read-only probe; expiry not tested)\n", lease.ms); break;
    }
}

bool codec_tx_name(const char* name) {
    constexpr char kCodecTx[] = "CODEC_DMA-LPAIF_RXTX-TX-";
    return strncmp(name, kCodecTx, sizeof(kCodecTx) - 1) == 0;
}

void report_ctl_pcms(int fd, bool& spf) {
    // Fallback when /proc/asound/pcm isn't readable. Query names and directions
    // through the control node, without opening any of the streams themselves.
    int device = -1;
    for (;;) {
        if (ioctl(fd, SNDRV_CTL_IOCTL_PCM_NEXT_DEVICE, &device) < 0) {
            printf("  PCM enumeration: %s\n", strerror(errno));
            return;
        }
        if (device < 0) return;
        for (int stream : {SNDRV_PCM_STREAM_CAPTURE, SNDRV_PCM_STREAM_PLAYBACK}) {
            snd_pcm_info info{};
            info.device = device;
            info.stream = stream;
            if (ioctl(fd, SNDRV_CTL_IOCTL_PCM_INFO, &info) < 0) {
                if (errno != ENOENT)
                    printf("  PCM %d stream %d: %s\n", device, stream, strerror(errno));
                continue;
            }
            const auto* name = reinterpret_cast<const char*>(info.name);
            const bool capture = stream == SNDRV_PCM_STREAM_CAPTURE;
            const bool codec_tx = capture && codec_tx_name(name);
            spf |= codec_tx;
            printf("  %s %d: %.*s : %s %u\n", codec_tx ? "codec TX backend" : "PCM",
                   device, static_cast<int>(sizeof(info.name)), name,
                   capture ? "capture" : "playback", info.subdevices_count);
        }
    }
}

bool report_alsa_controls(unsigned card, bool proc_pcm_available, bool& spf) {
    char path[64];
    snprintf(path, sizeof(path), "/dev/snd/controlC%u", card);
    const int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) { printf("  %s: %s\n", path, strerror(errno)); return false; }
    snd_ctl_card_info info{};
    if (ioctl(fd, SNDRV_CTL_IOCTL_CARD_INFO, &info) == 0)
        printf("  ALSA: %.*s\n", static_cast<int>(sizeof(info.longname)),
               reinterpret_cast<const char*>(info.longname));
    if (!proc_pcm_available) report_ctl_pcms(fd, spf);
    snd_ctl_elem_id ids[32];
    snd_ctl_elem_list list{};
    list.space = sizeof(ids) / sizeof(ids[0]);
    list.pids = ids;
    LpassDecRoutes routes;
    liminspace::lpass::Probe<snd_ctl_elem_id> lpass;
    bool ok = true;
    do {
        if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_LIST, &list) < 0) {
            printf("  Control list: %s\n", strerror(errno));
            ok = false;
            break;
        }
        for (unsigned i = 0; i < list.used; ++i) {
            print_alsa_control(fd, ids[i]);
            routes.observe(ids[i]);
            if (ids[i].iface == SNDRV_CTL_ELEM_IFACE_MIXER) {
                const auto* raw = reinterpret_cast<const char*>(ids[i].name);
                lpass.observe(std::string_view(raw, strnlen(raw, sizeof(ids[i].name))), ids[i]);
            }
        }
        list.offset += list.used;
    } while (list.used && list.offset < list.count);
    if (ok) {
        const auto read_snapshot = [&] {
            return lpass.snapshot([fd](const auto& id, auto& control) {
                return read_lpass_control(fd, id, control);
            });
        };
        const auto snapshot = read_snapshot();
        report_lpass_capability(snapshot);
        const auto lease = lpass.lease(snapshot, [fd](const auto& id, auto& control) {
            return read_lpass_control(fd, id, control);
        });
        if (snapshot.status != liminspace::lpass::Status::Absent || lease.status != liminspace::lpass::Status::Absent)
            report_lpass_lease(lease);
        routes.report(fd, snapshot, read_snapshot);
    }
    close(fd);
    return ok;
}

bool report_alsa_pcm(unsigned card, bool verbose, bool& spf) {
    char path[64], line[512], target[512];
    snprintf(path, sizeof(path), "/sys/class/sound/card%u", card);
    const ssize_t size = readlink(path, target, sizeof(target) - 1);
    if (size >= 0) {
        target[size] = '\0';
        spf = strstr(target, "spf_core_platform") != nullptr;
        if (verbose) printf("  sysfs: %s\n", target);
    }

    FILE* f = fopen("/proc/asound/pcm", "re");
    if (!f) {
        if (verbose) printf("  /proc/asound/pcm: %s\n", strerror(errno));
        return false;
    }
    while (fgets(line, sizeof(line), f)) {
        unsigned c, device;
        int start = 0;
        if (sscanf(line, "%u-%u: %n", &c, &device, &start) != 2 || !start || c != card) continue;
        const bool codec_tx = codec_tx_name(line + start) && strstr(line + start, ": capture ");
        spf |= codec_tx;
        if (verbose) printf("  %s%s", codec_tx ? "codec TX backend: " : "PCM: ", line);
    }
    fclose(f);
    return true;
}

int probe_alsa(bool verbose) {
    // Discover control devices independently of /proc/asound/cards/pcm,
    // which may not be readable on an enforcing device.
    DIR* dir = opendir("/dev/snd");
    if (!dir) {
        if (verbose) perror("/dev/snd");
        return 2;
    }
    std::vector<unsigned> cards;
    while (const dirent* entry = readdir(dir)) {
        unsigned card;
        int end = 0;
        if (sscanf(entry->d_name, "controlC%u%n", &card, &end) == 1 && end && !entry->d_name[end])
            cards.push_back(card);
    }
    closedir(dir);
    std::sort(cards.begin(), cards.end());
    bool inspected = false;
    for (unsigned card : cards) {
        if (verbose) printf("Card %u\n", card);
        bool spf = false;
        const bool proc_pcm_available = report_alsa_pcm(card, verbose, spf);
        if (verbose && report_alsa_controls(card, proc_pcm_available, spf)) inspected = true;
        if (spf) {
            if (verbose) puts("  SPF/codec backend candidate; modem uplink and injection unverified");
            else fprintf(stderr, "[liminspaced] card=%u SPF/codec backend candidate; diagnostic only (--probe-alsa)\n", card);
        }
    }
    if (verbose && cards.empty()) puts("No ALSA control devices found");
    return inspected ? 0 : 2;
}

// Find a USB-Audio sound card (a USB/USB-C headset or a USB-C->jack DAC adapter) in
// /proc/asound/cards. Returns the index, or -1 if no USB card is present (no headset).
// Re-scanned each idle poll since a headset can be plugged/unplugged at runtime.
int find_usb_card() {
    FILE* f = fopen("/proc/asound/cards", "re");
    if (!f) return -1;
    char line[256];
    int idx = -1, found = -1;
    bool multiple = false;
    while (fgets(line, sizeof(line), f)) {
        int n;
        if (sscanf(line, " %d [", &n) == 1) idx = n;
        // USB-Audio cards advertise "USB-Audio" / "USB Audio" on the description line.
        if (idx >= 0 && (strstr(line, "USB-Audio") || strstr(line, "USB Audio"))) {
            if (found >= 0 && found != idx) multiple = true;
            else found = idx;
        }
    }
    fclose(f);
    return multiple ? -1 : found;
}

unsigned find_usb_rate(int card, int device) {
    if (card < 0 || device < 0) return 0;
    pcm_params* params = pcm_params_get(card, device, PCM_IN);
    if (!params) return 0;
    const unsigned min_rate = pcm_params_get_min(params, PCM_PARAM_RATE);
    const unsigned max_rate = pcm_params_get_max(params, PCM_PARAM_RATE);
    const bool mono = pcm_params_get_min(params, PCM_PARAM_CHANNELS) <= 1 &&
                      pcm_params_get_max(params, PCM_PARAM_CHANNELS) >= 1;
    const bool s16 = pcm_params_format_test(params, PCM_FORMAT_S16_LE) != 0;
    unsigned rate = 0;
    for (const unsigned candidate : {48000u, 44100u, 32000u, 16000u}) {
        if (candidate >= min_rate && candidate <= max_rate) { rate = candidate; break; }
    }
    pcm_params_free(params);
    return mono && s16 ? rate : 0;
}

void resolve_cards() {
    const int card = find_voice_card();
    if (card != g_card || (!g_mixer && card >= 0)) {
        if (g_mixer) { mixer_close(g_mixer); g_mixer = nullptr; }
        g_card = card;
        if (card >= 0) g_mixer = mixer_open(card);
        fprintf(stderr, "[liminspaced] cellular mixer: card=%d %s\n", card, g_mixer ? "ready" : "unavailable");
    }
    g_cap_device = card >= 0 ? find_pcm(card, "MultiMedia1", true) : -1;
    g_inj_device = card >= 0 ? find_pcm(card, "MultiMedia9", false) : -1;
    const bool old_patch = g_patch_present;
    const bool old_cvp = g_cvp_rebuild_present;
    g_patch_present = g_mixer && mixer_get_ctl_by_name(g_mixer, kDecMuteCtl);
    g_cvp_rebuild_present = g_mixer && mixer_get_ctl_by_name(g_mixer, kCvpRebuildCtl);
    if (g_mixer && (old_patch != g_patch_present || old_cvp != g_cvp_rebuild_present)) {
        fprintf(stderr, "[liminspaced] cellular controls: AVCRT Dec Mute=%s AVCRT CVP Rebuild=%s\n",
                g_patch_present ? "present" : "absent", g_cvp_rebuild_present ? "present" : "absent");
    }
    g_usb_card = find_usb_card();
    if (g_usb_card == g_card) g_usb_card = -1;
    g_usb_cap_device = g_usb_card >= 0 ? find_pcm(g_usb_card, nullptr, true) : -1;
    g_usb_rate = g_usb_cap_device >= 0 ? find_usb_rate(g_usb_card, g_usb_cap_device) : 0;
    g_usb_period = g_usb_rate > 0 ? (g_usb_rate * kPeriod + kRate - 1) / kRate : kUsbPeriodMax;
    if (!g_usb_rate) g_usb_cap_device = -1;
}

bool mx_set(const char* name, int value) {
    if (!g_mixer) return false;
    struct mixer_ctl* c = mixer_get_ctl_by_name(g_mixer, name);
    if (!c) { fprintf(stderr, "[liminspaced] ctl not found: %s\n", name); return false; }
    int n = mixer_ctl_get_num_values(c);
    bool ok = n > 0;
    for (int i = 0; i < n; ++i) {
        int rc = mixer_ctl_set_value(c, i, value);
        if (rc != 0) {
            fprintf(stderr, "[liminspaced] mixer write failed: %s[%d]=%d rc=%d\n", name, i, value, rc);
            ok = false;
        }
    }
    return ok;
}

bool mx_enum(const char* name, const char* val) {
    if (!g_mixer) return false;
    struct mixer_ctl* c = mixer_get_ctl_by_name(g_mixer, name);
    if (!c) return false;
    int rc = mixer_ctl_set_enum_by_string(c, val);
    if (rc != 0) fprintf(stderr, "[liminspaced] mixer enum write failed: %s=%s rc=%d\n", name, val, rc);
    return rc == 0;
}

// Returns the first value of a control, or -1 if absent.
int mx_get(const char* name) {
    if (!g_mixer) return -1;
    struct mixer_ctl* c = mixer_get_ctl_by_name(g_mixer, name);
    if (!c) return -1;
    return mixer_ctl_get_value(c, 0);
}

// Current STRING value of an ENUM control (e.g. a mux source). Writes into out (size sz);
// out is "" if the control is absent / not an enum. Used to DISCOVER, not assume, the mic
// source feeding the call's modem decimator (digital DMICx vs analog ADCx via SoundWire).
void mx_get_enum(const char* name, char* out, size_t sz) {
    if (sz) out[0] = '\0';
    if (!g_mixer) return;
    struct mixer_ctl* c = mixer_get_ctl_by_name(g_mixer, name);
    if (!c) return;
    int idx = mixer_ctl_get_value(c, 0);
    const char* s = mixer_ctl_get_enum_string(c, idx);
    if (s) snprintf(out, sz, "%s", s);
}

// Any value of a control non-zero?
bool mx_any_on(const char* name) {
    if (!g_mixer) return false;
    struct mixer_ctl* c = mixer_get_ctl_by_name(g_mixer, name);
    if (!c) return false;
    int n = mixer_ctl_get_num_values(c);
    for (int i = 0; i < n; ++i)
        if (mixer_ctl_get_value(c, i) > 0) return true;
    return false;
}

// ---- adaptive call/session/decimator detection -----------------------------

// Is the device in an ACTIVE call? On WiFi-Calling (VoWiFi) devices the CVD voice
// session (pcm15 / VoiceMMode Tx mixer) stays RUNNING permanently even when idle,
// so the mixer state is NOT a reliable "call up" signal. Audio mode is also no good
// on this device: `mode (internal)` stays NORMAL even during a real call, and
// `Actual mode` can stay stale IN_CALL with no call. The reliable signal is the
// telephony call state: `dumpsys telephony.registry` reports mCallState=2 (OFFHOOK)
// for an active call on a SIM (0=idle, 1=ringing). Cached ~1s (cheap).
bool is_in_call_uncached() {
    // CS (circuit-switched) call: telephony mCallState=2 (OFFHOOK).
    FILE* p = popen("dumpsys telephony.registry 2>/dev/null", "r");
    if (p) {
        char line[512];
        while (fgets(line, sizeof(line), p)) {
            const char* m = strstr(line, "mCallState=");
            if (m && m[11] == '2') { pclose(p); return true; }
        }
        pclose(p);
    }
    // VoLTE/IMS call: mCallState often stays 0; the audio HAL's "Actual mode = MODE_IN_CALL" catches
    // it. A STALE Actual-mode after a call ends is NOT a false-engage risk because detect_mode also
    // requires the voice Tx mixer to be routed (which is Off once the call really ends).
    p = popen("dumpsys audio 2>/dev/null", "r");
    if (p) {
        char line[512];
        while (fgets(line, sizeof(line), p)) {
            if (strstr(line, "Actual mode") && strstr(line, "MODE_IN_CALL")) { pclose(p); return true; }
        }
        pclose(p);
    }
    return false;
}

// Call state is polled by a BACKGROUND thread (dumpsys forks a process and blocks
// ~100ms — doing that in the audio loop between pcm_read/pcm_write underruns the
// stream → choppy audio + engage/disengage flapping). The audio loop only reads
// this atomic, which is instant.
std::atomic<bool> g_in_call{false};

void* call_monitor(void*) {
    while (g_run.load()) {
        g_in_call.store(is_in_call_uncached());
        // poll ~once a second; break the sleep into chunks so we exit promptly
        for (int i = 0; i < 10 && g_run.load(); ++i) sleep_ms(100);
    }
    return nullptr;
}

bool is_in_call() { return g_in_call.load(); }

// A separate invocation of this binary provides a vendor linker search path
// only for AGM. Nord and the AudioFlinger monitor retain their environment.
pid_t start_agm_worker(std::string& generation, int64_t revision) {
    std::vector<char*> env;
    for (char** p = environ; *p; ++p) {
        if (std::string_view(*p).substr(0, 16) != "LD_LIBRARY_PATH=") env.push_back(*p);
    }
    char libs[] = "LD_LIBRARY_PATH=/vendor/lib64:/vendor/lib64/hw:/odm/lib64";
    env.push_back(libs);
    env.push_back(nullptr);
    char path[] = "/proc/self/exe", arg[] = "--internal-cellular-agm";
    auto parent = std::to_string(getpid());
    auto preset = std::to_string(revision);
    char* args[]{path, arg, generation.data(), parent.data(), preset.data(), nullptr};
    posix_spawnattr_t attr;
    if (posix_spawnattr_init(&attr)) return -1;
    // The AGM worker and its dumpsys children must not outlive a stuck worker
    // on daemon shutdown. Do not signal the main daemon's process group.
    const int attr_rc = posix_spawnattr_setflags(&attr, POSIX_SPAWN_SETPGROUP) || posix_spawnattr_setpgroup(&attr, 0);
    pid_t pid = -1;
    if (attr_rc || posix_spawn(&pid, path, nullptr, &attr, args, env.data())) pid = -1;
    posix_spawnattr_destroy(&attr);
    return pid;
}

bool stop_agm_worker(pid_t pid) {
    if (pid <= 0) return true;
    kill(pid, SIGTERM);
    for (int i = 0; i < 60; ++i) {
        int status = 0;
        const auto rc = waitpid(pid, &status, WNOHANG);
        if (rc == pid) {
            using liminspace::agm::WorkerExit;
            if (!WIFEXITED(status)) return false;
            switch (static_cast<WorkerExit>(WEXITSTATUS(status))) {
            case WorkerExit::Stopped: case WorkerExit::Refused: case WorkerExit::MicWait:
            case WorkerExit::Recoverable: case WorkerExit::ColdUplink: case WorkerExit::LeaseLost:
                return true;
            default: return false;
            }
        }
        if (rc < 0 && errno != EINTR) return false;
        sleep_ms(20);
    }
    kill(-pid, SIGKILL);
    // Do not allow another worker if the previous process cannot exit.
    return false;
}

// Active VoiceMMode session: 1, 2, or 0 if no cellular call is up. Requires BOTH
// the voice Tx mixer route AND a real in-call audio mode (VoWiFi-safe).
// ---- no-hardcode codec mic-path discovery ----------------------------------
// The call's modem-uplink mic is NOT always the built-in DMIC on TX_AIF1/TX_CDC_DMA_TX_3.
// CONFIRMED on device: built-in mic = DMIC -> DECn -> TX_AIF1 -> TX_CDC_DMA_TX_3; an ANALOG
// headset (Type-C->3.5mm adapter) = ADC1 -> SWR_MIC -> DEC5 -> TX_AIF2 -> TX_CDC_DMA_TX_4.
// So we DISCOVER the live path each call (which VoiceMMode_Tx source, which AIF, which
// decimator, which mic) and replicate the SAME source on a spare decimator — no hardcoded
// TX_3 / AIF1 / DMIC1. One code path covers built-in + analog-headset (+ anything else codec).

// A decimator's mic source, so we can replicate it on a spare decimator for capture.
struct MicSrc {
    char dec_mux[16] = {0};   // "MSM_DMIC" (digital) or "SWR_MIC" (analog/SoundWire ADC)
    char sub_mux[16] = {0};   // DMICx (digital) or ADCx / SWR_DMICx (analog)
    bool valid = false;
};

// What mic source is decimator d reading right now?
MicSrc discover_mic_source(int d) {
    MicSrc m;
    char dec[20], dmic[20], smic[20], decv[16];
    snprintf(dec,  sizeof(dec),  "TX DEC%d MUX",  d);
    snprintf(dmic, sizeof(dmic), "TX DMIC MUX%d", d);
    snprintf(smic, sizeof(smic), "TX SMIC MUX%d", d);
    mx_get_enum(dec, decv, sizeof(decv));
    if (strcmp(decv, "SWR_MIC") == 0) {
        snprintf(m.dec_mux, sizeof(m.dec_mux), "SWR_MIC");
        mx_get_enum(smic, m.sub_mux, sizeof(m.sub_mux));     // ADCx / SWR_DMICx
    } else if (strcmp(decv, "MSM_DMIC") == 0) {
        snprintf(m.dec_mux, sizeof(m.dec_mux), "MSM_DMIC");
        mx_get_enum(dmic, m.sub_mux, sizeof(m.sub_mux));     // DMICx
    }
    m.valid = m.sub_mux[0] && strcmp(m.sub_mux, "ZERO") != 0;
    return m;
}

// Bitmask of decimators with a REAL (non-ZERO) mic source routed into TX_AIF<aif>_CAP.
int decs_in_aif(int aif) {
    int mask = 0;
    char name[40];
    for (int i = 0; i < 8; ++i) {
        snprintf(name, sizeof(name), "TX_AIF%d_CAP Mixer DEC%d", aif, i);
        if (mx_get(name) > 0 && discover_mic_source(i).valid) mask |= (1 << i);
    }
    return mask;
}

// Which VoiceMMode<n>_Tx codec backend is the modem reading? Sets session (1/2) + the AIF
// that carries the mic. Only the codec pairs understood by this backend are
// supported; never guess the AIF for an unknown or ambiguous uplink.
bool discover_codec_uplink(int& session, int& aif) {
    char name[64];
    bool found = false;
    for (int n = 1; n <= 2; ++n) {
        for (int tx = 0; tx <= 5; ++tx) {
            snprintf(name, sizeof(name), "VoiceMMode%d_Tx Mixer TX_CDC_DMA_TX_%d_MMode%d", n, tx, n);
            if (mx_any_on(name)) {
                if (found || (tx != 3 && tx != 4)) return false;
                found = true;
                session = n;
                if      (tx == 3) aif = 1;
                else if (tx == 4) aif = 2;
            }
        }
    }
    return found;
}

// Decide which clean-replace flow this call supports + the VoiceMMode session (1/2).
//  - USB-card headset on the uplink (VoiceMMode*_Tx <- USB_AUDIO_TX) -> MODE_HEADSET (reroute flow).
//  - Codec mic on the uplink (built-in DMIC *or* analog-headset ADC, DISCOVERED) -> MODE_BUILTIN.
//    Clean-replaced via AVCRT Dec Mute -> needs the LiminSpace kernel patch.
//  - else MODE_NONE (idle).
Mode detect_mode(int& session) {
    session = 0;
    if (!is_in_call() || !g_mixer || g_cap_device < 0 || g_inj_device < 0) return MODE_NONE;
    if (mx_any_on("VoiceMMode2_Tx Mixer USB_AUDIO_TX_MMode2")) { session = 2; return MODE_HEADSET; }
    if (mx_any_on("VoiceMMode1_Tx Mixer USB_AUDIO_TX_MMode1")) { session = 1; return MODE_HEADSET; }
    // Bluetooth (HFP/SCO) headset call: the uplink sources from INT_BT_SCO_TX. Detected like USB but
    // a BT device is NOT a USB sound card, so this is checked before the USB-card guard below and the
    // BT flow (engage_bt) frees + captures the BT mic on the voice card.
    if (mx_any_on("VoiceMMode2_Tx Mixer INT_BT_SCO_TX_MMode2")) { session = 2; return MODE_BT; }
    if (mx_any_on("VoiceMMode1_Tx Mixer INT_BT_SCO_TX_MMode1")) { session = 1; return MODE_BT; }
    // A USB-Audio CARD is present but the uplink isn't on USB yet (AHAL mid-transition / leftover
    // reroute) -> stay idle until the USB uplink appears (don't run the codec flow with a USB headset
    // = the double-voice regression). NOTE: an analog Type-C->jack adapter is NOT a USB card, so it
    // correctly falls through to the codec flow below.
    if (find_usb_card() >= 0) return MODE_NONE;
    int aif = 0;
    if (g_patch_present && discover_codec_uplink(session, aif)) return MODE_BUILTIN;
    return MODE_NONE;
}

pcm_config make_cfg() {
    pcm_config c; memset(&c, 0, sizeof(c));
    c.channels = kChannels; c.rate = kRate;
    c.period_size = kPeriod; c.period_count = kPeriods;
    c.format = PCM_FORMAT_S16_LE;
    c.start_threshold = kPeriod; c.stop_threshold = kPeriod * kPeriods;
    return c;
}

// USB headset mic: 48k mono, 768-frame periods (== 256 @16k after 3:1 decimation).
pcm_config make_usb_cfg() {
    pcm_config c; memset(&c, 0, sizeof(c));
    c.channels = 1; c.rate = g_usb_rate;
    c.period_size = g_usb_period; c.period_count = kPeriods;
    c.format = PCM_FORMAT_S16_LE;
    c.start_threshold = g_usb_period; c.stop_threshold = g_usb_period * kPeriods;
    return c;
}

// ---- engage / disengage ----------------------------------------------------

struct CodecControl {
    explicit CodecControl(const char* name) : CodecControl(g_mixer ? mixer_get_ctl_by_name(g_mixer, name) : nullptr) {}
    explicit CodecControl(mixer_ctl* control) : ctl(control) {}
    codec::Kind kind() const {
        if (ctl) {
            const auto type = mixer_ctl_get_type(ctl);
            if (type == MIXER_CTL_TYPE_BOOL) return codec::Kind::Switch;
            if (type == MIXER_CTL_TYPE_ENUM) return codec::Kind::Enum;
        }
        return codec::Kind::Unsupported;
    }
    unsigned count() const { return ctl ? mixer_ctl_get_num_values(ctl) : 0; }
    unsigned enums() const { return ctl ? mixer_ctl_get_num_enums(ctl) : 0; }
    const char* enum_name(unsigned index) const { return mixer_ctl_get_enum_string(ctl, index); }
    int get(unsigned index) const { return ctl ? mixer_ctl_get_value(ctl, index) : -1; }
    bool set(unsigned index, int value) const {
        return ctl && mixer_ctl_set_value(ctl, index, value) == 0;
    }
    mixer_ctl* ctl;
};

// Do not mistake a connected DEC with a ZERO mic source for a free AIF.
// Include every AIF in the spare's occupancy check, not just the two we use.
codec::DecActivity dec_activity(int cap_aif) {
    codec::DecActivity activity;
    for (unsigned i = 0; i < mixer_get_num_ctls(g_mixer); ++i) {
        mixer_ctl* ctl = mixer_get_ctl(g_mixer, i);
        activity.inspect(mixer_ctl_get_name(ctl), cap_aif, CodecControl(ctl));
    }
    return activity;
}

struct Session {
    int   mode       = MODE_NONE;
    int   session    = 0;          // VoiceMMode 1 or 2
    int   modem_mask = 0;          // DECs the AHAL shows in the modem leg (discovered AIF)
    int   mute_mask  = 0;          // DECs we actually mute
    int   modem_aif  = 1;          // AIF carrying the modem mic (1=TX_3, 2=TX_4) — DISCOVERED
    codec::SpareDec spare;
    MicSrc mic;                    // the modem mic source we replicate on the spare (DMIC/ADC)
    char  inj_mixer[48] = {0};     // Incall_Music[_2] Audio Mixer MultiMedia9
    char  cap_from[48]  = {0};     // MultiMedia1 Mixer TX_CDC_DMA_TX_<cap> = our capture FE source
    struct pcm* cap = nullptr;     // built-in: spare-DEC capture through the discovered capture PCM
    struct pcm* inj = nullptr;     // incall_music injection through the discovered playback PCM
    // ---- headset mode only ----
    struct pcm* usb_cap   = nullptr;   // the freed USB headset mic (pcm <usb>,0, 48k mono)
    struct pcm* be_keeper = nullptr;   // keeps the placeholder codec chain powered
    char  vtx_usb[44] = {0};           // VoiceMMode<n>_Tx Mixer USB_AUDIO_TX_MMode<n>
    char  vtx_bt[48] = {0};            // VoiceMMode<n>_Tx Mixer INT_BT_SCO_TX_MMode<n> (BT mode)
    char  vtx_bolero[48] = {0};        // VoiceMMode<n>_Tx Mixer TX_CDC_DMA_TX_3_MMode<n>
    int usb_card = -1;
    int saved_tx3 = -1;
    int saved_tx4 = -1;
    bool route_touched = false;
    bool uplink_touched = false;
    bool inject_touched = false;
    bool mute_touched = false;
    bool  engaged = false;
    std::vector<codec::Edit> codec_edits;
};

const char* kCapFromTx4 = "MultiMedia1 Mixer TX_CDC_DMA_TX_4";
const char* kCapFromTx3 = "MultiMedia1 Mixer TX_CDC_DMA_TX_3";
bool g_mute_clear_pending = false;
bool g_codec_rollback_failed = false;

bool codec_write(Session& s, const CodecControl& ctl, const char* name, int value, bool spare = false) {
    if (codec::write(ctl, s.codec_edits, name, value, spare)) return true;
    fprintf(stderr, "[liminspaced] gsm mixer: rejected '%s' (%u values)\n", name, ctl.count());
    return false;
}

bool codec_switch(Session& s, const char* name, bool spare = false) {
    CodecControl ctl(name);
    return ctl.kind() == codec::Kind::Switch && codec_write(s, ctl, name, 1, spare);
}

bool codec_enum(Session& s, const char* name, const char* value) {
    CodecControl ctl(name);
    const int index = codec::enum_value(ctl, value);
    if (index < 0) {
        fprintf(stderr, "[liminspaced] gsm mixer: '%s' cannot select '%s'\n", name, value);
        return false;
    }
    return codec_write(s, ctl, name, index, true);
}

bool codec_route_matches(const Session& s) {
    if (s.codec_edits.empty() || !codec::off(CodecControl(s.spare.modem_switch))) return false;
    const char* other_dma = s.modem_aif == 1 ? kCapFromTx3 : kCapFromTx4;
    if (!codec::off(CodecControl(other_dma)) ||
        decs_in_aif(s.modem_aif == 1 ? 2 : 1) != (1 << s.spare.index)) return false;
    for (const auto& edit : s.codec_edits) {
        if (!codec::matches(CodecControl(edit.name.c_str()), edit)) return false;
    }
    return true;
}

void rollback_codec(Session& s) {
    // If HAL has changed the spare's source or routed it into another AIF, do not
    // put our old mux state back over the new route. These are value checks, not ALSA locks.
    MicSrc live = discover_mic_source(s.spare.index);
    const bool attached = !codec::off(CodecControl(s.spare.capture_switch));
    const auto activity = dec_activity(s.modem_aif == 1 ? 2 : 1);
    const bool reused = (activity.elsewhere & (1u << s.spare.index)) ||
        !codec::off(CodecControl(s.spare.modem_switch)) || (attached && (!live.valid ||
        strcmp(live.dec_mux, s.mic.dec_mux) || strcmp(live.sub_mux, s.mic.sub_mux)));
    int session = 0, aif = 0;
    const bool sole_uplink = attached && is_in_call() && discover_codec_uplink(session, aif) &&
        aif != s.modem_aif && decs_in_aif(aif) == (1 << s.spare.index);
    for (auto it = s.codec_edits.rbegin(); it != s.codec_edits.rend(); ++it) {
        if (it->before == it->written) continue;
        const char* name = it->name.c_str();
        if (it->spare && (reused || sole_uplink)) {
            g_codec_rollback_failed = true;
            fprintf(stderr, "[liminspaced] gsm rollback: spare ownership ambiguous for '%s'[%u]; leaving it to HAL\n",
                    name, it->index);
            continue;
        }
        const auto restored = codec::restore(CodecControl(name), *it);
        if (restored == codec::Restore::Failed) {
            g_codec_rollback_failed = true;
            fprintf(stderr, "[liminspaced] gsm rollback: cannot restore '%s'[%u]; cellular processing suspended\n",
                    name, it->index);
            if (it->spare) break;  // Don't change a source if its edge couldn't be detached.
        } else if (restored == codec::Restore::Restored) {
            fprintf(stderr, "[liminspaced] gsm rollback: restored '%s'[%u]\n", name, it->index);
        }
    }
}

bool set_session_mute(Session& s, int mask) {
    // A failed multi-value write may still have changed part of the control.
    s.mute_touched = true;
    bool ok = mx_set(kDecMuteCtl, mask);
    int cached = mx_get(kDecMuteCtl);
    fprintf(stderr, "[liminspaced] gsm mute: mode=%d session=%d requested=0x%x cached=%d write=%s\n",
            s.mode, s.session, mask, cached, ok ? "ok" : "failed");
    return ok && cached == mask;
}

bool prime_inject(Session& s) {
    // Check that the inject PCM accepts a period before committing codec mute.
    int16_t silence[kPeriod * kChannels] = {};
    if (pcm_write(s.inj, silence, sizeof(silence)) == 0) return true;
    fprintf(stderr, "[liminspaced] gsm inject prime failed: mode=%d session=%d: %s\n",
            s.mode, s.session, pcm_get_error(s.inj));
    return false;
}

bool enable_inject(Session& s) {
    s.inject_touched = true;
    return mx_set(s.inj_mixer, 1);
}

void save_capture_route(Session& s) {
    s.saved_tx3 = mx_get(kCapFromTx3);
    s.saved_tx4 = mx_get(kCapFromTx4);
    s.route_touched = true;
}

// Do not overwrite a concurrent HAL update that changed a mixer away from our value.
void restore_capture_ctl(const char* name, int saved, int ours) {
    if (saved >= 0 && saved != ours && mx_get(name) == ours) mx_set(name, saved);
}

// Read-only preflight. HAL can release a capture resource without changing the
// modem route, so a preflight failure must not reject that route for the call.
const char* prepare_codec(Session& s, int session, int expected_aif, int expected_mask,
                          const MicSrc& expected_mic) {
    s.mode = MODE_BUILTIN;
    s.session = session;

    // DISCOVER the modem's uplink AIF (1=TX_CDC_DMA_TX_3, 2=TX_4) for this session.
    int dsess = session, aif = 1;
    if (!discover_codec_uplink(dsess, aif) || dsess != session || aif != expected_aif) return "uplink changed";
    s.modem_aif  = aif;
    s.modem_mask = decs_in_aif(aif);                        // the real-source decs feeding the modem
    if (!s.modem_mask || s.modem_mask != expected_mask) return "modem DEC mask changed";
    // ALSO defensively mute DEC0. After a headset flow (which uses DEC0 as its bolero placeholder)
    // and a swap (type-c→...→codec), the codec DMA / CVP can stay LATCHED feeding the modem's TX
    // port from DEC0 even though TX_AIF only shows the new modem dec → the real voice leaks = the
    // swap ADDITIVE. DEC0 is unused on a fresh codec call → muting it is harmless (proven), and the
    // spare picker avoids the mute set. (This restores the pre-discovery-rewrite belt-and-suspenders
    // that was wrongly dropped — it was for exactly this headset→codec latch, not morph-specific.)
    s.mute_mask  = s.modem_mask | (1 << 0);

    // The modem's PRIMARY decimator + its mic source (DMICx digital / ADCx analog) — to replicate.
    int primary = __builtin_ctz((unsigned)s.modem_mask);
    s.mic = discover_mic_source(primary);
    if (!s.mic.valid || strcmp(s.mic.dec_mux, expected_mic.dec_mux) ||
        strcmp(s.mic.sub_mux, expected_mic.sub_mux)) return "modem mic source changed or unreadable";
    // Multiple digital mics are normal for the handset. A mixed digital/analog
    // route is not a proven tap source: do not pick the lowest DEC by accident.
    for (unsigned bits = static_cast<unsigned>(s.modem_mask); bits; bits &= bits - 1) {
        MicSrc other = discover_mic_source(__builtin_ctz(bits));
        if (!other.valid || strcmp(other.dec_mux, s.mic.dec_mux) ||
            (!strcmp(s.mic.dec_mux, "SWR_MIC") && strcmp(other.sub_mux, s.mic.sub_mux))) {
            return "mixed or unreadable modem mic sources";
        }
    }

    // Capture via the OTHER AIF/DMA (the modem holds one of the two codec capture pairs; we use
    // the free one: modem on AIF1/TX_3 -> we capture AIF2/TX_4, and vice-versa).
    int cap_aif = (aif == 1) ? 2 : 1;
    const char* cap_dma = (cap_aif == 1) ? kCapFromTx3 : kCapFromTx4;
    const char* off_dma = (cap_aif == 1) ? kCapFromTx4 : kCapFromTx3;
    snprintf(s.inj_mixer, sizeof(s.inj_mixer),
             session == 1 ? "Incall_Music Audio Mixer MultiMedia9"
                          : "Incall_Music_2 Audio Mixer MultiMedia9");
    snprintf(s.cap_from,       sizeof(s.cap_from),       "%s", cap_dma);
    const auto activity = dec_activity(cap_aif);
    if (activity.capture) return "capture AIF busy or unreadable";
    // Return the exact control that prevented the tap; do not claim it from HAL.
    for (const char* name : {off_dma, cap_dma, static_cast<const char*>(s.inj_mixer)}) {
        if (!codec::off(CodecControl(name))) return name;
    }
    s.spare = codec::pick_spare_dec(s.mute_mask | activity.elsewhere, aif, cap_aif,
                                  s.mic.dec_mux, s.mic.sub_mux,
                                  [](const char* name) { return CodecControl(name); });
    return s.spare.index < 0 ? "no usable spare decimator" : nullptr;
}

// Only called after preflight. Keep journaled writes and verify the route again
// after opening both PCMs, before committing mute.
bool engage_codec(Session& s) {
    const int session = s.session;
    const int aif = s.modem_aif;
    const int cap_aif = (aif == 1) ? 2 : 1;
    const int primary = __builtin_ctz((unsigned)s.modem_mask);
    fprintf(stderr, "[liminspaced] engage: session=%d modem_aif=%d modem_mask=0x%x mic=%s/%s spare_dec=%d cap_aif=%d inject='%s'\n",
            session, aif, s.modem_mask, s.mic.dec_mux, s.mic.sub_mux, s.spare.index, cap_aif, s.inj_mixer);

    // 1) spare UNMUTED capture: DEC<spare> reads the SAME mic as the modem (replicated source),
    //    routed to the free AIF/DMA and discovered capture PCM. It must feed ONLY our capture leg, NEVER
    //    the modem leg (else the real voice leaks to the modem AND we pitch it = ADDITIVE).
    if (!codec_enum(s, s.spare.dec_mux, s.mic.dec_mux) || !codec_enum(s, s.spare.source_mux, s.mic.sub_mux) ||
        !codec_switch(s, s.spare.capture_switch, true) || !codec_switch(s, s.cap_from)) return false;

    pcm_config ccfg = make_cfg(), icfg = make_cfg();
    s.cap = pcm_open(g_card, g_cap_device, PCM_IN, &ccfg);
    if (!s.cap || !pcm_is_ready(s.cap)) {
        fprintf(stderr, "[liminspaced] gsm capture open failed: %s\n", s.cap ? pcm_get_error(s.cap) : "null");
        return false;
    }
    int16_t first[kPeriod * kChannels];
    if (pcm_read(s.cap, first, sizeof(first)) != 0) {
        fprintf(stderr, "[liminspaced] gsm capture prime failed: session=%d: %s\n",
                session, pcm_get_error(s.cap));
        return false;
    }
    if (!codec_switch(s, s.inj_mixer)) return false;
    s.inj = pcm_open(g_card, g_inj_device, PCM_OUT, &icfg);
    if (!s.inj || !pcm_is_ready(s.inj)) {
        fprintf(stderr, "[liminspaced] gsm inject open failed: %s\n", s.inj ? pcm_get_error(s.inj) : "null");
        return false;
    }
    if (!prime_inject(s)) return false;
    const auto activity = dec_activity(cap_aif);
    const unsigned spare_bit = 1u << s.spare.index;
    int live_session = 0, live_aif = 0;
    if (!g_run.load() || !is_in_call() || find_usb_card() >= 0 ||
        !discover_codec_uplink(live_session, live_aif) || live_session != session ||
        live_aif != aif || decs_in_aif(aif) != s.modem_mask || activity.capture != spare_bit ||
        (activity.elsewhere & spare_bit) || !codec_route_matches(s)) {
        fprintf(stderr, "[liminspaced] gsm codec route changed during prime — abort before mute\n");
        return false;
    }
    MicSrc live_mic = discover_mic_source(primary);
    if (!live_mic.valid || strcmp(live_mic.dec_mux, s.mic.dec_mux) ||
        strcmp(live_mic.sub_mux, s.mic.sub_mux)) return false;
    if (!set_session_mute(s, s.mute_mask)) return false;
    s.engaged = true;
    return true;
}

// Decimate 48k mono -> 16k mono (3:1) by averaging each group of 3 (cheap anti-alias).
// in: kUsbPeriod (768) samples; out: kPeriod (256) samples.
void resample_usb_period(const int16_t* in, int16_t* out, size_t out_frames) {
    const size_t in_frames = g_usb_period;
    if (in_frames == 0 || out_frames == 0) return;
    for (size_t i = 0; i < out_frames; ++i) {
        const double pos = static_cast<double>(i) * (in_frames - 1) /
            (out_frames > 1 ? out_frames - 1 : 1);
        const size_t left = static_cast<size_t>(pos);
        const size_t right = left + 1 < in_frames ? left + 1 : left;
        const double fraction = pos - static_cast<double>(left);
        out[i] = static_cast<int16_t>(in[left] + (in[right] - in[left]) * fraction);
    }
}

// ───── HEADSET clean-replace (USB/USB-C-adapter headset, NO kernel patch required) ─────
// Reroute the call uplink USB→bolero (so the modem reads the built-in mic), silence the bolero
// placeholder (DMIC0 silent line; + AVCRT Dec Mute if the patch is present), which FREES the USB
// headset mic; capture the freed headset mic, pitch, and inject via incall_music. The user talks
// into the HEADSET, the far end hears ONLY the pitched headset voice. All stock mechanisms.
bool engage_headset(Session& s, int session) {
    if (g_usb_card < 0 || g_usb_cap_device < 0) return false;
    s.mode = MODE_HEADSET;
    s.session = session;
    s.usb_card = g_usb_card;

    snprintf(s.inj_mixer, sizeof(s.inj_mixer),
             session == 1 ? "Incall_Music Audio Mixer MultiMedia9"
                          : "Incall_Music_2 Audio Mixer MultiMedia9");
    snprintf(s.vtx_usb, sizeof(s.vtx_usb),
             "VoiceMMode%d_Tx Mixer USB_AUDIO_TX_MMode%d", session, session);
    snprintf(s.vtx_bolero, sizeof(s.vtx_bolero),
             "VoiceMMode%d_Tx Mixer TX_CDC_DMA_TX_3_MMode%d", session, session);

    fprintf(stderr, "[liminspaced] engage_headset: session=%d usb_card=%d inject='%s'\n",
            session, g_usb_card, s.inj_mixer);

    // 1) bolero PLACEHOLDER mic: DEC0 ← DMIC0 (silent line) → TX_AIF1 → TX_CDC_DMA_TX_3.
    save_capture_route(s);
    if (!mx_enum("TX DMIC MUX0", "DMIC0") || !mx_enum("TX DEC0 MUX", "MSM_DMIC") ||
        !mx_set("TX_AIF1_CAP Mixer DEC0", 1) || !mx_set(kCapFromTx3, 1)) return false;

    // 2) BE-keeper: open a capture on TX_CDC_DMA_TX_3 to power the codec chain AND make the BE
    //    'active' so the voice-Tx reroute fires voc_set_device_config. Read one period to start it.
    pcm_config bcfg = make_cfg();
    s.be_keeper = pcm_open(g_card, g_cap_device, PCM_IN, &bcfg);
    if (!s.be_keeper || !pcm_is_ready(s.be_keeper)) {
        fprintf(stderr, "[liminspaced] engage_headset: BE-keeper open failed: %s\n",
                s.be_keeper ? pcm_get_error(s.be_keeper) : "null");
        return false;
    }
    {
        int16_t tmp[kPeriod];
        if (pcm_read(s.be_keeper, tmp, sizeof(tmp)) != 0) return false;
    }

    // 3) reroute (ORDER CRITICAL): USB OFF first (voc_disable_device), bolero ON last
    //    (voc_set_device_config(bolero)+voc_enable_device) → modem reads the silent bolero mic.
    if (!is_in_call() || find_usb_card() != s.usb_card || !mx_any_on(s.vtx_usb)) return false;
    s.uplink_touched = true;
    if (!mx_set(s.vtx_usb, 0) || !mx_set(s.vtx_bolero, 1)) return false;
    // On a patched kernel, hard-mute ALL codec decimators (0xFF). In headset mode the modem must hear
    // ONLY our incall_music inject — the real voice comes from the type-c mic (captured via usb_cap),
    // so NO codec decimator should reach the uplink. Muting only DEC0 (the placeholder) left a leak on
    // a SWAP (analog→type-c): the transient bottom-mic moment latches the CVP/DMA onto DMIC1's dec, and
    // the visible routing (modem←DEC0 muted) looked clean yet the latched dec leaked = additive. Muting
    // all decs (they stay CLOCKED-but-silent) kills any latched dec; harmless on a fresh call (the
    // placeholder DEC0 is muted either way, the rest are unused). type-c capture is unaffected (it's the
    // USB card, not a codec dec).

    // 4) the USB headset mic is now FREE — open + PRIME it (card<usb>,0, 48k mono). The reroute
    //    releases the mic from the call's ADSP offload ASYNCHRONOUSLY, so the first start can EPIPE
    //    ("cannot start channel: Broken pipe") when the headset was plugged MID-CALL (the endpoint
    //    isn't ready yet). Retry open+start a few times before giving up — do NOT misread a startup
    //    race as "headset gone" (that fell back to built-in → the phone's bottom mic leaked = additive).
    //    A headset plugged BEFORE the call usually starts on the first try.
    pcm_config ucfg = make_usb_cfg();
    bool usb_started = false;
    for (int attempt = 0; attempt < 12 && g_run.load(); ++attempt) {
        sleep_ms(120);                              // let the ADSP release the USB capture endpoint
        if (find_usb_card() != s.usb_card) {
            fprintf(stderr, "[liminspaced] engage_headset: headset vanished during usb_cap prime\n");
            return false;
        }
        if (!s.usb_cap) s.usb_cap = pcm_open(s.usb_card, g_usb_cap_device, PCM_IN, &ucfg);
        if (!s.usb_cap || !pcm_is_ready(s.usb_cap)) {
            if (s.usb_cap) { pcm_close(s.usb_cap); s.usb_cap = nullptr; }
            continue;
        }
        std::vector<int16_t> tmp(g_usb_period);
        if (pcm_read(s.usb_cap, tmp.data(), tmp.size() * sizeof(int16_t)) == 0) { usb_started = true; break; }
        // start failed (EPIPE) — close + reopen for a clean retry next attempt
        pcm_close(s.usb_cap); s.usb_cap = nullptr;
    }
    if (!usb_started) {
        fprintf(stderr, "[liminspaced] engage_headset: usb_cap failed to start after retries (headset present) — bail\n");
        return false;
    }
    fprintf(stderr, "[liminspaced] engage_headset: usb_cap started\n");

    // 5) inject path.
    if (!enable_inject(s)) return false;
    pcm_config icfg = make_cfg();
    s.inj = pcm_open(g_card, g_inj_device, PCM_OUT, &icfg);
    if (!s.inj || !pcm_is_ready(s.inj)) {
        fprintf(stderr, "[liminspaced] engage_headset: inj open failed: %s\n",
                s.inj ? pcm_get_error(s.inj) : "null");
        return false;
    }

    if (!prime_inject(s) || !g_run.load() || !is_in_call() || find_usb_card() != s.usb_card ||
        mx_get(s.vtx_usb) != 0 || !mx_any_on(s.vtx_bolero)) return false;
    if (g_patch_present && !set_session_mute(s, 0xFF)) return false;
    s.engaged = true;
    return true;
}

// ───── BLUETOOTH (HFP/SCO) clean-replace — mirrors the USB headset flow ─────
// A BT-routed GSM call sources its uplink from INT_BT_SCO_TX (the BT chip <-> ADSP SCO bridge, the
// BT analogue of USB_AUDIO_TX). Same idea as engage_headset: reroute the uplink INT_BT_SCO_TX->bolero
// (the modem reads the silent bolero placeholder), which should FREE the BT SCO mic; capture the freed
// BT mic via MM1 <- INTERNAL_BT_SCO_TX, pitch (liminspace::Engine), inject via incall_music. The BT mic is on
// the voice card (not a separate USB card), so MM1 is reused SEQUENTIALLY: first as the BE-keeper to fire
// the reroute, then re-pointed to the BT mic.
//
// ⚠️ LIVE-VALIDATION PATH — needs a real BT (HFP) GSM call to confirm two unknowns the USB flow did NOT
// have: (1) whether the SCO link SURVIVES the uplink reroute off it (the BT stack owns the HFP link and
// may tear the SCO mic down), and (2) whether INTERNAL_BT_SCO_TX is AP-capturable once the call is off it
// (the same ADSP-bridge concurrency question USB had). engage_bt logs each step and BAILS SAFELY (returns
// false -> the daemon idles for this BT call, the call itself is unaffected) if the capture can't start.
bool engage_bt(Session& s, int session) {
    s.mode = MODE_BT;
    s.session = session;

    snprintf(s.inj_mixer, sizeof(s.inj_mixer),
             session == 1 ? "Incall_Music Audio Mixer MultiMedia9"
                          : "Incall_Music_2 Audio Mixer MultiMedia9");
    snprintf(s.vtx_bt, sizeof(s.vtx_bt),
             "VoiceMMode%d_Tx Mixer INT_BT_SCO_TX_MMode%d", session, session);
    snprintf(s.vtx_bolero, sizeof(s.vtx_bolero),
             "VoiceMMode%d_Tx Mixer TX_CDC_DMA_TX_3_MMode%d", session, session);

    fprintf(stderr, "[liminspaced] engage_bt: session=%d inject='%s' (BT GSM — live-validation path)\n",
            session, s.inj_mixer);

    save_capture_route(s);

    // 1) bolero PLACEHOLDER mic: DEC0 <- DMIC0 (clocked-but-silent line) -> TX_AIF1 -> TX_CDC_DMA_TX_3.
    if (!mx_enum("TX DMIC MUX0", "DMIC0") || !mx_enum("TX DEC0 MUX", "MSM_DMIC") ||
        !mx_set("TX_AIF1_CAP Mixer DEC0", 1) || !mx_set(kCapFromTx3, 1)) return false;

    // 2) BE-keeper on MM1 -> makes the bolero BE active so the voice-Tx reroute fires voc_set_device_config.
    pcm_config bcfg = make_cfg();
    s.be_keeper = pcm_open(g_card, g_cap_device, PCM_IN, &bcfg);
    if (!s.be_keeper || !pcm_is_ready(s.be_keeper)) {
        fprintf(stderr, "[liminspaced] engage_bt: BE-keeper open failed: %s\n",
                s.be_keeper ? pcm_get_error(s.be_keeper) : "null");
        return false;
    }
    { int16_t tmp[kPeriod]; pcm_read(s.be_keeper, tmp, sizeof(tmp)); }

    // 3) reroute (ORDER CRITICAL): BT off first (voc_disable_device), bolero on last
    //    (voc_set_device_config(bolero)+voc_enable_device) -> modem reads the silent bolero placeholder.
    if (!is_in_call() || !mx_any_on(s.vtx_bt)) return false;
    s.uplink_touched = true;
    if (!mx_set(s.vtx_bt, 0) || !mx_set(s.vtx_bolero, 1)) return false;

    // 4) close the BE-keeper (the CVP/modem now holds the bolero BE) and RE-POINT MM1 to capture the
    //    freed BT SCO mic (16k mono; the FE SRCs from the 8k/16k SCO BE). Retry the start — the SCO
    //    endpoint may need a moment to free after the reroute.
    pcm_close(s.be_keeper); s.be_keeper = nullptr;
    mx_set("MultiMedia1 Mixer TX_CDC_DMA_TX_3", 0);
    mx_set("MultiMedia1 Mixer INTERNAL_BT_SCO_TX", 1);
    pcm_config ccfg = make_cfg();
    bool started = false;
    for (int attempt = 0; attempt < 12 && g_run.load(); ++attempt) {
        sleep_ms(120);
        if (!mx_any_on(s.vtx_bolero)) {              // reroute didn't hold / call moved -> bail
            fprintf(stderr, "[liminspaced] engage_bt: bolero reroute didn't hold — bail\n");
            return false;
        }
        if (!s.cap) s.cap = pcm_open(g_card, g_cap_device, PCM_IN, &ccfg);
        if (!s.cap || !pcm_is_ready(s.cap)) {
            if (s.cap) { pcm_close(s.cap); s.cap = nullptr; }
            continue;
        }
        int16_t tmp[kPeriod];
        if (pcm_read(s.cap, tmp, sizeof(tmp)) == 0) { started = true; break; }
        pcm_close(s.cap); s.cap = nullptr;           // start failed (EPIPE) — clean retry
    }
    if (!started) {
        fprintf(stderr, "[liminspaced] engage_bt: BT mic capture failed to start — INTERNAL_BT_SCO_TX not "
                        "AP-capturable after reroute (likely needs kernel/AHAL work) — bail\n");
        return false;
    }
    fprintf(stderr, "[liminspaced] engage_bt: BT mic capture started (MM1 <- INTERNAL_BT_SCO_TX)\n");

    // 5) inject path on.
    if (!enable_inject(s)) return false;
    pcm_config icfg = make_cfg();
    s.inj = pcm_open(g_card, g_inj_device, PCM_OUT, &icfg);
    if (!s.inj || !pcm_is_ready(s.inj)) {
        fprintf(stderr, "[liminspaced] engage_bt: inj open failed: %s\n",
                s.inj ? pcm_get_error(s.inj) : "null");
        return false;
    }

    if (!prime_inject(s) || !g_run.load() || !is_in_call() ||
        mx_get(s.vtx_bt) != 0 || !mx_any_on(s.vtx_bolero)) return false;
    if (g_patch_present && !set_session_mute(s, 0xFF)) return false;
    s.engaged = true;
    return true;
}

void disengage(Session& s, bool headset_gone = false) {
    if (!s.route_touched && s.codec_edits.empty() && !s.engaged && !s.cap && !s.inj && !s.usb_cap && !s.be_keeper) {
        s = Session{};
        return;
    }
    if (s.mute_touched) g_mute_clear_pending = !set_session_mute(s, 0);

    if (s.mode == MODE_BT) {
        // Bluetooth teardown — mirror of the headset path. 'headset_gone' here = BT route/device gone.
        fprintf(stderr, "[liminspaced] disengage_bt: teardown (gone=%d)\n", (int)headset_gone);
        bool call_up = is_in_call();
        if (s.cap) { pcm_close(s.cap); s.cap = nullptr; }
        if (s.uplink_touched) mx_set(s.vtx_bolero, 0);
        // restore the BT uplink only if the call is CONTINUING + BT is still the route (engine toggled
        // off mid-call). On a call-end / BT gone, leave voice Tx for the AHAL (don't strand a dead route).
        if (call_up && !headset_gone && s.uplink_touched) mx_set(s.vtx_bt, 1);
        if (s.inj) { pcm_close(s.inj); s.inj = nullptr; }
        if (s.be_keeper) { pcm_close(s.be_keeper); s.be_keeper = nullptr; }
        if (s.inject_touched) mx_set(s.inj_mixer, 0);
        mx_set("MultiMedia1 Mixer INTERNAL_BT_SCO_TX", 0);   // drop our BT-mic capture tap
        mx_set("TX_AIF1_CAP Mixer DEC0", 0);                 // tear down the silent placeholder DEC
        mx_enum("TX DMIC MUX0", "ZERO");
        restore_capture_ctl(kCapFromTx3, s.saved_tx3, s.uplink_touched ? 0 : 1);
        Session fresh; s = fresh;
        return;
    }

    if (s.mode == MODE_HEADSET) {
        fprintf(stderr, "[liminspaced] disengage_headset: teardown (headset_gone=%d)\n", (int)headset_gone);
        // Voice-Tx restore is CONDITIONAL on the disengage REASON (NOT find_usb_card — that races the
        // async USB de-registration on unplug and wrongly reports "present"):
        //  - headset_gone (unplug / capture broke): the AHAL is moving the call to the built-in mic.
        //    Do NOT touch the voice Tx (forcing USB-on to a dead card confuses the CVP → additive leak).
        //  - else (call-end / engine-off, headset still there): restore the USB uplink so the call
        //    returns to the headset mic (bolero OFF, USB ON last).
        // Voice Tx is the AHAL's to own. We ALWAYS drop our bolero reroute. We only RESTORE the USB
        // uplink when the call is CONTINUING (engine toggled OFF mid-call) and the headset is still
        // present — so it keeps working with the headset mic. On a CALL-END we set NOTHING (let the
        // AHAL clear voice Tx for the ended call): setting USB here left a DEAD USB route that broke the
        // NEXT call once the headset was unplugged (the user's silence). NEVER restore USB when the
        // headset is gone (dead card).
        bool call_up = is_in_call();
        // Release our USB capture before handing the endpoint back to the HAL.
        if (s.usb_cap)   { pcm_close(s.usb_cap);   s.usb_cap = nullptr; }
        if (s.uplink_touched) mx_set(s.vtx_bolero, 0);
        if (call_up && !headset_gone && s.uplink_touched && find_usb_card() == s.usb_card)
            mx_set(s.vtx_usb, 1);
        if (s.inj)       { pcm_close(s.inj);       s.inj = nullptr; }
        if (s.be_keeper) { pcm_close(s.be_keeper); s.be_keeper = nullptr; }
        if (s.inject_touched) mx_set(s.inj_mixer, 0);
        // The HAL may already own DEC0 on the replacement route. Only remove our DMIC0 placeholder.
        char source[16];
        mx_get_enum("TX DMIC MUX0", source, sizeof(source));
        if (strcmp(source, "DMIC0") == 0) {
            mx_set("TX_AIF1_CAP Mixer DEC0", 0);
            mx_enum("TX DMIC MUX0", "ZERO");
        }
        // On unplug the HAL may already have reused the capture leg for the new route.
        if (!headset_gone) restore_capture_ctl(kCapFromTx3, s.saved_tx3, 1);
        Session fresh; s = fresh;
        return;
    }

    // built-in (bolero) mode
    fprintf(stderr, "[liminspaced] disengage: unmute + restore\n");
    if (s.inj) { pcm_close(s.inj); s.inj = nullptr; }
    if (s.cap) { pcm_close(s.cap); s.cap = nullptr; }
    if (!s.codec_edits.empty()) rollback_codec(s);
    Session fresh;
    s = fresh;
}

bool engine_enabled(ConfigStore& cfg, DspConfig& out) {
    out = cfg.snapshot();
    return out.enabled;
}

// Compare the observed mic path with the last engaged route.
// The old recovery path distinguished a mixer route change (the AHAL re-routed
// the call to a new mic → full rebuild) vs a TRANSIENT blip (same route → just retry). NO hardcode:
// compares the live discovered path to the engaged Session. This is what lets a capture I/O error
// distinguish "headset plugged/unplugged" (→ hammer) from a startup/xrun blip (→ retry, no needless
// audioserver restart / call-start glitch).
//   ACC_SAME    = same accessory + same modem mic decimators
//   ACC_CHANGED = USB plugged/unplugged, OR the codec modem AIF / decimators moved (analog jack
//                 plug/unplug, built-in<->analog)
//   ACC_UNKNOWN = codec uplink momentarily unreadable (mid-transition) — caller decides
enum AccCheck { ACC_SAME, ACC_CHANGED, ACC_UNKNOWN };
AccCheck check_accessory(const Session& s) {
    int usb_now = find_usb_card();
    if (s.mode == MODE_HEADSET) return usb_now == s.usb_card ? ACC_SAME : ACC_CHANGED;
    if (usb_now >= 0 && s.mode == MODE_BUILTIN) return ACC_CHANGED;
    if (s.mode == MODE_BUILTIN) {
        int ds = 0, na = 0;
        if (!discover_codec_uplink(ds, na)) return ACC_UNKNOWN;    // uplink gone for a moment
        if (ds != s.session || na != s.modem_aif) return ACC_CHANGED;
        int dmask = decs_in_aif(na);
        if (!dmask) return ACC_UNKNOWN;
        if (dmask != s.modem_mask) return ACC_CHANGED;
        MicSrc mic = discover_mic_source(__builtin_ctz((unsigned)dmask));
        if (!mic.valid) return ACC_UNKNOWN;
        if (strcmp(mic.dec_mux, s.mic.dec_mux) || strcmp(mic.sub_mux, s.mic.sub_mux)) return ACC_CHANGED;
        if (!codec_route_matches(s)) return ACC_CHANGED;
    }
    return ACC_SAME;
}

struct RouteSample {
    Mode mode = MODE_NONE;
    int session = 0;
    int aif = 0;
    int mask = 0;
    int usb = -1;
    MicSrc mic;

    bool operator==(const RouteSample& r) const {
        return mode == r.mode && session == r.session && aif == r.aif && mask == r.mask &&
               usb == r.usb && !strcmp(mic.dec_mux, r.mic.dec_mux) && !strcmp(mic.sub_mux, r.mic.sub_mux);
    }
};

RouteSample sample_route() {
    RouteSample r;
    r.mode = detect_mode(r.session);
    if (r.mode == MODE_HEADSET) {
        r.usb = g_usb_card;
        if (r.usb < 0) return {};
    } else if (r.mode == MODE_BUILTIN) {
        int session = 0;
        if (!discover_codec_uplink(session, r.aif) || session != r.session) return {};
        r.mask = decs_in_aif(r.aif);
        if (!r.mask) return {};
        r.mic = discover_mic_source(__builtin_ctz((unsigned)r.mask));
        if (!r.mic.valid) return {};
    }
    return r;
}

}  // namespace

// The dedicated LiminSpace control is not part of HAL routing. After a crash we
// cannot infer ownership of any topology controls from their values alone.
int run_unmute() {
    int fd = open("/data/local/tmp/liminspaced.lock", O_CREAT | O_RDWR, 0644);
    if (fd < 0) return 1;
    if (flock(fd, LOCK_EX | LOCK_NB) != 0) { close(fd); return 1; }
    resolve_cards();
    const int rc = g_patch_present && mx_get(kDecMuteCtl) != 0 && !mx_set(kDecMuteCtl, 0) ? 1 : 0;
    if (g_mixer) mixer_close(g_mixer);
    close(fd);
    return rc;
}

// Probe: does the running kernel expose the "AVCRT Dec Mute" kcontrol (i.e. is the
// LiminSpace kernel patch flashed)? Exit 0 if present, 1 if not. Used by customize.sh.
int run_probe_kcontrol() {
    const int card = find_voice_card();
    struct mixer* m = card >= 0 ? mixer_open(card) : nullptr;
    if (!m) return 1;
    struct mixer_ctl* c = mixer_get_ctl_by_name(m, kDecMuteCtl);
    int ok = (c != nullptr) ? 0 : 1;
    mixer_close(m);
    return ok;
}

// Read-only probe: a missing mixer is an inspection error, not an absent control.
int run_probe_cvp() {
    const int card = find_voice_card();
    if (card < 0) return 1;
    struct mixer* m = mixer_open(card);
    if (!m) return 2;
    const bool present = mixer_get_ctl_by_name(m, kCvpRebuildCtl) != nullptr;
    mixer_close(m);
    return present ? 0 : 1;
}

// ---- afhook auto-injection (the universal AudioFlinger-level voice hook) -----
//
// The legacy afhook can process eligible PCM reaching its guarded HAL read entry.
// This is a shared stream, not a per-track selection or universal capture path.
// It can't load itself: it must be ptrace-injected into the audioserver process (a
// non-zygote init service). We drive that here, in the already-root, auto-supervised
// daemon. Packaging keeps this experimental path separate from Zygisk. A mapped
// payload does not establish that an inline hook was installed or processes audio.
//
// Allow only one attempt per boot, even if audioserver or liminspaced restarts. This
// avoids repeatedly attaching to a replacement audioserver after a crash.

pid_t pidof_one(const char* name) {
    char cmd[96];
    snprintf(cmd, sizeof(cmd), "pidof %s 2>/dev/null", name);
    FILE* p = popen(cmd, "r");
    if (!p) return 0;
    pid_t pid = 0;
    if (fscanf(p, "%d", &pid) != 1) pid = 0;   // first pid only (audioserver is singleton)
    pclose(p);
    return pid;
}

bool afhook_in_maps(pid_t pid) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/maps", pid);
    FILE* f = fopen(path, "re");
    if (!f) return false;
    char line[512];
    bool found = false;
    while (fgets(line, sizeof(line), f)) {
        if (strstr(line, "libliminspace_afhook")) { found = true; break; }
    }
    fclose(f);
    return found;
}

// Query the versioned, dump-permission-gated source-ROM contract. On stock
// builds an unknown argument may return a full dump; don't collect it.
bool source_capture_contract_observed(pid_t pid) {
    if (pid <= 0) return false;
    FILE* p = popen("/system/bin/dumpsys -t 3 media.audio_flinger --liminspace-capture-contract 2>/dev/null", "r");
    if (!p) return false;
    char reply[liminspace::capture_probe::kPerTrackV1.size() + 1];
    const size_t size = fread(reply, 1, sizeof(reply), p);
    const bool complete = feof(p) && !ferror(p);
    const int status = pclose(p);
    return liminspace::capture_probe::source_contract_observed({reply, size},
            complete && status == 0, pid == pidof_one("audioserver"));
}

// Diagnostics only. Never start the routing daemon, attach to audioserver,
// change backend state, or interpret a contract marker as processed PCM.
int run_probe_capture() {
    const pid_t pid = pidof_one("audioserver");
    const auto is_one = [](const char* key) {
        char value[PROP_VALUE_MAX]{};
        return __system_property_get(key, value) == 1 && value[0] == '1';
    };
    const bool legacy = pid > 0 && afhook_in_maps(pid);
    const bool source = source_capture_contract_observed(pid);
    const bool optedIn = is_one("ro.debuggable") && is_one("debug.liminspace.af_capture");
    printf("audioserver_pid=%d\nlegacy_payload_observed=%s\n"
           "source_opt_in=%s\nsource_contract=%s\naudioflinger_advice=%s\n"
           "pcm_processing=unverified\n",
           pid, legacy ? "yes" : "not_observed", optedIn ? "on" : "off",
           source ? "per_track_pcm_v1" : "not_observed",
           liminspace::capture_probe::audioflinger_advice(source, optedIn, legacy));
    return 0;
}

// Run the liminspace_inject helper (sibling of this binary) in a child process. Returns 0
// only if it exits 0. Isolated so a ptrace failure never affects the daemon.
int run_injector(pid_t target, const char* payload) {
    char exe[512];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    if (n <= 0) return -1;
    exe[n] = '\0';
    char* slash = strrchr(exe, '/');
    if (!slash) return -1;
    *slash = '\0';
    char inj[600];
    snprintf(inj, sizeof(inj), "%s/liminspace_inject", exe);
    if (access(inj, X_OK) != 0) return -1;
    char pidstr[16];
    snprintf(pidstr, sizeof(pidstr), "%d", target);
    pid_t child = fork();
    if (child < 0) return -1;
    if (child == 0) {
        execl(inj, inj, pidstr, payload, (char*)nullptr);
        _exit(127);   // exec failed
    }
    int st = 0;
    if (waitpid(child, &st, 0) < 0) return -1;
    return (WIFEXITED(st) && WEXITSTATUS(st) == 0) ? 0 : 1;
}

// Record the attempt before launching the helper. Lock the marker separately
// so a missing daemon instance lock cannot admit two attempts.
bool claim_af_boot_attempt() {
    char boot[64]{};
    FILE* id = fopen("/proc/sys/kernel/random/boot_id", "re");
    if (!id) return false;
    const bool valid = fgets(boot, sizeof(boot), id) && strlen(boot) == 37 && boot[36] == '\n';
    fclose(id);
    if (!valid) return false;

    const int fd = open("/data/adb/liminspace_af_attempt_boot", O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) return false;
    struct stat st{};
    if (flock(fd, LOCK_EX | LOCK_NB) != 0 || fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        close(fd);
        return false;
    }
    char previous[sizeof(boot)]{};
    const ssize_t n = read(fd, previous, sizeof(previous));
    const bool claimed = n >= 0 && (n == 0 || (n == 37 && previous[36] == '\n')) &&
                         strcmp(boot, previous) != 0 &&
                         pwrite(fd, boot, 37, 0) == 37 && fsync(fd) == 0;
    close(fd);
    return claimed;
}

void* afhook_monitor(void*) {
    const char* payload = getenv("LIMINSPACE_AF_PAYLOAD");
    if (!payload || payload[0] != '/') {
        fprintf(stderr, "[liminspaced] AudioFlinger: no unique module overlay payload; skipping\n");
        return nullptr;
    }
    while (g_run.load()) {
        const pid_t as = pidof_one("audioserver");
        sleep_ms(1500);
        if (!g_run.load()) break;
        if (as == 0 || as != pidof_one("audioserver")) continue;
        if (afhook_in_maps(as)) {
            fprintf(stderr, "[liminspaced] AudioFlinger payload already mapped in pid=%d; not attaching\n", as);
            break;
        }
        const std::string target_path = "/proc/" + std::to_string(as) + "/root" + payload;
        struct stat st{};
        if (stat(target_path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) {
            fprintf(stderr, "[liminspaced] AudioFlinger: overlay not visible to pid=%d; skipping without attaching\n", as);
            break;
        }
        if (!claim_af_boot_attempt()) {
            fprintf(stderr, "[liminspaced] AudioFlinger: boot attempt already used or marker unavailable; skipping\n");
            break;
        }
        const int rc = run_injector(as, payload);
        if (afhook_in_maps(as)) {
            fprintf(stderr, "[liminspaced] AudioFlinger payload mapped in pid=%d; see liminspaceaf for hook status\n", as);
        } else {
            fprintf(stderr, "[liminspaced] AudioFlinger payload not mapped in pid=%d (helper=%d); no retry this boot\n",
                    as, rc);
        }
        break;
    }
    return nullptr;
}

// The "HAMMER" for an accessory change mid-call. Instead of surgically adapting our routing
// to each plug/unplug (the fragile morph/re-assert web — too many {built-in,analog,USB} ×
// {plug,unplug} combinations, each with different AHAL behavior), we RESET: the caller first
// disengages (clears all our mixer hacks), then this restarts audioserver so the AHAL rebuilds
// the call's routing from scratch on the NEW device. PROVEN on device: the modem call survives;
// the voice session drops ~3-5s then re-establishes. Afterwards the idle loop re-engages from a
// clean slate via detect_mode/engage — which self-gate on the voice route being back, so every
// transition reduces to the already-working fresh-call (static) case. Deterministic, no per-
// transition special cases. The daemon runs as root (magisk context) → setprop ctl.restart works
// (same context as the verified manual test).
// A crude fingerprint of the current accessory/uplink state — to tell a genuine NEW transition
// (different state → its hammer is legit) from a loop (SAME state re-firing → suppress).
int accessory_fp() {
    int usb = (find_usb_card() >= 0) ? 1 : 0;
    int s = 0, aif = 0;
    discover_codec_uplink(s, aif);            // aif 0 (none) / 1 (TX_3) / 2 (TX_4)
    return usb * 100 + aif;
}

static time_t g_last_hammer = 0;
static int    g_last_hammer_fp = -1;
void restart_audioserver() {
    // RATE-LIMIT — but STATE-AWARE. A hammer is the right tool for each DIFFERENT accessory transition
    // (type-c→built-in→analog = 3 legit hammers). The danger is a LOOP: the SAME state re-firing
    // hammers in a tight cycle → brick audio. So: suppress a hammer ONLY if it's the SAME accessory
    // state as the last hammer AND within ~8s (= a re-fire/loop). A DIFFERENT state (a real new
    // transition) is ALWAYS allowed — even right after another hammer. (The pure time-based limit
    // wrongly suppressed the minijack-after-type-c transition's hammer → the CVP latch wasn't cleared
    // → additive.)
    time_t now = time(nullptr);
    int fp = accessory_fp();
    if (g_last_hammer != 0 && now - g_last_hammer < 8 && fp == g_last_hammer_fp) {
        fprintf(stderr, "[liminspaced] HAMMER suppressed (same state fp=%d, %lds ago) — loop guard, settle only\n",
                fp, (long)(now - g_last_hammer));
        for (int i = 0; i < 15 && g_run.load(); ++i) sleep_ms(200);   // ~3s settle, no restart
        return;
    }
    g_last_hammer = now;
    g_last_hammer_fp = fp;
    fprintf(stderr, "[liminspaced] HAMMER: restart audioserver (rebuild call routing for the new device)\n");
    int rc = system("setprop ctl.restart audioserver");
    (void)rc;
    // wait for audioserver to respawn (init service), then settle for the AHAL to re-establish
    // the voice session. detect_mode won't engage until the voice-Tx route is back, so a modest
    // fixed settle is enough; the idle loop covers any remaining lag.
    for (int i = 0; i < 50 && g_run.load(); ++i) {        // up to ~10s for the new pid
        if (pidof_one("audioserver") > 0) { sleep_ms(200); break; }
        sleep_ms(200);
    }
    for (int i = 0; i < 25 && g_run.load(); ++i) sleep_ms(200);   // ~5s settle for the call audio
    resolve_cards();   // the restart may have renumbered the cards
}

// In-kernel CVP/CVS vocproc rebuild for the live call — the LiminSpace-unified-kernel replacement for the
// "hammer". Writing the "AVCRT CVP Rebuild" kcontrol runs voc_disable_device()+voc_enable_device() on
// the active voice session: a full vocproc teardown+rebuild (re-sends VSS_IVOCPROC_CMD_SET_DEVICE with
// the current Tx port) that FLUSHES a stale CVP Tx-device latch. Unlike the hammer it does NOT restart
// audioserver, so it (a) is much faster, and (b) does NOT re-enumerate the USB sound card — which is
// exactly what made hammering-with-a-USB-card loop, so this finally fixes the direct minijack->type-c
// swap latch. Called while DISENGAGED (no open capture/inject PCMs to disrupt); the idle loop then
// re-engages cleanly on the settled accessory. Caller gates on g_cvp_rebuild_present.
bool cvp_rebuild() {
    struct mixer_ctl* ctl = g_mixer ? mixer_get_ctl_by_name(g_mixer, kCvpRebuildCtl) : nullptr;
    if (!ctl || mixer_ctl_set_value(ctl, 0, 1) < 0) {
        fprintf(stderr, "[liminspaced] CVP rebuild FAILED — control missing or kernel rejected request; no audioserver restart\n");
        return false;
    }
    fprintf(stderr, "[liminspaced] CVP rebuild request accepted — active-session result unverified\n");
    // let voc_disable_device+voc_enable_device complete (it pauses then restarts the voice path).
    for (int i = 0; i < 12 && g_run.load(); ++i) sleep_ms(100);   // ~1.2s
    resolve_cards();
    return true;
}

// After a mid-call device change / capture failure: clear our hacks, then recover the RIGHT way:
//  - USB accessory present  → the headset (reroute) flow handles it → just settle and let the idle
//    loop run engage_headset. NEVER hammer with a USB card present: restarting audioserver flickers
//    USB enumeration → engage_headset's usb_cap prime fails ("headset vanished") → built-in fallback
//    → the 0.5s check sees the USB card again → hammer → LOOP (the type-c regression).
//  - no USB card (pure codec built-in<->analog transition) → HAMMER (restart audioserver → AHAL
//    rebuilds the call routing cleanly → idle re-engages the codec flow). Proven for minijack.
int main(int argc, char** argv) {
    if (argc == 5 && strcmp(argv[1], "--internal-cellular-agm") == 0) {
        const std::string_view parent(argv[3]);
        pid_t pid = 0;
        const auto n = std::from_chars(parent.data(), parent.data() + parent.size(), pid);
        if (n.ec != std::errc{} || n.ptr != parent.data() + parent.size() || pid <= 1 || getuid() != 0) return 2;
        const std::string_view preset(argv[4]);
        int64_t revision;
        const auto rev = std::from_chars(preset.data(), preset.data() + preset.size(), revision);
        if (rev.ec != std::errc{} || rev.ptr != preset.data() + preset.size()) return 2;
        struct sigaction action{};
        action.sa_handler = on_signal;
        if (sigaction(SIGTERM, &action, nullptr) || sigaction(SIGINT, &action, nullptr) ||
            prctl(PR_SET_PDEATHSIG, SIGTERM) || getppid() != pid) return 2;
        prctl(PR_SET_NAME, "liminspaced-agm");
        return liminspace::agm::run_cellular(argv[2], revision, [] { return g_run.load(); });
    }
#ifdef LIMINSPACE_AGM_LAB
    if (argc == 5 && strcmp(argv[1], "--agm-paths") == 0 && strcmp(argv[4], "--consent") == 0) {
        const auto miid = [](std::string_view s, unsigned& out) {
            if (s.substr(0, 2) == "0x") s.remove_prefix(2);
            if (s.empty()) return false;
            const auto r = std::from_chars(s.data(), s.data() + s.size(), out, 16);
            return r.ec == std::errc{} && r.ptr == s.data() + s.size() && out;
        };
        unsigned codec_tx, encoder;
        if (!miid(argv[2], codec_tx) || !miid(argv[3], encoder)) return 2;
        return liminspace::agm::probe_paths(agm_stock_mic, codec_tx, encoder);
    }
    const bool tx_probe = argc == 4 && strcmp(argv[1], "--probe-agm-tx") == 0;
    const bool tx_replace = argc == 5 && strcmp(argv[1], "--agm-replace-pcm") == 0 &&
                            strcmp(argv[4], "--consent") == 0;
    if (tx_probe || tx_replace) {
        const std::string_view number(argv[3]);
        unsigned aif = 0;
        const auto r = std::from_chars(number.data(), number.data() + number.size(), aif);
        if (r.ec != std::errc{} || r.ptr != number.data() + number.size() || !aif) return 2;
        return liminspace::agm::run(tx_probe ? liminspace::agm::Probe::TxRoute : liminspace::agm::Probe::ReplacePcm,
                               agm_stock_mic, argv[2], aif);
    }
#endif
    if (argc == 2) {
        if (strcmp(argv[1], "--unmute") == 0) return run_unmute();
        if (strcmp(argv[1], "--probe-kcontrol") == 0) return run_probe_kcontrol();
        if (strcmp(argv[1], "--probe-cvp") == 0) return run_probe_cvp();
        if (strcmp(argv[1], "--probe-voice-card") == 0) return find_voice_card(true) >= 0 ? 0 : 1;
        if (strcmp(argv[1], "--probe-alsa") == 0) return probe_alsa(true);
        if (strcmp(argv[1], "--probe-capture") == 0) return run_probe_capture();
#ifdef LIMINSPACE_AGM_LAB
        if (strcmp(argv[1], "--probe-agm") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::Capabilities, agm_stock_mic);
        if (strcmp(argv[1], "--probe-agm-va") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::VaTags, agm_stock_mic);
#endif
        if (strcmp(argv[1], "--list-probes") == 0) {
            puts("--probe-kcontrol\n--probe-cvp\n--probe-voice-card\n--probe-alsa\n--probe-capture");
#ifdef LIMINSPACE_AGM_LAB
            puts("--probe-agm\n--probe-agm-va\n--probe-agm-tx BACKEND TX_AIF_NUMBER");
#endif
            return 0;
        }
    }
#ifdef LIMINSPACE_AGM_LAB
    if (argc == 3 && strcmp(argv[2], "--consent") == 0) {
        if (strcmp(argv[1], "--agm-va-levels") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::VaLevels, agm_stock_mic);
        if (strcmp(argv[1], "--agm-tone") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::Tone, agm_stock_mic);
        if (strcmp(argv[1], "--agm-voice") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::Speech, agm_stock_mic);
        if (strcmp(argv[1], "--agm-capture-levels") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::CaptureLevels, agm_stock_mic);
        if (strcmp(argv[1], "--agm-capture-replay") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::CaptureReplay, agm_stock_mic);
        if (strcmp(argv[1], "--agm-overlap-check") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::Overlap, agm_stock_mic);
        if (strcmp(argv[1], "--agm-loopback-check") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::Calibrate, agm_stock_mic);
        if (strcmp(argv[1], "--agm-realtime") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::Realtime, agm_stock_mic);
        if (strcmp(argv[1], "--agm-live-pcm") == 0)
            return liminspace::agm::run(liminspace::agm::Probe::LivePcm, agm_stock_mic);
    }
#endif
    // Never let a typo or an unknown probe flag start the audio-routing daemon.
    if (argc != 1) {
#ifdef LIMINSPACE_AGM_LAB
        fprintf(stderr, "Usage: %s [--unmute|--list-probes|--probe-*|--agm-tone --consent|"
                        "--agm-voice --consent < voice.s16le|--agm-capture-levels --consent|"
                        "--agm-capture-replay --consent|--agm-overlap-check --consent|"
                        "--agm-loopback-check --consent|--agm-realtime --consent|--agm-va-levels --consent|"
                        "--agm-live-pcm --consent|--probe-agm-tx BACKEND TX_AIF_NUMBER|"
                        "--agm-replace-pcm BACKEND TX_AIF_NUMBER --consent (PCM pipe)|"
                        "--agm-paths CODEC_TX_MIID ENCODER_MIID --consent (hex, no PCM)]\n", argv[0]);
#else
        fprintf(stderr, "Usage: %s [--unmute|--list-probes|--probe-kcontrol|--probe-cvp|"
                        "--probe-voice-card|--probe-alsa|--probe-capture]\n", argv[0]);
#endif
        return 2;
    }

    // SINGLE-INSTANCE GUARD. Two daemons fight over pcm 0,0 / 0,23 (capture+inject)
    // → "cannot prepare channel" / "Bad address" → flap → torn audio. A second
    // instance (e.g. a supervisor respawn while the old one is still stuck in a
    // D-state pcm syscall) must NOT start. flock an exclusive lock; if held, exit.
    int lock_fd = open("/data/local/tmp/liminspaced.lock", O_CREAT | O_RDWR | O_CLOEXEC, 0644);
    if (lock_fd >= 0 && flock(lock_fd, LOCK_EX | LOCK_NB) != 0) {
        fprintf(stderr, "[liminspaced] another instance is running — exiting\n");
        return 0;
    }

    // Install handlers WITHOUT SA_RESTART so a blocked pcm_read/pcm_write returns
    // EINTR on SIGTERM/SIGINT -> the loop breaks and disengage() runs (unmute).
    // Without this, a stalled inject could hang the daemon while the mic stays
    // muted -> dead mic. This is the clean-stop path.
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_signal;
    sa.sa_flags = 0;                       // no SA_RESTART
    sigaction(SIGINT,  &sa, nullptr);
    sigaction(SIGTERM, &sa, nullptr);

    resolve_cards();
    if (!g_mixer) {
        if (liminspace::agm::candidate())
            fprintf(stderr, "[liminspaced] SPF call observer found; will check VA/AGM on active calls\n");
        else {
            fprintf(stderr, "[liminspaced] no supported cellular route selected; --probe-alsa lists other candidates\n");
            probe_alsa(false);
        }
    }

    // GATING (per-flow, NOT a hard cellular kill-switch):
    //  - BUILT-IN mic GSM clean-replace needs the "AVCRT Dec Mute" kcontrol (LiminSpace kernel patch).
    //    Absent on a stock kernel → we can't cleanly mute the codec mic → built-in flow disabled.
    //  - HEADSET (USB/adapter) GSM clean-replace needs NO patch (reroute to bolero + capture the freed
    //    headset mic + incall_music inject, all stock) → works on ANY kernel when a headset is on the call.
    // So the daemon RUNS regardless of the patch and engages whichever flow the live call supports.
    if (g_mixer) fprintf(stderr, "[liminspaced] AVCRT Dec Mute %s; codec GSM %s; headset support requires route validation.\n",
            g_patch_present ? "present" : "ABSENT",
            g_patch_present ? "enabled" : "disabled (stock kernel)");
    if (g_mixer) fprintf(stderr, "[liminspaced] CVP-rebuild kcontrol %s -> accessory recovery via %s.\n",
            g_cvp_rebuild_present ? "present" : "absent",
            g_cvp_rebuild_present ? "optional in-kernel request after route settles" : "rollback and settle only");

    ConfigStore cfg;
    Engine engine(kRate, kChannels, /*soundboard=*/true);
    Session s;
    int64_t applied_revision = -1;
    const size_t frames = kPeriod;
    const size_t bytes  = frames * kChannels * sizeof(int16_t);
    int16_t* buf = new int16_t[frames * kChannels];
    std::vector<int16_t> usbbuf;

    // Background call-state poller (keeps dumpsys OUT of the audio loop). ALWAYS runs — both the
    // built-in and headset flows need is_in_call().
    pthread_t mon;
    bool mon_ok = pthread_create(&mon, nullptr, call_monitor, nullptr) == 0;

    // Optional AudioFlinger monitor, separate from cellular capture.
    pthread_t afmon;
    const char* af_payload = getenv("LIMINSPACE_AF_PAYLOAD");
    bool afmon_ok = af_payload && af_payload[0] == '/' &&
                    pthread_create(&afmon, nullptr, afhook_monitor, nullptr) == 0;

    fprintf(stderr, "[liminspaced] service started (idle poll %d ms, patch=%s, af monitor=%s)\n",
            kIdlePollMs, g_patch_present ? "yes" : "no", afmon_ok ? "on" : "off");

    DspConfig dc;
    int  end_misses = 0;                 // consecutive "call not up" checks (×~0.5s)
    int  iters_since_check = 0;
    const int kCheckEvery = 30;          // re-check on/session every ~30 audio iters (~0.5s)
    using Clock = std::chrono::steady_clock;
    const auto agm_now_ms = [] {
        return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now().time_since_epoch()).count();
    };
    RouteSample observed;
    int failures = 0;
    int good_periods = 0;
    int off_polls = 0;
    bool bypass = false;
    RouteSample rejected_codec;
    bool cvp_pending = false;
    auto retry_at = Clock::time_point{};
    auto last_cvp = Clock::time_point{};
    auto next_preflight_log = Clock::time_point{};
    pid_t agm_pid = -1;
    liminspace::cellular::AgmAttempts agm_attempts;
    liminspace::agm::MicProbe agm_mic;
    auto agm_stop_at = Clock::time_point{};
    auto agm_recent_call_until = Clock::time_point{};
    std::string observed_usb_route;

    auto apply_preset = [&]() {
        liminspace::DspConfig ec = dc;
        ec.enabled = true;
        ec.time_ratio = 1.0;
        ec.gain_db = dc.gain_db + kInjectGainCompDb;
        engine.update(ec);
        applied_revision = dc.revision;
    };

    auto rollback = [&](const char* reason, AccCheck accessory, bool retry_failure) {
        const int usb_now = find_usb_card();
        const bool usb_gone = s.mode == MODE_HEADSET && usb_now != s.usb_card;
        const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now().time_since_epoch()).count();
        fprintf(stderr, "[liminspaced] gsm rollback: t_ms=%lld reason=%s route=%s mode=%d session=%d aif=%d mask=0x%x usb=%d->%d\n",
                static_cast<long long>(ms), reason,
                accessory == ACC_CHANGED ? "changed" : accessory == ACC_SAME ? "same" : "unknown",
                s.mode, s.session, s.modem_aif, s.modem_mask, s.usb_card, usb_now);
        const int previous_mode = s.mode;
        disengage(s, usb_gone);
        observed = {};
        end_misses = 0;
        good_periods = 0;
        retry_at = Clock::now() + std::chrono::milliseconds(600);
        if (retry_failure && ++failures >= 3) {
            bypass = true;
            fprintf(stderr, "[liminspaced] gsm bypass: repeated failures; no re-engage until engine off or call ends\n");
        }
        // First let HAL settle the codec-to-codec transition on its own.
        cvp_pending = !bypass && previous_mode != MODE_BUILTIN && g_cvp_rebuild_present && accessory == ACC_CHANGED;
    };

    while (g_run.load()) {
        // ---- engaged: stay in the tight audio loop; only re-check call/engine
        //      state every ~0.5s (NOT every iteration — those reads add jitter), and
        //      require kEndHysteresis consecutive misses before disengaging so a
        //      momentary mCallState/mixer blip doesn't flap us. ----
        if (s.engaged) {
            if (++iters_since_check >= kCheckEvery) {
                iters_since_check = 0;
                bool on = engine_enabled(cfg, dc);
                // While engaged we do NOT re-run detect_mode(): in headset mode our own reroute
                // (bolero on / USB off) would make it misread the mode → flap. Just check the call
                // is still up + the engine is still on.
                bool call_up = is_in_call();

                AccCheck accessory = call_up && on ? check_accessory(s) : ACC_SAME;
                if (accessory != ACC_SAME) {
                    rollback("route-check", accessory, accessory == ACC_UNKNOWN);
                    continue;
                }
                if (call_up && on && s.uplink_touched && !mx_any_on(s.vtx_bolero) &&
                    !mx_any_on(s.mode == MODE_HEADSET ? s.vtx_usb : s.vtx_bt)) {
                    rollback("external uplink unavailable", ACC_UNKNOWN, true);
                    continue;
                }

                if (!on || !call_up) {
                    if (!on || ++end_misses >= 3) {
                        fprintf(stderr, "[liminspaced] call/engine ended (on=%d call=%d) — disengage\n",
                                (int)on, (int)call_up);
                        rollback("engine-or-call-off", ACC_SAME, false);
                        continue;
                    }
                } else {
                    end_misses = 0;
                    // HEADSET: if the AHAL re-applied USB routing (our reroute got wiped → the real
                    // USB mic is back in the uplink = additive), re-assert the reroute.
                    if (s.mode == MODE_HEADSET && s.vtx_usb[0] && mx_any_on(s.vtx_usb)) {
                        fprintf(stderr, "[liminspaced] headset: AHAL re-applied USB uplink — re-asserting reroute\n");
                        if (!mx_set(s.vtx_usb, 0) || !mx_set(s.vtx_bolero, 1) ||
                            (g_patch_present && !set_session_mute(s, 0xFF))) {
                            rollback("USB reroute write", ACC_SAME, true);
                            continue;
                        }
                    }
                    // BT: same re-assert — if the AHAL put the BT SCO mic back on the uplink, re-reroute.
                    if (s.mode == MODE_BT && s.vtx_bt[0] && mx_any_on(s.vtx_bt)) {
                        fprintf(stderr, "[liminspaced] bt: AHAL re-applied BT uplink — re-asserting reroute\n");
                        if (!mx_set(s.vtx_bt, 0) || !mx_set(s.vtx_bolero, 1) ||
                            (g_patch_present && !set_session_mute(s, 0xFF))) {
                            rollback("BT reroute write", ACC_SAME, true);
                            continue;
                        }
                    }
                }
                // apply preset on revision change
                if (on && dc.revision != applied_revision) apply_preset();
            }
            // ---- audio iteration ----
            if (s.mode == MODE_HEADSET) {
                // Drain the BE-keeper (keeps the bolero placeholder powered). BEST-EFFORT — a read
                // error here is NOT "headset gone": tearing down on it left the call rerouted to a
                // dead placeholder = 0 sound (the mid-call-plug bug). Reopen once; if it still fails,
                // DROP it and carry on — the real capture (usb_cap) + incall_music inject deliver the
                // pitched voice regardless. (Seen on a built-in→headset transition: the bolero MM1
                // capture EFAULTs when the voice path takes over TX_CDC_DMA_TX_3.)
                if (s.be_keeper) {
                    int16_t bk[kPeriod];
                    if (pcm_read(s.be_keeper, bk, sizeof(bk)) != 0) {
                        fprintf(stderr, "[liminspaced] be_keeper read err: %s — reopen (non-fatal)\n", pcm_get_error(s.be_keeper));
                        pcm_close(s.be_keeper); s.be_keeper = nullptr;
                        pcm_config bcfg = make_cfg();
                        struct pcm* bk2 = pcm_open(g_card, g_cap_device, PCM_IN, &bcfg);
                        if (bk2 && pcm_is_ready(bk2)) {
                            int16_t t[kPeriod];
                            if (pcm_read(bk2, t, sizeof(t)) == 0) s.be_keeper = bk2;
                            else pcm_close(bk2);
                        } else if (bk2) { pcm_close(bk2); }
                        // s.be_keeper may stay null → we simply stop draining (placeholder stays
                        // configured; the inject still reaches the uplink). Do NOT disengage.
                    }
                }
                if (usbbuf.size() != g_usb_period) usbbuf.resize(g_usb_period);
                if (pcm_read(s.usb_cap, usbbuf.data(), usbbuf.size() * sizeof(int16_t)) != 0) {
                    fprintf(stderr, "[liminspaced] usb_cap read err: %s\n", pcm_get_error(s.usb_cap));
                    AccCheck result = check_accessory(s);
                    rollback("USB capture", result, result != ACC_CHANGED);
                    continue;
                }
                resample_usb_period(usbbuf.data(), buf, frames);
                engine.process(buf, frames);
            } else if (pcm_read(s.cap, buf, bytes) != 0) {
                fprintf(stderr, "[liminspaced] cap read err: %s\n", pcm_get_error(s.cap));
                AccCheck result = check_accessory(s);
                rollback("codec/BT capture", result, result != ACC_CHANGED);
                continue;
            } else {
                engine.process(buf, frames);
            }
            if (pcm_write(s.inj, buf, bytes) != 0) {
                fprintf(stderr, "[liminspaced] inj write err: %s\n", pcm_get_error(s.inj));
                AccCheck result = check_accessory(s);
                rollback("inject write", result, result != ACC_CHANGED);
                continue;
            }
            if (good_periods < 2 * kCheckEvery && ++good_periods == 2 * kCheckEvery) failures = 0;
            continue;
        }

        // ---- idle: poll for (engine on && a supported call), then engage once ----
        bool on = engine_enabled(cfg, dc);
        agm_mic.reap();
        if (!on) {
            agm_attempts.disable();
            agm_recent_call_until = {};
            observed_usb_route.clear();
        }
        if (agm_pid > 0) {
            int status;
            const auto wait = waitpid(agm_pid, &status, WNOHANG);
            if (wait == agm_pid || (wait < 0 && errno == ECHILD)) {
                using liminspace::agm::WorkerExit;
                const int result = wait == agm_pid && WIFEXITED(status) ? WEXITSTATUS(status) : -1;
                using liminspace::cellular::AgmRecovery;
                AgmRecovery recovery = AgmRecovery::None;
                const char* reason = nullptr;
                if (result == static_cast<int>(WorkerExit::ColdUplink)) {
                    recovery = AgmRecovery::ColdUplink;
                    reason = "no startup WRITE_DONE";
                } else if (result == static_cast<int>(WorkerExit::Recoverable)) {
                    recovery = AgmRecovery::Transient;
                    reason = "transient live failure";
                } else if (result == static_cast<int>(WorkerExit::LeaseLost)) {
                    recovery = AgmRecovery::LeaseLost;
                    reason = "TX lease cleared on unchanged ALSA route";
                }
                if (result == static_cast<int>(WorkerExit::MicWait)) {
                    std::string generation;
                    if (on && agm_stop_at == Clock::time_point{} && liminspace::agm::started_call(generation) &&
                        agm_attempts.wait_for_mic(generation, agm_now_ms()))
                        fprintf(stderr, "[liminspaced] AGM clean rollback; waiting for microphone permission on call %s\n",
                                generation.c_str());
                } else if (recovery != AgmRecovery::None) {
                    std::string generation;
                    bool usb_capture = false;
                    if (on && agm_stop_at == Clock::time_point{} && liminspace::agm::started_call(generation, &usb_capture)) {
                        const bool check_mic = usb_capture && recovery == AgmRecovery::LeaseLost;
                        const int delay = agm_attempts.recover(generation, dc.revision, recovery, agm_now_ms(), check_mic);
                        if (delay) fprintf(stderr, "[liminspaced] AGM clean rollback (%s); automatic recheck in %d ms for call %s%s\n",
                                           check_mic ? "USB TX lease lost" : reason, delay, generation.c_str(),
                                           check_mic ? "; waiting for microphone permission" : "");
                        else if (recovery == AgmRecovery::LeaseLost && agm_attempts.same_call(generation))
                            fprintf(stderr, "[liminspaced] AGM TX lease recovery rate limit reached; stock TX retained\n");
                    }
                } else if (result != static_cast<int>(WorkerExit::Stopped) && result != static_cast<int>(WorkerExit::Refused)) {
                    const char* kind = wait != agm_pid ? "no wait status" : WIFSIGNALED(status) ? "signal" : "exit";
                    const int code = wait != agm_pid ? 0 : WIFSIGNALED(status) ? WTERMSIG(status) : WEXITSTATUS(status);
                    fprintf(stderr, "[liminspaced] AGM worker %s %d without verified cleanup; no more AGM attempts this run\n",
                            kind, code);
                    agm_attempts.quarantine();
                }
                agm_pid = -1;
                agm_stop_at = {};
            } else if (wait == 0) {
                const auto now = Clock::now();
                std::string generation;
                if (agm_stop_at == Clock::time_point{} &&
                    (!on || !liminspace::agm::started_call(generation) || !agm_attempts.same_call(generation))) {
                    if (on) fprintf(stderr, "[liminspaced] AGM route no longer bound; stop worker at mono_ms=%lld\n",
                                    static_cast<long long>(agm_now_ms()));
                    kill(agm_pid, SIGTERM);
                    agm_stop_at = now + std::chrono::milliseconds(1200);
                } else if (agm_stop_at != Clock::time_point{} && now >= agm_stop_at) {
                    fprintf(stderr, "[liminspaced] AGM worker stalled on shutdown; kernel TX lease expires\n");
                    kill(-agm_pid, SIGKILL);
                    agm_attempts.quarantine();
                    agm_stop_at = Clock::time_point::max();
                } else if (agm_stop_at == Clock::time_point{}) {
                    agm_recent_call_until = now + std::chrono::seconds(1);
                }
            }
        }
        if (!on || !is_in_call()) {
            observed = {};
            if (!on || ++off_polls >= 3) {
                failures = 0;
                bypass = false;
                cvp_pending = false;
                rejected_codec = {};
                next_preflight_log = {};
            }
        } else {
            off_polls = 0;
        }
        if (g_mute_clear_pending) {
            Session cleanup;
            g_mute_clear_pending = !set_session_mute(cleanup, 0);
            sleep_ms(kIdlePollMs);
            continue;
        }
        if (agm_pid > 0 || !on || bypass || g_codec_rollback_failed || Clock::now() < retry_at) {
            sleep_ms(agm_pid > 0 ? kAgmHandoffPollMs : kIdlePollMs);
            continue;
        }
        const bool legacy_call = is_in_call();
        if (legacy_call) resolve_cards();
        bool agm_bound = false, agm_mic_wait = false;
        if (agm_attempts.may_discover(on, g_card >= 0)) {
            std::string generation;
            bool usb_capture = false;
            const bool started = liminspace::agm::started_call(generation, &usb_capture);
            if (usb_capture) {
                agm_recent_call_until = Clock::now() + std::chrono::seconds(1);
                if (observed_usb_route != generation) {
                    observed_usb_route = generation;
                    fprintf(stderr, "[liminspaced] AGM USB call %s identified for replacement\n",
                            generation.c_str());
                }
            } else if (started) {
                observed_usb_route.clear();
            }
            if (!started || !agm_attempts.same_call(generation)) agm_attempts.cancel_recovery();
            if (started) {
                if (!legacy_call) resolve_cards();
                if (g_card >= 0) agm_attempts.cancel_recovery();
                if (g_card < 0) {
                    using liminspace::agm::MicStatus;
                    agm_bound = true;
                    agm_recent_call_until = Clock::now() + std::chrono::seconds(1);
                    const bool waiting = agm_attempts.waiting_for_mic(generation);
                    agm_mic_wait = waiting;
                    auto mic = MicStatus::Unavailable;
                    bool eligible = g_run.load();
                    const auto mic_started = agm_now_ms();
                    if (eligible && waiting && agm_attempts.mic_check_due(generation, mic_started)) {
                        mic = agm_mic.sample(false);
                        if (mic == MicStatus::Clear) {
                            // Don't launch based on a call, app or priority snapshot
                            // from before the blocking read-only microphone query.
                            std::string after;
                            on = engine_enabled(cfg, dc);
                            if (!on) agm_attempts.disable();
                            eligible = g_run.load() && on && liminspace::agm::started_call(after) && after == generation;
                            if (eligible) {
                                resolve_cards();
                                eligible = g_card < 0;
                            }
                            if (!eligible) agm_attempts.cancel_recovery();
                            else mic = liminspace::agm::MicPoll::status(mic_started, agm_now_ms());
                        }
                    }
                    if (eligible && agm_attempts.begin(generation, dc.revision, agm_now_ms(), mic)) {
                        agm_pid = start_agm_worker(generation, dc.revision);
                        if (agm_pid < 0) fprintf(stderr, "[liminspaced] could not start AGM worker; stock TX unchanged\n");
                        else fprintf(stderr, "[liminspaced] AGM worker started call %s at mono_ms=%lld%s\n", generation.c_str(),
                                     static_cast<long long>(agm_now_ms()), waiting ? " after microphone clear" : "");
                    }
                }
            }
        } else {
            agm_attempts.cancel_recovery();
        }
        if (!on || agm_pid > 0 || agm_attempts.pending() || !legacy_call) {
            const bool handoff = on && !agm_bound && agm_attempts.may_discover(on, g_card >= 0) &&
                Clock::now() < agm_recent_call_until;
            const int interval = agm_pid > 0 || handoff ? kAgmHandoffPollMs :
                agm_attempts.pending() || (on && agm_mic_wait) ? kAgmWatchMs : kIdlePollMs;
            sleep_ms(interval);
            continue;
        }
        RouteSample current = sample_route();
        if (current.mode == MODE_NONE || !(current == observed)) {
            observed = current;
            sleep_ms(kIdlePollMs);
            continue;
        }
        if (current == rejected_codec) { sleep_ms(kIdlePollMs); continue; }
        rejected_codec = {};

        if (cvp_pending) {
            cvp_pending = false;
            if (last_cvp == Clock::time_point{} || Clock::now() - last_cvp >= std::chrono::seconds(5)) {
                last_cvp = Clock::now();
                if (!cvp_rebuild()) {
                    bypass = true;
                    fprintf(stderr, "[liminspaced] gsm bypass: CVP request rejected; no re-engage until engine off or call ends\n");
                }
                observed = {};  // Require a fresh pair of samples after the kernel request.
                continue;
            }
        }
        Mode m = current.mode;
        int session = current.session;
        if (m == MODE_BUILTIN) {
            if (const char* blocked = prepare_codec(s, session, current.aif, current.mask, current.mic)) {
                const auto now = Clock::now();
                if (now >= next_preflight_log) {
                    fprintf(stderr, "[liminspaced] gsm preflight: blocked by %s; keeping stock route "
                            "(session=%d aif=%d modem_mask=0x%x mic=%s/%s)\n",
                            blocked, session, current.aif, current.mask, current.mic.dec_mux, current.mic.sub_mux);
                    next_preflight_log = now + std::chrono::seconds(5);
                }
                s = Session{};
                sleep_ms(kIdlePollMs);
                continue;
            }
            next_preflight_log = {};
        }
        fprintf(stderr, "[liminspaced] gsm route stable: mode=%d session=%d aif=%d mask=0x%x usb=%d mic=%s/%s\n",
                m, session, current.aif, current.mask, current.usb, current.mic.dec_mux, current.mic.sub_mux);

        apply_preset();
        bool ok = (m == MODE_BT)      ? engage_bt(s, session)
                : (m == MODE_HEADSET) ? engage_headset(s, session)
                                      : engage_codec(s);
        if (!ok) {
            if (m == MODE_BUILTIN) {
                rejected_codec = current;
                fprintf(stderr, "[liminspaced] gsm codec route rejected; leaving stock until route changes or engine is toggled\n");
            }
            rollback("engage failed", ACC_UNKNOWN, m != MODE_BUILTIN);
            continue;
        }
        end_misses = 0;
        iters_since_check = 0;
    }

    if (!stop_agm_worker(agm_pid)) fprintf(stderr, "[liminspaced] AGM shutdown incomplete; kernel TX lease expires\n");
    disengage(s);
    if (mon_ok) pthread_join(mon, nullptr);
    if (afmon_ok) pthread_join(afmon, nullptr);
    delete[] buf;
    if (g_mixer) mixer_close(g_mixer);
    fprintf(stderr, "[liminspaced] service stopped\n");
    return 0;
}
