#include "liminspace_camera_probe.h"

#include <cassert>
#include <sstream>

int main() {
    using namespace liminspace::camera;

    assert(contains_camera_library("/system/lib64/libcameraservice.so"));
    assert(contains_camera_library("/vendor/lib64/hw/camera.board.so"));
    assert(contains_camera_library("/odm/lib64/camera/plugins/processor.so"));
    assert(!contains_camera_library("/vendor/lib64/libaudio.so"));
    assert(!contains_camera_library("/vendor/bin/android.hardware.camera.provider-service"));

    assert(classify_service("/system/bin/cameraserver", {}) == ProcessRole::CameraServer);
    assert(classify_service("/odm/bin/hw/vendor-daemon", "u:r:hal_camera_default:s0") ==
           ProcessRole::VendorProvider);
    assert(classify_service("/vendor/bin/hw/android.hardware.camera.provider@2.7-service", {}) ==
           ProcessRole::VendorProvider);
    assert(classify_service("com.example.camera", "u:r:untrusted_app:s0") == ProcessRole::Unknown);
    assert(classify_service("com.example.cameraserver", {}) == ProcessRole::Unknown);

    const std::string aidl = "/vendor/lib64/android.hardware.camera.provider-V2-ndk.so";
    const std::string hidl = "/vendor/lib64/android.hardware.camera.provider@2.7.so";
    assert(classify_provider({aidl}) == ProcessRole::AidlProvider);
    assert(classify_provider({hidl}) == ProcessRole::HidlProvider);
    assert(classify_provider({aidl, hidl}) == ProcessRole::MixedProvider);
    assert(classify_provider({"/system/lib64/libcamera_client.so"}) == ProcessRole::VendorProvider);

    std::istringstream active(
        "== Service global info: ==\nActive Camera Clients:\n[\n"
        "(Camera ID: 0, Cost: 98, PID: 223, Score: 0)\n"
        "(Camera ID: 1, Cost: 51, PID: 123, Score: 0)\n"
        "(Camera ID: 2, Cost: 51, PID: 223, Score: 0)\n]\n"
        "Active Client listener PIDs: 999\nCONNECT device 3 (PID 888)\n");
    const auto clients = parse_active_client_pids(active);
    assert(clients && *clients == (std::vector<int>{123, 223}));

    std::istringstream idle("Active Camera Clients:\r\n[]\r\nActive Client listener PIDs: 999\r\n");
    const auto idle_clients = parse_active_client_pids(idle);
    assert(idle_clients && idle_clients->empty());

    std::istringstream truncated("Active Camera Clients:\n[\n(Camera ID: 0, Cost: 98, PID: 223, Score: 0)\n");
    assert(!parse_active_client_pids(truncated));
    std::istringstream malformed("Active Camera Clients:\n[\n(Camera ID: 0, PID: 223x, Score: 0)\n]\n");
    assert(!parse_active_client_pids(malformed));
    std::istringstream no_snapshot("Active Client listener PIDs: 999\nCONNECT device 3 (PID 888)\n");
    assert(!parse_active_client_pids(no_snapshot));

    return 0;
}
