package dev.liminspace.engine.vcam.xposed

import android.graphics.ImageFormat
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class LegacyPreviewFrameTest {
    @Test fun `NV21 keeps U and V distinct without reading past the last pair`() {
        val preview = checkNotNull(LegacyPreviewFrame.create(4, 2, ImageFormat.NV21))
        val source = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 41, 101, 42, 102)
        val target = ByteBuffer.allocate(16)
        assertEquals(source.size, preview.byteCount)
        preview.copyI420(source, 4, 2, target, 4)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 101, 102, 41, 42), target.array().copyOfRange(4, 16))
    }

    @Test fun `YV12 skips luma and chroma padding`() {
        val preview = checkNotNull(LegacyPreviewFrame.create(4, 2, ImageFormat.YV12))
        val source = ByteArray(64).apply {
            byteArrayOf(1, 2, 3, 4).copyInto(this, 0)
            byteArrayOf(5, 6, 7, 8).copyInto(this, 16)
            byteArrayOf(41, 42).copyInto(this, 32)
            byteArrayOf(101, 102).copyInto(this, 48)
        }
        assertEquals(source.size, preview.byteCount)
        val target = ByteBuffer.allocate(12)
        preview.copyI420(source, 4, 2, target, 0)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 101, 102, 41, 42), target.array())
    }
}
