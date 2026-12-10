# LLVC in LiminSpace

[Back to the project overview](../README.md)

LLVC converts speech on the device using a single streaming ONNX model on the
CPU. LiminSpace supports LLVC models at **16, 32, and 48 kHz**. No separate
ContentVec, RMVPE, or HuBERT model is needed on the phone.

## Import and test a voice

1. Copy an LiminSpace-compatible `*.llvc.onnx` file to your phone. It must use the
   `llvc-stream-v1` format; changing the extension of another ONNX model does
   not make it compatible.
2. Open **AI Functions → Engine → LLVC**. Set **LLVC rate** to the rate the model was
   exported for, then tap **Import model** and select the file under **Choose
   voice model**. The selected rate must match the model metadata.
3. Tap **Record → Stop → Convert → Result** to hear the converted voice. Use
   **Original** to compare it with the input, or **Save WAV** to keep the result.
   LiminSpace saves the WAV at 48 kHz even when the model runs at a lower rate.

## Use LLVC on the system microphone

1. Install the matching LiminSpace root module with
   [AudioFlinger capture](architecture.md#system-microphone-voice-conversion)
   and reboot.
2. With the voice selected, tap **Start live** under **System microphone · LLVC**.
3. Start a new recording in a supported app. If LiminSpace keeps waiting for capture,
   try a recorder that uses the supported AudioFlinger input route. SIM calls
   and Zygisk-only capture paths do not use this live conversion pipeline.

The reference LLVC exports produce 52 ms of audio per block. That is the model's
block size; microphone latency also includes capture buffering and processing.

## Export or train a model

See the [LLVC conversion and distillation guide](../llvc_convert/README.md)
to export a compatible ONNX from LLVC weights and their matching config. The
guide also covers rendering training pairs with an RVC teacher, training an
LLVC student, and comparing exported voices. An RVC checkpoint cannot be
imported directly as LLVC.
