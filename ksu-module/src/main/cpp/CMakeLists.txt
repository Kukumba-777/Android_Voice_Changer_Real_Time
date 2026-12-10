cmake_minimum_required(VERSION 3.22.1)
project(liminspacefx LANGUAGES C CXX)

include(CTest)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Offline tests configure without the NDK, device access or fetching dependencies.
if(NOT ANDROID)
    if(BUILD_TESTING)
        function(liminspace_host_test name source)
            add_executable(${name} "${CMAKE_CURRENT_SOURCE_DIR}/../../../tests/${source}")
            target_include_directories(${name} PRIVATE daemon src)
            target_compile_options(${name} PRIVATE -Wall -Wextra -Werror -UNDEBUG)
            add_test(NAME ${name} COMMAND ${name})
        endfunction()
        liminspace_host_test(cellular_backend_fail_safe cellular_backend_test.cpp)
        liminspace_host_test(agm_path_reply agm_path_test.cpp)
        liminspace_host_test(soundboard_mix soundboard_test.cpp)
        liminspace_host_test(rvc_capture_transport rvc_capture_test.cpp)
        add_executable(camera_process_inventory
                "${CMAKE_CURRENT_SOURCE_DIR}/../../../tests/camera_probe_test.cpp"
                camera/liminspace_camera_probe.cpp
        )
        target_include_directories(camera_process_inventory PRIVATE camera)
        target_compile_definitions(camera_process_inventory PRIVATE LIMINSPACE_CAMERA_PROBE_NO_MAIN=1)
        target_compile_options(camera_process_inventory PRIVATE -Wall -Wextra -Werror -UNDEBUG)
        add_test(NAME camera_process_inventory COMMAND camera_process_inventory)
        set(LIMINSPACE_HOST_SOUNDTOUCH_SOURCE_DIR "" CACHE PATH "Local SoundTouch 2.3.3 source for the host Engine test")
        if(LIMINSPACE_HOST_SOUNDTOUCH_SOURCE_DIR)
            find_package(Threads REQUIRED)
            set(SOUNDSTRETCH OFF)
            set(INTEGER_SAMPLES OFF)
            add_subdirectory("${LIMINSPACE_HOST_SOUNDTOUCH_SOURCE_DIR}" soundtouch EXCLUDE_FROM_ALL)
            liminspace_host_test(cellular_engine cellular_engine_test.cpp)
            target_sources(cellular_engine PRIVATE src/liminspace_engine.cpp)
            target_compile_definitions(cellular_engine PRIVATE LIMINSPACE_HOST_LOCAL_SOUNDBOARD=1)
            target_link_libraries(cellular_engine PRIVATE SoundTouch Threads::Threads)
        endif()
    endif()
    return()
endif()

# -------------------------------------------------------------------
# Third-party deps fetched on first build into ${CMAKE_BINARY_DIR}/_deps
# so the source tree stays small + git stays clean.
# -------------------------------------------------------------------
include(FetchContent)

# nlohmann/json — header-only JSON parser used to read the active preset JSON.
FetchContent_Declare(
        nlohmann_json
        GIT_REPOSITORY https://github.com/nlohmann/json.git
        GIT_TAG v3.11.3
        GIT_SHALLOW TRUE
)
set(JSON_BuildTests OFF CACHE INTERNAL "")
set(JSON_Install OFF CACHE INTERNAL "")
FetchContent_MakeAvailable(nlohmann_json)

# SoundTouch — LGPL pitch / tempo shifter, self-contained (no external deps),
# ships with its own CMakeLists.txt that defines the `SoundTouch` target.
set(SOUNDTOUCH_DLL OFF CACHE BOOL "" FORCE)
set(SOUNDTOUCH_STATIC ON CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SOUNDSTRETCH OFF CACHE BOOL "" FORCE)
FetchContent_Declare(
        soundtouch
        GIT_REPOSITORY https://codeberg.org/soundtouch/soundtouch.git
        GIT_TAG 2.3.3
        GIT_SHALLOW TRUE
)
FetchContent_MakeAvailable(soundtouch)

# tinyalsa — userspace ALSA (PCM + mixer) for the cellular voice-changer daemon.
# Use the AOSP fork, NOT github.com/tinyalsa/tinyalsa: the github v2.0.0 release's
# pcm_read returns EFAULT ("Bad address") on this device → engage/disengage flap →
# torn audio. The AOSP fork has the Android pcm fixes (verified clean on a live call).
# AOSP tinyalsa ships Android.bp (no CMakeLists), so we only download it and compile
# its .c sources into our own static lib (mirrors the working standalone build).
FetchContent_Declare(
        tinyalsa
        GIT_REPOSITORY https://android.googlesource.com/platform/external/tinyalsa
        GIT_TAG 4e466e8f90e5c15c029a18461cc384c0f7777193
)
FetchContent_GetProperties(tinyalsa)
if(NOT tinyalsa_POPULATED)
        FetchContent_Populate(tinyalsa)
endif()
add_library(tinyalsa STATIC
        ${tinyalsa_SOURCE_DIR}/mixer.c
        ${tinyalsa_SOURCE_DIR}/mixer_hw.c
        ${tinyalsa_SOURCE_DIR}/mixer_plugin.c
        ${tinyalsa_SOURCE_DIR}/pcm.c
        ${tinyalsa_SOURCE_DIR}/pcm_hw.c
        ${tinyalsa_SOURCE_DIR}/pcm_plugin.c
        ${tinyalsa_SOURCE_DIR}/snd_utils.c
)
target_include_directories(tinyalsa PUBLIC ${tinyalsa_SOURCE_DIR}/include)
target_compile_options(tinyalsa PRIVATE -Wno-macro-redefined -Wno-unused-parameter)

# -------------------------------------------------------------------
# libliminspacefx.so — the Android Audio Effect implementation.
# -------------------------------------------------------------------
add_library(liminspacefx SHARED
        src/liminspace_effect.cpp
        src/liminspace_engine.cpp
        src/liminspace_config.cpp
        src/liminspace_log.cpp
)

target_include_directories(liminspacefx PRIVATE
        src
)

target_link_libraries(liminspacefx PRIVATE
        log
        SoundTouch
        nlohmann_json::nlohmann_json
)

target_compile_options(liminspacefx PRIVATE
        -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden
)

# Built WITHOUT CFI on purpose. bionic marks a loaded library that exports no __cfi_check as
# "unchecked" in the CFI shadow, so the CFI-instrumented effects factory's indirect calls into us
# pass cleanly — a non-CFI effect lib is valid. (A whole session was lost trying to satisfy CFI
# from our side — hand-rolled/compiler __cfi_check, recover, generalize-pointers, static-libsan —
# all dead ends, because the real crash was use-after-unload, not a CFI type-id mismatch.)
target_link_options(liminspacefx PRIVATE
        "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/liminspacefx.version"
        # Keep the .so permanently mapped. The effects factory dlopen's us to read the descriptor,
        # then dlclose's us; bionic AddInvalid's the unloaded pages (kInvalid), and a later
        # createEffect through a stale get_descriptor pointer SIGABRTs the audio HAL
        # (__loader_cfi_fail at Effect_GetDescriptor). -z nodelete makes dlclose a no-op so our
        # pages stay valid for the process lifetime — fixes both boot enumeration and record create.
        -Wl,-z,nodelete
)

# -------------------------------------------------------------------
# liminspaced — cellular voice-changer daemon (the clean-replace service).
# Self-contained native executable shipped in the KSU module's bin/ and launched
# by service.sh. Needs the patched kernel ("AVCRT Dec Mute" tx-macro kcontrol).
# -------------------------------------------------------------------
add_executable(liminspaced
        daemon/liminspaced.cpp
        daemon/liminspace_agm.cpp
        src/liminspace_engine.cpp
        src/liminspace_config.cpp
        src/liminspace_log.cpp
)
target_include_directories(liminspaced PRIVATE src)
target_link_libraries(liminspaced PRIVATE
        dl
        log
        SoundTouch
        nlohmann_json::nlohmann_json
        tinyalsa
)
target_compile_options(liminspaced PRIVATE
        -Wall -Wextra -Wno-unused-parameter -O2
)
# Static C++ runtime so the binary is self-contained in /data/adb/modules.
target_link_options(liminspaced PRIVATE -static-libstdc++)

# -------------------------------------------------------------------
# libzygisk_liminspace.so — Zygisk module for system-wide app voice change.
# This payload is built for ARM64 app processes. It combines JNI hooks with
# optional native entry-point hooks implemented by the AArch64 hooker.
# -------------------------------------------------------------------
if(ANDROID_ABI STREQUAL "arm64-v8a")
    # Root-side process inventory. This executable can inspect init-owned provider
    # processes that do not inherit the app-process Zygisk payload.
    add_executable(liminspace_camera_probe camera/liminspace_camera_probe.cpp)
    target_include_directories(liminspace_camera_probe PRIVATE camera)
    target_link_libraries(liminspace_camera_probe PRIVATE log)
    target_compile_options(liminspace_camera_probe PRIVATE -Wall -Wextra -Wno-unused-parameter -O2)
    target_link_options(liminspace_camera_probe PRIVATE -static-libstdc++)

    # Keep the capture backends self-contained; no external hook dependency.
    add_library(zygisk_liminspace SHARED
            zygisk/zygisk_liminspace.cpp
            zygisk/liminspace_recorder.cpp
            zygisk/liminspace_direct_aac.cpp
            src/liminspace_engine.cpp
            src/liminspace_log.cpp
    )
    target_include_directories(zygisk_liminspace PRIVATE src zygisk afhook)
    target_link_libraries(zygisk_liminspace PRIVATE
            log
            mediandk
            SoundTouch
    )
    target_compile_options(zygisk_liminspace PRIVATE
            -Wall -Wextra -Wno-unused-parameter -O2 -fPIC -fvisibility=hidden
    )
    # Keep the verified 4 KiB artifact format. A prior 16 KiB-aligned build did
    # not load with the tested Zygisk loader; alignment alone does not prove
    # compatibility. Qualify a flexible-page build with actual loaders first.
    target_link_options(zygisk_liminspace PRIVATE -static-libstdc++)

    # ---------------------------------------------------------------
    # libliminspace_afhook.so — shared AudioFlinger capture backend. liminspaced loads it into
    # audioserver, where it resolves AudioStreamIn::read at runtime and processes supported
    # PCM through the shared engine. Capture paths that bypass this entry are not covered.
    # ---------------------------------------------------------------
    add_library(liminspace_afhook SHARED
            afhook/liminspace_afhook.cpp
            src/liminspace_engine.cpp
            src/liminspace_log.cpp
    )
    target_include_directories(liminspace_afhook PRIVATE src zygisk afhook)
    target_link_libraries(liminspace_afhook PRIVATE log SoundTouch)
    target_compile_options(liminspace_afhook PRIVATE
            -Wall -Wextra -Wno-unused-parameter -O2 -fPIC -fvisibility=hidden -mbranch-protection=bti
    )
    # nodelete: the hook + its trampolines live in this .so for the audioserver lifetime.
    target_link_options(liminspace_afhook PRIVATE -static-libstdc++ -Wl,-z,nodelete)

    # liminspace_inject — tiny root ptrace remote-dlopen helper. liminspaced forks it to load the afhook .so
    # into audioserver (isolated in a child so a ptrace glitch can't take down the daemon).
    add_executable(liminspace_inject afhook/liminspace_inject.cpp)
    target_compile_options(liminspace_inject PRIVATE -O2)
    target_link_libraries(liminspace_inject PRIVATE dl)
    target_link_options(liminspace_inject PRIVATE -static-libstdc++)
endif()
