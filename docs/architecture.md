# How LiminSpace works

[Back to the project overview](../README.md)

LiminSpace separates the controls from the audio processing. The Kotlin/Compose app
stores presets and the enabled state, manages the installed root module, and
controls the soundboard. Native C++ code in the module processes audio where the
active backend can access it. LiminSpace does not create a virtual microphone device
that every app can select.

## Voice DSP and soundboard

The shared [`Engine`](../ksu-module/src/main/cpp/src/liminspace_engine.cpp) processes
PCM audio. It applies configured voice effects and uses
[SoundTouch](https://codeberg.org/soundtouch/soundtouch) for pitch and tempo
processing. The effects chain supplies features such as EQ, gating, distortion,
echo, and reverb. Formant preservation is an approximation, not an independent
formant shifter or AI voice conversion.

The app decodes and prepares imported clips ahead of playback. On a backend
that supports the soundboard, the engine mixes clip audio with the microphone
signal after voice processing. **Original voice** skips voice effects but still
allows that mix. Turning LiminSpace off disables processing instead.

## App recordings and internet calls

| Backend | How it works | Limits |
| --- | --- | --- |
| **Zygisk** | Loads a native hook into compatible ARM64 app processes. Supported `AudioRecord` and AAudio paths can pass microphone buffers through the engine before the app encodes or sends them. | Depends on the Zygisk loader, Android audio ABI, and the capture API/format used by the app. |
| **Shared AudioFlinger capture** | Hooks a compatible audio-server input path and processes eligible PCM as Android's audio server reads it from the HAL. | Experimental and system-wide rather than per-app. It can affect multiple microphone consumers and does not cover paths that bypass the hooked input. |

These backends do not need the cellular kernel patches. For apps that record
through another process or use an unsupported path, having root or installing
the module is not enough to guarantee processing.

### System microphone voice conversion

**AI Functions → System microphone** uses the existing shared AudioFlinger backend
on ARM64. Install the matching LiminSpace root module and reboot so that backend can
claim the input path. Select an engine and its models, start live conversion,
then open a supported recorder or call app. One eligible PCM16 input
stream is converted at a time; Android can distribute that stream to multiple
consumers. Zygisk-only routes and SIM calls do not use this pipeline.

All engines run on-device in the same foreground service. The capture path
exchanges samples through bounded queues and never waits for inference.

- [RVC](../rvc_convert/README.md) runs ContentVec, pitch tracking and a generator.
  It uses 160 ms blocks with 120 ms of lookahead for 40-frame models or 40 ms for
  24-frame models. A QNN package can offload its INT8 decoder to Qualcomm Hexagon
  HTP after a runtime probe.
- [LLVC](llvc.md) runs a single CPU graph with explicit recurrent
  state. The graph runs at its declared rate (16, 32 or 48 kHz); capture audio is
  resampled only when needed. The reference configuration emits 52 ms blocks
  with 1 ms of lookahead.
- [MeanVC2](meanvc2.md) runs a 16 kHz CPU pipeline: log-mel features, Fast-U2++,
  a streaming DiT and Vocos. The 120+40 ms model ingests 160 ms PCM blocks;
  reference encoding is performed separately when the voice is created.

The capture worker resets model and resampling state on a new epoch.

The capture backend still buffers at least 160 ms before playing converted audio.
During warmup or an underrun, the active stream supplies silence. Stopping the service or losing its
heartbeat restores the previously configured capture behavior, which may send
unmodified microphone audio.

## Cellular calls

SIM calls use a vendor audio path to the modem that is separate from ordinary
app recording. The [`liminspaced`](../ksu-module/src/main/cpp/daemon) service selects
a compatible uplink based on the active call route and available kernel and
vendor interfaces. It prefers the legacy backend when that route qualifies.

| Route | Capture and uplink | What the kernel provides |
| --- | --- | --- |
| **Legacy ALSA** | Captures from a supported PCM route and sends processed audio through the vendor in-call music mixer. | A control to mute the stock modem microphone feed and, where supported, a control to rebuild the voice processing path. |
| **AudioReach / AGM, built-in microphone** | Uses a compatible VA (voice activation) capture path and submits processed PCM through a private AGM `Incall_Music` stream. | An observable call route and a time-limited LPASS codec TX mute lease. |
| **AudioReach / AGM, USB-C headset** | Uses a private, non-tunneled AGM capture graph and a private `Incall_Music` uplink. Requires compatible vendor AGM/ACDB graph definitions. | SPF interfaces to observe the call route, lease the stock USB uplink cutoff, and verify capture cleanup. |

On AGM routes, LiminSpace waits for fresh processed audio and an uplink buffer
completion before requesting the stock microphone cutoff. A buffer completion
does not prove what the other caller heard. If the route or microphone privacy
state becomes unsuitable, LiminSpace stops processing and attempts to restore the
stock route. It will not reopen a route after an unverified rollback. The kernel
lease is a fallback if the worker cannot release it. The original microphone
can still be audible at startup or during a route change; Android's microphone
mute and privacy controls are not intended to be bypassed.

### Kernel patches

Kernel patches expose route, mute, or recovery controls; they do not perform
voice effects themselves. Use source patches that match the device's kernel
and firmware. The [OnePlus Nord patch repository](https://github.com/Kukumba-777/avcrt_kernel_patches/tree/master/avicii-oneplus-nord-1)
documents the legacy controls. For Poco F6, the LPASS and SPF patches target the
Linux 6.1 **vendor audio modules tree**, not the main kernel source tree. The app
and module build do not compile or install these kernel patches.

An available kernel interface does not guarantee that the vendor graph, active
route, or connected accessory is compatible. Adding a new device may require
kernel work as well as changes to the audio backend.

## Source layout

| Directory | Responsibility |
| --- | --- |
| [`app/`](../app/) and [`feature/`](../feature/) | App navigation, floating window, presets, files, settings, and logs. |
| [`engine/`](../engine/) | Android-side engine API, root module integration, and diagnostics. |
| [`ksu-module/src/main/cpp/`](../ksu-module/src/main/cpp/) | Native DSP, capture hooks, and cellular daemon. |
| [`ksu-module/src/main/module/`](../ksu-module/src/main/module/) | Root module installation and boot scripts. |
