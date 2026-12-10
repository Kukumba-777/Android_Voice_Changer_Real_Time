package dev.liminspace.engine.avatar.body

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import dev.liminspace.engine.avatar.MediaPipeModelAssets
import timber.log.Timber

/** CPU body and hand tracking kept on the avatar render thread. */
class MediaPipeBodyTracker(
    private val context: Context,
    private val staggerInference: Boolean = false,
) : AutoCloseable {

    private var poseLandmarker: PoseLandmarker? = null
    private var handLandmarker: HandLandmarker? = null
    private var lastTimestampMs = 0L
    private var lastDetectionAt = 0L
    private var lastObservation: BodyTrackingObservation? = null
    private var detectPoseNext = true
    private var disabled = false

    fun detect(bitmap: Bitmap): BodyTrackingObservation? {
        val now = SystemClock.uptimeMillis()
        if (lastObservation == null && now - lastDetectionAt < DETECTION_INTERVAL_MS) return null
        lastObservation?.let { cached ->
            if (now - lastDetectionAt < DETECTION_INTERVAL_MS &&
                now - cached.timestampMs <= HOLD_MS &&
                cached.imageWidth == bitmap.width && cached.imageHeight == bitmap.height
            ) {
                return cached
            }
        }
        if (disabled) return lastObservation?.takeIf { now - it.timestampMs <= HOLD_MS }
        lastDetectionAt = now
        val timestamp = if (now <= lastTimestampMs) lastTimestampMs + 1 else now
        lastTimestampMs = timestamp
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
        return try {
            val cached = lastObservation?.takeIf {
                it.imageWidth == bitmap.width && it.imageHeight == bitmap.height
            }
            val body = if (!staggerInference || detectPoseNext) {
                requirePose().detectForVideo(image, timestamp).landmarks().firstOrNull()?.let { points ->
                    val confidence = FloatArray(points.size) { index ->
                        val point = points[index]
                        minOf(point.visibility().orElse(0f), point.presence().orElse(1f))
                    }
                    BodyObservation(points.toPacked(), timestamp, bitmap.width, bitmap.height, confidence)
                }
            } else {
                cached?.body?.takeIf { now - it.timestampMs <= HOLD_MS }
            }
            val handObservations = if (!staggerInference || !detectPoseNext) {
                val hands = requireHands().detectForVideo(image, timestamp)
                hands.landmarks().mapIndexedNotNull { index, points ->
                    val category = hands.handedness().getOrNull(index)?.firstOrNull()
                    val side = when (category?.categoryName()?.lowercase()) {
                        "left" -> BodySide.LEFT
                        "right" -> BodySide.RIGHT
                        else -> return@mapIndexedNotNull null
                    }
                    HandObservation(side, points.toPacked(), timestamp, bitmap.width, bitmap.height)
                }
            } else {
                cached?.hands.orEmpty().filter { now - it.timestampMs <= HOLD_MS }
            }
            detectPoseNext = !detectPoseNext
            BodyTrackingObservation(
                body = body,
                hands = handObservations,
                timestampMs = timestamp,
                imageWidth = bitmap.width,
                imageHeight = bitmap.height,
            ).also { lastObservation = it }
        } catch (error: Throwable) {
            Timber.w(error, "Body or hand tracking failed")
            disabled = true
            lastObservation?.takeIf { now - it.timestampMs <= HOLD_MS }
        } finally {
            runCatching { image.close() }
        }
    }

    private fun requirePose(): PoseLandmarker {
        poseLandmarker?.let { return it }
        return PoseLandmarker.createFromOptions(
            context,
            PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(baseOptions(POSE_MODEL_ASSET))
                .setRunningMode(RunningMode.VIDEO)
                .setNumPoses(1)
                .setMinPoseDetectionConfidence(0.35f)
                .setMinPosePresenceConfidence(0.35f)
                .setMinTrackingConfidence(0.35f)
                .setOutputSegmentationMasks(false)
                .build(),
        ).also { poseLandmarker = it }
    }

    private fun requireHands(): HandLandmarker {
        handLandmarker?.let { return it }
        return HandLandmarker.createFromOptions(
            context,
            HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions(HAND_MODEL_ASSET))
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.35f)
                .setMinHandPresenceConfidence(0.35f)
                .setMinTrackingConfidence(0.35f)
                .build(),
        ).also { handLandmarker = it }
    }

    private fun baseOptions(asset: String): BaseOptions = BaseOptions.builder()
        .setModelAssetBuffer(MediaPipeModelAssets.buffer(context, asset))
        .setDelegate(Delegate.CPU)
        .build()

    override fun close() {
        runCatching { poseLandmarker?.close() }
        runCatching { handLandmarker?.close() }
        poseLandmarker = null
        handLandmarker = null
        lastObservation = null
    }

    private companion object {
        const val POSE_MODEL_ASSET = "pose_landmarker_lite.task"
        const val HAND_MODEL_ASSET = "hand_landmarker.task"
        const val TRACKING_MAX_SIDE = 320
        const val DETECTION_INTERVAL_MS = 66L
        const val HOLD_MS = 240L
    }
}

private fun List<NormalizedLandmark>.toPacked(): FloatArray = FloatArray(size * 3).also { packed ->
    forEachIndexed { index, point ->
        packed[index * 3] = point.x()
        packed[index * 3 + 1] = point.y()
        packed[index * 3 + 2] = point.z()
    }
}
