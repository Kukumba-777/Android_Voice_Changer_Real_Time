package dev.liminspace.engine.avatar.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import dev.liminspace.domain.settings.FaceWarpEffect
import dev.liminspace.engine.avatar.face.FaceLandmarks
import dev.liminspace.engine.avatar.face.FaceObservation
import kotlin.math.exp

/** Repositions a regular image mesh around tracked facial features. */
internal class FaceMeshWarp : AutoCloseable {

    private val meshWidth = 24
    private val meshHeight = 24
    private val vertices = FloatArray((meshWidth + 1) * (meshHeight + 1) * 2)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private var bitmap: Bitmap? = null
    private var canvas: Canvas? = null

    fun draw(
        source: Bitmap,
        face: FaceObservation,
        effect: FaceWarpEffect,
        intensity: Float,
    ): Bitmap {
        val target = ensureBitmap(source.width, source.height)
        target.eraseColor(android.graphics.Color.BLACK)
        val centerX = face.centerX * source.width
        val centerY = face.centerY * source.height
        val radiusX = face.faceWidth * source.height * 0.72f
        val radiusY = face.faceHeight * source.height * 0.68f
        val strength = intensity.coerceIn(0f, 1f)
        var offset = 0
        for (row in 0..meshHeight) {
            val y = source.height * row.toFloat() / meshHeight
            for (column in 0..meshWidth) {
                val x = source.width * column.toFloat() / meshWidth
                val displacement = displacement(
                    x, y, centerX, centerY, radiusX, radiusY,
                    face, effect, strength, source.width, source.height,
                )
                vertices[offset++] = x + displacement.first
                vertices[offset++] = y + displacement.second
            }
        }
        canvas?.drawBitmapMesh(source, meshWidth, meshHeight, vertices, 0, null, 0, paint)
        return target
    }

    private fun displacement(
        x: Float,
        y: Float,
        centerX: Float,
        centerY: Float,
        radiusX: Float,
        radiusY: Float,
        face: FaceObservation,
        effect: FaceWarpEffect,
        strength: Float,
        sourceWidth: Int,
        sourceHeight: Int,
    ): Pair<Float, Float> {
        if (effect == FaceWarpEffect.NONE || radiusX <= 0f || radiusY <= 0f) return 0f to 0f
        val nx = (x - centerX) / radiusX
        val ny = (y - centerY) / radiusY
        val falloff = exp(-(nx * nx + ny * ny) * 2.1f)
        val amount = strength * falloff
        return when (effect) {
            FaceWarpEffect.NONE -> 0f to 0f
            FaceWarpEffect.SLIM -> -nx * radiusX * 0.22f * amount to 0f
            FaceWarpEffect.WIDE -> nx * radiusX * 0.24f * amount to 0f
            FaceWarpEffect.PINCH -> -nx * radiusX * 0.38f * amount to -ny * radiusY * 0.12f * amount
            FaceWarpEffect.BIG_EYES -> {
                val eyeRadius = face.faceWidth * sourceHeight * 0.18f
                val leftEyeX = face.x(FaceLandmarks.LEFT_IRIS) * sourceWidth
                val leftEyeY = face.y(FaceLandmarks.LEFT_IRIS) * sourceHeight
                val rightEyeX = face.x(FaceLandmarks.RIGHT_IRIS) * sourceWidth
                val rightEyeY = face.y(FaceLandmarks.RIGHT_IRIS) * sourceHeight
                val left = eyeDisplacement(x, y, leftEyeX, leftEyeY, eyeRadius, strength)
                val right = eyeDisplacement(x, y, rightEyeX, rightEyeY, eyeRadius, strength)
                left.first + right.first to left.second + right.second
            }
        }
    }

    private fun eyeDisplacement(
        x: Float,
        y: Float,
        eyeX: Float,
        eyeY: Float,
        radius: Float,
        strength: Float,
    ): Pair<Float, Float> {
        val dx = x - eyeX
        val dy = y - eyeY
        val distanceSquared = (dx * dx + dy * dy) / (radius * radius).coerceAtLeast(1f)
        val amount = exp(-distanceSquared * 2.6f) * strength * 0.12f
        return dx * amount to dy * amount
    }

    private fun ensureBitmap(width: Int, height: Int): Bitmap {
        val current = bitmap
        if (current != null && current.width == width && current.height == height) return current
        current?.recycle()
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            bitmap = it
            canvas = Canvas(it)
        }
    }

    override fun close() {
        bitmap?.recycle()
        bitmap = null
        canvas = null
    }
}
