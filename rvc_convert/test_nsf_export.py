import io
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import numpy as np
import onnxruntime as ort
import torch

from export_rvc import StableSineGen


class NsfExportTest(unittest.TestCase):
    def test_phase_after_unvoiced_frames(self):
        for rate, frames in [(32000, 40), (40000, 40), (48000, 24), (48000, 40)]:
            with self.subTest(rate=rate, frames=frames):
                hop = rate // 100
                source = SimpleNamespace(harmonic_num=0, sampling_rate=rate, sine_amp=0.1,
                                         noise_std=0.003, voiced_threshold=0)
                generator = StableSineGen(source)

                class TestSource(torch.nn.Module):
                    def forward(self, f0):
                        return generator(f0, hop)[0]

                f0 = np.resize([174.2, 218.13, 0, 0, 0, 149.79, 0, 274.46], frames).astype(np.float32)[None]
                graph = io.BytesIO()
                # Fix only the independent excitation noise for the phase comparison.
                with patch.object(torch, "randn_like", torch.zeros_like):
                    torch.onnx.export(TestSource(), (torch.from_numpy(f0),), graph,
                                      input_names=["f0"], opset_version=18, dynamo=False)
                options = ort.SessionOptions()
                options.intra_op_num_threads = 1
                runtime = ort.InferenceSession(graph.getvalue(), options, providers=["CPUExecutionProvider"])
                actual, = runtime.run(None, {"f0": f0})
                f0_at_sample = np.repeat(f0.astype(np.float64).ravel(), hop)
                phase = np.cumsum(f0_at_sample / rate)
                expected = 0.1 * np.sin(2 * np.pi * phase) * (f0_at_sample > 0)
                np.testing.assert_allclose(actual.ravel(), expected, rtol=0, atol=5e-6)


if __name__ == "__main__":
    unittest.main()
