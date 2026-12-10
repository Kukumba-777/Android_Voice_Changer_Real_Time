package dev.liminspace.engine.vcam.xposed

import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewOrientationTest {
    @Test fun `portrait display requests yield upright Camera1 buffers for both lenses`() {
        assertEquals(0, PreviewOrientation.forLegacyDisplay(90, 90, front = false))
        assertEquals(0, PreviewOrientation.forLegacyDisplay(270, 90, front = true))
        assertEquals(0, PreviewOrientation.forLegacyDisplay(90, 270, front = true))
    }

    @Test fun `legacy recording honors its requested display orientation`() {
        assertEquals(90, PreviewOrientation.forLegacyDisplay(90, 0, front = false))
        assertEquals(90, PreviewOrientation.forLegacyDisplay(270, 0, front = true))
        assertEquals(270, PreviewOrientation.forLegacyDisplay(90, 180, front = false))
    }

    @Test fun `landscape Camera2 buffers keep sensor orientation and portrait buffers stay upright`() {
        assertEquals(270, PreviewOrientation.forBuffer(270, 1280, 720))
        assertEquals(0, PreviewOrientation.forBuffer(270, 720, 1280))
    }
}
