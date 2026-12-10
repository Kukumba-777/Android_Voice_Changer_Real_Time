package dev.liminspace.engine.rvc.meanvc2

import dev.liminspace.domain.converter.ConversionEngine
import dev.liminspace.domain.converter.VoiceModelFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MeanVc2VoiceFormatTest {
    @Test
    fun `MeanVC2 voice packages cannot be chosen as other engines or encoders`() {
        val name = "voice.MEANVC2PACK"
        assertTrue(VoiceModelFile.isModel(name))
        assertTrue(VoiceModelFile.matchesEngine(name, ConversionEngine.MEANVC2))
        assertFalse(VoiceModelFile.matchesEngine(name, ConversionEngine.RVC))
        assertFalse(VoiceModelFile.matchesEngine(name, ConversionEngine.LLVC))
        assertFalse(VoiceModelFile.isEncoderCandidate(name))
    }

    @Test
    fun `timbre serialization preserves embedding and both token memories`() {
        val original = MeanVc2Timbre(
            FloatArray(MeanVc2Timbre.EMBEDDING) { it / 256f },
            FloatArray(MeanVc2Timbre.MEMORY) { it / 8192f },
            FloatArray(MeanVc2Timbre.MEMORY) { -it / 8192f },
        )
        val restored = MeanVc2Timbre.decode(original.encode())
        assertArrayEquals(original.embedding, restored.embedding, 0f)
        assertArrayEquals(original.key, restored.key, 0f)
        assertArrayEquals(original.value, restored.value, 0f)
    }

    @Test
    fun `stereo WAV is averaged to mono and odd metadata chunks are skipped`() {
        val frames = 32_000
        val dataSize = frames * 4
        val bytes = ByteBuffer.allocate(54 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".encodeToByteArray()).putInt(bytes.capacity() - 8).put("WAVE".encodeToByteArray())
        bytes.put("JUNK".encodeToByteArray()).putInt(1).put(42).put(0)
        bytes.put("fmt ".encodeToByteArray()).putInt(16).putShort(1).putShort(2)
        bytes.putInt(16_000).putInt(64_000).putShort(4).putShort(16)
        bytes.put("data".encodeToByteArray()).putInt(dataSize)
        repeat(frames) { bytes.putShort(16_384).putShort(-8_192) }
        val audio = MeanVc2ReferenceWav.read(bytes.array().inputStream())
        assertEquals(frames, audio.size)
        assertTrue(audio.all { it == 0.125f })
    }
}
