package dev.liminspace.engine.avatar.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.max

/**
 * Converts camera frames into reusable ARGB bitmaps.
 *
 * The hook always sends tightly packed I420. Everything here is allocation
 * free after the first frame so a 30 fps session does not create GC pauses
 * on the render thread.
 */
class FrameDecoder {

    private var raw: Bitmap? = null
    private var display: Bitmap? = null
    private var displayCanvas: Canvas? = null
    private var pixels = IntArray(0)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()

    private class YuvMatrix(fullRange: Boolean, bt709: Boolean) {
        private val yScale = if (fullRange) 256 else 298
        private val yOffset = if (fullRange) 0 else 16
        val luma = IntArray(256) { yScale * (it - yOffset).coerceAtLeast(0) + 128 }
        val redV = chroma(if (bt709) if (fullRange) 403 else 459 else if (fullRange) 359 else 409)
        val greenU = chroma(if (bt709) if (fullRange) -48 else -55 else if (fullRange) -88 else -100)
        val greenV = chroma(if (bt709) if (fullRange) -120 else -136 else if (fullRange) -183 else -208)
        val blueU = chroma(if (bt709) if (fullRange) 475 else 541 else if (fullRange) 454 else 516)

        private fun chroma(coefficient: Int) = IntArray(256) { coefficient * (it - 128) }
    }

    private val yuvMatrices = Array(4) { YuvMatrix(fullRange = it and 1 != 0, bt709 = it and 2 != 0) }

    var displayWidth: Int = 0
        private set
    var displayHeight: Int = 0
        private set

    fun decodeI420(
        data: ByteArray,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        mirror: Boolean,
        fullRange: Boolean = false,
        bt709: Boolean = false,
    ): Bitmap {
        val w = width and 1.inv()
        val h = height and 1.inv()
        require(w > 0 && h > 0) { "Invalid frame size ${width}x$height" }
        val ySize = w * h
        require(data.size >= ySize + ySize / 2) {
            "I420 frame too short: ${data.size} < ${ySize + ySize / 2}"
        }

        val rawBitmap = ensureRaw(w, h)
        if (pixels.size != w * h) pixels = IntArray(w * h)
        val out = pixels
        val uvWidth = w / 2

        val coefficients = yuvMatrices[(if (fullRange) 1 else 0) + (if (bt709) 2 else 0)]
        val vStart = ySize + ySize / 4
        for (row in 0 until h step 2) {
            val uvRow = row / 2 * uvWidth
            var top = row * w
            var bottom = top + w
            for (col in 0 until uvWidth) {
                val u = data[ySize + uvRow + col].toInt() and 255
                val v = data[vStart + uvRow + col].toInt() and 255
                val r = coefficients.redV[v]
                val g = coefficients.greenU[u] + coefficients.greenV[v]
                val b = coefficients.blueU[u]
                out[top] = rgb(coefficients.luma[data[top].toInt() and 255], r, g, b)
                out[top + 1] = rgb(coefficients.luma[data[top + 1].toInt() and 255], r, g, b)
                out[bottom] = rgb(coefficients.luma[data[bottom].toInt() and 255], r, g, b)
                out[bottom + 1] = rgb(coefficients.luma[data[bottom + 1].toInt() and 255], r, g, b)
                top += 2
                bottom += 2
            }
        }
        rawBitmap.setPixels(out, 0, w, 0, 0, w, h)
        return drawDisplay(rawBitmap, rotationDegrees, mirror)
    }

    private fun rgb(luma: Int, r: Int, g: Int, b: Int): Int =
        0xFF000000.toInt() or
        (((luma + r) shr 8).coerceIn(0, 255) shl 16) or
        (((luma + g) shr 8).coerceIn(0, 255) shl 8) or
        ((luma + b) shr 8).coerceIn(0, 255)

    /** Used by the in-app preview where CameraX hands us an RGBA buffer. */
    fun decodeBitmap(source: Bitmap, rotationDegrees: Int, mirror: Boolean): Bitmap =
        drawDisplay(source, rotationDegrees, mirror)

    private fun drawDisplay(source: Bitmap, rotationDegrees: Int, mirror: Boolean): Bitmap {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        val swap = rotation == 90 || rotation == 270
        val w = if (swap) source.height else source.width
        val h = if (swap) source.width else source.height
        val target = ensureDisplay(w, h)
        val canvas = displayCanvas ?: Canvas(target).also { displayCanvas = it }
        matrix.reset()
        matrix.setRotate(rotation.toFloat())
        when (rotation) {
            90 -> matrix.postTranslate(source.height.toFloat(), 0f)
            180 -> matrix.postTranslate(source.width.toFloat(), source.height.toFloat())
            270 -> matrix.postTranslate(0f, source.width.toFloat())
        }
        if (mirror) {
            // Mirror in final display space, after rotation and translation.
            matrix.postScale(-1f, 1f)
            matrix.postTranslate(w.toFloat(), 0f)
        }
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(source, matrix, paint)
        displayWidth = w
        displayHeight = h
        return target
    }

    fun displayBitmap(): Bitmap = requireNotNull(display)

    private fun ensureRaw(w: Int, h: Int): Bitmap {
        val current = raw
        if (current != null && current.width == w && current.height == h) return current
        current?.recycle()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { raw = it }
    }

    private fun ensureDisplay(w: Int, h: Int): Bitmap {
        val current = display
        if (current != null && current.width == w && current.height == h) return current
        current?.recycle()
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        display = bitmap
        displayCanvas = Canvas(bitmap)
        displayCanvas?.drawColor(Color.BLACK)
        return bitmap
    }

    fun close() {
        raw?.recycle()
        display?.recycle()
        raw = null
        display = null
        displayCanvas = null
    }
}

/** Geometry that maps normalized display coordinates into the output frame. */
data class FrameMapping(
    val drawLeft: Float,
    val drawTop: Float,
    val drawWidth: Float,
    val drawHeight: Float,
) {
    fun x(normalized: Float): Float = drawLeft + normalized * drawWidth
    fun y(normalized: Float): Float = drawTop + normalized * drawHeight

    companion object {
        /** Center-crop [sourceWidth] x [sourceHeight] into the output. */
        fun fitCenterCrop(
            sourceWidth: Int,
            sourceHeight: Int,
            targetWidth: Int,
            targetHeight: Int,
        ): FrameMapping {
            if (sourceWidth <= 0 || sourceHeight <= 0) {
                return FrameMapping(0f, 0f, targetWidth.toFloat(), targetHeight.toFloat())
            }
            val scale = max(
                targetWidth.toFloat() / sourceWidth,
                targetHeight.toFloat() / sourceHeight,
            )
            val width = sourceWidth * scale
            val height = sourceHeight * scale
            return FrameMapping(
                drawLeft = (targetWidth - width) / 2f,
                drawTop = (targetHeight - height) / 2f,
                drawWidth = width,
                drawHeight = height,
            )
        }
    }
}

internal object BackgroundPainter {

    private const val TOP_COLOR = 0xFF2A1747.toInt()
    private const val BOTTOM_COLOR = 0xFFF27FB4.toInt()

    fun drawGradient(canvas: Canvas, width: Int, height: Int) {
        val paint = Paint()
        paint.shader = LinearGradient(
            0f,
            0f,
            width.toFloat(),
            height.toFloat(),
            intArrayOf(TOP_COLOR, 0xFF4B2E83.toInt(), BOTTOM_COLOR),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }

    fun drawVignette(canvas: Canvas, width: Int, height: Int) {
        val paint = Paint()
        paint.shader = LinearGradient(
            height * 0.55f,
            0f,
            height.toFloat(),
            0f,
            intArrayOf(0x00000000, 0x55000000),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(RectF(0f, height * 0.55f, width.toFloat(), height.toFloat()), paint)
    }
}
