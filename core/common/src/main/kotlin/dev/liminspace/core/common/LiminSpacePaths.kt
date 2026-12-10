package dev.liminspace.core.common

/**
 * On-device paths shared between the Android app and the KSU native module.
 *
 * Both sides MUST agree on these strings — they live here so neither side
 * hardcodes literals. The KSU module reads the matching C++ constants in
 * `liminspace_paths.h` (kept in sync manually; see README).
 */
object LiminSpacePaths {
    /** Root directory the module reads at runtime. World-readable. */
    const val MODULE_DATA_DIR = "/data/local/tmp/liminspace"

    /** JSON file with the active preset’s DSP settings. */
    const val ACTIVE_PRESET_FILE = "$MODULE_DATA_DIR/active_preset.json"

    /** Sentinel file: presence + content = engine on/off. */
    const val ENGINE_STATE_FILE = "$MODULE_DATA_DIR/engine_state"

    /** Module manifest written during install — used for version diff checks. */
    const val MODULE_MANIFEST_FILE = "$MODULE_DATA_DIR/module.manifest"

    /** Boot ID at install time. A legacy empty marker is not proof of a pending reboot. */
    const val INSTALL_PENDING_MARKER = "/data/adb/liminspace_install_pending"
    const val EARLY_BOOT_FILE = "/data/adb/liminspace_early_boot"
    const val SERVICE_BOOT_FILE = "/data/adb/liminspace_service_boot"

    /**
     * Log file the daemon's supervisor (`service.sh`) appends to (liminspaced writes
     * to stderr → redirected here). Root-only; surfaced read-only in the Logs
     * tab. MUST match the `LOG=` path in ksu-module/src/main/module/service.sh.
     */
    const val DAEMON_LOG_FILE = "/data/adb/liminspace_daemon.log"
    const val CURRENT_DAEMON_LOG_GUARD =
        "[ -s '$SERVICE_BOOT_FILE' ] && [ \"\$(cat '$SERVICE_BOOT_FILE')\" = \"\$(cat /proc/sys/kernel/random/boot_id)\" ]"

    /** Module ID — also the directory name under /data/adb/modules. */
    const val MODULE_ID = BuildConfig.MODULE_ID
    const val MODULE_DIR = "/data/adb/modules/$MODULE_ID"
    const val STAGED_MODULE_DIR = "/data/adb/modules_update/$MODULE_ID"

    /** System property the native side watches to reload its config. */
    const val RELOAD_PROPERTY = "liminspace.config.revision"

    /** Read-only playback transport to capture clients, plus a root-private PCM cache. */
    const val SOUNDBOARD_DIR = "/data/liminspace_sound"
    const val SOUNDBOARD_PLAYBACK = "$SOUNDBOARD_DIR/playback"
    const val SOUNDBOARD_CLIP = "$SOUNDBOARD_DIR/clip.pcm"
    const val SOUNDBOARD_CACHE = "$SOUNDBOARD_DIR/cache-v2"
    const val SOUNDBOARD_CONTEXT = "u:object_r:liminspace_sound_file:s0"

    /** App-private media directories. Keeping them here avoids feature-specific path literals. */
    const val APP_MODELS_DIR = "models"
    const val APP_SOUNDS_DIR = "sounds"
    const val APP_VIDEO_MODELS_DIR = "video_models"
    const val APP_AVATARS_DIR = "avatars"
    const val APP_VIDEOS_DIR = "videos"

    /**
     * Live DSP config mirrored to system properties. App processes cannot read the
     * preset JSON (SELinux), so the Zygisk app-capture hook reads these instead;
     * they are set (as root) alongside [ACTIVE_PRESET_FILE]. Names match the C++
     * Zygisk module (zygisk_liminspace.cpp).
     */
    const val PROP_ENABLED = "liminspace.dsp.enabled"
    const val PROP_BYPASS_VOICE = "liminspace.dsp.bypass_voice"
    const val PROP_PITCH = "liminspace.dsp.pitch"
    const val PROP_FORMANT = "liminspace.dsp.formant"
    const val PROP_GAIN = "liminspace.dsp.gain"
    const val PROP_PRESERVE_FORMANTS = "liminspace.dsp.preserve_formants"
    const val PROP_CRISPNESS = "liminspace.dsp.crispness"

    /**
     * Phase-6 effect chain, delivered to the Zygisk hook as GROUPED CSV props (one per category)
     * because PROP_VALUE_MAX is 92 bytes — a flat CSV of all params doesn't fit one prop. Each
     * prop's field ORDER is the contract shared with the native parser
     * (ksu-module/.../zygisk_liminspace.cpp parse_fx_props). The daemon instead reads the full JSON.
     */
    const val PROP_FX_GATE = "liminspace.dsp.fxgate"     // en,thresholdDb,attackMs,releaseMs
    const val PROP_FX_EQ = "liminspace.dsp.fxeq"         // en,lowDb,midDb,highDb,telephoneEn
    const val PROP_FX_MOD = "liminspace.dsp.fxmod"       // ringEn,carrierHz,ringMix,tremEn,tremRate,tremDepth,tremShape
    const val PROP_FX_DRIVE = "liminspace.dsp.fxdrive"   // distEn,drive,distMix
    const val PROP_FX_TIME = "liminspace.dsp.fxtime"     // echoEn,timeMs,feedback,mix
    const val PROP_FX_VERB = "liminspace.dsp.fxverb"     // verbEn,roomSize,damping,wet,width

    // Tier-2 grouped CSV props (same contract; names < 32 chars, each value < PROP_VALUE_MAX).
    const val PROP_FX_FILTER = "liminspace.dsp.fxfilter"   // filterEn,hpHz,lpHz,q
    const val PROP_FX_MOD2 = "liminspace.dsp.fxmod2"       // vibEn,vibRate,vibDepth,chorEn,chorRate,chorDepth,chorMix
    const val PROP_FX_FLANGER = "liminspace.dsp.fxflanger" // flanEn,flanRate,flanDepth,flanFb,flanMix
    const val PROP_FX_PHASER = "liminspace.dsp.fxphaser"   // phasEn,phasRate,phasDepth,phasFb,phasMix
    const val PROP_FX_WAH = "liminspace.dsp.fxwah"         // wahEn,sensitivity,baseHz,rangeHz,mix
    const val PROP_FX_CRUSH = "liminspace.dsp.fxcrush"     // crushEn,bits,downsample,mix
    const val PROP_FX_COMP = "liminspace.dsp.fxcomp"       // compEn,thresholdDb,ratio,attackMs,releaseMs,makeupDb

    // Tier-3 (channel-vocoder family) grouped CSV props.
    const val PROP_FX_FORMANT = "liminspace.dsp.fxformant" // formantEn,shift
    const val PROP_FX_VOCODER = "liminspace.dsp.fxvocoder" // vocEn,carrierHz,carrierType,mix
    const val PROP_FX_WHISPER = "liminspace.dsp.fxwhisper" // whisEn,mix

    // Phase 7 experimental (FFT spectral + phase-vocoder) grouped CSV props.
    const val PROP_FX_SPECTRAL = "liminspace.dsp.fxspectral" // robotEn,whisperEn,freezeEn,blurEn,blurAmt,specMix
    const val PROP_FX_AUTOTUNE = "liminspace.dsp.fxautotune" // en,strength
    const val PROP_FX_HARMON = "liminspace.dsp.fxharmon"     // en,interval1,interval2,mix
}
