#!/usr/bin/env python3
"""Evaluate streaming LLVC exports against held-out RVC pairs and write A/B audio."""

import argparse
from pathlib import Path

import numpy as np
import soundfile as sf
import torch
from scipy.signal import welch

from finetune_llvc import SpectralLoss, clips
from render_pairs import cpu_session, resample


class Stream:
    def __init__(self, path, threads):
        self.session = cpu_session(path, threads)
        meta = self.session.get_modelmeta().custom_metadata_map
        if meta.get("liminspace_format") != "llvc-stream-v1":
            raise ValueError(f"Unsupported LLVC graph: {path}")
        self.rate = int(meta["sample_rate"])
        self.left = int(meta["left_samples"])
        self.right = int(meta["right_samples"])
        self.block = self.session.get_outputs()[0].shape[-1]
        self.states = self.session.get_inputs()[1:]

    def convert(self, source, rate):
        audio = resample(source, rate, self.rate)
        block = self.block
        padded = np.pad(audio, (self.left, self.right + (-audio.size) % block))
        states = {value.name: np.zeros(value.shape, np.float32) for value in self.states}
        parts = []
        for start in range(0, audio.size, block):
            pcm = padded[start:start + self.left + block + self.right][None, None]
            converted, *next_states = self.session.run(None, {"pcm": pcm, **states})
            states = dict(zip(states, next_states))
            parts.append(converted.ravel())
        output = np.concatenate(parts)[:audio.size]
        if not np.isfinite(output).all() or np.max(np.abs(output)) < 0.001:
            raise ValueError("Streaming graph produced invalid or silent audio")
        return resample(output, self.rate, rate)[:source.size]


def phase_locked_energy(waveforms, rate, interval_ms):
    # The reference configurations use a 1 ms analysis stride at all three rates.
    stride = rate // 1000
    periodic = power = 0.0
    for audio in waveforms:
        length = interval_ms * stride
        groups = audio[:audio.size // length * length].reshape(-1, interval_ms, stride)
        pattern = groups.mean(axis=1)
        pattern -= pattern.mean(axis=1, keepdims=True)
        periodic += np.square(pattern).sum() / stride
        power += np.square(groups).sum() / length
    return 100 * periodic / power if power else float("nan")


def report(label, waveforms, rate):
    buzz = [phase_locked_energy(waveforms, rate, ms) for ms in (50, 150, 1000)]
    clipped = sum(np.count_nonzero(np.abs(audio) >= .999) for audio in waveforms)
    detail = f"phase-locked energy (50/150/1000 ms): {' / '.join(f'{v:.4f}%' for v in buzz)}; near full scale: {clipped}"
    if rate >= 32000:
        upper = total = 0.0
        for audio in waveforms:
            freqs, power = welch(audio, fs=rate, nperseg=min(1024, audio.size))
            upper += power[freqs >= 8500].sum()
            total += power.sum()
        detail += f"; energy above 8.5 kHz: {100 * upper / total if total else 0:.4f}%"
    print(f"{label}: {detail}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("models", nargs="+", type=Path, help="Streaming .llvc.onnx exports in A/B order")
    parser.add_argument("--pairs", nargs="+", type=Path, required=True, help="Directories of held-out WAV pairs")
    parser.add_argument("--rate", type=int, choices=(16000, 32000, 48000), default=16000,
                        help="Sample rate of held-out pairs and preview")
    parser.add_argument("--preview-source", type=Path, help="Optional mono WAV at --rate; defaults to the first pair")
    parser.add_argument("--preview", type=Path, help="Write the model outputs in argument order with pauses")
    parser.add_argument("--threads", type=int, default=2)
    args = parser.parse_args()
    if args.threads < 1 or (args.preview_source and not args.preview):
        parser.error("Use positive --threads and specify --preview when using --preview-source")
    if args.preview and args.preview.exists():
        parser.error("Choose a new preview path")

    torch.set_num_threads(args.threads)
    pairs = [pair for directory in args.pairs for pair in clips(directory, args.rate)]
    distance = SpectralLoss(args.rate, context=0)
    report("RVC targets", [target for _, target in pairs], args.rate)
    previews = []
    preview_source = pairs[0][0]
    if args.preview_source:
        preview_source, rate = sf.read(args.preview_source, dtype="float32")
        if rate != args.rate or preview_source.ndim != 1 or not preview_source.size or not np.isfinite(preview_source).all():
            parser.error("The preview source must be a nonempty mono WAV at --rate")
    for model in args.models:
        stream = Stream(model, args.threads)
        converted = [stream.convert(source, args.rate) for source, _ in pairs]
        scores = [distance(torch.from_numpy(output)[None, None], torch.from_numpy(target)[None, None]).item()
                  for output, (_, target) in zip(converted, pairs)]
        print(f"{model.name}: mean spectral distance {np.mean(scores):.6f} on {len(scores)} held-out clips")
        report(model.name, converted, args.rate)
        if args.preview:
            previews.append(stream.convert(preview_source, args.rate) if args.preview_source else converted[0])
    if args.preview:
        gap = np.zeros(int(0.6 * args.rate), np.float32)
        audio = np.concatenate([part for index, preview in enumerate(previews)
                                for part in ((gap, preview) if index else (preview,))])
        args.preview.parent.mkdir(parents=True, exist_ok=True)
        sf.write(args.preview, audio, args.rate, subtype="PCM_16")
        print(f"Wrote {args.preview}")


if __name__ == "__main__":
    main()
