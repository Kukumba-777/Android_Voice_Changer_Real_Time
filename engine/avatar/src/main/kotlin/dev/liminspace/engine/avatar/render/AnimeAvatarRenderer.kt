package dev.liminspace.engine.avatar.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import dev.liminspace.domain.settings.AvatarBackground
import dev.liminspace.domain.settings.AvatarStyle
import dev.liminspace.engine.avatar.face.FaceLandmarks
import dev.liminspace.engine.avatar.face.FaceObservation
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Canvas 2D avatar painter.
 *
 * Two looks share the same face rig:
 *  - [AvatarStyle.ANIME_FACE] replaces only the tracked face with big anime
 *    eyes, a fringe and a mouth driven by MediaPipe blendshapes;
 *  - [AvatarStyle.CHARACTER_2D] draws a full bust that follows the head, or
 *    composites a user-provided PNG/WEBP if one is selected.
 *
 * The painter never allocates Bitmaps; the destination Canvas is owned by
 * [AvatarProcessor] and reused every frame.
 */
class AnimeAvatarRenderer {

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun drawTrackedFace(canvas: Canvas, mapping: FrameMapping, face: FaceObservation) {
        drawFace(canvas, face.asFrame(mapping), bust = false, overlay = null)
    }

    data class FaceFrame(
        val cx: Float,
        val cy: Float,
        val faceWidth: Float,
        val faceHeight: Float,
        val rollDeg: Float,
        val eyeLeftX: Float,
        val eyeLeftY: Float,
        val eyeRightX: Float,
        val eyeRightY: Float,
        val mouthX: Float,
        val mouthY: Float,
        val mouthWidth: Float,
        val blinkLeft: Float,
        val blinkRight: Float,
        val jawOpen: Float,
        val smile: Float,
        val browUp: Float,
    )

    fun draw(
        canvas: Canvas,
        width: Int,
        height: Int,
        display: Bitmap?,
        mapping: FrameMapping,
        face: FaceObservation?,
        style: AvatarStyle,
        background: AvatarBackground,
        overlay: Bitmap?,
        positionX: Float = 0f,
        positionY: Float = 0f,
        cameraDistance: Float = 1f,
    ) {
        val keepCamera = when (background) {
            AvatarBackground.CAMERA -> style != AvatarStyle.MODEL_3D
            AvatarBackground.GRADIENT -> false
        }
        if (keepCamera && display != null) {
            canvas.drawBitmap(
                display,
                null,
                RectF(
                    mapping.drawLeft,
                    mapping.drawTop,
                    mapping.drawLeft + mapping.drawWidth,
                    mapping.drawTop + mapping.drawHeight,
                ),
                bitmapPaint,
            )
        } else {
            BackgroundPainter.drawGradient(canvas, width, height)
        }

        when (style) {
            AvatarStyle.ANIME_FACE -> {
                val frame = (face?.asFrame(mapping) ?: idleFrame(width, height)).offset(positionX, positionY)
                drawFaceAtDistance(canvas, frame, bust = false, overlay = null, cameraDistance)
            }
            AvatarStyle.CHARACTER_2D -> {
                val frame = (face?.asFrame(mapping) ?: idleFrame(width, height)).offset(positionX, positionY)
                drawFaceAtDistance(canvas, frame, bust = true, overlay = overlay, cameraDistance)
            }
            AvatarStyle.MODEL_3D -> {
                // The Filament pass paints the model on top; this branch only
                // runs when no model is available and keeps an idle 2D stand-in.
                if (display != null && background == AvatarBackground.CAMERA) {
                    val frame = face?.asFrame(mapping) ?: idleFrame(width, height)
                    drawFace(canvas, frame, bust = true, overlay = overlay)
                }
            }
        }
    }

    private fun drawFaceAtDistance(
        canvas: Canvas,
        frame: FaceFrame,
        bust: Boolean,
        overlay: Bitmap?,
        cameraDistance: Float,
    ) {
        val zoom = 1f / cameraDistance.coerceIn(0.3f, 3f)
        val save = canvas.save()
        canvas.scale(zoom, zoom, frame.cx, frame.cy)
        drawFace(canvas, frame, bust, overlay)
        canvas.restoreToCount(save)
    }

    private fun FaceFrame.offset(x: Float, y: Float): FaceFrame {
        val dx = x.coerceIn(-1f, 1f) * 0.4f * faceWidth
        val dy = y.coerceIn(-1f, 1f) * 0.4f * faceHeight
        return copy(
            cx = cx + dx,
            cy = cy + dy,
            eyeLeftX = eyeLeftX + dx,
            eyeLeftY = eyeLeftY + dy,
            eyeRightX = eyeRightX + dx,
            eyeRightY = eyeRightY + dy,
            mouthX = mouthX + dx,
            mouthY = mouthY + dy,
        )
    }

    private fun FaceObservation.asFrame(mapping: FrameMapping): FaceFrame {
        // Face metrics are expressed in height-normalised units, so both
        // dimensions use the mapped height scale.
        val facePx = faceWidth * mapping.drawHeight
        val headPx = faceHeight * mapping.drawHeight
        val eyeRightX = mapping.x((x(FaceLandmarks.RIGHT_IRIS) + x(FaceLandmarks.RIGHT_EYE_OUTER)) / 2f)
        val eyeRightY = mapping.y((y(FaceLandmarks.RIGHT_IRIS) + y(FaceLandmarks.RIGHT_EYE_OUTER)) / 2f)
        val eyeLeftX = mapping.x((x(FaceLandmarks.LEFT_IRIS) + x(FaceLandmarks.LEFT_EYE_OUTER)) / 2f)
        val eyeLeftY = mapping.y((y(FaceLandmarks.LEFT_IRIS) + y(FaceLandmarks.LEFT_EYE_OUTER)) / 2f)
        val mouthX = mapping.x((x(FaceLandmarks.MOUTH_LEFT) + x(FaceLandmarks.MOUTH_RIGHT)) / 2f)
        val mouthY = mapping.y((y(FaceLandmarks.MOUTH_TOP) + y(FaceLandmarks.MOUTH_BOTTOM)) / 2f)
        val mouthWidth = abs(mapping.x(x(FaceLandmarks.MOUTH_RIGHT)) - mapping.x(x(FaceLandmarks.MOUTH_LEFT)))
        return FaceFrame(
            cx = mapping.x(centerX),
            cy = mapping.y(centerY),
            faceWidth = facePx,
            faceHeight = headPx,
            rollDeg = pose.rollDeg,
            eyeLeftX = eyeLeftX,
            eyeLeftY = eyeLeftY,
            eyeRightX = eyeRightX,
            eyeRightY = eyeRightY,
            mouthX = mouthX,
            mouthY = mouthY,
            mouthWidth = mouthWidth.coerceAtLeast(facePx * 0.22f),
            blinkLeft = expression.blinkLeft,
            blinkRight = expression.blinkRight,
            jawOpen = expression.jawOpen,
            smile = expression.smile,
            browUp = expression.browInnerUp,
        )
    }

    private fun idleFrame(width: Int, height: Int): FaceFrame {
        val t = SystemClock.uptimeMillis() / 1000f
        val cx = width * 0.5f
        val cy = height * 0.42f
        val faceW = width * 0.30f
        val faceH = faceW * 1.18f
        val blinkPhase = (t % 4.2f)
        val blink = when {
            blinkPhase > 4.05f -> 1f
            blinkPhase > 3.9f -> (4.05f - blinkPhase) / 0.15f
            else -> 0f
        }
        val smile = 0.35f + 0.15f * kotlin.math.sin(t * 1.7f)
        return FaceFrame(
            cx = cx,
            cy = cy,
            faceWidth = faceW,
            faceHeight = faceH,
            rollDeg = 0f,
            eyeLeftX = cx + faceW * 0.20f,
            eyeLeftY = cy - faceH * 0.02f,
            eyeRightX = cx - faceW * 0.20f,
            eyeRightY = cy - faceH * 0.02f,
            mouthX = cx,
            mouthY = cy + faceH * 0.30f,
            mouthWidth = faceW * 0.20f,
            blinkLeft = blink,
            blinkRight = blink,
            jawOpen = 0.05f + 0.03f * kotlin.math.sin(t * 2.4f),
            smile = smile,
            browUp = 0.2f,
        )
    }

    private fun drawFace(canvas: Canvas, frame: FaceFrame, bust: Boolean, overlay: Bitmap?) {
        val cx = frame.cx
        val cy = frame.cy
        val fw = frame.faceWidth
        val fh = frame.faceHeight
        val roll = frame.rollDeg

        if (bust) {
            drawBustBack(canvas, frame)
        }
        if (overlay != null && bust) {
            drawOverlay(canvas, frame, overlay)
            return
        }

        canvas.save()
        canvas.rotate(roll, cx, cy)
        // Back hair.
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            cx,
            cy - fh * 0.9f,
            cx,
            cy + fh * 1.3f,
            intArrayOf(HAIR_LIGHT, HAIR, HAIR_DARK),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        val hairRx = fw * 0.82f
        val hairRy = fh * (if (bust) 0.88f else 0.80f)
        canvas.drawOval(
            RectF(cx - hairRx, cy - hairRy * 0.95f, cx + hairRx, cy + hairRy),
            paint,
        )
        paint.shader = null

        // Neck and ears.
        paint.color = SKIN_SHADOW
        canvas.drawRoundRect(
            RectF(cx - fw * 0.16f, cy + fh * 0.34f, cx + fw * 0.16f, cy + fh * 0.55f),
            fw * 0.08f,
            fw * 0.08f,
            paint,
        )
        paint.color = SKIN
        canvas.drawOval(
            RectF(cx - fw * 0.70f, cy - fh * 0.02f, cx - fw * 0.48f, cy + fh * 0.30f),
            paint,
        )
        canvas.drawOval(
            RectF(cx + fw * 0.48f, cy - fh * 0.02f, cx + fw * 0.70f, cy + fh * 0.30f),
            paint,
        )

        // Face.
        paint.shader = RadialGradient(
            cx,
            cy - fh * 0.1f,
            fh * 0.75f,
            intArrayOf(SKIN_LIGHT, SKIN, SKIN_SHADOW),
            floatArrayOf(0f, 0.72f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawOval(
            RectF(cx - fw * 0.60f, cy - fh * 0.62f, cx + fw * 0.60f, cy + fh * 0.50f),
            paint,
        )
        paint.shader = null

        // Blush.
        paint.color = BLUSH
        canvas.drawOval(
            RectF(cx - fw * 0.52f, cy + fh * 0.12f, cx - fw * 0.20f, cy + fh * 0.28f),
            paint,
        )
        canvas.drawOval(
            RectF(cx + fw * 0.20f, cy + fh * 0.12f, cx + fw * 0.52f, cy + fh * 0.28f),
            paint,
        )

        // Brows.
        drawBrow(canvas, frame.eyeLeftX, frame.eyeLeftY - fh * 0.20f, fw * 0.30f, frame.browUp)
        drawBrow(canvas, frame.eyeRightX, frame.eyeRightY - fh * 0.20f, fw * 0.30f, frame.browUp)

        // Eyes.
        val eyeDistance = abs(frame.eyeLeftX - frame.eyeRightX)
        val eyeW = max(fw * 0.30f, eyeDistance * 0.42f)
        drawEye(canvas, frame.eyeLeftX, frame.eyeLeftY, eyeW, frame.blinkLeft, flip = false)
        drawEye(canvas, frame.eyeRightX, frame.eyeRightY, eyeW, frame.blinkRight, flip = true)

        // Nose.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(1.5f, fw * 0.012f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = SKIN_LINE
        canvas.drawLine(
            cx + fw * 0.02f,
            cy + fh * 0.10f,
            cx - fw * 0.01f,
            cy + fh * 0.16f,
            paint,
        )

        // Mouth.
        drawMouth(canvas, frame, fw)

        // Fringe.
        drawFringe(canvas, cx, cy, fw, fh)

        // Hair sides.
        paint.style = Paint.Style.FILL
        paint.color = HAIR
        val side = Path().apply {
            moveTo(cx - fw * 0.72f, cy - fh * 0.38f)
            cubicTo(
                cx - fw * 0.92f, cy + fh * 0.10f,
                cx - fw * 0.82f, cy + fh * 0.62f,
                cx - fw * 0.68f, cy + fh * 0.88f,
            )
            lineTo(cx - fw * 0.46f, cy + fh * 0.82f)
            cubicTo(
                cx - fw * 0.62f, cy + fh * 0.42f,
                cx - fw * 0.62f, cy + fh * 0.02f,
                cx - fw * 0.55f, cy - fh * 0.32f,
            )
            close()
        }
        canvas.drawPath(side, paint)
        canvas.scale(-1f, 1f, cx, cy)
        canvas.drawPath(side, paint)

        canvas.restore()
    }

    private fun drawBustBack(canvas: Canvas, frame: FaceFrame) {
        val cx = frame.cx
        val cy = frame.cy
        val fw = frame.faceWidth
        val fh = frame.faceHeight
        val bottom = cy + fh * 3.2f

        // Torso / dress.
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            cx,
            cy + fh * 0.45f,
            cx,
            bottom,
            intArrayOf(DRESS_LIGHT, DRESS, DRESS_DARK),
            null,
            Shader.TileMode.CLAMP,
        )
        val body = Path().apply {
            moveTo(cx - fw * 1.65f, bottom)
            lineTo(cx - fw * 1.15f, cy + fh * 0.62f)
            quadTo(cx - fw * 0.55f, cy + fh * 0.45f, cx, cy + fh * 0.50f)
            quadTo(cx + fw * 0.55f, cy + fh * 0.45f, cx + fw * 1.15f, cy + fh * 0.62f)
            lineTo(cx + fw * 1.65f, bottom)
            close()
        }
        canvas.drawPath(body, paint)
        paint.shader = null

        // Collar.
        paint.color = Color.WHITE
        val collar = Path().apply {
            moveTo(cx - fw * 0.52f, cy + fh * 0.48f)
            lineTo(cx, cy + fh * 0.78f)
            lineTo(cx + fw * 0.52f, cy + fh * 0.48f)
            lineTo(cx + fw * 0.28f, cy + fh * 0.44f)
            lineTo(cx, cy + fh * 0.64f)
            lineTo(cx - fw * 0.28f, cy + fh * 0.44f)
            close()
        }
        canvas.drawPath(collar, paint)

        // Ribbon.
        paint.color = RIBBON
        canvas.drawOval(
            RectF(cx - fw * 0.30f, cy + fh * 0.62f, cx - fw * 0.04f, cy + fh * 0.80f),
            paint,
        )
        canvas.drawOval(
            RectF(cx + fw * 0.04f, cy + fh * 0.62f, cx + fw * 0.30f, cy + fh * 0.80f),
            paint,
        )
        paint.color = RIBBON_DARK
        canvas.drawCircle(cx, cy + fh * 0.71f, fw * 0.08f, paint)

        // Long hair behind the shoulders.
        paint.color = HAIR_DARK
        val hair = Path().apply {
            moveTo(cx - fw * 0.78f, cy - fh * 0.48f)
            cubicTo(
                cx - fw * 1.40f, cy + fh * 0.60f,
                cx - fw * 1.25f, cy + fh * 1.75f,
                cx - fw * 1.10f, cy + fh * 2.30f,
            )
            lineTo(cx - fw * 0.62f, cy + fh * 2.10f)
            cubicTo(
                cx - fw * 0.86f, cy + fh * 1.10f,
                cx - fw * 0.88f, cy + fh * 0.30f,
                cx - fw * 0.60f, cy - fh * 0.30f,
            )
            close()
        }
        canvas.drawPath(hair, paint)
        canvas.scale(-1f, 1f, cx, cy)
        canvas.drawPath(hair, paint)
    }

    private fun drawOverlay(canvas: Canvas, frame: FaceFrame, overlay: Bitmap) {
        val targetHeight = frame.faceHeight * 3.4f
        val ratio = overlay.width.toFloat() / overlay.height.toFloat()
        val targetWidth = targetHeight * ratio
        val left = frame.cx - targetWidth / 2f
        // Assume the head occupies the top ~22% of the artwork.
        val top = frame.cy - targetHeight * 0.22f
        canvas.save()
        canvas.rotate(frame.rollDeg * 0.35f, frame.cx, frame.cy)
        canvas.drawBitmap(
            overlay,
            null,
            RectF(left, top, left + targetWidth, top + targetHeight),
            bitmapPaint,
        )
        canvas.restore()
    }

    private fun drawBrow(
        canvas: Canvas,
        x: Float,
        y: Float,
        width: Float,
        browUp: Float,
    ) {
        canvas.save()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(2f, width * 0.075f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = BROW
        val lift = width * 0.16f * browUp
        val path = Path().apply {
            moveTo(x - width / 2f, y + width * 0.06f)
            quadTo(x, y - width * 0.10f - lift, x + width / 2f, y + width * 0.03f)
        }
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    private fun drawEye(
        canvas: Canvas,
        x: Float,
        y: Float,
        width: Float,
        blink: Float,
        flip: Boolean,
    ) {
        val height = width * 0.92f
        canvas.save()
        if (blink > 0.82f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = width * 0.12f
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = LASH
            val dir = if (flip) -1f else 1f
            val closed = Path().apply {
                moveTo(x - width * 0.48f * dir, y)
                quadTo(x, y + height * 0.24f, x + width * 0.48f * dir, y)
            }
            canvas.drawPath(closed, paint)
            canvas.restore()
            return
        }
        val open = 1f - (blink * 0.85f).coerceIn(0f, 0.85f)
        val eyeHeight = height * open
        val rect = RectF(x - width / 2f, y - eyeHeight / 2f, x + width / 2f, y + eyeHeight / 2f)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawOval(rect, paint)

        // Iris.
        paint.shader = RadialGradient(
            x,
            y + eyeHeight * 0.05f,
            width * 0.34f,
            intArrayOf(IRIS_LIGHT, IRIS, IRIS_DARK),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.save()
        canvas.clipRect(rect)
        canvas.drawOval(
            RectF(
                x - width * 0.30f,
                y - eyeHeight * 0.34f,
                x + width * 0.30f,
                y + eyeHeight * 0.36f,
            ),
            paint,
        )
        paint.shader = null
        paint.color = Color.BLACK
        canvas.drawCircle(x, y, width * 0.12f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(x - width * 0.10f, y - eyeHeight * 0.12f, width * 0.085f, paint)
        paint.color = 0x99FFFFFF.toInt()
        canvas.drawCircle(x + width * 0.12f, y + eyeHeight * 0.12f, width * 0.045f, paint)
        canvas.restore()

        // Lash line.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width * 0.10f
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = LASH
        val dir = if (flip) -1f else 1f
        val lash = Path().apply {
            moveTo(x - width * 0.52f * dir, y - eyeHeight * 0.10f)
            quadTo(x, y - eyeHeight * 0.66f, x + width * 0.52f * dir, y - eyeHeight * 0.12f)
            lineTo(x + width * 0.58f * dir, y - eyeHeight * 0.26f)
        }
        canvas.drawPath(lash, paint)
        paint.strokeWidth = width * 0.045f
        val lower = Path().apply {
            moveTo(x - width * 0.36f * dir, y + eyeHeight * 0.38f)
            quadTo(x, y + eyeHeight * 0.54f, x + width * 0.36f * dir, y + eyeHeight * 0.38f)
        }
        canvas.drawPath(lower, paint)
        canvas.restore()
    }

    private fun drawMouth(canvas: Canvas, frame: FaceFrame, fw: Float) {
        val x = frame.mouthX
        val y = frame.mouthY
        val width = frame.mouthWidth
        val open = frame.jawOpen
        val smile = frame.smile
        canvas.save()
        if (open > 0.18f) {
            val h = width * (0.28f + open * 0.80f)
            paint.style = Paint.Style.FILL
            paint.color = MOUTH_DARK
            val mouth = Path().apply {
                moveTo(x - width / 2f, y)
                quadTo(x, y - h * 0.25f, x + width / 2f, y)
                quadTo(x, y + h, x - width / 2f, y)
                close()
            }
            canvas.drawPath(mouth, paint)
            paint.color = TONGUE
            canvas.drawOval(
                RectF(x - width * 0.28f, y + h * 0.30f, x + width * 0.28f, y + h * 0.82f),
                paint,
            )
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = max(1.5f, fw * 0.012f)
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = LASH
            canvas.drawPath(mouth, paint)
        } else {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = max(2f, fw * 0.020f)
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = MOUTH_LINE
            val lift = width * (0.18f + smile * 0.22f)
            val mouth = Path().apply {
                moveTo(x - width / 2f, y - lift * 0.25f)
                quadTo(x, y + lift * 0.8f, x + width / 2f, y - lift * 0.25f)
            }
            canvas.drawPath(mouth, paint)
        }
        canvas.restore()
    }

    private fun drawFringe(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        fw: Float,
        fh: Float,
    ) {
        canvas.save()
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            cx,
            cy - fh * 0.68f,
            cx,
            cy - fh * 0.02f,
            intArrayOf(HAIR_LIGHT, HAIR),
            null,
            Shader.TileMode.CLAMP,
        )
        val path = Path().apply {
            moveTo(cx - fw * 0.66f, cy - fh * 0.38f)
            cubicTo(
                cx - fw * 0.52f, cy - fh * 0.82f,
                cx + fw * 0.52f, cy - fh * 0.82f,
                cx + fw * 0.66f, cy - fh * 0.38f,
            )
            lineTo(cx + fw * 0.42f, cy - fh * 0.18f)
            quadTo(cx + fw * 0.30f, cy - fh * 0.46f, cx + fw * 0.16f, cy - fh * 0.20f)
            quadTo(cx + fw * 0.02f, cy - fh * 0.50f, cx - fw * 0.12f, cy - fh * 0.22f)
            quadTo(cx - fw * 0.34f, cy - fh * 0.52f, cx - fw * 0.50f, cy - fh * 0.18f)
            close()
        }
        canvas.drawPath(path, paint)
        paint.shader = null
        // Highlight.
        paint.color = 0x66FFFFFF
        val highlight = Path().apply {
            moveTo(cx - fw * 0.44f, cy - fh * 0.44f)
            quadTo(cx - fw * 0.18f, cy - fh * 0.66f, cx + fw * 0.06f, cy - fh * 0.48f)
            quadTo(cx - fw * 0.18f, cy - fh * 0.55f, cx - fw * 0.44f, cy - fh * 0.40f)
            close()
        }
        canvas.drawPath(highlight, paint)
        canvas.restore()
    }

    fun syntheticFace(width: Int, height: Int, timeSeconds: Float): FaceFrame = idleFrame(width, height)

    private companion object {
        val SKIN_LIGHT = 0xFFFFF1E4.toInt()
        val SKIN = 0xFFFFE0C7.toInt()
        val SKIN_SHADOW = 0xFFF3C3A4.toInt()
        val SKIN_LINE = 0x66A15A48
        val BLUSH = 0x66FF8FA8
        val HAIR = 0xFF6C4A8E.toInt()
        val HAIR_LIGHT = 0xFF9B73C4.toInt()
        val HAIR_DARK = 0xFF3B2452.toInt()
        val BROW = 0xFF4A2F63.toInt()
        val LASH = 0xFF24142F.toInt()
        val IRIS = 0xFF7B5CFF.toInt()
        val IRIS_LIGHT = 0xFFC9B8FF.toInt()
        val IRIS_DARK = 0xFF34216B.toInt()
        val MOUTH_LINE = 0xFFB4425C.toInt()
        val MOUTH_DARK = 0xFF7B2338.toInt()
        val TONGUE = 0xFFE87C93.toInt()
        val DRESS_LIGHT = 0xFF7D5BB8.toInt()
        val DRESS = 0xFF5A3C8E.toInt()
        val DRESS_DARK = 0xFF38245C.toInt()
        val RIBBON = 0xFFFF5C8A.toInt()
        val RIBBON_DARK = 0xFFC93A66.toInt()
    }
}
