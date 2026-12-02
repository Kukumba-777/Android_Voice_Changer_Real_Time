#!/usr/bin/env python3
"""Render time-aligned LLVC training pairs using an offline RVC teacher."""

import argparse
import math
import random
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

import numpy as np
import onnxruntime as ort
import soundfile as sf
import torch
import torchaudio
from scipy.signal import resample_poly

ENCODER_RATE = 16000
HOP = 160
RVC_RATES = {"32k": 32000, "40k": 40000, "48k": 48000}


def resample(audio, source_rate, target_rate):
    if source_rate == target_rate:
        return audio
    common = math.gcd(source_rate, target_rate)
    return resample_poly(audio, target_rate // common, source_rate // common).astype(np.float32)


def cpu_session(path, threads):
    options = ort.SessionOptions()
    options.intra_op_num_threads = threads
    options.add_session_config_entry("session.intra_op.allow_spinning", "0")
    options.enable_cpu_mem_arena = False
    return ort.InferenceSession(str(path), options, providers=["CPUExecutionProvider"])


class Teacher:
    def __init__(self, args):
        sys.path.insert(0, str(args.upstream.resolve()))
        from infer.lib.infer_pack.models import SynthesizerTrnMs256NSFsid, SynthesizerTrnMs768NSFsid

        checkpoint = torch.load(args.teacher, weights_only=True, map_location="cpu")
        version = checkpoint.get("version", "v1")
        if version not in ("v1", "v2") or checkpoint.get("f0", 1) not in (1, "1", True):
            raise ValueError("Expected a pitch-conditioned RVC v1/v2 inference checkpoint")
        weights = checkpoint["weight"]
        config = list(checkpoint["config"])
        config[-3] = weights["emb_g.weight"].shape[0]
        if not 0 <= args.speaker < config[-3]:
            raise ValueError("Speaker ID outside the checkpoint's embedding table")
        self.rate = RVC_RATES.get(config[-1], config[-1])
        if self.rate not in RVC_RATES.values() or math.prod(config[12]) * 100 != self.rate:
            raise ValueError("RVC sample rate and generator hop do not match")
        if args.rate > self.rate:
            raise ValueError("Use an RVC teacher with a native rate at least as high as --rate")
        generator = SynthesizerTrnMs256NSFsid if version == "v1" else SynthesizerTrnMs768NSFsid
        self.width = 256 if version == "v1" else 768
        self.model = generator(*config, is_half=False).eval()
        del self.model.enc_q
        self.model.load_state_dict({key: value for key, value in weights.items() if not key.startswith("enc_q.")})
        self.model.dec.remove_weight_norm()
        self.model.flow.remove_weight_norm()
        self.speaker = torch.tensor([args.speaker])
        self.target_f0 = args.target_f0
        self.encoder = cpu_session(args.contentvec, args.threads)
        self.pitch = cpu_session(args.rmvpe, args.threads)
        self.encoder_input, = self.encoder.get_inputs()
        self.pitch_input, = self.pitch.get_inputs()
        if len(self.encoder_input.shape) not in (2, 3):
            raise ValueError("ContentVec needs a rank 2 or 3 waveform input with dynamic length")
        self.mel = torchaudio.functional.melscale_fbanks(
            513, 30, 8000, 128, ENCODER_RATE, norm="slaney", mel_scale="htk")
        self.window = torch.hann_window(1024)

    def estimate_pitch(self, audio):
        magnitude = torch.stft(torch.from_numpy(audio), 1024, HOP, window=self.window, return_complex=True).abs()
        mel = torch.log((self.mel.T @ magnitude).clamp_min(1e-5)).numpy()
        count = mel.shape[-1]
        mel = np.pad(mel, ((0, 0), (0, -count % 32)), mode="reflect")
        salience = self.pitch.run(None, {self.pitch_input.name: mel[None]})[0]
        if salience.ndim != 3 or salience.shape[0] != 1 or salience.shape[1] < count or salience.shape[2] != 360:
            raise RuntimeError("RMVPE output must contain [1, frames, 360] pitch salience")
        salience = salience[0, :count]
        bins = np.clip(salience.argmax(axis=1)[:, None] + np.arange(-4, 5), 0, 359)
        weights = np.take_along_axis(salience, bins, axis=1)
        cents = 1997.3794084376191 + 20 * (weights * bins).sum(axis=1) / weights.sum(axis=1).clip(1e-8)
        hz = np.where(salience.max(axis=1) > 0.03, 10 * 2 ** (cents / 1200), 0).astype(np.float32)
        voiced = hz[hz > 0]
        if not voiced.size:
            raise ValueError("No voiced frames")
        if self.target_f0 is not None:
            shift = np.clip(round(12 * math.log2(self.target_f0 / float(np.median(voiced)))), -3, 12)
            hz *= 2 ** (shift / 12)
        return hz

    @torch.inference_mode()
    def convert(self, source, output_rate):
        context = ENCODER_RATE // 2
        audio = np.pad(source, (context, context + (-source.size % HOP) + 2 * HOP), mode="reflect")
        shape = [1] * (len(self.encoder_input.shape) - 1) + [-1]
        features = self.encoder.run(None, {self.encoder_input.name: audio.reshape(shape)})[0]
        expected = audio.size // (2 * HOP)
        if (features.ndim != 3 or features.shape[0] != 1 or features.shape[2] != self.width
                or features.shape[1] not in (expected - 1, expected)):
            raise RuntimeError(f"ContentVec must return [1, frames, {self.width}] at 50 Hz")
        features = features.repeat(2, axis=1)
        hz = self.estimate_pitch(audio)
        count = min(features.shape[1], hz.size, audio.size // HOP)
        hz = hz[:count]
        lo, hi = np.log1p(np.array([50, 1100]) / 700)
        coarse = np.rint(1 + (np.log1p(hz / 700) - lo) * 254 / (hi - lo)).clip(1, 255).astype(np.int64)
        result = self.model.infer(
            torch.from_numpy(features[:, :count]), torch.tensor([count]), torch.from_numpy(coarse[None]),
            torch.from_numpy(hz[None]), self.speaker,
        )[0][0, 0].numpy()
        result = resample(result, self.rate, output_rate)
        begin = context * output_rate // ENCODER_RATE
        size = source.size * output_rate // ENCODER_RATE
        result = result[begin:begin + size]
        if result.size != size or not np.isfinite(result).all() or np.max(np.abs(result)) < 0.01:
            raise ValueError("Invalid or silent teacher output")
        return result


def render_split(files, output, teacher, rate, limit):
    output.mkdir()
    written = 0
    for path in files:
        if limit is not None and written >= limit:
            break
        try:
            original, sample_rate = sf.read(path, frames=8 * sf.info(path).samplerate, dtype="float32")
            if original.ndim != 1 or original.size < sample_rate or not np.isfinite(original).all():
                raise ValueError("Expected at least one second of finite mono audio")
            frames = original.size * ENCODER_RATE // sample_rate
            converted = teacher.convert(resample(original, sample_rate, ENCODER_RATE)[:frames], rate)
            original = resample(original, sample_rate, rate)[:converted.size]
        except (ValueError, sf.LibsndfileError) as error:
            print(f"Skipped {path}: {error}", flush=True)
            continue
        sf.write(output / f"{path.stem}_original.wav", original, rate, subtype="PCM_16")
        sf.write(output / f"{path.stem}_converted.wav", converted, rate, subtype="PCM_16")
        written += 1
    if not written:
        raise ValueError(f"No usable pairs in {output.name}")
    print(f"{output.name}: {written} aligned pairs", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path, help="Directory of local mono WAV/FLAC files")
    parser.add_argument("output", type=Path, help="New directory for the rendered pairs")
    parser.add_argument("--teacher", type=Path, required=True, help="Pitch-conditioned RVC inference checkpoint")
    parser.add_argument("--contentvec", type=Path, required=True, help="Dynamic-length ContentVec ONNX")
    parser.add_argument("--rmvpe", type=Path, required=True, help="RMVPE mel-to-salience ONNX")
    parser.add_argument("--upstream", type=Path, default=Path(__file__).resolve().parents[1] / "rvc_convert/rvc")
    parser.add_argument("--rate", type=int, choices=(16000, 32000, 48000), default=16000)
    parser.add_argument("--speaker", type=int, default=0, help="RVC teacher speaker ID")
    parser.add_argument("--target-f0", type=float, help="Optional target median voiced pitch in Hz")
    parser.add_argument("--train-limit", type=int, help="Maximum number of successful training pairs")
    parser.add_argument("--val-limit", type=int, help="Maximum number of successful validation pairs")
    parser.add_argument("--held-out", action="store_true", help="Render the input into one test/ directory")
    parser.add_argument("--threads", type=int, default=3)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()
    if args.output.exists():
        parser.error("Output already exists; choose a fresh directory")
    if not (args.upstream / "infer/lib/infer_pack/models.py").is_file():
        parser.error("--upstream must point to the RVC source checkout")
    if args.target_f0 is not None and (not math.isfinite(args.target_f0) or args.target_f0 <= 0):
        parser.error("--target-f0 must be finite and positive")
    if any(value is not None and value < 1 for value in (args.threads, args.train_limit, args.val_limit)):
        parser.error("Thread count and clip limits must be positive")
    if args.held_out and args.val_limit is not None:
        parser.error("--held-out uses --train-limit for the test cap")

    files = sorted(path for path in args.input.rglob("*") if path.is_file() and path.suffix.lower() in (".wav", ".flac"))
    if not files or len({path.stem for path in files}) != len(files):
        parser.error("Input must contain WAV/FLAC files with unique basenames")

    def speaker(path):
        return path.stem.split("-")[0]

    rng = random.Random(args.seed)
    speakers = sorted({speaker(path) for path in files})
    if not args.held_out and (len(speakers) < 2 or any("-" not in path.stem for path in files)):
        parser.error("Use speaker-utterance filenames from at least two speakers for a train/val split")
    rng.shuffle(speakers)
    validation = set(speakers[:max(1, len(speakers) // 6)])
    rng.shuffle(files)
    torch.set_num_threads(args.threads)
    torch.manual_seed(args.seed)
    teacher = Teacher(args)

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=args.output.parent) as directory:
        dataset = Path(directory) / "pairs"
        dataset.mkdir()
        if args.held_out:
            render_split(files, dataset / "test", teacher, args.rate, args.train_limit)
        else:
            render_split([path for path in files if speaker(path) not in validation],
                         dataset / "train", teacher, args.rate, args.train_limit)
            render_split([path for path in files if speaker(path) in validation],
                         dataset / "val", teacher, args.rate, args.val_limit)
        dataset.rename(args.output)
    print(f"Wrote {args.output}")


if __name__ == "__main__":
    main()
