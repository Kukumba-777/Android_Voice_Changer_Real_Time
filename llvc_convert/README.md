# LLVC models for LiminSpace

LLVC runs on the phone as a self-contained streaming ONNX graph. LiminSpace supports
models trained at 16, 32, or 48 kHz. An RVC checkpoint cannot be exported directly
as LLVC: use RVC to generate target audio and train a separate LLVC student.

| Tool | Purpose |
| --- | --- |
| [`export_llvc.py`](export_llvc.py) | Export and verify a streaming ONNX model from LLVC weights and their matching config. |
| [`render_pairs.py`](render_pairs.py) | Render aligned training, validation, or held-out WAV pairs with an offline RVC teacher. |
| [`finetune_llvc.py`](finetune_llvc.py) | Distill an LLVC student with multi-resolution spectral loss and an optional buzz penalty. |
| [`finetune_llvc_gan.py`](finetune_llvc_gan.py) | Continue training with an audio discriminator, feature matching, and optional HuBERT loss. |
| [`prepare_hubert.py`](prepare_hubert.py) | Extract the waveform frontend from the official HuBERT Base LS960 checkpoint. |
| [`evaluate_llvc.py`](evaluate_llvc.py) | Compare streaming exports against held-out RVC targets and generate listening samples. |

## Phone setup

See [LLVC in LiminSpace](../docs/llvc.md) for model import, recording conversion,
and live microphone setup.

## Setup and export an existing checkpoint

Run all commands from the repository root. The examples use Linux, Python 3.13,
Git, curl, and CPU PyTorch. Use a fresh virtual environment. All downloaded
models, audio, experiment directories, and exports go under ignored `artifacts/`.

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install torch==2.11.0 torchaudio==2.11.0 --index-url https://download.pytorch.org/whl/cpu
python -m pip install -r llvc_convert/requirements.txt

WORK=artifacts/llvc
mkdir -p "$WORK"
git clone https://github.com/tothepoweroftom/LLVC_2.git "$WORK/llvc-src"
git -C "$WORK/llvc-src" checkout 1627c5d358cf9bb2b92b0ccc513d8b36807c923d
curl -fL -o "$WORK/G_500000.pth" \
  https://huggingface.co/KoeAI/llvc_models/resolve/ebfe8c0fdeb974a7eeb463b3abbc8ce42a0e3851/models/checkpoints/llvc/G_500000.pth

python llvc_convert/export_llvc.py "$WORK/G_500000.pth" \
  "$WORK/llvc-src/experiments/llvc/config.json" "$WORK/KoeAI.llvc.onnx" \
  --upstream "$WORK/llvc-src" --verify-blocks 128
```

For your own weights, substitute the generator checkpoint and the config from
the same run. The exporter checks whole-clip vs. streaming PyTorch, then checks
ONNX audio and cache states against PyTorch over consecutive blocks and verifies
finite output over the full run. It exports LiminSpace's `llvc-stream-v1` format with
the sample rate and context sizes in the metadata. The default `--chunk-factor 4`
produces 52 ms of audio per call for the reference configs (832, 1664, or 2496
samples at 16, 32, or 48 kHz). This is block size, not microphone latency.

## 1. Render RVC teacher pairs

Use mono WAV/FLAC recordings from several speakers with unique basenames in
`speaker-utterance` form. Use a separate input directory containing speakers
absent from both the training and validation corpora for the final held-out test.
[LibriSpeech](https://www.openslr.org/12/) and [CSTR VCTK 0.92](https://doi.org/10.7488/ds/2645)
are English-language examples (CC BY 4.0). For VCTK, credit Junichi Yamagishi,
Christophe Veaux, and Kirsten MacDonald, University of Edinburgh. Keep any
required notices with the data and use recordings and weights you have permission to use.

Get the pinned [RVC source checkout](../rvc_convert/README.md#setup) and put your
pitch-conditioned RVC inference checkpoint and encoder files in `$WORK`. The
renderer accepts RVC v1 (256 features) or v2 (768 features), a dynamic-length
ContentVec ONNX with 50 Hz features, and an RMVPE ONNX taking `[1, 128, frames]`
log-mel and returning `[1, frames, 360]` pitch salience. All rendering is local.

```sh
# Place recordings under $WORK/speech and separate test speakers under $WORK/test-speech.
python llvc_convert/render_pairs.py "$WORK/speech" "$WORK/pairs-16k" \
  --teacher "$WORK/teacher.pth" --contentvec "$WORK/contentvec.onnx" \
  --rmvpe "$WORK/rmvpe.onnx" --rate 16000 --train-limit 220 --val-limit 24

python llvc_convert/render_pairs.py "$WORK/test-speech" "$WORK/test-16k" \
  --teacher "$WORK/teacher.pth" --contentvec "$WORK/contentvec.onnx" \
  --rmvpe "$WORK/rmvpe.onnx" --rate 16000 --held-out
```

By default the development data is split by speaker into `train/` and `val/`;
`--held-out` writes only `test/`. `--speaker` selects a voice from a multi-speaker
RVC checkpoint. `--target-f0 275` enables the per-utterance pitch adaptation used
in the high-pitched Hu Tao experiments: it keeps the F0 contour and shifts its
median toward 275 Hz, by up to −3/+12 semitones. Omit the option to keep the
source pitch. Use the same teacher, speaker ID, and pitch settings for training
and test targets. Listen to rendered targets before training, since distortion
can transfer from the teacher to the student.

You can also provide existing aligned mono PCM16 pairs, for example
`train/s01-001_original.wav` and `train/s01-001_converted.wav`. Both files must
have the same sample count and the requested sample rate. For native 48 kHz
training, use `--rate 48000` with a native 48 kHz RVC teacher. Upsampling the
16 kHz teacher targets would supply no new high-frequency information.

## 2. Train the student

### Spectral baseline and native higher rates

```sh
python llvc_convert/finetune_llvc.py "$WORK/pairs-16k" "$WORK/student-16k" \
  --upstream "$WORK/llvc-src" --starting-point "$WORK/G_500000.pth" \
  --rate 16000 --steps 700
```

The script writes `G_*.pth` and `config.json` to a fresh experiment directory.
For 32/48 kHz, use pairs rendered at the matching rate and set `--rate 32000` or
`--rate 48000`. Starting from the reference 16 kHz model without
`--starting-config` widens the temporal filters before training. To continue a
same-rate student, pass both its `G_*.pth` and `--starting-config` from that run.
`--buzz-weight` optionally penalizes sustained frame-periodic energy above the
teacher's; it is disabled by default. Compare with the unmodified student since
reducing the proxy metric alone does not establish better speech.

### Short GAN fine-tuning

```sh
python llvc_convert/finetune_llvc_gan.py "$WORK/pairs-16k" "$WORK/student-gan" \
  --upstream "$WORK/llvc-src" --starting-point "$WORK/student-16k/G_700.pth" \
  --starting-config "$WORK/student-16k/config.json" --rate 16000 \
  --objective spectral --steps 100 --learning-rate 0.000003 --chunk-count 50
```

This is the short spectral + adversarial + feature-matching recipe used to
explore the cleaner-sounding 16 kHz GAN variant. The maintained trainer computes
the losses on the generated segment after trimming the left context. Use the
example as a starting point; it is not a guarantee of the same weights or sound
on different data or toolchain versions. The default `--objective mel` uses the
upstream LLVC mel objective and its `aux_mel.c` coefficient instead. The
discriminator and optimizer are initialized on each invocation; a starting
checkpoint transfers the generator weights.

### Optional HuBERT continuation (16 kHz)

```sh
curl -fL -o "$WORK/hubert_base_ls960.pt" \
  https://dl.fbaipublicfiles.com/hubert/hubert_base_ls960.pt
python llvc_convert/prepare_hubert.py "$WORK/hubert_base_ls960.pt" "$WORK/hubert-frontend.pt"

python llvc_convert/finetune_llvc_gan.py "$WORK/pairs-16k" "$WORK/student-hubert" \
  --upstream "$WORK/llvc-src" --starting-point "$WORK/student-gan/G_100.pth" \
  --starting-config "$WORK/student-gan/config.json" --rate 16000 \
  --objective mel --steps 200 --learning-rate 0.000003 --chunk-count 50 \
  --hubert-checkpoint "$WORK/hubert-frontend.pt"
```

The trainer also accepts the original HuBERT checkpoint directly; extraction
just saves a smaller weights-only file for repeated runs. No Fairseq install is
needed. LLVC's feature loss uses MSE on the frozen waveform CNN features, not
the transformer outputs. The reference config sets `aux_fairseq.c` to 100000.
Save and compare early checkpoints: in the Hu Tao run, step 20 matched the
previous GAN on held-out spectral distance, and later checkpoints scored slightly
worse. That comparison did not establish a HuBERT quality improvement.

## 3. Select and listen to the streaming export

Choose a checkpoint using validation data and listening tests. Export the
baseline and candidates, then compare them on the separate test set:

```sh
python llvc_convert/export_llvc.py "$WORK/student-gan/G_100.pth" \
  "$WORK/student-gan/config.json" "$WORK/GAN.llvc.onnx" \
  --upstream "$WORK/llvc-src" --verify-blocks 128

python llvc_convert/export_llvc.py "$WORK/student-hubert/G_20.pth" \
  "$WORK/student-hubert/config.json" "$WORK/HuBERT.llvc.onnx" \
  --upstream "$WORK/llvc-src" --verify-blocks 128

python llvc_convert/evaluate_llvc.py "$WORK/GAN.llvc.onnx" "$WORK/HuBERT.llvc.onnx" \
  --pairs "$WORK/test-16k/test" --rate 16000 --preview "$WORK/compare.wav"
```

`--preview` writes all outputs in model argument order, separated by silence;
`--preview-source` optionally takes a separate mono WAV. The evaluator uses each
model at its native rate and compares all outputs at the pair rate. For direct
spectral comparisons use matching model and pair rates. Phase-locked energy,
near-full-scale samples, and energy above 8.5 kHz (for 32/48 kHz pairs) are
diagnostics. Confirm intelligibility, timbre, metallic buzz, and live latency on
the target phone and languages before selecting a release voice.
