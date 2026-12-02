# AVCRT — Android Voice Changer Real Time

AVCRT changes the sound of your microphone in real time on rooted Android
devices. Use it to apply voice presets or mix soundboard clips into compatible
recordings and calls. The Android app controls presets, effects, and playback;
the KernelSU/Magisk module processes the audio. Processing runs on the device.

## What works

| Feature | Current support |
| --- | --- |
| **Voice presets and effects** | Built-in and custom presets with pitch, EQ, gain, and effects such as echo and reverb. **Original voice** bypasses voice effects while keeping the soundboard available. |
| **App recordings and VoIP** | Works on supported microphone paths. Processed audio has been confirmed in saved recordings from Camera, Telegram, and Recorder. That does not guarantee support for every app version or VoIP call. |
| **Soundboard** | Import clips and play them from the floating window. Audio is mixed into the microphone stream, not played through the phone speaker. |
| **Cellular (SIM) calls** | Works on specific routes with matching kernel patches. Support depends on the call audio path, not just the phone model. |
| **AI voice conversion (experimental)** | Choose [RVC](rvc_convert/README.md), [LLVC](docs/llvc.md), or [MeanVC2](docs/meanvc2.md) under **AI Voice**. The engines support recordings and the experimental [AudioFlinger live microphone path](docs/architecture.md#system-microphone-voice-conversion). |

### AI voice conversion status

AI voice conversion is **experimental and still in development**. Recordings
work with all three engines, but live system-microphone conversion uses the
separate shared AudioFlinger backend, not the Zygisk app hook. It processes one
compatible PCM16 AudioFlinger input stream at a time; camera, recorder, and
other apps are covered only when they use that path. Zygisk-only capture paths
and SIM calls do not use this pipeline. When the AudioFlinger backend is active,
Zygisk processing steps aside to avoid double processing. The regular module is
required; the cellular-only module does not include this backend. Expect
latency, buffering, unsupported formats, and device-dependent performance.

## Confirmed devices for SIM calls

| Device | Confirmed routes | Requirements |
| --- | --- | --- |
| **OnePlus Nord 1** (`avicii`) | Legacy cellular audio route | [AVCRT patches for the vendor Linux 4.19 kernel](https://github.com/Kukumba-777/avcrt_kernel_patches/tree/master/avicii-oneplus-nord-1). |
| **Xiaomi Poco F6** (`peridot`) | Built-in handset microphone and USB-C headset microphone on compatible routes; experimental | [AVCRT patches for the vendor Linux 6.1 audio modules](https://github.com/Kukumba-777/avcrt_kernel_patches/tree/master/peridot-xiaomi-poco-f6) and compatible Qualcomm AudioReach/AGM firmware. |

These are confirmed device and route combinations, not a model allowlist or a
guarantee for every firmware, accessory, or speakerphone mode. Other devices can
use the same backend if their kernel and audio stack expose the required
interfaces. Ordinary app recording does not require the SIM-call patches.
See the [AVCRT kernel patches repository](https://github.com/Kukumba-777/avcrt_kernel_patches)
for patch files and application instructions, and the
[cellular routing overview](docs/architecture.md#cellular-calls) for how AVCRT uses them.

> **Experimental:** Modules and kernel patches can cause audio glitches, brief
> returns to the original microphone, or loss of call audio. Keep a known-good
> boot image and a recovery plan before installing a patched kernel. Do not
> install patches or kernel images intended for a different device.

## Quick start

1. Use an ARM64 device running **Android 11 or newer** with **KernelSU or Magisk**.
2. Install the APK, grant root access, choose **Install module**, and reboot.
   For Zygisk app capture, make sure a compatible Zygisk loader is active.
3. Select a preset, turn on **System voice changer**, and start a new recording
   or supported call. For soundboard playback, import a clip in **Files → Sounds**
   and use **Sounds** in the floating window.

See the [user guide](docs/user-guide.md) for choosing a module, updating,
backing up, and troubleshooting.

## Build from source

Use JDK 17 and the Android SDK, NDK, and CMake versions specified in
[`gradle/libs.versions.toml`](gradle/libs.versions.toml). From the repository root:

```sh
./gradlew :app:assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. It
includes the root module ZIPs. See the [build guide](docs/build.md) for setup,
artifact locations, and the SDK setup script.

## Documentation

- [User guide](docs/user-guide.md) — installation, presets, soundboard, backups,
  and troubleshooting.
- [How AVCRT works](docs/architecture.md) — DSP, Zygisk, shared AudioFlinger
  capture, cellular routing, and kernel patches.
- [Build guide](docs/build.md) — toolchain, Gradle commands, and module packages.
- [RVC conversion](rvc_convert/README.md) — checkpoint export to CPU ONNX or a calibrated Qualcomm `.rvcpack`.
- [LLVC voice setup](docs/llvc.md) — import a voice, convert recordings, and use the system microphone.
- [LLVC conversion and distillation](llvc_convert/README.md) — render teacher pairs, train and evaluate students, and export streaming ONNX.
- [MeanVC2 voice setup](docs/meanvc2.md) — create and import voice profiles on-device.

Downloaded weights, datasets, generated model files, listening samples, debug
builds, and logs are local outputs. Use the ignored `artifacts/` directory for
model work and keep those files out of commits.
