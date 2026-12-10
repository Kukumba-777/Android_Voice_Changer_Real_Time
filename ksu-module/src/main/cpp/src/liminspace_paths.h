#pragma once
//
// On-device paths shared between the Kotlin app and this native effect.
// MUST stay in lockstep with dev/liminspace/core/common/LiminSpacePaths.kt — when one
// side changes a constant, change the other side or the engine cannot reload.
//
namespace liminspace::paths {
constexpr const char* kModuleDataDir   = "/data/local/tmp/liminspace";
constexpr const char* kActivePreset    = "/data/local/tmp/liminspace/active_preset.json";
constexpr const char* kEngineState     = "/data/local/tmp/liminspace/engine_state";
constexpr const char* kReloadProperty  = "liminspace.config.revision";
constexpr const char* kBypassVoiceProperty = "liminspace.dsp.bypass_voice";
#if !defined(__ANDROID__) && defined(LIMINSPACE_HOST_LOCAL_SOUNDBOARD)
// The host integration test runs in its own temporary working directory.
constexpr const char* kSoundboardClip = "clip.pcm";
constexpr const char* kSoundboardPlayback = "playback";
#else
constexpr const char* kSoundboardClip = "/data/liminspace_sound/clip.pcm";
constexpr const char* kSoundboardPlayback = "/data/liminspace_sound/playback";
#endif
constexpr const char* kLogTag          = "liminspacefx";
}  // namespace liminspace::paths
