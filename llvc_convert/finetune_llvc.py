"""Fine-tune the reference LLVC generator on paired RVC teacher audio."""

import argparse
import json
import math
import random
import sys
from pathlib import Path
from time import monotonic

import numpy as np
import soundfile as sf
import torch
import torch.nn.functional as F
import torchaudio

DEFAULT_RATE = 16000


def clips(root, rate):
    pairs = []
    for original_path in sorted(root.glob("*_original.wav")):
        target_path = original_path.with_name(original_path.name.removesuffix("_original.wav") + "_converted.wav")
        original, original_rate = sf.read(original_path, dtype="float32")
        target, target_rate = sf.read(target_path, dtype="float32")
        if (original_rate != rate or target_rate != rate or original.shape != target.shape
                or original.ndim != 1 or not original.size or not np.isfinite(original).all()
                or not np.isfinite(target).all()):
            raise ValueError(f"Invalid training pair: {original_path}")
        pairs.append((original, target))
    if not pairs:
        raise ValueError(f"No training pairs in {root}")
    return pairs


def batch(pairs, rng, size, samples, context):
    originals = []
    targets = []
    for original, target in rng.choices(pairs, k=size):
        available = max(0, original.size - samples)
        start = rng.randrange(available + 1) if available else 0
        begin = max(start - context, 0)
        end = min(start + samples, original.size)
        pad_left = max(context - start, 0)
        pad_right = context + samples - (end - begin) - pad_left
        originals.append(np.pad(original[begin:end], (pad_left, pad_right)))
        targets.append(np.pad(target[begin:end], (pad_left, pad_right)))
    return torch.from_numpy(np.stack(originals))[:, None], torch.from_numpy(np.stack(targets))[:, None]


class SpectralLoss:
    def __init__(self, rate, context):
        self.context = context
        self.resolutions = []
        for fft in (256, 512, 1024):
            fft *= rate // DEFAULT_RATE
            mel = torchaudio.functional.melscale_fbanks(fft // 2 + 1, 30, rate // 2, 96, rate, mel_scale="slaney")
            self.resolutions.append((fft, torch.hann_window(fft), mel.T))

    def __call__(self, output, target):
        loss = 0.0
        output, target = output[:, 0, self.context:], target[:, 0, self.context:]
        for fft, window, mel in self.resolutions:
            x = torch.stft(output, fft, fft // 4, window=window, return_complex=True).abs()
            y = torch.stft(target, fft, fft // 4, window=window, return_complex=True).abs()
            # The mel term tolerates phase differences; the high-resolution STFT also supervises pitch.
            loss += F.l1_loss(torch.log1p(mel @ x * 5), torch.log1p(mel @ y * 5))
            loss += 0.5 * F.l1_loss(torch.log1p(x * 10), torch.log1p(y * 10))
        return loss / len(self.resolutions)


def repeated_frame_energy(audio, stride, frame_count):
    size = stride * frame_count
    groups = audio[..., :audio.size(-1) // size * size].reshape(audio.size(0), -1, frame_count, stride)
    pattern = groups.mean(dim=-2)
    pattern = pattern - pattern.mean(dim=-1, keepdim=True)
    return pattern.square().mean(dim=-1), groups.square().mean(dim=(-1, -2))


class BuzzLoss:
    def __init__(self, stride, context):
        self.stride = stride
        self.context = context

    def __call__(self, output, target):
        output, target = output[..., self.context:], target[..., self.context:]
        losses = []
        for frame_count in (52, 156):
            periodic, power = repeated_frame_energy(output, self.stride, frame_count)
            reference_periodic, reference_power = repeated_frame_energy(target, self.stride, frame_count)
            # Penalize persistent frame-rate harmonics above the teacher's natural
            # harmonic energy; the floor avoids over-weighting near-silent windows.
            fraction = periodic / (power.detach() + 1e-4)
            reference = reference_periodic / (reference_power + 1e-4)
            losses.append(F.relu(fraction - reference).mean())
        return sum(losses) / len(losses)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pairs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--steps", type=int, default=1200)
    parser.add_argument("--upstream", type=Path, required=True, help="Local LLVC source checkout")
    parser.add_argument("--starting-point", type=Path, required=True, help="LLVC generator checkpoint")
    parser.add_argument("--starting-config", type=Path, help="Matching config to continue training at its existing rate")
    parser.add_argument("--rate", type=int, choices=(16000, 32000, 48000), default=DEFAULT_RATE)
    parser.add_argument("--learning-rate", type=float, default=8e-5)
    parser.add_argument("--buzz-weight", type=float, default=0.0)
    parser.add_argument("--threads", type=int, default=4)
    args = parser.parse_args()
    if args.steps < 1 or args.threads < 1:
        parser.error("--steps and --threads must be positive")
    if not math.isfinite(args.learning_rate) or args.learning_rate <= 0:
        parser.error("--learning-rate must be finite and positive")
    if not math.isfinite(args.buzz_weight) or args.buzz_weight < 0:
        parser.error("--buzz-weight must be finite and nonnegative")
    if not (args.upstream / "model.py").is_file():
        parser.error("--upstream must point to the LLVC source checkout containing model.py")
    sys.path.insert(0, str(args.upstream.resolve()))
    from model import Net

    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    torch.manual_seed(81)
    config_path = args.starting_config or args.upstream / "experiments/llvc/config.json"
    config = json.loads(config_path.read_text())
    if config["data"]["sr"] != (args.rate if args.starting_config else DEFAULT_RATE):
        parser.error("The config must match --rate when provided, or the upstream config must be 16 kHz")
    rate_scale = 1 if args.starting_config else args.rate // DEFAULT_RATE
    config["data"]["sr"] = args.rate
    config["data"]["wav_len"] *= rate_scale
    params = config["model_params"]
    params["L"] *= rate_scale
    convnet = params["convnet_config"]
    convnet["dilations"] = [dilation * rate_scale for dilation in convnet["dilations"]]
    chunk = params["dec_chunk_size"] * params["L"]
    samples = chunk * 56
    context = chunk * 24
    # Keep decoder and prenet dropout off when distilling the streaming inference graph.
    model = Net(**params).eval()
    state = torch.load(args.starting_point, map_location="cpu", weights_only=True)
    weights = state["model"]
    if rate_scale != 1:
        for name in ("in_conv.0.weight", "out_conv.0.weight"):
            weights[name] = F.interpolate(weights[name], size=weights[name].shape[-1] * rate_scale,
                                          mode="linear", align_corners=False)
        # The analysis convolution sums more input samples. Synthesis adds no extra latent frames.
        weights["in_conv.0.weight"] /= rate_scale
    model.load_state_dict(weights)
    del state
    loss = SpectralLoss(args.rate, context)
    buzz = BuzzLoss(params["L"], context)

    def objective(output, target):
        spectral = loss(output, target)
        value = spectral
        if args.buzz_weight:
            value = value + args.buzz_weight * buzz(output, target)
        return value

    optimizer = torch.optim.AdamW(model.parameters(), lr=args.learning_rate, weight_decay=0)
    train = clips(args.pairs / "train", args.rate)
    val = clips(args.pairs / "val", args.rate)
    valid = [batch([pair], random.Random(16 + i), 1, samples, context) for i, pair in enumerate(val)]

    @torch.no_grad()
    def validate():
        spectral = periodic = 0.0
        for source, target in valid:
            output = model(source)
            spectral += loss(output, target).item()
            if args.buzz_weight:
                periodic += buzz(output, target).item()
        return spectral / len(valid), periodic / len(valid)
    rng = random.Random(81)
    args.output.mkdir(parents=True, exist_ok=True)
    if (args.output / "config.json").exists():
        parser.error("Choose a new output directory to avoid mixing experiments")
    config["data"]["dir"] = str(args.pairs.resolve())
    (args.output / "config.json").write_text(json.dumps(config, indent=2) + "\n")
    start = monotonic()
    print(f"Pair counts: train={len(train)} val={len(val)}", flush=True)
    spectral, periodic = validate()
    print(f"Reference validation: {spectral:.4f}; excess buzz: {periodic:.4f}", flush=True)
    for step in range(1, args.steps + 1):
        source, target = batch(train, rng, 2, samples, context)
        optimizer.zero_grad(set_to_none=True)
        value = objective(model(source), target)
        if not math.isfinite(value.item()):
            raise RuntimeError(f"Non-finite training loss at step {step}")
        value.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        optimizer.step()
        if step % 20 == 0:
            print(f"Step {step}: train={value.item():.4f} elapsed={monotonic() - start:.1f}s", flush=True)
        if step in (20, 100, 250) or step % 400 == 0 or step == args.steps:
            spectral, periodic = validate()
            path = args.output / f"G_{step}.pth"
            temporary = path.with_suffix(".pth.tmp")
            torch.save({"model": model.state_dict(), "step": step,
                        "val_loss": spectral, "val_buzz": periodic}, temporary)
            temporary.replace(path)
            print(f"{path.name}: val={spectral:.4f}; excess buzz={periodic:.4f}", flush=True)


if __name__ == "__main__":
    main()
