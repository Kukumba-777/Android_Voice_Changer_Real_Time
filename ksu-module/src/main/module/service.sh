#!/system/bin/sh
# service.sh — Magisk/KSU late_start service. Launches the LiminSpace cellular
# voice-changer daemon supervisor and returns immediately (never blocks boot).
#
# The daemon (bin/liminspaced) is self-managing: it idles until the app enables the
# engine (active_preset.json "enabled":true) AND a cellular call is up, then
# engages a clean voice replace, and disengages + restores on call-end/disable.
# The supervisor attempts to clear the dedicated LiminSpace mute control via
# `liminspaced --unmute`. It intentionally does not reconstruct HAL routing after a crash:
# mixer edits are ownership-journaled only in daemon memory, so blind restoration could
# overwrite a route concurrently claimed by the audio HAL. A device-level audio-service
# restart/reboot is the safe way to force a full HAL rebuild after a daemon crash mid-route.

MODDIR=${0%/*}
BIN="$MODDIR/bin/liminspaced"
LOG=/data/adb/liminspace_daemon.log
CAMERA_LOG=/data/adb/liminspace_camera.log
CAMERA_PROBE_PID=/data/adb/liminspace_camera_probe.pid
BOOT_FILE=/data/adb/liminspace_service_boot

[ -x "$BIN" ] || exit 0
BOOT=$(cat /proc/sys/kernel/random/boot_id) || exit 1
[ -n "$BOOT" ] || exit 1
if [ "$(cat "$BOOT_FILE" 2>/dev/null)" != "$BOOT" ]; then
    umask 077
    : > "$LOG" || exit 1
    printf '%s\n' "$BOOT" > "$BOOT_FILE" || exit 1
fi

# Derive the optional shared-HAL payload. Only the installed hook can claim
# the backend. A daemon attempt or restart must not overwrite that claim.
LIMINSPACE_AF_PAYLOAD=
for payload in "$MODDIR"/system/lib*/libliminspace_afhook.so; do
    [ -f "$payload" ] || continue
    if [ -n "$LIMINSPACE_AF_PAYLOAD" ]; then LIMINSPACE_AF_PAYLOAD=; break; fi
    LIMINSPACE_AF_PAYLOAD=${payload#"$MODDIR"}
done
export LIMINSPACE_AF_PAYLOAD

# Track camera services started by init and changes to their mapped libraries.
CAMERA_PROBE="$MODDIR/bin/liminspace_camera_probe"
if [ -x "$CAMERA_PROBE" ]; then
    camera_probe_pid=$(cat "$CAMERA_PROBE_PID" 2>/dev/null)
    if [ -n "$camera_probe_pid" ] && [ -r "/proc/$camera_probe_pid/cmdline" ] &&
       tr '\000' ' ' < "/proc/$camera_probe_pid/cmdline" | grep -Fq "$CAMERA_PROBE"; then
        :
    else
        (umask 077; exec "$CAMERA_PROBE" --watch > "$CAMERA_LOG" 2>&1) &
        echo $! > "$CAMERA_PROBE_PID"
    fi
fi

supervise() {
    # Clear any stale mute from a previous unclean shutdown.
    "$BIN" --unmute >> "$LOG" 2>&1
    while true; do
        echo "$(date '+%H:%M:%S') supervisor: starting liminspaced" >> "$LOG"
        "$BIN" >> "$LOG" 2>&1
        # Daemon exited (clean stop, crash, kill) — clear LiminSpace mute, then respawn.
        "$BIN" --unmute >> "$LOG" 2>&1
        sleep 3
    done
}

supervise &
