#!/usr/bin/env python3
"""Export a KoeAI LLVC checkpoint as a self-contained LiminSpace streaming ONNX model."""

import argparse
import json
import sys
import tempfile
from pathlib import Path
from time import perf_counter

import numpy as np
import onnx
import onnxruntime as ort
import torch


class StreamingStep(torch.nn.Module):
    def __init__(self, model):
        super().__init__()
        self.model = model

    def forward(self, pcm, enc, dec, out, *prenet):
        # Upstream updates its caches in place. Export explicit next-state outputs.
        audio, enc, dec, out, pre = self.model(
            pcm, enc.clone(), dec.clone(), out.clone(),
            prenet[0].clone() if prenet else None, pad=False,
        )
        return (audio, enc, dec, out, pre) if prenet else (audio, enc, dec, out)


class OverlapPrenet(torch.nn.Module):
    """Cache the history immediately before the next overlapping input window."""

    def __init__(self, prenet, overlap):
        super().__init__()
        self.prenet = prenet
        self.overlap = overlap

    def forward(self, pcm, cache):
        next_cache = []
        for layer, start, length in zip(self.prenet.down_convs, self.prenet.buf_indices, self.prenet.buf_lengths):
            history = cache[:, :pcm.shape[1], start:start + length]
            layer_input = torch.cat((history, pcm), dim=-1)
            # The next call starts `overlap` samples before the end of this window.
            next_history = layer_input[:, :, -self.overlap - length:-self.overlap]
            unused_channels = cache[:, pcm.shape[1]:, start:start + length]
            next_cache.append(torch.cat((next_history, unused_channels), dim=1))
            filtered = layer(layer_input)
            if self.prenet.combine_residuals == 'add':
                pcm = pcm + filtered
            elif self.prenet.combine_residuals == 'multiply':
                pcm = pcm * filtered
            else:
                pcm = filtered
        return pcm, torch.cat(next_cache, dim=-1)


def verify_streaming(step, example, n, left, right, offline, pcm):
    """Require whole-graph agreement across boundaries, not just ONNX/PyTorch agreement per block."""
    padded = torch.nn.functional.pad(pcm, (left, right))
    state = example[1:]
    for start in range(0, pcm.size(-1), n):
        window = padded[..., start:start + n + left + right]
        audio, *state = step(window, *state)
        torch.testing.assert_close(audio, offline[..., start:start + n], atol=3e-6, rtol=2e-4)


def verification_input(n):
    rng = torch.Generator().manual_seed(42)
    return torch.randn((1, 1, 5 * n), generator=rng) * 0.1


def verify(path, model, example, n, left, right, blocks, rate):
    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    options.add_session_config_entry("session.intra_op.allow_spinning", "0")
    session = ort.InferenceSession(str(path), options, providers=["CPUExecutionProvider"])
    names = [value.name for value in session.get_inputs()]
    # Check recurrent state over multiple nonzero inputs, not just the zero-state trace.
    rng = np.random.default_rng(41)
    test = rng.normal(0, 0.1, size=blocks * n).astype(np.float32)
    test = np.pad(test, (left, right))
    expected_state = example[1:]
    onnx_state = [value.numpy().copy() for value in expected_state]
    times = []
    for i in range(blocks):
        pcm = test[i * n:i * n + n + left + right].reshape(example[0].shape)
        if i < 8:
            expected, *expected_state = model(torch.from_numpy(pcm), *expected_state)
        start = perf_counter()
        output, *onnx_state = session.run(None, dict(zip(names, [pcm, *onnx_state])))
        times.append((perf_counter() - start) * 1000)
        if not np.isfinite(output).all():
            raise RuntimeError("Non-finite ONNX audio")
        if i < 8:
            np.testing.assert_allclose(output, expected.numpy(), atol=2e-4, rtol=2e-3)
            for actual, reference in zip(onnx_state, expected_state):
                np.testing.assert_allclose(actual, reference.numpy(), atol=2e-4, rtol=2e-3)
    print(f"CPU graph only: {n * 1000 / rate:g} ms of audio per block, "
          f"p50={np.median(times):.2f} ms, p95={np.percentile(times, 95):.2f} ms "
          f"({blocks} blocks)")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("checkpoint", type=Path)
    cli.add_argument("config", type=Path)
    cli.add_argument("output", type=Path, help="Output .llvc.onnx file")
    cli.add_argument("--upstream", required=True, type=Path, help="Local LLVC source checkout")
    cli.add_argument("--chunk-factor", type=int, default=4, help="Decoder chunks per run (default: 4)")
    cli.add_argument("--verify-blocks", type=int, default=32)
    args = cli.parse_args()
    if not args.output.name.lower().endswith(".llvc.onnx") or args.verify_blocks < 8:
        cli.error("Use a .llvc.onnx output path and verify at least 8 blocks")

    if not (args.upstream / "model.py").is_file():
        cli.error("--upstream must point to the LLVC source checkout containing model.py")
    checkpoint = torch.load(args.checkpoint, map_location="cpu", weights_only=True)
    if isinstance(checkpoint, dict) and "weight" in checkpoint and "config" in checkpoint:
        cli.error("This appears to be an RVC checkpoint. Train an LLVC model on paired audio first; see llvc_convert/README.md.")
    if not isinstance(checkpoint, dict) or not isinstance(checkpoint.get("model"), dict):
        cli.error("Expected a KoeAI LLVC generator checkpoint (G_*.pth) containing model weights")

    sys.path.insert(0, str(args.upstream.resolve()))
    from model import Net

    torch.set_num_threads(2)
    torch.backends.mha.set_fastpath_enabled(False)
    config = json.loads(args.config.read_text())
    sample_rate = config["data"]["sr"]
    if sample_rate not in (16000, 32000, 48000):
        cli.error("LiminSpace LLVC supports 16, 32 or 48 kHz checkpoints")
    model = Net(**config["model_params"]).eval()
    model.load_state_dict(checkpoint["model"])
    n = model.L * model.dec_chunk_size * args.chunk_factor
    left = right = model.L if model.lookahead else 0
    if not sample_rate // 50 <= n <= sample_rate * 160 // 1000 or left > min(sample_rate // 50, n // 2):
        cli.error("Choose a chunk factor producing 20–160 ms of audio with bounded context")
    device = torch.device("cpu")
    buffers = list(model.init_buffers(1, device))
    state = ["encoder", "decoder", "synthesis"]
    if hasattr(model, "convnet_pre"):
        buffers.append(model.convnet_pre.init_ctx_buf(1, device))
        state.append("prenet")
    example = (torch.zeros(1, 1, n + left + right), *buffers)
    pcm = verification_input(n)
    with torch.no_grad():
        offline = model(pcm)
    if hasattr(model, 'convnet_pre') and left + right:
        model.convnet_pre = OverlapPrenet(model.convnet_pre, left + right)
    step = StreamingStep(model).eval()
    with torch.no_grad():
        verify_streaming(step, example, n, left, right, offline, pcm)

    # Publish only after ONNX Runtime has verified the artifact against PyTorch.
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as temp, torch.no_grad():
        path = Path(temp) / args.output.name
        torch.onnx.export(
            step, example, str(path), dynamo=False, opset_version=17,
            input_names=["pcm", *state], output_names=["audio", *(f"next_{s}" for s in state)],
        )
        graph = onnx.load(path)
        onnx.helper.set_model_props(graph, {
            "liminspace_format": "llvc-stream-v1", "sample_rate": str(sample_rate),
            "left_samples": str(left), "right_samples": str(right),
        })
        onnx.checker.check_model(graph)
        onnx.save(graph, path)
        verify(path, step, example, n, left, right, args.verify_blocks, sample_rate)
        path.replace(args.output)
    print(f"Exported {args.output}")


if __name__ == "__main__":
    main()
