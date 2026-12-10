package dev.liminspace.engine.rvc.live

import timber.log.Timber

/** Bounded histogram of processing time; contains no microphone data. */
internal class RvcLiveTimings {
    private val histogram = IntArray(1001)
    private var blocks = 0
    private var misses = 0
    private var worst = 0L
    private var inputHighMs = 0
    private var outputLowMs = Int.MAX_VALUE
    private var outputHighMs = 0

    fun queues(depth: Long, rate: Int, outputStarted: Boolean) {
        inputHighMs = maxOf(inputHighMs, (depth ushr 32).toInt() * 1000 / rate)
        if (outputStarted) {
            val pendingMs = depth.toInt() * 1000 / rate
            outputLowMs = minOf(outputLowMs, pendingMs)
            outputHighMs = maxOf(outputHighMs, pendingMs)
        }
    }

    fun add(milliseconds: Long, overBudget: Boolean) {
        histogram[milliseconds.coerceIn(0, histogram.lastIndex.toLong()).toInt()]++
        blocks++
        if (overBudget) misses++
        worst = maxOf(worst, milliseconds)
        if (blocks % 60 == 0) log("progress")
    }

    fun log(reason: String) {
        if (blocks == 0) return
        Timber.tag("liminspace-rvc-live").i(
            "%s: batches=%d p50=%dms p95=%dms p99=%dms max=%dms over_budget=%d input_queue_max=%dms output_queue_min/max=%s",
            reason, blocks, percentile(50), percentile(95), percentile(99), worst, misses, inputHighMs,
            if (outputLowMs == Int.MAX_VALUE) "n/a" else "$outputLowMs/$outputHighMs ms",
        )
    }

    private fun percentile(percent: Int): Int {
        val threshold = (blocks.toLong() * percent + 99) / 100
        var seen = 0L
        histogram.forEachIndexed { milliseconds, count ->
            seen += count
            if (seen >= threshold) return milliseconds
        }
        return histogram.lastIndex
    }
}
