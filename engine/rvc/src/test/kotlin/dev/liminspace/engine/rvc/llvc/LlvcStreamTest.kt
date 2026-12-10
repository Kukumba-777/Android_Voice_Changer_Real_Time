package dev.liminspace.engine.rvc.llvc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class LlvcStreamTest {
    @Test
    fun `lookahead is reused as next input and output never overlaps`() {
        val window = LlvcWindow(block = 4, left = 1, right = 1)
        val windows = mutableListOf<FloatArray>()
        fun feed(vararg samples: Float) = window.feed(samples) { input ->
            windows += input.copyOf()
            input.copyOfRange(1, 5)
        }

        assertEquals(0, feed(1f, 2f, 3f, 4f).size)
        assertArrayEquals(floatArrayOf(1f, 2f, 3f, 4f), feed(5f, 6f), 0f)
        assertArrayEquals(floatArrayOf(5f, 6f, 7f, 8f, 9f, 10f, 11f, 12f), feed(7f, 8f, 9f, 10f, 11f, 12f, 13f), 0f)
        assertArrayEquals(floatArrayOf(0f, 1f, 2f, 3f, 4f, 5f), windows[0], 0f)
        assertArrayEquals(floatArrayOf(4f, 5f, 6f, 7f, 8f, 9f), windows[1], 0f)
        assertArrayEquals(floatArrayOf(8f, 9f, 10f, 11f, 12f, 13f), windows[2], 0f)
    }

    @Test
    fun `resampling does not round the length of each block`() {
        for ((from, to) in listOf(
            44100 to 16000,
            16000 to 44100,
            48000 to 16000,
            16000 to 48000,
            48000 to 32000,
            48000 to 48000,
            32000 to 48000,
        )) {
            val input = FloatArray(from * 2) { (it % 37 - 18) / 18f }
            val single = LlvcResampler(from, to).feed(input)
            val chunked = LlvcResampler(from, to)
            val chunks = input.indices.step(832).flatMap { start ->
                chunked.feed(input.copyOfRange(start, minOf(start + 832, input.size))).asList()
            }.toFloatArray()
            assertArrayEquals(single, chunks, 0f)
            val expected = if (from == to) input.size else ((input.size - 1L) * to + from - 1) / from
            assertEquals(expected.toInt(), chunks.size)
        }
    }
}
