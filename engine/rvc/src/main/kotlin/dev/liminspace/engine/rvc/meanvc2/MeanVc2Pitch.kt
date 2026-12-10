package dev.liminspace.engine.rvc.meanvc2

/** Pitch-only post-processing. One instance owns the state for a capture epoch. */
internal class MeanVc2Pitch(semitones: Int) : AutoCloseable {
    private var handle = create(MeanVc2Stream.RATE, semitones).also {
        check(it != 0L) { "Could not start the MeanVC2 pitch shifter" }
    }

    fun feed(input: FloatArray, end: Boolean = false): FloatArray {
        if (input.isEmpty() && !end) return input
        return checkNotNull(process(handle, input, end)) { "MeanVC2 pitch shifting failed" }
    }

    override fun close() {
        if (handle != 0L) destroy(handle)
        handle = 0L
    }

    private external fun create(rate: Int, semitones: Int): Long
    private external fun process(handle: Long, input: FloatArray, end: Boolean): FloatArray?
    private external fun destroy(handle: Long)

    private companion object {
        init { System.loadLibrary("liminspace_rvc_bridge") }
    }
}
