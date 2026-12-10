package dev.liminspace.engine.avatar.face

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Landmark indices from the 478-point MediaPipe Face Mesh. */
object FaceLandmarks {
    const val NOSE_TIP = 1
    const val FOREHEAD = 10
    const val CHIN = 152

    const val RIGHT_EYE_OUTER = 33
    const val RIGHT_EYE_INNER = 133
    const val RIGHT_EYE_TOP = 159
    const val RIGHT_EYE_BOTTOM = 145
    const val RIGHT_IRIS = 468

    const val LEFT_EYE_INNER = 362
    const val LEFT_EYE_OUTER = 263
    const val LEFT_EYE_TOP = 386
    const val LEFT_EYE_BOTTOM = 374
    const val LEFT_IRIS = 473

    const val MOUTH_LEFT = 61
    const val MOUTH_RIGHT = 291
    const val MOUTH_TOP = 13
    const val MOUTH_BOTTOM = 14

    const val FACE_LEFT = 234
    const val FACE_RIGHT = 454
    const val CHEEK_LEFT = 50
    const val CHEEK_RIGHT = 280

    const val RIGHT_BROW_OUTER = 70
    const val RIGHT_BROW_INNER = 107
    const val LEFT_BROW_INNER = 336
    const val LEFT_BROW_OUTER = 300

    /** Closed loop around the face, in drawing order. */
    val FACE_OVAL = intArrayOf(
        10, 338, 297, 332, 284, 251, 389, 356, 454, 323, 361, 288,
        397, 365, 379, 378, 400, 377, 152, 148, 176, 149, 150, 136,
        172, 58, 132, 93, 234, 127, 162, 21, 54, 103, 67, 109,
    )
}

/**
 * Immutable-ish face observation. Landmarks are stored as packed `x,y,z`
 * triplets in normalized image coordinates, which keeps allocation low on the
 * 30 fps camera path.
 */
data class FaceObservation(
    val landmarks: FloatArray,
    val blendshapes: Map<String, Float>,
    val pose: HeadPose,
    val expression: FaceExpression,
    val faceWidth: Float,
    val faceHeight: Float,
    val centerX: Float,
    val centerY: Float,
    val timestampMs: Long,
    val imageWidth: Int,
    val imageHeight: Int,
) {
    val landmarkCount: Int get() = landmarks.size / 3

    fun x(index: Int): Float = landmarks[index * 3]
    fun y(index: Int): Float = landmarks[index * 3 + 1]
    fun z(index: Int): Float = landmarks[index * 3 + 2]

    fun point(index: Int): Pair<Float, Float> = x(index) to y(index)
}

data class HeadPose(
    val yawDeg: Float,
    val pitchDeg: Float,
    val rollDeg: Float,
)

data class FaceExpression(
    val blinkLeft: Float = 0f,
    val blinkRight: Float = 0f,
    val jawOpen: Float = 0f,
    val smile: Float = 0f,
    val browDown: Float = 0f,
    val browInnerUp: Float = 0f,
    val pucker: Float = 0f,
) {
    val blink: Float get() = max(blinkLeft, blinkRight)
}

/** Geometry helpers shared by the 2D painter and the 3D rig. */
internal object FaceGeometry {

    fun distance(a: FloatArray, aIndex: Int, b: FloatArray, bIndex: Int): Float {
        val dx = a[aIndex * 3] - b[bIndex * 3]
        val dy = a[aIndex * 3 + 1] - b[bIndex * 3 + 1]
        return hypot(dx, dy)
    }

    fun eyeAspectRatio(
        landmarks: FloatArray,
        top: Int,
        bottom: Int,
        left: Int,
        right: Int,
    ): Float {
        val vertical = abs(landmarks[top * 3 + 1] - landmarks[bottom * 3 + 1])
        val horizontal = abs(landmarks[left * 3] - landmarks[right * 3])
        if (horizontal < 1e-4f) return 0.3f
        return vertical / horizontal
    }

    fun blinkFromEar(ear: Float): Float {
        // Open adult eyes have an EAR around 0.28-0.35; closed around 0.05.
        return ((0.23f - ear) / 0.16f).coerceIn(0f, 1f)
    }

    fun poseFromLandmarks(
        landmarks: FloatArray,
        aspect: Float,
        previous: HeadPose?,
    ): HeadPose {
        fun x(i: Int) = landmarks[i * 3]
        fun y(i: Int) = landmarks[i * 3 + 1]

        val eyeRightX = (x(FaceLandmarks.RIGHT_EYE_OUTER) + x(FaceLandmarks.RIGHT_EYE_INNER)) / 2f
        val eyeRightY = (y(FaceLandmarks.RIGHT_EYE_OUTER) + y(FaceLandmarks.RIGHT_EYE_INNER)) / 2f
        val eyeLeftX = (x(FaceLandmarks.LEFT_EYE_OUTER) + x(FaceLandmarks.LEFT_EYE_INNER)) / 2f
        val eyeLeftY = (y(FaceLandmarks.LEFT_EYE_OUTER) + y(FaceLandmarks.LEFT_EYE_INNER)) / 2f
        val eyeMidX = (eyeRightX + eyeLeftX) / 2f
        val eyeMidY = (eyeRightY + eyeLeftY) / 2f
        val interocular = hypot(
            (eyeLeftX - eyeRightX) * aspect,
            eyeLeftY - eyeRightY,
        ).coerceAtLeast(1e-4f)

        val faceWidth = hypot(
            (x(FaceLandmarks.FACE_RIGHT) - x(FaceLandmarks.FACE_LEFT)) * aspect,
            y(FaceLandmarks.FACE_RIGHT) - y(FaceLandmarks.FACE_LEFT),
        ).coerceAtLeast(interocular)
        val faceHeight = hypot(
            (x(FaceLandmarks.CHIN) - x(FaceLandmarks.FOREHEAD)) * aspect,
            y(FaceLandmarks.CHIN) - y(FaceLandmarks.FOREHEAD),
        ).coerceAtLeast(interocular)

        val noseX = x(FaceLandmarks.NOSE_TIP)
        val irisMidX = (x(FaceLandmarks.RIGHT_IRIS) + x(FaceLandmarks.LEFT_IRIS)) / 2f
        val noseOffset = (noseX - eyeMidX) * aspect / interocular
        val gazeOffset = (irisMidX - eyeMidX) * aspect / interocular
        val yaw = ((noseOffset * 34f) + (gazeOffset * 9f)).coerceIn(-38f, 38f)

        val rollRad = atan2(
            (eyeLeftY - eyeRightY) * (if (aspect > 0) 1f else 1f),
            (eyeLeftX - eyeRightX) * aspect,
        )
        val roll = Math.toDegrees(rollRad.toDouble()).toFloat().coerceIn(-30f, 30f)

        val eyeToChin = (y(FaceLandmarks.CHIN) - eyeMidY) / faceWidth
        val pitch = ((eyeToChin - 0.86f) * 62f).coerceIn(-32f, 32f)

        val target = HeadPose(yaw, pitch, roll)
        return previous?.let { smoothPose(it, target) } ?: target
    }

    fun smoothPose(previous: HeadPose, target: HeadPose, alpha: Float = 0.55f): HeadPose {
        fun lerp(a: Float, b: Float) = a + (b - a) * alpha
        return HeadPose(
            yawDeg = lerp(previous.yawDeg, target.yawDeg),
            pitchDeg = lerp(previous.pitchDeg, target.pitchDeg),
            rollDeg = lerp(previous.rollDeg, target.rollDeg),
        )
    }

    fun expressionFromBlendshapes(
        blendshapes: Map<String, Float>,
        landmarks: FloatArray,
    ): FaceExpression {
        fun shape(name: String): Float = blendshapes[name] ?: 0f
        val rightEar = eyeAspectRatio(
            landmarks, FaceLandmarks.RIGHT_EYE_TOP, FaceLandmarks.RIGHT_EYE_BOTTOM,
            FaceLandmarks.RIGHT_EYE_OUTER, FaceLandmarks.RIGHT_EYE_INNER,
        )
        val leftEar = eyeAspectRatio(
            landmarks, FaceLandmarks.LEFT_EYE_TOP, FaceLandmarks.LEFT_EYE_BOTTOM,
            FaceLandmarks.LEFT_EYE_OUTER, FaceLandmarks.LEFT_EYE_INNER,
        )
        val blinkRight = max(shape("eyeBlinkRight"), blinkFromEar(rightEar))
        val blinkLeft = max(shape("eyeBlinkLeft"), blinkFromEar(leftEar))
        val mouthHeight = abs(
            landmarks[FaceLandmarks.MOUTH_BOTTOM * 3 + 1] -
                landmarks[FaceLandmarks.MOUTH_TOP * 3 + 1],
        )
        val mouthWidth = abs(
            landmarks[FaceLandmarks.MOUTH_RIGHT * 3] -
                landmarks[FaceLandmarks.MOUTH_LEFT * 3],
        ).coerceAtLeast(1e-4f)
        val fallbackJaw = ((mouthHeight / mouthWidth) - 0.08f).coerceIn(0f, 1f) * 1.6f
        val smile = max(
            shape("mouthSmileLeft"),
            shape("mouthSmileRight"),
        )
        return FaceExpression(
            blinkLeft = blinkLeft.coerceIn(0f, 1f),
            blinkRight = blinkRight.coerceIn(0f, 1f),
            jawOpen = max(shape("jawOpen"), fallbackJaw.coerceIn(0f, 1f)),
            smile = smile.coerceIn(0f, 1f),
            browDown = max(shape("browDownLeft"), shape("browDownRight")).coerceIn(0f, 1f),
            browInnerUp = shape("browInnerUp").coerceIn(0f, 1f),
            pucker = max(shape("mouthPucker"), shape("mouthFunnel")).coerceIn(0f, 1f),
        )
    }

    fun faceMetrics(landmarks: FloatArray, aspect: Float): Triple<Float, Float, Pair<Float, Float>> {
        fun x(i: Int) = landmarks[i * 3]
        fun y(i: Int) = landmarks[i * 3 + 1]
        val width = hypot(
            (x(FaceLandmarks.FACE_RIGHT) - x(FaceLandmarks.FACE_LEFT)) * aspect,
            y(FaceLandmarks.FACE_RIGHT) - y(FaceLandmarks.FACE_LEFT),
        )
        val height = hypot(
            (x(FaceLandmarks.CHIN) - x(FaceLandmarks.FOREHEAD)) * aspect,
            y(FaceLandmarks.CHIN) - y(FaceLandmarks.FOREHEAD),
        )
        val cx = (x(FaceLandmarks.FACE_LEFT) + x(FaceLandmarks.FACE_RIGHT)) / 2f
        val cy = (y(FaceLandmarks.FOREHEAD) + y(FaceLandmarks.CHIN)) / 2f
        return Triple(width, height, cx to cy)
    }
}
