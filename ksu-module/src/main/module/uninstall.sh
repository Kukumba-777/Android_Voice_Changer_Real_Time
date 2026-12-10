#!/system/bin/sh
# Only remove LiminSpace's playback files; leave the app's library and backups alone.
CAMERA_PROBE_PID=/data/adb/liminspace_camera_probe.pid
camera_probe_pid=$(cat "$CAMERA_PROBE_PID" 2>/dev/null)
if [ -n "$camera_probe_pid" ] && [ -r "/proc/$camera_probe_pid/cmdline" ] &&
   tr '\000' ' ' < "/proc/$camera_probe_pid/cmdline" | grep -Fq "/liminspace_camera_probe"; then
    kill "$camera_probe_pid" 2>/dev/null
fi
rm -f "$CAMERA_PROBE_PID" /data/adb/liminspace_camera.log

SOUND=/data/liminspace_sound
rm -f "$SOUND/clip.pcm" "$SOUND/playback" "$SOUND/.link-pending" "$SOUND/.playback-pending" "$SOUND"/.clip-*.pcm
rm -f "$SOUND/cache-v2"/*.pcm "$SOUND/cache-v2"/.build-*.pcm
rmdir "$SOUND/cache-v2" 2>/dev/null || true
rmdir "$SOUND" 2>/dev/null || true
rm -f /data/liminspace_rvc/stream-v1 /data/liminspace_rvc/.pending-v1
rmdir /data/liminspace_rvc 2>/dev/null || true
