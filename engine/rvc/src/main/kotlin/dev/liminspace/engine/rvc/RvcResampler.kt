package dev.liminspace.engine.rvc

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Band-limited rational resampling. Live mode keeps phase and FIR history across feeds. */
internal class RvcResampler(private val from: Int, private val to: Int, private val live: Boolean) {
    private val history = if (live && from != to) FloatArray(2 * RADIUS + (from - 1) / to + 1) else FloatArray(0)
    private val kernels = if (from == to) emptyArray() else makeKernels(from, to)
    private var consumed = 0L
    private var emitted = 0L

    fun feed(input: FloatArray): FloatArray {
        if (from == to || input.isEmpty()) return input
        check(live || consumed == 0L) { "Offline resampling expects the complete signal" }
        val end = consumed + input.size
        val target = end * to / from
        val output = FloatArray((target - emitted).toInt())
        for (i in output.indices) {
            val position = (emitted + i) * from
            val phase = ((position % to) * PHASES / to).toInt()
            val left = (position / to - consumed).toInt() - (if (live) 2 * RADIUS else RADIUS)
            val kernel = kernels[phase]
            var sum = 0f
            if (left >= 0 && left <= input.size - TAPS) {
                for (j in kernel.indices) sum += input[left + j] * kernel[j]
            } else {
                for (j in kernel.indices) {
                    val index = left + j
                    val sample = when {
                        index in input.indices -> input[index]
                        !live -> input[index.coerceIn(0, input.lastIndex)]
                        index < 0 -> history[history.size + index]
                        else -> error("Live filter read ahead of input")
                    }
                    sum += sample * kernel[j]
                }
            }
            output[i] = sum
        }
        if (live) {
            val keep = minOf(history.size, input.size)
            history.copyInto(history, 0, keep)
            input.copyInto(history, history.size - keep, input.size - keep)
        }
        consumed = end
        emitted = target
        return output
    }

    private companion object {
        const val RADIUS = 48
        const val TAPS = 2 * RADIUS + 1
        const val PHASES = 128

        fun makeKernels(from: Int, to: Int): Array<FloatArray> {
            val cutoff = minOf(1.0, to.toDouble() / from) * 0.94
            return Array(PHASES) { phase ->
                val fractional = phase.toDouble() / PHASES
                val taps = FloatArray(TAPS) { tap ->
                    val x = tap - RADIUS - fractional
                    val angle = PI * x / RADIUS
                    val window = if (kotlin.math.abs(x) > RADIUS) 0.0 else
                        0.42 + 0.5 * cos(angle) + 0.08 * cos(2 * angle)
                    val sinc = if (x == 0.0) cutoff else sin(PI * cutoff * x) / (PI * x)
                    (sinc * window).toFloat()
                }
                val dc = taps.sum()
                for (i in taps.indices) taps[i] /= dc
                taps
            }
        }
    }
}
