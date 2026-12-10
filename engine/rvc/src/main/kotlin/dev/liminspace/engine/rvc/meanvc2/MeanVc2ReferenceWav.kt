package dev.liminspace.engine.rvc.meanvc2

import dev.liminspace.engine.rvc.llvc.LlvcResampler
import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.abs

/** Read a bounded PCM16 reference. Long recordings use only the first ten seconds. */
internal object MeanVc2ReferenceWav {
    fun read(input: InputStream): FloatArray = DataInputStream(input.buffered()).use { wav ->
        require(wav.readInt() == RIFF) { "Expected a PCM16 WAV file" }
        wav.readInt() // RIFF length
        require(wav.readInt() == WAVE) { "Expected a PCM16 WAV file" }
        var rate = 0
        var channels = 0
        var inspected = 0L
        while (inspected < 1_048_576) {
            val chunk = wav.readInt()
            val size = Integer.reverseBytes(wav.readInt()).toLong() and 0xffff_ffffL
            if (chunk == DATA) {
                require(rate > 0 && size % (channels * 2) == 0L) { "Invalid WAV data" }
                val frames = minOf(size / (channels * 2), rate.toLong() * 10).toInt()
                require(frames >= 2 * rate) { "Use at least two seconds of speech" }
                val mono = FloatArray(frames) {
                    var sum = 0
                    repeat(channels) { sum += java.lang.Short.reverseBytes(wav.readShort()).toInt() }
                    sum / (32768f * channels)
                }
                require(mono.any { abs(it) >= 0.004f }) { "Reference WAV is silent" }
                return@use LlvcResampler(rate, MeanVc2Stream.RATE).feed(mono)
            }
            val padded = size + size % 2
            inspected += padded + 8
            require(inspected <= 1_048_576) { "WAV headers are too large" }
            if (chunk == FMT) {
                require(size >= 16 && wav.uint16Le() == 1) { "Use uncompressed PCM16 WAV" }
                channels = wav.uint16Le()
                rate = Integer.reverseBytes(wav.readInt())
                wav.readInt() // Byte rate
                val alignment = wav.uint16Le()
                val bits = wav.uint16Le()
                require(channels in 1..2 && rate in 8000..96000 && alignment == 2 * channels && bits == 16) {
                    "Use mono or stereo PCM16 WAV (8–96 kHz)"
                }
                skip(wav, padded.toInt() - 16)
            } else {
                skip(wav, padded.toInt())
            }
        }
        error("WAV data not found")
    }

    private fun DataInputStream.uint16Le() = java.lang.Short.reverseBytes(readShort()).toInt() and 0xffff

    private fun skip(wav: DataInputStream, count: Int) {
        var left = count
        while (left > 0) {
            val skipped = wav.skipBytes(left)
            if (skipped == 0) {
                wav.readByte()
                left--
            } else left -= skipped
        }
    }

    private const val RIFF = 0x52494646
    private const val WAVE = 0x57415645
    private const val FMT = 0x666d7420
    private const val DATA = 0x64617461
}
