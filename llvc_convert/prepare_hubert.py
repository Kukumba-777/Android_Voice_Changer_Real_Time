#!/usr/bin/env python3
"""Extract the frozen waveform frontend from Meta's HuBERT Base LS960 checkpoint."""

import argparse
from pathlib import Path
from tempfile import TemporaryDirectory

import torch


class _UnusedDictionary:
    """Inert placeholder for legacy fairseq task metadata; never used by LLVC."""


def feature_weights(path):
    with torch.serialization.safe_globals([
        argparse.Namespace, (_UnusedDictionary, "fairseq.data.dictionary.Dictionary"),
    ]):
        state = torch.load(path, map_location="cpu", weights_only=True, mmap=True)["model"]

    prefix = "feature_extractor.conv_layers."
    legacy = prefix + "0.0.weight" in state
    weights = {}
    for layer in range(7):
        key = f"{prefix}{layer}."
        weights[key + "conv.weight"] = state[key + ("0.weight" if legacy else "conv.weight")]
    for param in ("weight", "bias"):
        key = prefix + "0."
        weights[key + f"layer_norm.{param}"] = state[key + ("2." if legacy else "layer_norm.") + param]
    for name, tensor in weights.items():
        if not isinstance(tensor, torch.Tensor) or not tensor.is_floating_point() or not tensor.isfinite().all():
            raise ValueError(f"Invalid HuBERT frontend tensor: {name}")
    # Clone so the compact checkpoint owns just these tensors, not their original storage.
    return {name: tensor.clone() for name, tensor in weights.items()}


def load_frontend(path):
    from torchaudio.models import wav2vec2_model
    from torchaudio.pipelines import HUBERT_BASE

    weights = feature_weights(path)
    # Only the seven CNN layers are used by the upstream LLVC feature loss.
    model = wav2vec2_model(**{**HUBERT_BASE._params, "encoder_num_layers": 0})
    frontend = model.feature_extractor
    frontend.load_state_dict({key.removeprefix("feature_extractor."): value
                              for key, value in weights.items()})
    return frontend.eval().requires_grad_(False)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkpoint", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    if args.output.resolve() == args.checkpoint.resolve() or args.output.exists():
        parser.error("Choose a new output path")

    frontend = load_frontend(args.checkpoint)
    weights = {f"feature_extractor.{name}": value for name, value in frontend.state_dict().items()}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=args.output.parent) as directory:
        temporary = Path(directory) / "features.pt"
        torch.save({"model": weights}, temporary)
        temporary.replace(args.output)
    print(f"Saved {len(weights)} HuBERT frontend tensors to {args.output}")


if __name__ == "__main__":
    main()
