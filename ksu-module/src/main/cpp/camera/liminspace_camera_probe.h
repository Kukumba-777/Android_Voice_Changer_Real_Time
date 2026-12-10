#pragma once

#include <istream>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

namespace liminspace::camera {

enum class ProcessRole {
    Unknown,
    CameraServer,
    AidlProvider,
    HidlProvider,
    MixedProvider,
    VendorProvider,
    CameraClient,
};

struct DeviceInfo {
    int api_level = 0;
    std::string release;
    std::string fingerprint;
    std::string soc_manufacturer;
    std::string soc_model;
    std::string hardware;
    std::string board_platform;
};

struct CameraProcess {
    int pid = 0;
    std::string name;
    ProcessRole role = ProcessRole::Unknown;
    std::optional<std::vector<std::string>> libraries;
};

std::string_view role_name(ProcessRole role);
bool contains_camera_library(std::string_view path);
ProcessRole classify_service(std::string_view executable, std::string_view context);
ProcessRole classify_provider(const std::vector<std::string>& libraries);
std::optional<std::vector<int>> parse_active_client_pids(std::istream& dump);

DeviceInfo read_device_info();
std::vector<CameraProcess> scan_camera_processes(const std::vector<int>& active_clients = {});

}  // namespace liminspace::camera
