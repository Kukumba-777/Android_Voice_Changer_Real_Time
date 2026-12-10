cmake_minimum_required(VERSION 3.22.1)
# SoundTouch reads the top-level CMAKE_PROJECT_VERSION even when used as a subproject.
project(liminspace_rvc_bridge VERSION 1.0 LANGUAGES CXX)

# Use the same SoundTouch revision as the capture module. Keep it a separate
# shared library so the app's DSP dependency can be replaced independently.
include(FetchContent)
set(SOUNDSTRETCH OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS ON)
FetchContent_Declare(soundtouch
        GIT_REPOSITORY https://codeberg.org/soundtouch/soundtouch.git
        GIT_TAG 2.3.3
        GIT_SHALLOW TRUE)
FetchContent_MakeAvailable(soundtouch)
# Android packages the unversioned .so name.
set_target_properties(SoundTouch PROPERTIES VERSION "" SOVERSION "")

add_library(liminspace_rvc_bridge SHARED live_bridge.cpp rvc_dsp.cpp pitch_shift.cpp)
# Keep the ARM DSP loops optimized in debug APKs used for on-device profiling.
set_source_files_properties(rvc_dsp.cpp PROPERTIES COMPILE_OPTIONS "$<$<CONFIG:Debug>:-O2>")
target_link_libraries(liminspace_rvc_bridge PRIVATE SoundTouch)
target_compile_features(liminspace_rvc_bridge PRIVATE cxx_std_17)
target_include_directories(liminspace_rvc_bridge PRIVATE "${LIMINSPACE_CAPTURE_HEADERS}")
target_compile_options(liminspace_rvc_bridge PRIVATE -Wall -Wextra -Werror)
