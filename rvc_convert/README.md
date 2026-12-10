# RVC models for LiminSpace

In **AI Voice**, import local `.onnx` or `.rvcpack` files or download them from direct HTTPS links.
Select an ONNX ContentVec encoder and a pitch-conditioned RVC voice. RVC v1 needs
the projected 256-channel features; v2 needs 768 channels. The encoder must take
16 kHz mono float32 audio and return `[1, frames, channels]` features at 50 Hz.
The app tests the pair at startup and derives the generator's sample rate from
its output. YIN provides pitch; there is no separate pitch model to download.

## Setup

Run the commands from the LiminSpace repository root. Use Linux, Git, and Python 3.13.
If the [LLVC environment](../llvc_convert/README.md#setup-and-export-an-existing-checkpoint)
is already active, use it and skip the environment setup below. The RVC source
checkout is also used by the LLVC pair renderer.

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install torch==2.11.0 --index-url https://download.pytorch.org/whl/cpu
python -m pip install -r rvc_convert/requirements.txt

git clone --branch 2.2.231006 https://github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI.git rvc_convert/rvc
git -C rvc_convert/rvc checkout 9f2f0559e6932c10c48642d404e7d2e771d9db43
mkdir -p artifacts/rvc
```

Keep input weights, ContentVec, calibration clips, and all generated files under
`artifacts/rvc/` or another directory outside version control. The exporter only
imports the model definitions from the upstream checkout; the WebUI and its full
dependency set are unnecessary.

## CPU ONNX export

Place the pitch-conditioned `.pth` inference checkpoint in `artifacts/rvc/`:

```sh
python rvc_convert/export_rvc.py artifacts/rvc/voice.pth artifacts/rvc/voice.onnx
```

`--speaker N` selects a speaker when exporting a multi-speaker checkpoint. The
default speaker is `0`. Use `--upstream PATH` if your RVC source is elsewhere. The
script loads weights with PyTorch's restricted loader and verifies the exported
graph with ONNX Runtime before publishing the file. Copy the resulting ONNX file
to the phone or host it at an HTTPS URL. For existing 200-frame-only ONNX voices,
recording conversion is available; live use requires re-exporting the original
checkpoint. Retrieval indexes and pitch-free RVC checkpoints are not supported.

## Qualcomm Hexagon live export

```sh
python rvc_convert/export_rvc.py artifacts/rvc/voice.pth artifacts/rvc/voice.rvcpack --qnn \
  --contentvec artifacts/rvc/contentvec.onnx \
  --calibration artifacts/rvc/speech1.wav --calibration artifacts/rvc/speech2.wav
```

Use mono PCM16 WAV clips covering the speech and pitch range the voice will run
on. Calibration and validation run on the computer, without sending audio to a
service. Import the `.rvcpack` as the voice and select its matching ContentVec
ONNX as the encoder. The package includes a 40-frame FP32 generator and a
24-frame split live graph. The app keeps ContentVec on CPU and automatically
enables the INT8 decoder only after verifying QNN HTP execution on the device.
Start live conversion to see the selected backend in **AI Voice**. If hardware
validation fails, the app uses the CPU generator from the same file. Recording
conversion and plain `.onnx` voices use CPU inference.

[`export_rvc_qnn.py`](export_rvc_qnn.py) is called by `export_rvc.py --qnn`.
It handles calibration, decoder quantization, validation, and packaging. It
has no standalone CLI. The desktop checks use CPU ONNX Runtime; HTP execution
is tested by the app on the target Android device.

If an older export sounds metallic on CPU as well as in live mode, re-export
from the original `.pth`. The current exporter integrates NSF phase at the
frame rate to avoid spurious phase wraps in older exported graphs. Existing
`.onnx` and `.rvcpack` files still load; updating the APK alone does not rewrite
their graphs.

## Export regression check

[`test_nsf_export.py`](test_nsf_export.py) checks exported NSF phase around
voiced/unvoiced transitions at the supported generator rates. It needs no
voice checkpoint or audio files:

```sh
python -m unittest discover -s rvc_convert -p 'test_*.py' -v
```

The legacy `export_sb.py` entry point forwards to the supported exporter. With
no arguments it reads `SpongeBobSquarePants.pth` and writes `SpongeBob.onnx` in
the current directory. For new models, use `export_rvc.py` directly.

[System microphone compatibility](../docs/architecture.md#system-microphone-voice-conversion)

[Snapdragon 8s Gen 3: latency and precision measurements](../docs/rvc-performance.md)

For the LLVC engine, see the separate [LLVC guide](../llvc_convert/README.md).
RVC weights can generate training audio for LLVC but cannot be exported as LLVC weights.
