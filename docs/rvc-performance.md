# RVC on Snapdragon 8s Gen 3

Device: POCO F6 (`peridot`, SM8635, Adreno 735), Android with SELinux
Enforcing, ONNX Runtime QNN 1.24.3 / QAIRT 2.42.0. These are standalone
inference measurements, not microphone-to-app latency.

## Hu Tao v2, 48 kHz

The benchmark used 24 RVC frames per inference (240 ms input with context),
producing one 160 ms block. It replayed the same synthetic Russian speech and
measured warm runs. Total time includes ContentVec, pitch, the CPU generator
prefix, and the decoder. Runs were sequential where possible; contention and
temperature can affect results. In another run with background load, even the
existing Hexagon package missed the budget. This single clip is not a listening
evaluation.

| ContentVec / decoder | Decoder p50 | Total p50 / p95 | Blocks over 160 ms |
| --- | ---: | ---: | ---: |
| CPU FP32 / CPU FP32 | 226 ms | 300 / 347 ms | 30 / 30 |
| CPU FP32 / Adreno FP16 | 88 ms | 188 / 213 ms | 29 / 30 |
| CPU FP32 / existing Hexagon 8-bit package | 36 ms | 113 / 144 ms | 0 / 60 |
| CPU FP32 / experimental Hexagon 16-bit activations, 8-bit weights | 84 ms | 161 / 176 ms | 19 / 30 |
| Hexagon 8-bit ContentVec with CPU partitions / Adreno FP16 | 94 ms | 767 / 812 ms | 60 / 60 |

The Adreno FP16 decoder ran entirely on the QNN GPU backend with CPU fallback
disabled. Comparing both decoders on **identical** latent, speaker embedding and
harmonic input, its sample error relative to CPU FP32 was large (−13.7 dB waveform
SNR across 24 windows with seeded Gaussian latent noise). A CPU comparison on
a fixed test input showed that FP16 conversion alone can stay much closer to
FP32. The cause of the Adreno mismatch was not isolated.
The existing Hexagon decoder measured +8.7 dB on the same paired speech windows;
that is also a material signal difference, so keep FP32 as the quality reference.
Waveform SNR detects numerical differences; it does not rate perceived quality.

The initial static ContentVec export failed at `InstanceNormalization`. After
expanding the normalization into elementary operations and folding constants,
the graph ran with mixed Hexagon/CPU execution. QNN accounted for about 96% of
profiled kernel time, but the encoder alone had a 612 ms median. Simple CPU
dynamic INT8 quantization of ContentVec's matrix multiplications also changed
the features substantially. Neither encoder experiment is suitable as a default.

The production path retains the existing verified Hexagon decoder and FP32 CPU
fallback. The live screen reports the backend selected after preparation. In
the app on the same phone, the Hu Tao package passed the Hexagon probe (93% of
profiled decoder kernel time on QNN). A 44.1 kHz Recorder session processed 123
batches at p50/p95 146/171 ms, with 15 over budget. The app timing includes
streaming and resampling work, and stopping live closed the transport.

Hexagon FP16 was also tested with the FP32 decoder and QNN's FP16 precision
option as well as an explicit FP16 export. Both failed session initialization
on a harmonic-source convolution rejected after QNN's NHWC transform. A 2D
reshape did not remove the failure, and rewriting the first rejected convolution
as multiply/add moved the rejection to the next convolution. No Hexagon FP16
latency or quality result has been established.

The live YIN pitch tracker now stops calculating lags when the first
eligible dip and its right neighbor are known. On the same phone, all pitch
outputs were bit-identical across 512 windows of speech, sine waves, noise, and
silence; mean pitch-tracker time went from 0.322 to 0.252 ms in that test.

The next useful targets are equivalent ContentVec graph rewrites and a paired
accuracy check of the Adreno convolution/upsampling path. Compare any candidate
against the same FP32 output and measure the full pipeline before enabling it.

References: [ONNX Runtime QNN provider](https://onnxruntime.ai/docs/execution-providers/QNN-ExecutionProvider.html)
and [Qualcomm's Adreno backend guide](https://www.qualcomm.com/developer/blog/2025/05/unlocking-power-of-qualcomm-qnn-execution-provider-gpu-backend-onnx-runtime).

## Hu Tao export and resampling regression

With matching ContentVec, F0, latent noise and NSF noise, the original 40-frame
FP32 ONNX graph measured 7.5–108 dB waveform SNR against the upstream PyTorch
checkpoint across four Russian speech windows. The re-export measured 103–109 dB
on the same windows. The old NSF source inferred integer phase wraps from an
interpolated phase and accumulated phase at audio sample rate. The new export
integrates phase at 100 Hz and expands it analytically to audio samples, fixing
the measured divergence without changing the checkpoint weights. The app and
INT8 calibration also use the upstream inference scale for latent noise (0.66666).

RVC now uses an anti-aliasing FIR before downsampling; in live mode the filter
preserves fractional phase and history across feeds, with approximately 1 ms of
input filter delay at 44.1/48 kHz. The offline path uses the centered filter and
the same native pitch tracker as live. Regression tests verify that chunking does
not change the waveform and that a 10 kHz input tone stays below 0.001 RMS after
downsampling to 16 kHz.

On the same POCO F6 with SELinux Enforcing, a 4.136 s clip took about 11 ms
for native YIN in the final debug APK, versus 191 ms for Kotlin YIN in the
original plain-ONNX test. Total offline conversion took 8.0 s in that final
run versus 6.6 s originally; the separate sequential runs do not establish
an end-to-end speedup.

Streaming the same speech fixture repeatedly in 20 ms slices into the app's
RVC converter, with the stock 160 ms output stride, gave these results:

| Package / input rate | p50 / p95 / p99 | Max | Over 160 ms |
| --- | ---: | ---: | ---: |
| Old pack, new resampler, 48 kHz | 131 / 139 / 148 ms | 245 ms | 1 / 308 |
| Re-exported pack, 44.1 kHz | 137 / 153 / 158 ms | 214 ms | 3 / 308 |
| Re-exported pack, 48 kHz | 119 / 143 / 155 ms | 264 ms | 2 / 308 |

The re-export verified Hexagon INT8 (92–96% of profiled decoder kernel time
on QNN). These replay runs exclude AudioFlinger and do not measure queue
underruns, Telegram quality or mic-to-app latency.

## Live scheduling and stage profiling

On the same device and fixture, repeated four-run sweeps gave the following
results. Each probe processes the audio in 20 ms feeds; the long runs contain
308 timed blocks. Runs were sequential, so the small difference between four
and five workers is within observed run-to-run variation.

| CPU workers / setting | Blocks | p50 / p95 / p99 | Max | Over 160 ms |
| --- | ---: | ---: | ---: | ---: |
| 4 workers, spinning 1 ms, 48 kHz | 308 | 132 / 153 / 160 ms | 234 ms | 4 |
| 5 workers, spinning 1 ms, 48 kHz | 308 | 131 / 152 / 160 ms | 240 ms | 5 |
| 4 workers, SOLA enabled, 48 kHz | 308 | 125 / 160 / 171 ms | 267 ms | 16 |
| 4 workers, spinning 1 ms, 44.1 kHz | 308 | 130 / 163 / 176 ms | 283 ms | 22 |

SOLA was worse on this replay and remains disabled. Disabling ONNX worker
spinning also regressed in a shorter sweep: p95 166 ms and 32/102 blocks over
budget. Four workers did not show a reliable improvement over the existing
five-worker setting across both short and long runs, so the app default remains
five workers with 1 ms spinning.

The 48 kHz stage histogram in the long run (five workers) reported p50/p95:
ContentVec 62/71 ms, CPU generator 24/44 ms, HTP decoder plus readback 35/37 ms,
input packing 2/3 ms, and pitch preparation below 1 ms. ContentVec is the
largest single stage; this supports prioritizing a ContentVec-compatible
streaming student over more YIN or tensor-copy tuning. Reusable direct input
buffers are retained to avoid repeated large allocations, but packing itself
is already a small part of the measured block time.

The service logs capture epoch changes with queued input/output sample counts,
first-publish time, and queue-depth extrema alongside block histograms. This
helps distinguish capture restarts and queue starvation from slow inference.
The test APK replay harness bypasses AudioFlinger, so these runs cannot report
real capture queue behavior. The earlier user-recorded Telegram/Recorder
session showed capture epoch changes and two blocks over budget in 180 blocks;
the logs did not establish a reproducible microphone underrun.

## ContentVec worker tuning and capture-epoch diagnostics

ContentVec has an independent intra-op worker limit for live mode. The initial
debug setting requests four workers for ContentVec while retaining five workers
for the generator CPU graph; the limit is capped to the device's available
processors. This is a tuning candidate, not an accuracy or latency claim yet.
The current feature path, ContentVec graph, model windows and 100 Hz feature
alignment remain unchanged. The device replay after install should compare
ContentVec p50/p95 and full-block budget misses against the earlier 62/71 ms
stage result before retaining the lower worker count.

Each capture epoch now reports its end reason, duration, input feeds, returned
blocks, blocks over budget, time to first publish, maximum input queue depth,
minimum/maximum output queue depth, and queue depth at the transition. Same-rate
epoch changes are explicitly identified as capture restarts. Epoch summaries
are emitted when capture idles or changes epoch/rate, so short voice recordings
remain diagnosable even when they never reach the 60-block periodic log.
