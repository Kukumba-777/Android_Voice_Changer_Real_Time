#!/usr/bin/env python3
"""Export a standard pitch-conditioned RVC v1/v2 checkpoint for LiminSpace."""

import argparse
import math
import os
from pathlib import Path
import sys
import tempfile

import numpy as np
import onnx
import onnxruntime as ort
import torch


UPSTREAM_REVISION = "9f2f0559e6932c10c48642d404e7d2e771d9db43"
LIVE_FRAMES = 40  # 160 ms output + two 120 ms context windows at 100 Hz.
HTP_FRAMES = 24  # Same output stride with 40 ms of context on either side.
INPUTS = ["phone", "phone_lengths", "pitch", "pitchf", "ds", "rnd"]
BOUNDARY = ["latent", "embedding", "harmonic"]
MODEL_RATES = {"32k": 32000, "40k": 40000, "48k": 48000}


class StableSineGen(torch.nn.Module):
    """The stock single-harmonic NSF source with phase integrated at frame rate."""

    def __init__(self, source):
        super().__init__()
        if source.harmonic_num != 0:
            raise ValueError("Expected the standard single-harmonic RVC source")
        self.sample_rate = source.sampling_rate
        self.sine_amp = source.sine_amp
        self.noise_std = source.noise_std
        self.voiced_threshold = source.voiced_threshold

    def forward(self, f0, hop):
        steps = f0 / self.sample_rate
        frame_cycles = steps * hop
        # Accumulate once per frame. The upstream wrap detector can interpret
        # rounding differences on a flat phase as repeated wraps in ONNX.
        start = torch.cumsum(torch.nn.functional.pad(frame_cycles[:, :-1], (1, 0)), dim=1)
        start = start - torch.floor(start)
        within = torch.arange(1, hop + 1, dtype=f0.dtype, device=f0.device)
        phase = start.unsqueeze(-1) + steps.unsqueeze(-1) * within
        sine = (torch.sin(phase * (2 * math.pi)) * self.sine_amp).flatten(1).unsqueeze(-1)
        uv = (f0 > self.voiced_threshold).to(f0.dtype).repeat_interleave(hop, dim=1).unsqueeze(-1)
        noise = (uv * self.noise_std + (1 - uv) * self.sine_amp / 3) * torch.randn_like(sine)
        return sine * uv + noise, uv, noise


def export(args):
    upstream = args.upstream.resolve()
    if not (upstream / "infer/lib/infer_pack/models_onnx.py").is_file():
        raise ValueError(f"RVC upstream not found at {upstream}; use revision {UPSTREAM_REVISION}")
    sys.path.insert(0, str(upstream))
    from infer.lib.infer_pack.models_onnx import SynthesizerTrnMsNSFsidM

    checkpoint = torch.load(args.checkpoint, map_location="cpu", weights_only=True)
    version = checkpoint.get("version", "v1")
    if version not in ("v1", "v2") or checkpoint.get("f0", 1) not in (1, True, "1"):
        raise ValueError("Expected a pitch-conditioned RVC v1/v2 inference checkpoint")
    config = list(checkpoint["config"])
    weights = checkpoint["weight"]
    if len(config) != 18 or config[2] != 192:
        raise ValueError("Unsupported RVC generator configuration")
    width = 256 if version == "v1" else 768
    if weights["enc_p.emb_phone.weight"].shape[1] != width:
        raise ValueError("The checkpoint's content width does not match its declared version")
    rate = MODEL_RATES.get(config[-1], config[-1])
    if rate not in MODEL_RATES.values() or math.prod(config[12]) * 100 != rate:
        raise ValueError("RVC sample rate and generator hop do not match")
    config[-3] = weights["emb_g.weight"].shape[0]
    if not 0 <= args.speaker < config[-3]:
        raise ValueError("Speaker ID outside the checkpoint's embedding table")
    weights = {name: value for name, value in weights.items() if not name.startswith("enc_q.")}
    weights["emb_g.weight"] = weights["emb_g.weight"][args.speaker:args.speaker + 1]
    config[-3] = 1
    model = SynthesizerTrnMsNSFsidM(*config, is_half=False, version=version)
    del model.enc_q
    model.load_state_dict(weights, strict=True)
    model.dec.remove_weight_norm()
    model.flow.remove_weight_norm()
    model.dec.m_source.l_sin_gen = StableSineGen(model.dec.m_source.l_sin_gen)
    model.eval()

    class InferenceGenerator(torch.nn.Module):
        def __init__(self, generator):
            super().__init__()
            self.generator = generator

        def encode(self, phone, phone_lengths, pitch, speaker, noise):
            generator = self.generator
            embedding = generator.emb_g(speaker.unsqueeze(0)).transpose(1, 2)
            mean, log_scale, mask = generator.enc_p(phone, pitch, phone_lengths)
            latent = (mean + torch.exp(log_scale) * noise) * mask
            # The upstream ONNX wrapper expects tensor returns, but its reverse layers return tuples.
            for flow in reversed(generator.flow.flows):
                latent, _ = flow(latent, mask, g=embedding, reverse=True)
            return latent * mask, embedding

        def forward(self, phone, phone_lengths, pitch, pitchf, speaker, noise):
            latent, embedding = self.encode(phone, phone_lengths, pitch, speaker, noise)
            return self.generator.dec(latent, pitchf, g=embedding)

    class Prefix(InferenceGenerator):
        def forward(self, phone, phone_lengths, pitch, pitchf, speaker, noise):
            latent, embedding = self.encode(phone, phone_lengths, pitch, speaker, noise)
            decoder = self.generator.dec
            harmonic, _, _ = decoder.m_source(pitchf, decoder.upp)
            return latent, embedding, harmonic.transpose(1, 2)

    class Decoder(torch.nn.Module):
        def __init__(self, decoder):
            super().__init__()
            self.decoder = decoder

        def forward(self, latent, embedding, harmonic):
            # Same upstream GeneratorNSF decoder, with the excitation computed by the CPU prefix.
            dec = self.decoder
            x = dec.conv_pre(latent) + dec.cond(embedding)
            for i in range(dec.num_upsamples):
                x = dec.ups[i](torch.nn.functional.leaky_relu(x, modules.LRELU_SLOPE))
                x = x + dec.noise_convs[i](harmonic)
                start = i * dec.num_kernels
                residual = dec.resblocks[start](x)
                for j in range(1, dec.num_kernels):
                    residual = residual + dec.resblocks[start + j](x)
                x = residual / dec.num_kernels
            return torch.tanh(dec.conv_post(torch.nn.functional.leaky_relu(x)))

    from infer.lib.infer_pack import modules

    frame_count = LIVE_FRAMES

    def example(frames):
        return (
            torch.zeros(1, frames, width),
            torch.tensor([frames]),
            torch.ones(1, frames, dtype=torch.int64),
            torch.full((1, frames), 160.0),
            torch.tensor([0]),
            torch.zeros(1, 192, frames),
        )

    tensors = example(frame_count)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as staging:
        staging = Path(staging)
        staged = staging / "voice.onnx"
        with torch.inference_mode():
            # A fixed window avoids the traced relative-attention padding trap.
            torch.onnx.export(InferenceGenerator(model).eval(), tensors, staged, input_names=INPUTS, output_names=["audio"],
                              opset_version=18, dynamo=False)
        graph = onnx.load(staged)
        # Keep the default ONNX IR compatible with the Android ORT version.
        graph.ir_version = 10
        onnx.helper.set_model_props(graph, {"liminspace.rvc.version": version, "liminspace.rvc.sample_rate": str(rate)})
        onnx.checker.check_model(graph)
        onnx.save(graph, staged)
        options = ort.SessionOptions()
        options.intra_op_num_threads = 2
        runtime = ort.InferenceSession(str(staged), options, providers=["CPUExecutionProvider"])
        audio, = runtime.run(["audio"], dict(zip(INPUTS, (tensor.numpy() for tensor in tensors))))
        if audio.size != frame_count * rate // 100 or not np.isfinite(audio).all():
            raise ValueError("Exported generator failed its live-window audio check")
        if args.qnn:
            from export_rvc_qnn import build_package

            tensors = example(HTP_FRAMES)
            prefix = Prefix(model).eval()
            decoder = Decoder(model.dec).eval()
            with torch.inference_mode():
                split_inputs = prefix(*tensors)
                # The decoder is deterministic once the stochastic excitation is computed.
                same_harmonic = model.dec.m_source
                torch.manual_seed(0)
                original = model.dec(split_inputs[0], tensors[3], g=split_inputs[1])
                torch.manual_seed(0)
                harmonic, _, _ = same_harmonic(tensors[3], model.dec.upp)
                split = decoder(split_inputs[0], split_inputs[1], harmonic.transpose(1, 2))
                torch.testing.assert_close(original, split)
                torch.onnx.export(prefix, tensors, staging / "prefix.onnx", input_names=INPUTS,
                                  output_names=BOUNDARY, opset_version=18, dynamo=False)
                torch.onnx.export(decoder, split_inputs, staging / "decoder-fp32.onnx", input_names=BOUNDARY,
                                  output_names=["audio"], opset_version=18, dynamo=False)
            del runtime
            build_package(staging, args.output, args.contentvec, args.calibration, width, HTP_FRAMES, rate,
                          INPUTS, BOUNDARY, config[2])
        else:
            os.replace(staged, args.output)
    windows = f"{frame_count} CPU / {HTP_FRAMES} HTP" if args.qnn else str(frame_count)
    print(f"{args.output}: RVC {version}, {rate} Hz, {width} features, {windows} frames")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkpoint", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--upstream", type=Path, default=Path(__file__).resolve().parent / "rvc")
    parser.add_argument("--speaker", type=int, default=0, help="Speaker ID to export from a multi-speaker checkpoint")
    parser.add_argument("--qnn", action="store_true", help="Export a portable INT8 HTP live package")
    parser.add_argument("--contentvec", type=Path, help="Matching ContentVec ONNX for QNN calibration")
    parser.add_argument("--calibration", type=Path, action="append", default=[],
                        help="Mono PCM16 speech WAV for QNN calibration (repeat for more clips)")
    args = parser.parse_args()
    extension = ".rvcpack" if args.qnn else ".onnx"
    if args.output.suffix.lower() != extension or args.output.resolve() == args.checkpoint.resolve():
        parser.error(f"Choose a separate {extension} output path")
    if args.qnn and (not args.contentvec or not args.calibration):
        parser.error("--qnn requires --contentvec and at least one --calibration WAV")
    if args.output.exists():
        parser.error("The output file already exists")
    try:
        export(args)
    except Exception as error:
        parser.exit(1, f"RVC export failed: {error}\n")


if __name__ == "__main__":
    main()
