package dev.liminspace.engine.rvc.llvc

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/** Fixed inference windows; only the overlap and one partially filled block survive a feed. */
internal class LlvcWindow(val block: Int, val left: Int, val right: Int) {
    private val window = FloatArray(left + block + right)
    private var filled = left

    fun feed(input: FloatArray, render: (FloatArray) -> FloatArray): FloatArray {
        val output = FloatArray(((filled + input.size - left - right).coerceAtLeast(0) / block) * block)
        var consumed = 0
        var written = 0
        while (consumed < input.size) {
            val count = minOf(input.size - consumed, window.size - filled)
            input.copyInto(window, filled, consumed, consumed + count)
            filled += count
            consumed += count
            if (filled != window.size) continue
            render(window).copyInto(output, written)
            written += block
            window.copyInto(window, 0, block)
            filled = left + right
        }
        return output
    }
}

/** Keep the fractional phase across blocks, including 44.1 kHz capture. */
internal class LlvcResampler(private val from: Int, private val to: Int) {
    private var inputPosition = 0L
    private var outputPosition = 0L
    private var previous = 0f
    private val lowPass = if (from > to) arrayOf(
        LowPass(from, to * 0.44, 0.5411961), LowPass(from, to * 0.44, 1.306563),
    ) else emptyArray()

    fun feed(input: FloatArray): FloatArray {
        if (from == to) return input
        val end = inputPosition + to.toLong() * input.size
        // Linear interpolation needs the sample to the right of each output position.
        val available = (end - to - outputPosition).coerceAtLeast(0)
        val output = FloatArray(ceil(available.toDouble() / from).toInt())
        var written = 0
        for (value in input) {
            var sample = value
            for (filter in lowPass) sample = filter.process(sample)
            while (outputPosition < inputPosition) {
                val fraction = (outputPosition - inputPosition + to).toFloat() / to
                output[written++] = previous + (sample - previous) * fraction
                outputPosition += from
            }
            previous = sample
            inputPosition += to
        }
        return output
    }

    private class LowPass(rate: Int, cutoff: Double, q: Double) {
        private val frequency = 2 * PI * cutoff / rate
        private val cosine = cos(frequency)
        private val alpha = sin(frequency) / (2 * q)
        private val b0 = ((1 - cosine) / (2 * (1 + alpha))).toFloat()
        private val a1 = (-2 * cosine / (1 + alpha)).toFloat()
        private val a2 = ((1 - alpha) / (1 + alpha)).toFloat()
        private var z1 = 0f
        private var z2 = 0f

        fun process(input: Float): Float {
            val output = b0 * input + z1
            z1 = 2 * b0 * input - a1 * output + z2
            z2 = b0 * input - a2 * output
            return output
        }
    }
}
