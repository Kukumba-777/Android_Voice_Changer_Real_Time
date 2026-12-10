"""Calibrate the split RVC decoder and assemble the portable LiminSpace voice package."""

import math
import os
import wave
import zipfile

import numpy as np
import onnx
import onnxruntime as ort
from onnxruntime.quantization import CalibrationDataReader, QuantFormat, QuantType, quantize_static
from scipy.signal import resample_poly


class Reader(CalibrationDataReader):
    def __init__(self, batches):
        self.batches = batches
        self.rewind()

    def rewind(self):
        self.iterator = iter(self.batches)

    def get_next(self):
        return next(self.iterator, None)


def read_speech(path):
    with wave.open(str(path), "rb") as source:
        if source.getnchannels() != 1 or source.getsampwidth() != 2:
            raise ValueError(f"Expected mono PCM16 WAV: {path}")
        rate = source.getframerate()
        samples = np.frombuffer(source.readframes(source.getnframes()), dtype="<i2").astype(np.float32) / 32768
    if samples.size == 0:
        raise ValueError(f"Empty calibration WAV: {path}")
    factor = math.gcd(rate, 16000)
    return resample_poly(samples, 16000 // factor, rate // factor) if rate != 16000 else samples


def pitch_yin(signal, frames):
    padded = np.pad(signal, (0, 640))
    windows = np.lib.stride_tricks.sliding_window_view(padded, 320)
    f0 = np.zeros(frames, dtype=np.float32)
    lags = np.arange(1, 321)
    for frame in range(frames):
        start = max(0, frame * 160 - 160)
        differences = windows[start + 1:start + 321] - windows[start]
        squared = np.sum(differences * differences, axis=1)
        running = np.cumsum(squared)
        scores = np.divide(squared * lags, running, out=np.ones(320), where=running > 0)
        for index in np.flatnonzero(scores[13:] < 0.15) + 13:
            while index < 319 and scores[index + 1] < scores[index]:
                index += 1
            lag = index + 1.0
            if 13 < index < 319:
                left, mid, right = scores[index - 1:index + 2]
                if left + right != 2 * mid:
                    lag += np.clip(0.5 * (left - right) / (left + right - 2 * mid), -1, 1)
            f0[frame] = 16000 / lag
            break
    f0 = np.median(np.lib.stride_tricks.sliding_window_view(np.pad(f0, 1, mode="edge"), 3), axis=1)
    lo, hi = np.log1p(np.array([50, 1100]) / 700)
    pitch = np.clip(np.rint(1 + 254 * (np.log1p(f0 / 700) - lo) / (hi - lo)), 1, 255)
    return f0[None, :], pitch[None, :].astype(np.int64)


def build_package(staging, destination, contentvec, clips, width, frames, rate, inputs, boundary, latent_channels):
    options = ort.SessionOptions()
    options.intra_op_num_threads = min(4, os.cpu_count() or 1)

    def session(path):
        return ort.InferenceSession(str(path), options, providers=["CPUExecutionProvider"])

    for name in ("prefix.onnx", "decoder-fp32.onnx"):
        path = staging / name
        graph = onnx.load(path)
        graph.ir_version = 10
        onnx.checker.check_model(graph)
        onnx.save(graph, path)

    encoder = session(contentvec)
    prefix = session(staging / "prefix.onnx")
    (waveform,) = encoder.get_inputs()
    if len(waveform.shape) not in (2, 3):
        raise ValueError("Expected a rank 2 or 3 ContentVec waveform input")

    rng = np.random.default_rng(42)
    batches = []
    samples = frames * 160
    for clip in clips:
        speech = read_speech(clip)
        speech = np.pad(speech, (0, max(0, samples - speech.size)))
        # Sample across the clip instead of calibrating on its opening silence.
        starts = range(0, speech.size - samples + 1, 1600)
        count = min(24, len(starts))
        for index in np.linspace(0, len(starts) - 1, count, dtype=np.int64):
            start = starts[index]
            signal = speech[start:start + samples]
            if np.max(np.abs(signal)) < 0.005:
                continue
            (features,) = encoder.run(None, {waveform.name: signal.reshape([1] * (len(waveform.shape) - 1) + [-1])})
            if features.ndim != 3 or features.shape[0] != 1 or features.shape[2] != width or features.shape[1] not in (frames // 2 - 1, frames // 2):
                raise ValueError("ContentVec output does not match the voice feature width or frame rate")
            phone = features[:, np.minimum(np.arange(frames) // 2, features.shape[1] - 1), :]
            f0, pitch = pitch_yin(signal, frames)
            noise = rng.standard_normal((1, latent_channels, frames), dtype=np.float32) * np.float32(0.66666)
            feeds = dict(zip(inputs, (phone, np.array([frames], np.int64), pitch, f0,
                                      np.array([0], np.int64), noise)))
            batches.append(dict(zip(boundary, prefix.run(boundary, feeds))))
    del encoder, prefix
    if len(batches) < 4:
        raise ValueError("Provide a longer WAV with at least four non-silent calibration windows")

    float_path = staging / "decoder-fp32.onnx"
    decoder_path = staging / "decoder.onnx"
    ops = ["Conv", "ConvTranspose", "LeakyRelu", "Add", "Tanh"]
    quantize_static(float_path, decoder_path, Reader(batches), quant_format=QuantFormat.QDQ,
                    op_types_to_quantize=ops, activation_type=QuantType.QUInt8, weight_type=QuantType.QUInt8,
                    extra_options={"ForceQuantizeNoInputCheck": True})
    onnx.checker.check_model(str(decoder_path))
    baseline = session(float_path)
    quantized = session(decoder_path)
    for batch in batches[::max(1, len(batches) // 4)]:
        (reference,) = baseline.run(None, batch)
        (output,) = quantized.run(None, batch)
        if output.shape != reference.shape or output.size != frames * rate // 100 or not np.isfinite(output).all():
            raise ValueError("Quantized decoder failed its audio output check")
        if np.max(np.abs(reference)) > 0.01 and np.max(np.abs(output)) < 0.001:
            raise ValueError("Quantized decoder produced silence on an active calibration window")

    archive = staging / "voice.rvcpack"
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=1) as package:
        package.writestr("format", "liminspace-rvc-htp-v1\n")
        for name in ("voice.onnx", "prefix.onnx", "decoder.onnx"):
            package.write(staging / name, name)
    os.replace(archive, destination)
    print(f"INT8 decoder calibrated on {len(batches)} speech windows")
