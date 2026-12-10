package dev.liminspace.engine.rvc

/** Gates converted audio using the level of the corresponding microphone frames. */
internal class RvcLiveGate(private val block: Int, private val context: Int, private val hop: Int) {
    private val lookahead = minOf(context, LOOKAHEAD)
    private val power = DoubleArray(block + lookahead)
    private val open = BooleanArray(block)
    private var hold = 0
    private var previousOpen = false

    fun prepare(window: FloatArray): Boolean {
        for (frame in power.indices) {
            val start = (context + frame) * hop
            var sum = 0.0
            var square = 0.0
            for (i in start until start + hop) {
                val sample = window[i].toDouble()
                sum += sample
                square += sample * sample
            }
            val mean = sum / hop
            // Ignore DC offset; a steady microphone offset is not speech.
            power[frame] = square / hop - mean * mean
        }
        var audible = previousOpen // Allow the final ramp to complete after speech.
        for (frame in open.indices) {
            val threshold = if (hold > 0) CLOSE_POWER else OPEN_POWER
            if (power[frame] >= threshold) hold = HOLD_FRAMES
            // Use the model's existing lookahead to preserve quiet consonants before speech.
            open[frame] = hold > 0 || (frame + 1..frame + lookahead).any { power[it] >= OPEN_POWER }
            if (hold > 0) hold--
            audible = audible || open[frame]
        }
        return audible
    }

    fun apply(output: FloatArray, offset: Int, samplesPerFrame: Int) {
        for (frame in open.indices) {
            val start = offset + frame * samplesPerFrame
            if (open[frame] != previousOpen) {
                for (i in 0 until samplesPerFrame) {
                    val ramp = (i + 1f) / samplesPerFrame
                    output[start + i] *= if (open[frame]) ramp else 1f - ramp
                }
            } else if (!open[frame]) {
                output.fill(0f, start, start + samplesPerFrame)
            }
            previousOpen = open[frame]
        }
    }

    private companion object {
        // Power thresholds for normalized PCM (approximately -48/-54 dBFS RMS).
        const val OPEN_POWER = 0.000016
        const val CLOSE_POWER = 0.000004
        const val LOOKAHEAD = 3 // 30 ms at 100 Hz.
        const val HOLD_FRAMES = 8
    }
}
