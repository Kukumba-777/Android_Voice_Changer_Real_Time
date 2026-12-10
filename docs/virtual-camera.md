# Virtual camera and avatars

LiminSpace can replace the image produced by the camera in other apps with a
tracked 2D or 3D avatar. The feature is experimental and aimed at rooted devices
with LSPosed. It does not install a camera HAL and it does not need a reboot
after every change.

## Requirements

- Android 11 or newer (`minSdk 30`).
- Root through KernelSU or Magisk.
- LSPosed installed and working.
- LiminSpace enabled in the LSPosed scope for every app whose camera should be
  replaced. The module does not hook apps that are not in the scope.
- The regular LiminSpace root module is not required for the virtual camera, but
  it is required for the other LiminSpace features.

## Enable it

1. Open **Studio → 2D/3D Models**.
2. Import a model:
   - **3D:** `.vrm`, `.glb`, or `.gltf`. VRM 0.x, VRM 1.0, and ordinary glTF
     humanoids are supported.
   - **2D:** a transparent `.png` or `.webp` bust, or use the built-in anime
     character without importing anything.
3. Pick a style:
   - **Anime face** replaces only the tracked face and keeps the camera image.
   - **2D character** draws a full bust that follows the head. If a PNG/WEBP is
     selected, it is composited instead of the built-in character.
   - **3D model** renders the selected VRM/GLTF through Filament and tracks the
     head with MediaPipe. Choose a camera or gradient background.
4. Turn on **Virtual camera**. LiminSpace asks for root, publishes
   `liminspace.vcam.enabled=1` and a session token through `setprop`. The
   renderer service starts when a scoped camera app connects. If Studio shows
   the host as hidden, use **Visible to other apps → Allow**, reopen LiminSpace
   after the reinstall, and enable the camera again. For a debug APK installed
   over ADB, you can apply the same flag during installation:

   ```sh
   adb install -r --force-queryable app/build/outputs/apk/debug/app-debug.apk
   adb push samples/avatars/Sendagaya_Shino.vrm /sdcard/Download/
   ```

5. In LSPosed, enable LiminSpace for the target app and force-stop that app.
   Open its camera again. The preview, video recordings, and (best effort) photo
   captures should use the avatar.

The system properties are:

```sh
getprop liminspace.vcam.enabled   # "1" when the hook is active
getprop liminspace.vcam.token     # shared with the exported renderer service
```

The Studio switch is the supported way to change them. If the properties are
missing, the hook stays completely passive and does not touch the camera.

## Native camera discovery status

The root module runs `liminspace_camera_probe --watch` independently of app
Zygote processes. It reports device properties for diagnostics, identifies
camera services from Android service names and SELinux domains, and logs changes
to their mapped camera libraries in `/data/adb/liminspace_camera.log`. AIDL and
HIDL library markers describe what is loaded; they do not prove which transport
is active. Detection does not use a list of SoCs or build fingerprints.

Run `bin/liminspace_camera_probe --once` from the installed module directory as
root to include clients with active sessions reported by `dumpsys media.camera`.
This ignores listener registrations, preloaded libraries and historical camera
events. If Android does not expose a recognized active-client list, the command
still prints the service inventory and returns a nonzero status.

Discovery is deliberately separate from interception. Zygisk app specialization
does not run inside init-started camera provider processes. The root module must
identify those processes and a backend adapter must match the running service,
loaded library, symbols, ABI, and Android version before attaching. Unknown or
ambiguous layouts must remain pass-through.

The Android camera stack has several distinct boundaries:

- Camera1 clients normally pass through `cameraserver` and the legacy camera
  HAL.
- Camera2 and CameraX clients send stream buffers through `cameraserver` to a
  provider. Android 13+ supports AIDL camera HAL, while HIDL providers remain
  supported on upgraded devices.
- Some vendor camera applications use private vendor interfaces or additional
  camera processes. Discovering a provider library does not prove that its
  capture ABI is compatible with a hook.
- The AOSP camera-service `ICameraService.injectCamera` path replaces a session
  with an external camera and requires an available external-camera provider;
  it is not a generic permission-free hook for arbitrary apps.

The native probe provides read-only diagnostics. The existing LSPosed
Camera1/Camera2 renderer is the camera replacement backend.

## References

- [AOSP Camera HAL architecture and HAL3 request/result contract](https://source.android.com/docs/core/camera/camera3)
- [AOSP `camera3.h` public device/module structures](https://android.googlesource.com/platform/hardware/libhardware/+/refs/heads/master/include/hardware/camera3.h)
- [AOSP `ICameraService.injectCamera` declaration](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/camera/aidl/android/hardware/ICameraService.aidl)
- [AOSP CameraService injection implementation](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/services/camera/libcameraservice/CameraService.cpp)
- [VirtCam Camera1/Camera2 application hook points](https://github.com/wrlu/VirtCam)

## How it works

```
target app process                         LiminSpace app process
┌──────────────────────────────┐           ┌──────────────────────────────┐
│ Camera2 / CameraX / Camera1  │           │ VcamHostService              │
│   real camera ──► YUV sink   │  input    │   SharedMemory (I420)        │
│        │                     │ ────────► │   MediaPipe Face Landmarker  │
│        ▼                     │           │   2D Canvas / Filament 3D    │
│   VcamBridge                 │  output   │   SharedMemory (RGBA)        │
│        │                     │ ◄──────── │                              │
│        ▼                     │           └──────────────────────────────┘
│ VirtualSurfaceRenderer (EGL) │
│   original preview / encoder │
│   / photo surfaces           │
└──────────────────────────────┘
```

- The LSPosed entry point is
  `dev.liminspace.engine.vcam.xposed.LiminSpaceXposedEntry`, listed in
  `app/src/main/assets/xposed_init`.
- Camera2 sessions are rewritten so the real camera writes into a private
  `ImageReader`. The app's original preview and encoder surfaces are painted by
  an EGL compositor in the hooked process.
- Camera1 preview textures and displays are replaced with a private
  `SurfaceTexture`; preview callbacks are forwarded as NV21 and the original
  `SurfaceTexture`/`Surface` is repainted with EGL.
- The app-side service owns the avatar pipeline. MediaPipe returns 478
  landmarks, 52 blendshapes, and a transformation matrix. 2D styles are drawn
  with Canvas; 3D models are rendered offscreen with Filament and read back
  into the shared RGBA frame.
- Frames use a single-producer/single-consumer seqlock: the sequence number is
  written last, and both sides drop frames that were overwritten while being
  copied. No Binder call is made per frame.

## Importing 3D models

Filament's `gltfio` loads GLB and glTF 2.0. VRM is glTF with an extension, so
both VRM 0.x and VRM 1.0 load through the same path. LiminSpace detects the VRM
version from the GLB JSON chunk and rotates VRM 0.x models 180° so they face the
camera.

The rig is matched heuristically by bone names, including:

- VRM 0.x: `J_Bip_C_Hips`, `J_Bip_C_Spine`, `J_Bip_C_Chest`, `J_Bip_C_Head`,
  `J_Bip_L_UpperArm`, and so on.
- VRM 1.0: `hips`, `spine`, `chest`, `head`, `leftUpperArm`, and so on.
- Mixamo-style names such as `mixamorig:Head` and
  `mixamorig:LeftArm`.

Missing bones are skipped, so a plain GLB still renders and follows the camera
through its root transform. Morph targets are matched for blink (`Fcl_EYE_Close`,
`Blink`, `eyeBlink*`), jaw (`Fcl_MTH_A`, `JawOpen`, `mouthOpen`), and smile
(`MouthSmile`, `Fcl_MTH_Joy`). A model without facial morphs still gets head
pose and idle motion.

A sample model ([source and license](../samples/avatars/README.md)) is kept outside the APK in
`samples/avatars/Sendagaya_Shino.vrm` for local testing. Import it with the
Studio button to test the same import flow used for any other model.

## Limitations

- **ImageAnalysis / QR scanners / CameraX analyzers stay on the real camera.**
  This is deliberate so barcode scanning, face analysis inside other apps, and
  camera-based measurements keep working. They see the real world, not the
  avatar.
- **JPEG photos are best effort.** The hook replaces the JPEG bytes after the
  real capture when the rendered frame fits into the app's buffer. Some apps
  read the photo through a different path and keep the real image.
- **Native camera users are not covered.** Apps that bypass `android.hardware`
  and talk to a vendor camera service directly, or that use a system camera
  provider with its own surface pipeline, may not be intercepted.
- **Surface combinations vary by device.** The hook keeps one private YUV sink
  and leaves app-owned `ImageReader`s untouched, but some HALs still reject the
  rewritten session. If the app falls back to a black preview, disable the
  virtual camera for that app in LSPosed.
- **The host serves one client at a time.** Parallel connections and specialized
  Camera2 sessions (high speed, reprocessing, or physical-camera outputs) are
  not part of the supported workflow.
- **3D performance depends on the device.** Filament renders at 540×960 and the
  app composites into a 720×1280 output with MediaPipe tracking. Older devices
  may not sustain 24 fps. The Studio preview is intentionally smaller.
- **Transparent 3D backgrounds are not exposed as a setting yet.** The renderer
  clears to transparent and composites over the camera or gradient background.
  If a driver ignores the alpha channel, use the gradient background.
- **A reboot does not keep the virtual camera on.** The properties are runtime
  state; enable it again from Studio after a reboot.

## Troubleshooting

- Check that LSPosed shows LiminSpace as a module and that the target app is in
  its scope. Scope changes usually require force-stopping the target app.
- `adb logcat -s LiminSpaceVcam` shows hook installation, handshake, session
  rewriting, and EGL errors.
- `su -c 'tail -n 100 /data/adb/liminspace_camera.log'` shows runtime camera
  process/library discovery from the root module.
- `adb shell getprop liminspace.vcam.enabled` should be `1`. If it is `0` or
  empty, use the Studio switch and check the root prompt.
- If Studio says the renderer is waiting, open the target app's camera; the
  service starts its render loop when the first frame arrives.
- If the preview is green or has swapped colors, file an issue with the device
  model, GPU, and a `logcat` capture.
- If a 3D model does not load, try exporting it as GLB with embedded textures.
  External textures and `.gltf` files that reference files outside the imported
  document are not resolved.

## Privacy

The real camera frames are copied only into the renderer's private shared
memory. They are not uploaded or written to disk. The avatar frames are sent
back to the hooked app's own surfaces. The exported service accepts a token
published through a root-set system property; it does not expose the real
camera feed. The token is readable by the camera hook and is not an OS-level
permission or an LSPosed scope check.
