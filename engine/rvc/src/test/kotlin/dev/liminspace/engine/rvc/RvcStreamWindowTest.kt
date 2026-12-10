package dev.liminspace.engine.rvc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RvcStreamWindowTest {
    @Test
    fun contentVecThreadsAreCappedToAvailableProcessors() {
        val available = Runtime.getRuntime().availableProcessors()
        assertTrue(rvcWorkerCount(available, 1) in 1..available)
        assertEquals(minOf(available, 2), rvcWorkerCount(available, 2))
        assertEquals(minOf(available, 5), rvcWorkerCount(available, 5))
    }

    @Test
    fun streamsEachSampleOnceAcrossOverlappingWindows() {
        val window = RvcStreamWindow(block = 4, context = 2, hop = 1)
        val render = { samples: FloatArray, _: Int -> samples.copyOf() }
        assertArrayEquals(FloatArray(0), window.process(floatArrayOf(1f, 2f, 3f), 1, 1, render), 0f)
        val input = FloatArray(11) { it + 4f }
        assertArrayEquals(FloatArray(12) { it + 1f }, window.process(input, 1, 1, render), 0f)
        assertArrayEquals(floatArrayOf(13f, 14f, 15f, 16f),
            window.process(floatArrayOf(15f, 16f, 17f, 18f), 1, 1, render), 0f)
    }

    @Test
    fun skipsSynthesisForQuietInputWithoutDroppingSamples() {
        val window = RvcStreamWindow(block = 16, context = 4, hop = 4, gateQuietInput = true)
        val background = FloatArray(36 * 4) { if (it % 2 == 0) 0.021f else 0.019f }
        val output = window.process(background, 4, 1) { _, _ -> error("Quiet input ran synthesis") }
        assertArrayEquals(FloatArray(32 * 4), output, 0f)
        assertEquals(2, window.quietBlocks)
    }

    @Test
    fun opensBeforeSpeechAndReturnsToSilenceWithSmoothEdges() {
        val window = RvcStreamWindow(block = 16, context = 4, hop = 4, gateQuietInput = true)
        // Speech starts across the seam. Lookahead opens the gate while still in the previous block.
        val input = FloatArray(52 * 4) { if (it / 4 == 17) (if (it % 2 == 0) 0.1f else -0.1f) else 0f }
        val output = window.process(input, 4, 1) { _, frames -> FloatArray(frames * 4) { 1f } }
        val expected = FloatArray(48 * 4)
        floatArrayOf(0.25f, 0.5f, 0.75f, 1f).copyInto(expected, 14 * 4)
        expected.fill(1f, 15 * 4, 25 * 4)
        floatArrayOf(0.75f, 0.5f, 0.25f, 0f).copyInto(expected, 25 * 4)
        assertArrayEquals(expected, output, 0f)
        assertEquals(2, window.inferredBlocks)
        assertEquals(1, window.quietBlocks)
    }
}
