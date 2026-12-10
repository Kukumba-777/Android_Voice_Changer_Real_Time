package dev.liminspace.engine.rvc

/** Slides by one output block, retaining left context and a small right lookahead. */
internal class RvcStreamWindow(
    private val block: Int,
    private val context: Int,
    private val hop: Int,
    gateQuietInput: Boolean = false,
) {
    private val frames = block + 2 * context
    private val window = FloatArray(frames * hop)
    private var filled = context * hop
    private var tail = FloatArray(0)
    private val gate = if (gateQuietInput) RvcLiveGate(block, context, hop) else null
    var quietBlocks: Int = 0
        private set
    var inferredBlocks: Int = 0
        private set

    fun process(
        input: FloatArray,
        samplesPerFrame: Int,
        seamFrames: Int,
        render: (FloatArray, Int) -> FloatArray,
    ): FloatArray {
        val stride = block * hop
        val blockSamples = block * samplesPerFrame
        val seam = seamFrames * samplesPerFrame
        val ready = ((filled + input.size - (window.size - stride)).coerceAtLeast(0)) / stride
        val output = FloatArray(ready * blockSamples)
        var consumed = 0
        var written = 0
        while (consumed < input.size) {
            val count = minOf(input.size - consumed, window.size - filled)
            input.copyInto(window, filled, consumed, consumed + count)
            consumed += count
            filled += count
            if (filled != window.size) continue
            if (gate?.prepare(window) != false) {
                val rendered = render(window, frames)
                val start = context * samplesPerFrame
                rendered.copyInto(output, written, start, start + blockSamples)
                // Both predictions cover the same time interval across the seam.
                for (i in tail.indices) {
                    val blend = (i + 1f) / (tail.size + 1f)
                    output[written + i] = tail[i] * (1f - blend) + output[written + i] * blend
                }
                if (tail.isEmpty()) tail = FloatArray(seam)
                rendered.copyInto(tail, 0, start + blockSamples, start + blockSamples + seam)
                gate?.apply(output, written, samplesPerFrame)
                inferredBlocks++
            } else {
                // Publish a full silent block so the capture timeline does not slip.
                if (tail.isNotEmpty()) tail = FloatArray(0)
                quietBlocks++
            }
            written += blockSamples
            window.copyInto(window, 0, stride, window.size)
            filled -= stride
        }
        check(written == output.size)
        return output
    }
}

internal object RvcLiveProfile {
    const val BLOCK_MS = 160
}
