package dev.liminspace.engine.vcam.xposed

/** Counter-clockwise transform from the composed image to the producer buffer. */
internal object PreviewOrientation {
    fun forLegacyDisplay(sensor: Int, display: Int, front: Boolean): Int =
        Math.floorMod(if (front) -sensor - display else sensor - display, 360)

    fun forBuffer(sensor: Int, width: Int, height: Int): Int =
        if (width > height) sensor else 0
}
