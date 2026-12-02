#!/usr/bin/env python3
"""Fine-tune LLVC with paired RVC targets and a multi-period audio discriminator."""

import argparse
import json
import math
import random
import sys
from pathlib import Path
from time import monotonic

import torch

from finetune_llvc import SpectralLoss, batch, clips
from prepare_hubert import load_frontend


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pairs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--upstream", type=Path, required=True)
    parser.add_argument("--starting-point", type=Path, required=True)
    parser.add_argument("--starting-config", type=Path, required=True)
    parser.add_argument("--rate", type=int, choices=(16000, 32000, 48000), required=True)
    parser.add_argument("--steps", type=int, default=400)
    parser.add_argument("--threads", type=int, default=4)
    parser.add_argument("--learning-rate", type=float, default=1e-5)
    parser.add_argument("--adversarial-weight", type=float, default=1.0)
    parser.add_argument("--feature-weight", type=float, default=2.0)
    parser.add_argument("--hubert-checkpoint", type=Path,
                        help="Original HuBERT Base LS960 checkpoint or extracted frontend (16 kHz only)")
    parser.add_argument("--objective", choices=("mel", "spectral"), default="mel",
                        help="Use the LLVC mel objective or the experimental spectral GAN objective")
    parser.add_argument("--chunk-count", type=int, default=50,
                        help="Training crop length in decoder chunks (about 650 ms with the reference config)")
    args = parser.parse_args()
    if not (args.upstream / "model.py").is_file():
        parser.error("--upstream must point to the LLVC source checkout containing model.py")
    if args.hubert_checkpoint and not args.hubert_checkpoint.is_file():
        parser.error("--hubert-checkpoint must point to a downloaded HuBERT checkpoint")
    if args.hubert_checkpoint and args.rate != 16000:
        parser.error("HuBERT feature loss requires 16 kHz training pairs")
    if args.steps < 1 or args.threads < 1 or args.chunk_count < 8:
        parser.error("steps/threads must be positive and chunk-count at least 8")
    for name in ("learning_rate", "adversarial_weight", "feature_weight"):
        value = getattr(args, name)
        if not math.isfinite(value) or value < 0 or (name == "learning_rate" and value == 0):
            parser.error(f"--{name.replace('_', '-')} must be finite and valid")

    sys.path.insert(0, str(args.upstream.resolve()))
    from model import Net
    from discriminators import MultiPeriodDiscriminator, discriminator_loss, generator_loss, feature_loss
    import utils as llvc_utils

    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    torch.manual_seed(224)
    random.seed(224)
    config = json.loads(args.starting_config.read_text())
    if config["data"]["sr"] != args.rate:
        parser.error("--starting-config sample rate must match --rate")
    config["data"]["dir"] = str(args.pairs.resolve())
    hubert_weight = config.get("aux_fairseq", {}).get("c", 0) if args.hubert_checkpoint else 0.0
    if args.hubert_checkpoint and (not math.isfinite(hubert_weight) or hubert_weight <= 0):
        parser.error("HuBERT requires a positive aux_fairseq.c in --starting-config")
    # Keep RNG usage for generator/discriminator initialization independent of the frozen frontend.
    with torch.random.fork_rng(devices=[]):
        hubert = load_frontend(args.hubert_checkpoint) if args.hubert_checkpoint else None
    # The reference generator has dropout layers for training the original
    # separation task. Disable them while adapting the deterministic VC graph.
    model = Net(**config["model_params"]).eval()
    state = torch.load(args.starting_point, map_location="cpu", weights_only=True)
    model.load_state_dict(state["model"])
    del state
    discriminator = MultiPeriodDiscriminator(periods=config["periods"]).train()

    training = clips(args.pairs / "train", args.rate)
    validation = clips(args.pairs / "val", args.rate)
    samples_per_chunk = config["model_params"]["L"] * config["model_params"]["dec_chunk_size"]
    samples = samples_per_chunk * args.chunk_count
    context = samples_per_chunk * 24
    if args.objective == "spectral":
        spectral = SpectralLoss(args.rate, context=0)
        reconstruction_loss = spectral
        reconstruction_weight = 1.0
    else:
        def reconstruction_loss(output, target):
            return llvc_utils.aux_mel_loss(output, target, config)

        reconstruction_weight = config["aux_mel"]["c"]
    betas = tuple(config["optim"]["betas"])
    epsilon = config["optim"]["eps"]
    weight_decay = config["optim"].get("weight_decay", 0.0)
    generator_optimizer = torch.optim.AdamW(
        model.parameters(), lr=args.learning_rate, betas=betas, eps=epsilon, weight_decay=weight_decay)
    discriminator_optimizer = torch.optim.AdamW(
        discriminator.parameters(), lr=args.learning_rate, betas=betas, eps=epsilon,
        weight_decay=weight_decay)
    generator_rng = random.Random(224)
    output = args.output
    output.mkdir(parents=True, exist_ok=True)
    if (output / "config.json").exists():
        parser.error("Choose a new output directory to avoid mixing experiments")
    (output / "config.json").write_text(json.dumps(config, indent=2) + "\n")

    @torch.no_grad()
    def validate():
        scores = []
        for original, target in validation:
            source, reference = batch([(original, target)], random.Random(19), 1, samples, context)
            generated = model(source)[:, :, context:]
            target_core = reference[:, :, context:]
            scores.append(reconstruction_loss(generated, target_core).item())
        return sum(scores) / len(scores)

    started = monotonic()
    initial = validate()
    print(f"Pairs: train={len(training)} val={len(validation)}; initial val {args.objective}={initial:.4f}; "
          f"HuBERT weight={hubert_weight:g}", flush=True)
    for step in range(1, args.steps + 1):
        source, target = batch(training, generator_rng, 2, samples, context)
        target_core = target[:, :, context:]
        discriminator_optimizer.zero_grad(set_to_none=True)
        with torch.no_grad():
            generated = model(source)
        generated_core = generated[:, :, context:]
        discriminator_real, discriminator_fake, _, _ = discriminator(target_core, generated_core.detach())
        d_loss, _, _ = discriminator_loss(discriminator_real, discriminator_fake)
        d_loss.backward()
        torch.nn.utils.clip_grad_norm_(discriminator.parameters(), 10.0)
        discriminator_optimizer.step()

        generator_optimizer.zero_grad(set_to_none=True)
        for parameter in discriminator.parameters():
            parameter.requires_grad_(False)
        generated = model(source)
        generated_core = generated[:, :, context:]
        _, generated_logits, real_features, generated_features = discriminator(target_core, generated_core)
        adversarial, _ = generator_loss(generated_logits)
        matching = feature_loss(real_features, generated_features)
        reconstruction = reconstruction_loss(generated_core, target_core)
        hubert_loss = generated.new_zeros(())
        if hubert is not None:
            generated_hubert, _ = hubert(generated_core[:, 0], None)
            with torch.no_grad():
                target_hubert, _ = hubert(target_core[:, 0], None)
            hubert_loss = torch.nn.functional.mse_loss(generated_hubert, target_hubert)
        g_loss = (reconstruction_weight * reconstruction + args.adversarial_weight * adversarial
                  + args.feature_weight * matching + hubert_weight * hubert_loss)
        if not torch.isfinite(g_loss):
            raise RuntimeError(f"Non-finite generator loss at step {step}")
        g_loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        generator_optimizer.step()
        for parameter in discriminator.parameters():
            parameter.requires_grad_(True)

        if step % 20 == 0:
            print(f"Step {step}: {args.objective}={reconstruction.item():.4f} adv={adversarial.item():.4f} "
                  f"feature={matching.item():.4f} hubert={hubert_loss.item():.6f} "
                  f"elapsed={monotonic() - started:.1f}s", flush=True)
        if step in (20, 50, 100, 200, 300, 400, 600, 800, 1000) or step == args.steps:
            score = validate()
            checkpoint = output / f"G_{step}.pth"
            temporary = checkpoint.with_suffix(".pth.tmp")
            torch.save({"model": model.state_dict(), "step": step, "val_loss": score}, temporary)
            temporary.replace(checkpoint)
            print(f"{checkpoint.name}: val {args.objective}={score:.4f}", flush=True)


if __name__ == "__main__":
    main()
