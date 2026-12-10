package dev.liminspace.engine.vcam.xposed

import android.graphics.ImageFormat
import java.nio.ByteBuffer

/** Camera1 layout, including the aligned V and U rows in planar YV12. */
internal class LegacyPreviewFrame private constructor(
    val width: Int,
    val height: Int,
    private val yStride: Int,
    private val chromaStride: Int,
    private val chromaStep: Int,
    private val interleaved: Boolean,
) {
    private val vOffset = yStride * height
    private val uOffset = vOffset + if (interleaved) 1 else chromaStride * (height / 2)
    val byteCount = vOffset + chromaStride * (height / 2) * if (interleaved) 1 else 2

    fun copyI420(data: ByteArray, targetWidth: Int, targetHeight: Int, out: ByteBuffer, offset: Int) {
        for (row in 0 until targetHeight) {
            val sourceOffset = row * height / targetHeight * yStride
            val targetOffset = offset + row * targetWidth
            if (targetWidth == width) {
                out.position(targetOffset)
                out.put(data, sourceOffset, width)
            } else {
                for (col in 0 until targetWidth) {
                    out.put(targetOffset + col, data[sourceOffset + col * width / targetWidth])
                }
            }
        }
        val targetChromaWidth = targetWidth / 2
        val targetChromaHeight = targetHeight / 2
        val targetU = offset + targetWidth * targetHeight
        val targetV = targetU + targetChromaWidth * targetChromaHeight
        for (row in 0 until targetChromaHeight) {
            val sourceRow = row * (height / 2) / targetChromaHeight * chromaStride
            val targetRow = row * targetChromaWidth
            for (col in 0 until targetChromaWidth) {
                val sourceCol = col * (width / 2) / targetChromaWidth
                val source = sourceRow + sourceCol * chromaStep
                out.put(targetU + targetRow + col, data[uOffset + source])
                out.put(targetV + targetRow + col, data[vOffset + source])
            }
        }
    }

    companion object {
        fun create(width: Int, height: Int, format: Int): LegacyPreviewFrame? {
            if (width < 2 || height < 2 || width % 2 != 0 || height % 2 != 0) return null
            return when (format) {
                ImageFormat.NV21 -> LegacyPreviewFrame(width, height, width, width, 2, true)
                ImageFormat.YV12 -> {
                    val yStride = align16(width)
                    LegacyPreviewFrame(width, height, yStride, align16(yStride / 2), 1, false)
                }
                else -> null
            }
        }

        private fun align16(value: Int): Int = (value + 15) and 15.inv()
    }
}
