package dev.liminspace.engine.avatar.face

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import dev.liminspace.engine.avatar.MediaPipeModelAssets
import timber.log.Timber

/**
 * MediaPipe Face Landmarker wrapper.
 *
 * Returns 478 normalized landmarks, 52 ARKit-style blendshapes and the
 * facial transformation matrix. The landmarker is intentionally *not*
 * thread-safe: each render session owns one instance and calls [detect] from
 * its own single render thread. That keeps the expensive graph state hot and
 * avoids the LIVE_STREAM callback plumbing.
 */
class MediaPipeFaceTracker(private val context: Context, preferGpu: Boolean = false) : AutoCloseable {

    private var landmarker: FaceLandmarker? = null
    private var lastTimestampMs = 0L
    // Prefer CPU to avoid waiting for GPU delegate initialization on camera startup.
    private var useGpu = false
    private var lastPose: HeadPose? = null

    private fun requireLandmarker(): FaceLandmarker {
        landmarker?.let { return it }
        if (useGpu) {
            val gpu = runCatching { createLandmarker(Delegate.GPU) }
                .onFailure { Timber.i(it, "Face tracking GPU unavailable; using CPU") }
                .getOrNull()
            if (gpu != null) {
                Timber.i("Face tracking GPU delegate active")
                return gpu.also { landmarker = it }
            }
            useGpu = false
        }
        return createLandmarker(Delegate.CPU).also { landmarker = it }
    }

    private fun createLandmarker(delegate: Delegate): FaceLandmarker {
        val base = BaseOptions.builder()
            .setModelAssetBuffer(MediaPipeModelAssets.buffer(context, MODEL_ASSET))
            .setDelegate(delegate)
            .build()
        val options = FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.VIDEO)
            .setNumFaces(1)
            .setMinFaceDetectionConfidence(0.35f)
            .setMinFacePresenceConfidence(0.35f)
            .setMinTrackingConfidence(0.35f)
            .setOutputFaceBlendshapes(true)
            .build()
        return FaceLandmarker.createFromOptions(context, options)
    }

    /**
     * [bitmap] must already be upright (rotation applied) and match the
     * coordinates the caller will use for drawing.
     */
    fun detect(bitmap: Bitmap): FaceObservation? {
        val detector = requireLandmarker()
        val now = SystemClock.uptimeMillis()
        // detectForVideo requires strictly increasing timestamps.
        val timestamp = if (now <= lastTimestampMs) lastTimestampMs + 1 else now
        lastTimestampMs = timestamp

        // Closing an MPImage recycles its backing bitmap. The caller still
        // needs its frame for compositing and will reuse it for the next frame.
        val largestSide = maxOf(bitmap.width, bitmap.height)
        val trackingBitmap = if (largestSide > TRACKING_MAX_SIDE) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * TRACKING_MAX_SIDE / largestSide).coerceAtLeast(1),
                (bitmap.height * TRACKING_MAX_SIDE / largestSide).coerceAtLeast(1),
                true,
            )
        } else {
            checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
        }
        val image = BitmapImageBuilder(trackingBitmap).build()
        val result = try {
            detector.detectForVideo(image, timestamp)
        } catch (t: Throwable) {
            Timber.w(t, "FaceLandmarker.detectForVideo failed")
            if (useGpu) {
                close()
                useGpu = false
            }
            return null
        } finally {
            runCatching { image.close() }
        }

        val face = result.faceLandmarks().firstOrNull() ?: return null
        if (face.isEmpty()) return null

        val landmarks = FloatArray(face.size * 3)
        face.forEachIndexed { index, point ->
            landmarks[index * 3] = point.x()
            landmarks[index * 3 + 1] = point.y()
            landmarks[index * 3 + 2] = point.z()
        }

        val blendshapes = HashMap<String, Float>(64)
        result.faceBlendshapes().orElse(null)?.firstOrNull()?.forEach { category ->
            blendshapes[category.categoryName()] = category.score()
        }

        val aspect = if (bitmap.height > 0) {
            bitmap.width.toFloat() / bitmap.height.toFloat()
        } else {
            1f
        }
        val (width, height, center) = FaceGeometry.faceMetrics(landmarks, aspect)
        val pose = FaceGeometry.poseFromLandmarks(landmarks, aspect, lastPose).also { lastPose = it }
        val expression = FaceGeometry.expressionFromBlendshapes(blendshapes, landmarks)

        return FaceObservation(
            landmarks = landmarks,
            blendshapes = blendshapes,
            pose = pose,
            expression = expression,
            faceWidth = width,
            faceHeight = height,
            centerX = center.first,
            centerY = center.second,
            timestampMs = timestamp,
            imageWidth = bitmap.width,
            imageHeight = bitmap.height,
        )
    }

    override fun close() {
        runCatching { landmarker?.close() }
        landmarker = null
        lastPose = null
    }

    private companion object {
        const val MODEL_ASSET = "face_landmarker.task"
        const val TRACKING_MAX_SIDE = 384
    }
}
