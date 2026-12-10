package dev.liminspace.engine.avatar.body

/** MediaPipe Pose Landmarker indices. */
object BodyLandmarks {
    const val LEFT_SHOULDER = 11
    const val RIGHT_SHOULDER = 12
    const val LEFT_ELBOW = 13
    const val RIGHT_ELBOW = 14
    const val LEFT_WRIST = 15
    const val RIGHT_WRIST = 16
    const val LEFT_HIP = 23
    const val RIGHT_HIP = 24
    const val LEFT_KNEE = 25
    const val RIGHT_KNEE = 26
    const val LEFT_ANKLE = 27
    const val RIGHT_ANKLE = 28
}

/** MediaPipe Hand Landmarker indices. */
object HandLandmarks {
    const val WRIST = 0
    const val THUMB_CMC = 1
    const val THUMB_MCP = 2
    const val THUMB_IP = 3
    const val THUMB_TIP = 4
    const val INDEX_MCP = 5
    const val INDEX_PIP = 6
    const val INDEX_DIP = 7
    const val INDEX_TIP = 8
    const val MIDDLE_MCP = 9
    const val MIDDLE_PIP = 10
    const val MIDDLE_DIP = 11
    const val MIDDLE_TIP = 12
    const val RING_MCP = 13
    const val RING_PIP = 14
    const val RING_DIP = 15
    const val RING_TIP = 16
    const val PINKY_MCP = 17
    const val PINKY_PIP = 18
    const val PINKY_DIP = 19
    const val PINKY_TIP = 20
}

enum class BodySide {
    LEFT,
    RIGHT,
}

data class BodyObservation(
    val landmarks: FloatArray,
    val timestampMs: Long,
    val imageWidth: Int,
    val imageHeight: Int,
    val confidence: FloatArray,
) {
    fun x(index: Int): Float = landmarks[index * 3]
    fun y(index: Int): Float = landmarks[index * 3 + 1]
    fun z(index: Int): Float = landmarks[index * 3 + 2]
    fun isVisible(index: Int): Boolean = confidence.getOrElse(index) { 0f } >= 0.55f
}

data class HandObservation(
    val side: BodySide,
    val landmarks: FloatArray,
    val timestampMs: Long,
    val imageWidth: Int,
    val imageHeight: Int,
) {
    fun x(index: Int): Float = landmarks[index * 3]
    fun y(index: Int): Float = landmarks[index * 3 + 1]
    fun z(index: Int): Float = landmarks[index * 3 + 2]
}

data class BodyTrackingObservation(
    val body: BodyObservation?,
    val hands: List<HandObservation>,
    val timestampMs: Long,
    val imageWidth: Int,
    val imageHeight: Int,
) {
    val bodyTracked: Boolean get() = body != null
    val handsTracked: Boolean get() = hands.isNotEmpty()
}
