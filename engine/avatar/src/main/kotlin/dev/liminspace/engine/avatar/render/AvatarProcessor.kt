package dev.liminspace.engine.avatar.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import dev.liminspace.domain.settings.AvatarBackground
import dev.liminspace.domain.settings.AvatarStyle
import dev.liminspace.domain.settings.FaceWarpEffect
import dev.liminspace.engine.avatar.body.BodyTrackingObservation
import dev.liminspace.engine.avatar.body.MediaPipeBodyTracker
import dev.liminspace.engine.avatar.face.FaceExpression
import dev.liminspace.engine.avatar.face.FaceLandmarks
import dev.liminspace.engine.avatar.face.FaceObservation
import dev.liminspace.engine.avatar.face.HeadPose
import dev.liminspace.engine.avatar.face.MediaPipeFaceTracker
import timber.log.Timber
import java.io.File

data class AvatarRuntimeConfig(
    val style: AvatarStyle = AvatarStyle.ANIME_FACE,
    val background: AvatarBackground = AvatarBackground.CAMERA,
    val mirror: Boolean = true,
    val modelPath: String? = null,
    val overlayPath: String? = null,
    val positionX: Float = 0f,
    val positionY: Float = 0f,
    val lightIntensity: Float = 1f,
    val cameraDistance: Float = 1f,
    val faceWarpEffect: FaceWarpEffect = FaceWarpEffect.NONE,
    val faceWarpIntensity: Float = 0.65f,
)

data class ProcessedFrame(
    val bitmap: Bitmap,
    val faceTracked: Boolean,
    val bodyTracked: Boolean = false,
    val handsTracked: Boolean = false,
)

/**
 * One-stop frame transformer used by both the virtual camera session and the
 * Studio preview:
 *
 *   I420 → upright Bitmap → MediaPipe landmarks → 2D/3D composite.
 *
 * Instances are thread-confined (Filament requirement) and must be created,
 * used and closed on the same thread.
 */
class AvatarProcessor(
    private val context: Context,
    private val outputWidth: Int,
    private val outputHeight: Int,
    private val liveVcam: Boolean = false,
) : AutoCloseable {

    private val decoder = FrameDecoder()
    private val tracker = MediaPipeFaceTracker(context, preferGpu = liveVcam)
    private val bodyTracker = MediaPipeBodyTracker(context, staggerInference = liveVcam)
    private val anime = AnimeAvatarRenderer()
    private val outputBitmap = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(outputBitmap)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val faceMask = Path()
    private val faceWarp = FaceMeshWarp()

    private var overlayPath: String? = null
    private var overlay: Bitmap? = null
    private var faceOverlay: Bitmap? = null

    private var rendererPath: String? = null
    private var rendererWidth = 0
    private var rendererHeight = 0
    private var filament: FilamentAvatarRenderer? = null
    private var filmLoadingLogged = false
    private var filamentFailurePath: String? = null
    private var filamentFailureAt = 0L
    private var lastFace: FaceObservation? = null
    private var lastBodyTracking: BodyTrackingObservation? = null
    private var lastConfig: AvatarRuntimeConfig? = null
    private var lastRotation: Int? = null
    private var lastMaskedFrameAt: Long? = null
    private var faceHits = 0
    private var cachedAvatar: Bitmap? = null
    private var viewGeneration = 0
    private var smoothedAvatarZoom = 1f
    private var lastAvatarZoomAt = 0L
    internal var decodeNanos = 0L
        private set
    internal var trackingNanos = 0L
        private set
    internal var avatarNanos = 0L
        private set

    var modelReady = false
        private set
    var lastError: String? = null
        private set

    fun processI420(
        data: ByteArray,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        frontCamera: Boolean,
        config: AvatarRuntimeConfig,
        fullRange: Boolean = false,
        bt709: Boolean = false,
    ): ProcessedFrame {
        val started = System.nanoTime()
        val display = decoder.decodeI420(
            data,
            width,
            height,
            rotationDegrees,
            mirror = frontCamera && config.mirror,
            fullRange = fullRange,
            bt709 = bt709,
        )
        decodeNanos = System.nanoTime() - started
        return processDisplay(display, config, rotationChanged(rotationDegrees))
    }

    fun processBitmap(
        bitmap: Bitmap,
        rotationDegrees: Int,
        frontCamera: Boolean,
        config: AvatarRuntimeConfig,
    ): ProcessedFrame = processDisplay(
        decoder.decodeBitmap(bitmap, rotationDegrees, mirror = frontCamera && config.mirror),
        config,
        rotationChanged(rotationDegrees),
    )

    private fun rotationChanged(rotation: Int): Boolean {
        val changed = lastRotation != rotation
        lastRotation = rotation
        return changed
    }

    private fun processDisplay(
        display: Bitmap,
        config: AvatarRuntimeConfig,
        sourceChanged: Boolean = false,
    ): ProcessedFrame {
        val now = SystemClock.uptimeMillis()
        avatarNanos = 0L
        val configChanged = config != lastConfig
        if (configChanged || sourceChanged) {
            lastConfig = config
            lastFace = null
            lastBodyTracking = null
            lastMaskedFrameAt = null
            faceHits = 0
            cachedAvatar = null
            smoothedAvatarZoom = 1f
            lastAvatarZoomAt = 0L
            viewGeneration++
        }
        val trackingStarted = System.nanoTime()
        val face = runCatching { tracker.detect(display) }
            .onFailure { Timber.w(it, "face tracking failed") }
            .getOrNull()
        if (face != null) lastFace = face
        val usableFace = lastFace?.takeIf {
            it.imageWidth == display.width && it.imageHeight == display.height &&
                now - it.timestampMs <= FACE_HOLD_MS
        }
        if (usableFace == null) lastFace = null
        val bodyTracking = if (config.style == AvatarStyle.MODEL_3D) {
            runCatching { bodyTracker.detect(display) }
                .onFailure { Timber.w(it, "body tracking failed") }
                .getOrNull()
        } else {
            null
        }
        trackingNanos = System.nanoTime() - trackingStarted
        if (bodyTracking != null) lastBodyTracking = bodyTracking
        val usableBodyTracking = lastBodyTracking?.takeIf {
            it.imageWidth == display.width && it.imageHeight == display.height &&
                now - it.timestampMs <= BODY_HOLD_MS
        }
        val mapping = FrameMapping.fitCenterCrop(display.width, display.height, outputWidth, outputHeight)
        val renderedDisplay = if (usableFace != null && config.faceWarpEffect != FaceWarpEffect.NONE) {
            faceWarp.draw(display, usableFace, config.faceWarpEffect, config.faceWarpIntensity)
        } else {
            display
        }

        if (config.background != AvatarBackground.CAMERA) {
            draw(renderedDisplay, config, usableFace, usableBodyTracking)
            return ProcessedFrame(
                bitmap = outputBitmap,
                faceTracked = face != null,
                bodyTracked = usableBodyTracking?.bodyTracked == true,
                handsTracked = usableBodyTracking?.handsTracked == true,
            )
        }

        val lastMasked = lastMaskedFrameAt
        faceHits = if (face == null) 0 else (faceHits + 1).coerceAtMost(FACE_ACQUIRE_FRAMES)
        if (face != null && (lastMasked != null || faceHits >= FACE_ACQUIRE_FRAMES)) {
            if (drawCameraWithFace(renderedDisplay, config, face, mapping, usableBodyTracking)) {
                lastMaskedFrameAt = SystemClock.uptimeMillis()
                return ProcessedFrame(
                    bitmap = outputBitmap,
                    faceTracked = true,
                    bodyTracked = usableBodyTracking?.bodyTracked == true,
                    handsTracked = usableBodyTracking?.handsTracked == true,
                )
            }
        }
        // Hold the already-masked frame briefly; never draw a fresh camera
        // frame with a stale face position. After loss, require stable tracking again.
        if (lastMasked == null || now - lastMasked >= MASKED_FRAME_HOLD_MS) {
            lastMaskedFrameAt = null
            BackgroundPainter.drawGradient(canvas, outputWidth, outputHeight)
        }
        return ProcessedFrame(outputBitmap, false)
    }

    private fun draw(
        display: Bitmap,
        config: AvatarRuntimeConfig,
        face: FaceObservation?,
        bodyTracking: BodyTrackingObservation?,
    ) {
        val mapping = FrameMapping.fitCenterCrop(
            display.width,
            display.height,
            outputWidth,
            outputHeight,
        )
        val is3d = config.style == AvatarStyle.MODEL_3D && config.modelPath != null
        if (!is3d) {
            ensureOverlay(config.overlayPath)
            anime.draw(
                canvas = canvas,
                width = outputWidth,
                height = outputHeight,
                display = display,
                mapping = mapping,
                face = face,
                style = config.style,
                background = AvatarBackground.GRADIENT,
                overlay = overlay,
                positionX = config.positionX / 2f,
                positionY = config.positionY / 2f,
                cameraDistance = config.cameraDistance,
            )
            return
        }

        BackgroundPainter.drawGradient(canvas, outputWidth, outputHeight)

        val avatar = render3d(config, face, bodyTracking)
        if (avatar != null) {
            canvas.drawBitmap(avatar, null, RectF(0f, 0f, outputWidth.toFloat(), outputHeight.toFloat()), paint)
            BackgroundPainter.drawVignette(canvas, outputWidth, outputHeight)
        }
    }

    private fun drawCameraWithFace(
        display: Bitmap,
        config: AvatarRuntimeConfig,
        face: FaceObservation,
        mapping: FrameMapping,
        bodyTracking: BodyTrackingObservation?,
    ): Boolean {
        val contour = FaceLandmarks.FACE_OVAL
        val bounds = RectF(
            contour.minOf { mapping.x(face.x(it)) },
            contour.minOf { mapping.y(face.y(it)) },
            contour.maxOf { mapping.x(face.x(it)) },
            contour.maxOf { mapping.y(face.y(it)) },
        )
        if (!bounds.width().isFinite() || !bounds.height().isFinite() || bounds.isEmpty) return false
        val avatar = if (config.style == AvatarStyle.MODEL_3D) {
            render3d(config, face, bodyTracking, closeUp = true)
        } else {
            ensureOverlay(config.overlayPath)
            faceOverlay
        }
        // Overlap the detected contour so skin and features aren't visible
        // through transparent pixels in the avatar or gaps at the edges.
        bounds.inset(-0.22f * bounds.width(), -0.22f * bounds.height())
        canvas.drawBitmap(display, null, RectF(
            mapping.drawLeft, mapping.drawTop,
            mapping.drawLeft + mapping.drawWidth, mapping.drawTop + mapping.drawHeight,
        ), paint)
        faceMask.rewind()
        faceMask.addOval(bounds, Path.Direction.CW)
        val save = canvas.save()
        try {
            canvas.clipPath(faceMask)
            canvas.drawColor(FACE_MASK_COLOR)
        if (avatar != null) {
                val scale = maxOf(bounds.width() / avatar.width, bounds.height() / avatar.height)
                val halfWidth = avatar.width * scale / 2f
                val halfHeight = avatar.height * scale / 2f
                val overlayBounds = RectF(
                    bounds.centerX() - halfWidth, bounds.centerY() - halfHeight,
                    bounds.centerX() + halfWidth, bounds.centerY() + halfHeight,
                )
                drawOverlayMesh(avatar, overlayBounds, bounds, face, mapping, config)
            } else if (config.style != AvatarStyle.MODEL_3D) {
                anime.drawTrackedFace(canvas, mapping, face)
            }
        } finally {
            canvas.restoreToCount(save)
        }
        return true
    }

    private fun drawOverlayMesh(
        bitmap: Bitmap,
        imageBounds: RectF,
        faceBounds: RectF,
        face: FaceObservation,
        mapping: FrameMapping,
        config: AvatarRuntimeConfig,
    ) {
        val columns = 12
        val rows = 12
        val vertices = FloatArray((columns + 1) * (rows + 1) * 2)
        var offset = 0
        val centerX = mapping.x(face.centerX)
        val centerY = mapping.y(face.centerY)
        val radiusX = faceBounds.width() * 0.78f
        val radiusY = faceBounds.height() * 0.78f
        for (row in 0..rows) {
            val v = row.toFloat() / rows
            val sourceY = imageBounds.top + v * imageBounds.height()
            val faceY = (sourceY - centerY) / radiusY
            val ovalWidth = (1f - faceY * faceY).coerceAtLeast(0f).let { kotlin.math.sqrt(it) }
            for (column in 0..columns) {
                val u = column.toFloat() / columns
                val sourceX = imageBounds.left + u * imageBounds.width()
                val faceX = (sourceX - centerX) / radiusX
                val x = faceBounds.centerX() + faceX * radiusX * ovalWidth
                val y = sourceY
                val radial = kotlin.math.exp(-(faceX * faceX + faceY * faceY) * 2.1f)
                val horizontal = when (config.faceWarpEffect) {
                    FaceWarpEffect.SLIM -> -faceX * faceBounds.width() * 0.16f
                    FaceWarpEffect.WIDE -> faceX * faceBounds.width() * 0.18f
                    FaceWarpEffect.PINCH -> -faceX * faceBounds.width() * 0.26f
                    else -> 0f
                } * radial * config.faceWarpIntensity
                vertices[offset++] = x + horizontal
                vertices[offset++] = y
            }
        }
        canvas.drawBitmapMesh(bitmap, columns, rows, vertices, 0, null, 0, paint)
    }

    private fun render3d(
        config: AvatarRuntimeConfig,
        face: FaceObservation?,
        bodyTracking: BodyTrackingObservation?,
        closeUp: Boolean = false,
    ): Bitmap? {
        val path = config.modelPath ?: return null
        val started = System.nanoTime()
        val renderHeight = when {
            closeUp -> minOf(480, outputHeight)
            liveVcam -> minOf(640, outputHeight)
            else -> outputHeight
        }
        ensureFilament(path, renderHeight)
        val renderer = filament ?: return null
        if (!renderer.isModelLoaded) return null
        val now = SystemClock.uptimeMillis()
        val pose = face?.pose ?: HeadPose(0f, 0f, 0f)
        val expression = face?.expression ?: FaceExpression()
        val time = now / 1000f
        val trackingOffset = if (face != null && !closeUp) (0.5f - face.centerX) * 0.55f else 0f
        val offset = trackingOffset + config.positionX.coerceIn(-2f, 2f) * 0.8f
        val avatarZoom = if (closeUp) {
            1f
        } else {
            val targetZoom = ((face?.faceHeight ?: 0.20f) / FACE_HEIGHT_REFERENCE)
                .coerceIn(MIN_FACE_ZOOM, MAX_FACE_ZOOM)
            val elapsedMs = (now - lastAvatarZoomAt).coerceIn(0L, 250L)
            val smoothing = if (lastAvatarZoomAt == 0L) {
                1f
            } else {
                1f - kotlin.math.exp(-elapsedMs / ZOOM_SMOOTHING_MS)
            }
            smoothedAvatarZoom += (targetZoom - smoothedAvatarZoom) * smoothing
            lastAvatarZoomAt = now
            smoothedAvatarZoom
        }
        val rendered = runCatching {
            renderer.render(
                pose,
                expression,
                time,
                offset,
                closeUp,
                avatarZoom,
                config.positionY.coerceIn(-2f, 2f) * 0.9f,
                config.lightIntensity,
                config.cameraDistance,
                bodyTracking = bodyTracking,
                // A fresh view needs a completed image before it can publish
                // an avatar. Later frames can reuse it while readback is pending.
                asynchronous = liveVcam && cachedAvatar != null,
                viewGeneration = viewGeneration,
            )
        }
            .onFailure { Timber.w(it, "3D render failed") }
            .getOrNull()
        if (rendered != null) cachedAvatar = rendered
        avatarNanos = System.nanoTime() - started
        return cachedAvatar
    }

    private fun ensureFilament(path: String, targetHeight: Int = 480) {
        val targetWidth = (outputWidth.toFloat() * targetHeight / outputHeight).toInt().coerceAtLeast(2)
        val current = filament
        if (current != null && rendererPath == path &&
            rendererWidth == targetWidth && rendererHeight == targetHeight
        ) {
            return
        }
        if (current == null && filamentFailurePath == path &&
            android.os.SystemClock.uptimeMillis() - filamentFailureAt < 5_000L
        ) {
            return
        }
        current?.let { runCatching { it.close() } }
        filament = null
        modelReady = false
        val renderer = runCatching { FilamentAvatarRenderer(targetWidth, targetHeight) }
            .onFailure { Timber.w(it, "Filament engine init failed") }
            .getOrNull() ?: return
        rendererWidth = targetWidth
        rendererHeight = targetHeight
        rendererPath = path
        filament = renderer
        modelReady = renderer.loadModel(path)
        lastError = renderer.lastError
        if (!modelReady) {
            if (!filmLoadingLogged) {
                filmLoadingLogged = true
                Timber.w("3D model not available: %s", lastError)
            }
            runCatching { renderer.close() }
            filament = null
            rendererPath = null
            filamentFailurePath = path
            filamentFailureAt = android.os.SystemClock.uptimeMillis()
        } else {
            filamentFailurePath = null
        }
    }

    private fun ensureOverlay(path: String?) {
        if (path == overlayPath) return
        overlayPath = path
        overlay?.recycle()
        faceOverlay?.recycle()
        overlay = null
        faceOverlay = null
        if (path == null) return
        overlay = runCatching {
            val file = File(path)
            if (file.isFile) BitmapFactory.decodeFile(path) else null
        }.getOrNull()
        val image = overlay ?: return
        val headHeight = if (image.height > image.width * 1.5f) {
            (image.height * 0.38f).toInt().coerceAtLeast(1)
        } else {
            image.height
        }
        faceOverlay = if (headHeight == image.height) {
            image
        } else {
            Bitmap.createBitmap(image, 0, 0, image.width, headHeight)
        }
    }

    /** A transparent preview of the imported asset. */
    fun renderPreview(config: AvatarRuntimeConfig): Bitmap? {
        outputBitmap.eraseColor(android.graphics.Color.TRANSPARENT)
        val avatar = if (config.modelPath != null) {
            ensureFilament(config.modelPath, targetHeight = outputHeight)
            filament?.takeIf { it.isModelLoaded }?.render(
                HeadPose(0f, 0f, 0f),
                FaceExpression(),
                0f,
                offsetY = config.positionY.coerceIn(-2f, 2f) * 0.9f,
                lightIntensity = config.lightIntensity,
                cameraDistance = config.cameraDistance,
            )
        } else {
            ensureOverlay(config.overlayPath)
            overlay
        } ?: return null
        val scale = minOf(outputWidth.toFloat() / avatar.width, outputHeight.toFloat() / avatar.height)
        val width = avatar.width * scale
        val height = avatar.height * scale
        val left = (outputWidth - width) / 2f
        val top = (outputHeight - height) / 2f
        canvas.drawBitmap(avatar, null, RectF(left, top, left + width, top + height), paint)
        return outputBitmap
    }

    private companion object {
        const val FACE_HOLD_MS = 250L
        const val MASKED_FRAME_HOLD_MS = 450L
        const val FACE_ACQUIRE_FRAMES = 2
        const val FACE_MASK_COLOR = 0xFF241D31.toInt()
        const val FACE_HEIGHT_REFERENCE = 0.20f
        const val MIN_FACE_ZOOM = 0.75f
        const val MAX_FACE_ZOOM = 1.65f
        const val ZOOM_SMOOTHING_MS = 180f
        const val BODY_HOLD_MS = 240L
    }

    override fun close() {
        filament?.let { runCatching { it.close() } }
        filament = null
        tracker.close()
        decoder.close()
        faceWarp.close()
        bodyTracker.close()
        overlay?.recycle()
        if (faceOverlay !== overlay) faceOverlay?.recycle()
        overlay = null
        faceOverlay = null
        outputBitmap.recycle()
    }

}
