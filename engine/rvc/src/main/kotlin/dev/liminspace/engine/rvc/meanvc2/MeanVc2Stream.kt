package dev.liminspace.engine.rvc.meanvc2

import ai.onnxruntime.OrtSession
import java.util.Random

/** Streaming state for the 120 ms + 40 ms ONNX export. Recreated for every capture epoch.
 * State transitions follow ASLP-lab/MeanVC2's run_rt.py and kiarina/meanvc2_onnx's
 * onnx_stream.py (Apache-2.0); see the bundled MeanVC2 notice and license.
 */
internal class MeanVc2Stream(
    private val ort: MeanVc2Ort,
    private val sessions: Map<String, OrtSession>,
    private val timbre: MeanVc2Timbre,
    private val noise: () -> Float = gaussianNoise(),
    private val steps: Int = 2,
) {
    init { require(steps in 1..3) }

    private var samples = FloatArray(0)
    private var fbankHistory = FloatArray(0)
    private var bnLast: FloatArray? = null
    private var bnBuffer = FloatArray(0)
    private var asrOffset = 8
    private var attention = FloatArray(6 * 4 * 8 * 128)
    private var convolution = FloatArray(6 * 256 * 8)
    private var ditOffset = 0
    private var kv = List(8) { FloatArray(0) }
    private var noiseTail = FloatArray(0)
    private var melTail: FloatArray? = null
    private var wavTail: FloatArray? = null

    fun process(block: FloatArray): FloatArray {
        require(block.size == BLOCK_SAMPLES)
        val features = encode(block) ?: return FloatArray(0)
        bnBuffer += features
        var audio = FloatArray(0)
        while (bnBuffer.size >= DIT_FRAMES * BN_WIDTH) {
            val condition = bnBuffer.copyOf(DIT_FRAMES * BN_WIDTH)
            bnBuffer = bnBuffer.copyOfRange(OUTPUT_FRAMES * BN_WIDTH, bnBuffer.size)
            audio += vocode(generate(condition))
        }
        return audio
    }

    private fun encode(block: FloatArray): FloatArray? {
        val pcm = samples + block
        val frames = 1 + (pcm.size - ANALYSIS_WINDOW) / HOP
        val framed = FloatArray(frames * ANALYSIS_WINDOW) { index ->
            pcm[(index / ANALYSIS_WINDOW) * HOP + index % ANALYSIS_WINDOW] * 32768f
        }
        samples = pcm.copyOfRange(frames * HOP, pcm.size)
        val features = fbankHistory + ort.run(sessions.getValue("fbank.onnx")) {
            floats("frames", framed, frames.toLong(), ANALYSIS_WINDOW.toLong())
        }.requireTensor("fbank", frames * MEL_WIDTH)
        val windowFloats = 19 * MEL_WIDTH
        if (features.size < windowFloats) {
            fbankHistory = features
            return null
        }
        // One 16-frame stride per call; retain the three overlapping frames.
        check(features.size < windowFloats + 16 * MEL_WIDTH)
        fbankHistory = features.copyOfRange(16 * MEL_WIDTH, features.size)
        if (asrOffset >= 4000) asrOffset = maxOf(8, asrOffset - 4000)
        val result = ort.run(sessions.getValue("asr.onnx")) {
            floats("xs", features.copyOf(windowFloats), 1, 19, 80)
            scalar("offset", asrOffset)
            scalar("required_cache_size", 8)
            floats("att_cache", attention, 6, 4, 8, 128)
            floats("cnn_cache", convolution, 6, 1, 256, 8)
        }
        asrOffset += 4
        attention = result.requireTensor("new_att_cache", attention.size)
        convolution = result.requireTensor("new_cnn_cache", convolution.size)
        val bn = result.requireTensor("bn", 4 * BN_WIDTH)
        val points = bnLast?.plus(bn) ?: bn
        bnLast = bn.copyOfRange(bn.size - BN_WIDTH, bn.size)
        val intervals = points.size / BN_WIDTH - 1
        // Linear interpolation with aligned corners. The first point overlaps the previous call.
        return FloatArray(DIT_FRAMES * BN_WIDTH) { index ->
            val position = (index / BN_WIDTH + 1) * (intervals.toFloat() / DIT_FRAMES)
            val lower = position.toInt().coerceAtMost(intervals - 1)
            val weight = position - lower
            val element = lower * BN_WIDTH + index % BN_WIDTH
            points[element] * (1f - weight) + points[element + BN_WIDTH] * weight
        }
    }

    private fun generate(condition: FloatArray): FloatArray {
        val latent = FloatArray(DIT_FRAMES * MEL_WIDTH) { noise() }
        noiseTail.copyInto(latent)
        noiseTail = latent.copyOfRange(OUTPUT_FRAMES * MEL_WIDTH, latent.size)
        if (ditOffset >= 4000) {
            ditOffset = 0
            kv = List(8) { FloatArray(0) }
        }
        // Keep the recurrent cache from the final evaluation only.
        val dt = 1f / steps
        for (step in 0 until steps) {
            val t = 1f - step * dt
            val r = if (step == steps - 1) 0f else t - dt
            val result = ort.run(sessions.getValue("dit.onnx")) {
                floats("x", latent, 1, 16, 80)
                floats("t", floatArrayOf(t), 1)
                floats("r", floatArrayOf(r), 1)
                floats("cond", condition, 1, 16, 256)
                floats("spks", timbre.embedding, 1, 256)
                floats("k_mem", timbre.key, 1, 32, 256)
                floats("v_mem", timbre.value, 1, 32, 256)
                scalar("offset", ditOffset)
                cacheNames.forEachIndexed { index, name ->
                    floats(name, kv[index], 1, 2, (kv[index].size / 128).toLong(), 64)
                }
            }
            val update = result.requireTensor("u", latent.size)
            for (i in latent.indices) latent[i] -= dt * update[i]
            if (step == steps - 1) {
                kv = cacheNames.map { name -> result.getValue("new_$name").also {
                    check(it.size % 128 == 0 && it.size <= 36 * 128) { "Invalid MeanVC2 DiT cache" }
                } }
            }
        }
        ditOffset += OUTPUT_FRAMES
        return latent.copyOf(OUTPUT_FRAMES * MEL_WIDTH)
    }

    private fun vocode(mel: FloatArray): FloatArray {
        val frames = (melTail?.plus(mel) ?: mel)
        val count = frames.size / MEL_WIDTH
        melTail = frames.copyOfRange(frames.size - 2 * MEL_WIDTH, frames.size)
        val channelFirst = FloatArray(frames.size) { index ->
            (frames[(index % count) * MEL_WIDTH + index / count] + 1f) * 0.5f
        }
        val waveform = ort.run(sessions.getValue("vocos.onnx")) {
            floats("mel", channelFirst, 1, MEL_WIDTH.toLong(), count.toLong())
        }.requireTensor("wav", (count - 1) * HOP)
        wavTail?.let { tail ->
            for (i in 0 until HOP) {
                val t = i.toFloat() / (HOP - 1)
                waveform[i] = tail[i] * (1f - t) + waveform[i] * t
            }
        }
        check(waveform.all(Float::isFinite)) { "MeanVC2 returned non-finite audio" }
        wavTail = waveform.copyOfRange(waveform.size - HOP, waveform.size)
        return waveform.copyOf(waveform.size - HOP)
    }

    companion object {
        const val RATE = 16_000
        const val BLOCK_SAMPLES = 2560
        private const val ANALYSIS_WINDOW = 400
        private const val HOP = 160
        private const val BN_WIDTH = 256
        private const val MEL_WIDTH = 80
        private const val DIT_FRAMES = 16
        private const val OUTPUT_FRAMES = 12
        private val cacheNames = (0..3).flatMap { listOf("k_cache$it", "v_cache$it") }

        private fun gaussianNoise(): () -> Float {
            val random = Random(0)
            return { random.nextGaussian().toFloat() }
        }
    }
}
