package dev.liminspace.engine.rvc

import timber.log.Timber

internal class RvcStageTimings {
    private val stages = Array(6) { IntArray(501) }
    private var blocks = 0

    fun record(start: Long, content: Long, pitch: Long, prefixStart: Long, prefixEnd: Long, decoderStart: Long, end: Long) {
        add(0, content - start)
        add(1, pitch - content)
        add(2, prefixStart - pitch)
        add(3, prefixEnd - prefixStart)
        add(4, decoderStart - prefixEnd)
        add(5, end - decoderStart)
        if (++blocks % 60 == 0) log()
    }

    private fun add(stage: Int, nanos: Long) {
        stages[stage][(nanos / 1_000_000).coerceIn(0, 500).toInt()]++
    }

    fun logRemainder() {
        if (blocks % 60 != 0) log()
    }

    private fun log() {
        fun percentile(samples: IntArray, percent: Int): Int {
            var count = 0L
            val threshold = (blocks.toLong() * percent + 99) / 100
            for (ms in samples.indices) {
                count += samples[ms]
                if (count >= threshold) return ms
            }
            return samples.lastIndex
        }
        val summary = listOf("contentvec", "pitch", "prepare_inputs", "cpu_generator", "bind_decoder", "decoder_and_readback")
            .zip(stages).joinToString(" ") { (name, samples) ->
                "$name=${percentile(samples, 50)}/${percentile(samples, 95)}"
            }
        Timber.tag("liminspace-rvc").i("Inference stages: blocks=%d p50/p95 ms %s", blocks, summary)
    }
}
