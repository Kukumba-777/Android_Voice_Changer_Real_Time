#!/system/bin/sh
# post-fs-data.sh — early boot. Data dir + sentinels, and mirror the active preset
# into liminspace.dsp.* system properties so the Zygisk app-capture hook has the config
# from boot (app processes can't read the JSON; props don't survive reboot).
MODDIR=${0%/*}
DATA=/data/local/tmp/liminspace
PRESET="$DATA/active_preset.json"

# Distinguish a skipped module from one that reached early boot only.
if BOOT=$(cat /proc/sys/kernel/random/boot_id) && [ -n "$BOOT" ]; then
    (umask 077; printf '%s\n' "$BOOT" > /data/adb/liminspace_early_boot)
fi

mkdir -p "$DATA"; chmod 0755 "$DATA"
[ -f "$DATA/engine_state" ] || { echo off > "$DATA/engine_state"; chmod 0644 "$DATA/engine_state"; }
rm -f /data/adb/liminspace_install_pending 2>/dev/null

# Persistent PCM on disk. Only the published hard link is visible to capture clients.
SOUND=/data/liminspace_sound
mkdir -p "$SOUND" && chmod 0711 "$SOUND"
rm -f "$SOUND/clip.pcm" "$SOUND/playback" "$SOUND/.link-pending" "$SOUND/.playback-pending" "$SOUND"/.clip-*.pcm
mkdir -p "$SOUND/cache-v2" && chmod 0700 "$SOUND/cache-v2"
rm -f "$SOUND/cache-v2"/.build-*.pcm
if [ -d "$MODDIR/zygisk" ] || [ -f "$MODDIR/bin/liminspace_inject" ]; then
    chcon u:object_r:liminspace_sound_file:s0 "$SOUND"
fi

# The AF claim is non-persistent; only an installed hook publishes it.
rm -f /data/liminspace_rvc/stream-v1 /data/liminspace_rvc/.pending-v1

# Clear only LiminSpace's dedicated mute control. Topology is deliberately not restored
# from stale values because ownership cannot be proven across a daemon crash.
"$MODDIR/bin/liminspaced" --unmute >/dev/null 2>&1 &

# mirror active_preset.json -> props (single-line JSON; grep the fields)
if [ -f "$PRESET" ]; then
    jget() { grep -o "\"$1\":[-0-9.]*" "$PRESET" 2>/dev/null | head -1 | cut -d: -f2; }
    en=$(grep -o '"enabled":[a-z]*' "$PRESET" | head -1 | cut -d: -f2); [ "$en" = true ] && en=1 || en=0
    pf=$(grep -o '"preserveFormants":[a-z]*' "$PRESET" | head -1 | cut -d: -f2); [ "$pf" = false ] && pf=0 || pf=1
    setprop liminspace.dsp.enabled "$en"
    bypass=$(grep -o '"bypassVoice":[a-z]*' "$PRESET" | head -1 | cut -d: -f2)
    [ "$bypass" = true ] && bypass=1 || bypass=0
    setprop liminspace.dsp.bypass_voice "$bypass"
    setprop liminspace.dsp.pitch "$(jget pitchSemitones)"
    setprop liminspace.dsp.formant "$(jget formantSemitones)"
    setprop liminspace.dsp.gain "$(jget gainDb)"
    setprop liminspace.dsp.preserve_formants "$pf"
    setprop liminspace.config.revision "$(jget revision)"
fi
