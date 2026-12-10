# MeanVC2 in LiminSpace

[Back to the project overview](../README.md)

## Create or import a voice

1. Open **AI Functions → Engine → MeanVC2 → Create voice from WAV**.
2. Pick a mono or stereo PCM16 WAV with 2–10 seconds of clean speech in the
   target voice. Avoid music, effects, and other speakers. If the recording is
   longer, the app uses only the first 10 seconds.
3. The first setup downloads about 460 MB of model weights. LiminSpace processes the
   WAV on the device and saves the voice as a `.meanvc2pack`. The reference
   recording is never uploaded, and the downloaded weights are reused when you
   create another voice.

If you already have a `.meanvc2pack`, choose **Import model** and select it
under **Choose voice model**. Importing a ready-made package does not require
downloading the speaker encoder. Use **Export selected voice file** to move a
voice to another device. Each package contains the voice profile and four
streaming ONNX graphs (about 57 MB total). MeanVC2 does not use ContentVec,
RVC checkpoints, or `.llvc.onnx` files.

## Convert a recording or use the system microphone

Select a voice and tap **Record → Stop → Convert → Result** to hear it. For
live conversion, install the LiminSpace root module with compatible
[AudioFlinger capture](architecture.md#system-microphone-voice-conversion) and
reboot. Tap **Start live** under **System microphone · MeanVC2**, then start a
new recording in a supported app.

## Pitch, synthesis steps, and language

- **Transpose** shifts the converted voice by up to ±12 semitones without
  changing tempo. A nonzero shift adds buffering in live mode.
- **Synthesis steps** defaults to 2. Use 1 to reduce live CPU load, or try 3 on
  a recording to compare quality. More steps do not guarantee clearer speech.
- The published weights were trained and evaluated on Mandarin speech, as
  described in [the MeanVC2 paper, §4.1](https://arxiv.org/html/2606.09050v1#S4.SS1).
  MeanVC2 can alter Russian speech sounds and word stress even with a Russian
  reference. If Russian pronunciation matters, compare the result with an RVC
  voice model trained on Russian speech.

## Model and licenses

LiminSpace uses the **120+40 ms** variant of [MeanVC2](https://github.com/ASLP-lab/MeanVC2)
from [kiarina's streaming ONNX export](https://huggingface.co/kiarina/MeanVC2-ONNX/tree/2db97430c6e315a819daa30e255e14615205a3d1).
The speech encoder, DiT, and vocoder use INT8 weights and run on the CPU. The
model takes 160 ms input blocks and synthesizes audio at 16 kHz. Live mode
buffers at least 320 ms of converted audio before playing it to accommodate
uneven model output. End-to-end latency depends on the device.

The conversion models are distributed under Apache 2.0. The WavLM-Large +
ECAPA-TDNN speaker encoder is distributed under CC BY-SA 3.0. It is only used
to create voice profiles and is not included in exported packages. See the
[NOTICE](../engine/rvc/src/main/assets/meanvc2/NOTICE) and
[license texts](../engine/rvc/src/main/assets/meanvc2/).
