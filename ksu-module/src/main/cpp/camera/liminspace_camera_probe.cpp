#include "liminspace_camera_probe.h"

#ifdef __ANDROID__
#include <android/log.h>
#include <sys/system_properties.h>
#endif
#include <dirent.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <charconv>
#include <chrono>
#include <cstdio>
#include <fstream>
#include <set>
#include <sstream>
#include <string>
#include <thread>

namespace liminspace::camera {
namespace {

bool starts_with(std::string_view value, std::string_view prefix) {
    return value.substr(0, prefix.size()) == prefix;
}

bool ends_with(std::string_view value, std::string_view suffix) {
    return value.size() >= suffix.size() && value.substr(value.size() - suffix.size()) == suffix;
}

std::string_view trim(std::string_view value) {
    constexpr std::string_view whitespace = " \t\r\n";
    const auto first = value.find_first_not_of(whitespace);
    if (first == std::string_view::npos) return {};
    return value.substr(first, value.find_last_not_of(whitespace) - first + 1);
}

std::string_view basename(std::string_view path) {
    const auto slash = path.find_last_of('/');
    return slash == std::string_view::npos ? path : path.substr(slash + 1);
}

std::string property(const char* name) {
#ifdef __ANDROID__
    char value[PROP_VALUE_MAX]{};
    if (__system_property_get(name, value) <= 0) return {};
    return value;
#else
    (void)name;
    return {};
#endif
}

int positive_int(std::string_view value) {
    if (value.empty()) return 0;
    int parsed = 0;
    const auto end = value.data() + value.size();
    const auto result = std::from_chars(value.data(), end, parsed);
    return result.ec == std::errc{} && result.ptr == end && parsed > 0 ? parsed : 0;
}

std::string first_field(const std::string& path, char delimiter = '\n') {
    std::ifstream file(path, std::ios::binary);
    std::string value;
    std::getline(file, value, delimiter);
    return value;
}

std::optional<std::vector<std::string>> process_libraries(const std::string& proc_path) {
    std::ifstream maps(proc_path + "/maps");
    if (!maps) return std::nullopt;
    std::set<std::string> paths;
    std::string line;
    while (std::getline(maps, line)) {
        const auto path_start = line.find('/');
        if (path_start == std::string::npos) continue;
        auto path = std::string_view(line).substr(path_start);
        constexpr std::string_view deleted = " (deleted)";
        if (ends_with(path, deleted)) path.remove_suffix(deleted.size());
        if (contains_camera_library(path)) paths.emplace(path);
    }
    if (maps.bad()) return std::nullopt;
    return std::vector<std::string>{paths.begin(), paths.end()};
}

[[maybe_unused]] std::optional<std::vector<int>> query_active_clients() {
#ifdef __ANDROID__
    FILE* dump = popen("/system/bin/dumpsys -t 2 media.camera", "r");
    if (!dump) return std::nullopt;
    // The current client list is in the global header. Drain the rest without
    // retaining event history or camera metadata so dumpsys can finish normally.
    std::array<char, 16 * 1024> buffer;
    const auto size = std::fread(buffer.data(), 1, buffer.size(), dump);
    std::istringstream header(std::string(buffer.data(), size));
    while (std::fread(buffer.data(), 1, buffer.size(), dump) != 0) {}
    const bool read_failed = std::ferror(dump);
    if (pclose(dump) != 0 || read_failed) return std::nullopt;
    return parse_active_client_pids(header);
#else
    return std::nullopt;
#endif
}

[[maybe_unused]] void log_device(const DeviceInfo& info) {
    std::fprintf(stderr, "device: api=%d release=%s soc=%s/%s hardware=%s board=%s fingerprint=%s\n",
                 info.api_level, info.release.c_str(), info.soc_manufacturer.c_str(), info.soc_model.c_str(),
                 info.hardware.c_str(), info.board_platform.c_str(), info.fingerprint.c_str());
}

[[maybe_unused]] std::string describe_processes(const std::vector<CameraProcess>& processes) {
    std::ostringstream text;
    if (processes.empty()) text << "scan: no camera processes identified\n";
    for (const auto& process : processes) {
        text << "process: pid=" << process.pid << " role=" << role_name(process.role)
             << " name=" << process.name << " camera_libraries=";
        if (!process.libraries) {
            text << "unavailable\n";
            continue;
        }
        text << process.libraries->size() << '\n';
        for (const auto& library : *process.libraries) text << "  " << library << '\n';
    }
    return text.str();
}

[[maybe_unused]] void watch_processes() {
    const auto device = read_device_info();
    log_device(device);
    std::string previous;
    for (;;) {
        auto current = describe_processes(scan_camera_processes());
        if (current != previous) {
            std::fputs(current.c_str(), stderr);
            previous = std::move(current);
        }
        std::this_thread::sleep_for(std::chrono::seconds(2));
    }
}

}  // namespace

std::string_view role_name(ProcessRole role) {
    switch (role) {
        case ProcessRole::Unknown: return "unknown";
        case ProcessRole::CameraServer: return "cameraserver";
        case ProcessRole::AidlProvider: return "provider-with-aidl-library";
        case ProcessRole::HidlProvider: return "provider-with-hidl-library";
        case ProcessRole::MixedProvider: return "provider-with-aidl-and-hidl-libraries";
        case ProcessRole::VendorProvider: return "provider-transport-unknown";
        case ProcessRole::CameraClient: return "camera-client";
    }
    return "unknown";
}

bool contains_camera_library(std::string_view path) {
    return ends_with(path, ".so") && (basename(path).find("camera") != std::string_view::npos ||
                                    path.find("/camera/") != std::string_view::npos);
}

ProcessRole classify_service(std::string_view executable, std::string_view context) {
    if (starts_with(context, "u:r:cameraserver:") || basename(executable) == "cameraserver") {
        return ProcessRole::CameraServer;
    }
    if (starts_with(context, "u:r:hal_camera_") ||
        starts_with(basename(executable), "android.hardware.camera.provider")) {
        return ProcessRole::VendorProvider;
    }
    return ProcessRole::Unknown;
}

ProcessRole classify_provider(const std::vector<std::string>& libraries) {
    bool aidl = false;
    bool hidl = false;
    for (const auto& path : libraries) {
        const auto name = basename(path);
        aidl |= starts_with(name, "android.hardware.camera.provider-V");
        hidl |= starts_with(name, "android.hardware.camera.provider@");
    }
    if (aidl && hidl) return ProcessRole::MixedProvider;
    if (aidl) return ProcessRole::AidlProvider;
    if (hidl) return ProcessRole::HidlProvider;
    return ProcessRole::VendorProvider;
}

std::optional<std::vector<int>> parse_active_client_pids(std::istream& dump) {
    std::string line;
    while (std::getline(dump, line) && trim(line) != "Active Camera Clients:") {}
    if (!std::getline(dump, line)) return std::nullopt;
    auto row = trim(line);
    if (row == "[]") return std::vector<int>{};
    if (row != "[") return std::nullopt;

    std::set<int> pids;
    while (std::getline(dump, line)) {
        row = trim(line);
        if (row == "]") return std::vector<int>{pids.begin(), pids.end()};
        constexpr std::string_view pid_field = ", PID:";
        const auto start = row.find(pid_field);
        if (!starts_with(row, "(Camera ID:") || start == std::string_view::npos) return std::nullopt;
        row.remove_prefix(start + pid_field.size());
        const auto end = row.find(',');
        if (end == std::string_view::npos) return std::nullopt;
        const int pid = positive_int(trim(row.substr(0, end)));
        if (!pid) return std::nullopt;
        pids.insert(pid);
    }
    return std::nullopt;
}

DeviceInfo read_device_info() {
    DeviceInfo info;
    info.api_level = positive_int(property("ro.build.version.sdk"));
    info.release = property("ro.build.version.release");
    info.fingerprint = property("ro.build.fingerprint");
    info.soc_manufacturer = property("ro.soc.manufacturer");
    info.soc_model = property("ro.soc.model");
    info.hardware = property("ro.hardware");
    info.board_platform = property("ro.board.platform");
    if (info.soc_manufacturer.empty()) info.soc_manufacturer = property("ro.hardware.chipname");
    return info;
}

std::vector<CameraProcess> scan_camera_processes(const std::vector<int>& active_clients) {
    std::vector<CameraProcess> result;
    const std::set<int> clients(active_clients.begin(), active_clients.end());
    DIR* proc = opendir("/proc");
    if (!proc) return result;

    while (const dirent* entry = readdir(proc)) {
        const int pid = positive_int(entry->d_name);
        if (!pid) continue;
        const std::string path = "/proc/" + std::to_string(pid);
        auto name = first_field(path + "/cmdline", '\0');
        if (name.empty()) continue;
        auto role = classify_service(name, first_field(path + "/attr/current"));
        if (role == ProcessRole::Unknown) {
            if (!clients.count(pid)) continue;
            role = ProcessRole::CameraClient;
        }
        auto libraries = process_libraries(path);
        if (role == ProcessRole::VendorProvider && libraries) role = classify_provider(*libraries);
        result.push_back({pid, std::move(name), role, std::move(libraries)});
    }
    closedir(proc);
    std::sort(result.begin(), result.end(), [](const CameraProcess& lhs, const CameraProcess& rhs) {
        return lhs.pid < rhs.pid;
    });
    return result;
}

}  // namespace liminspace::camera

#ifndef LIMINSPACE_CAMERA_PROBE_NO_MAIN
int main(int argc, char** argv) {
    using namespace liminspace::camera;
    const std::string_view mode = argc == 2 ? argv[1] : "";
    if (mode == "--once") {
        const auto clients = query_active_clients();
        log_device(read_device_info());
        if (!clients) std::fputs("scan: active camera client list unavailable\n", stderr);
        const auto processes = clients ? scan_camera_processes(*clients) : scan_camera_processes();
        std::fputs(describe_processes(processes).c_str(), stdout);
        return clients ? 0 : 1;
    }
    if (mode != "--watch") {
        std::fputs("usage: liminspace_camera_probe --once | --watch\n", stderr);
        return 2;
    }
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_INFO, "liminspace-camera", "native camera inventory started (pid=%d)", getpid());
#endif
    watch_processes();
}
#endif
