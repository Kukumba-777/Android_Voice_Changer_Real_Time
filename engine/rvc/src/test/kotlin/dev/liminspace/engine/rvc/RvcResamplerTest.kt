package dev.liminspace.engine.rvc

import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RvcResamplerTest {
    @Test
    fun liveFeedsPreservePhaseAndSampleCount() {
        for ((from, to) in listOf(44100 to 16000, 48000 to 16000, 16000 to 48000, 48000 to 8000, 40000 to 44100)) {
            val input = tone(12345, from, 1100)
            val expected = RvcResampler(from, to, live = true).feed(input)
            val resampler = RvcResampler(from, to, live = true)
            val result = input.asList().chunked(137).flatMap { resampler.feed(it.toFloatArray()).asList() }.toFloatArray()
            assertEquals(input.size * to / from, result.size)
            assertArrayEquals(expected, result, 0f)
        }
    }

    @Test
    fun rejectsOutOfBandInputWithoutAttenuatingSpeechBand() {
        for (rate in listOf(44100, 48000)) {
            for (live in listOf(false, true)) {
                fun rms(hz: Int): Double {
                    val input = tone(rate / 2, rate, hz)
                    val result = RvcResampler(rate, 16000, live).feed(input).drop(100).dropLast(100)
                    return sqrt(result.map { (it * it).toDouble() }.average())
                }
                assertTrue(rms(3000) > 0.69)
                assertTrue(rms(10000) < 0.001)
            }
        }
    }

    private fun tone(size: Int, rate: Int, hz: Int): FloatArray =
        FloatArray(size) { sin(2 * PI * hz * it / rate).toFloat() }
}
