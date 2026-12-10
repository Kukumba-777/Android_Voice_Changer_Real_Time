package dev.liminspace.engine.vcam

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Wire contract shared by the app-side renderer and the LSPosed hook.
 *
 * Frames travel through two ashmem regions so neither process has to copy
 * pixels through Binder:
 *
 *  - **input**  — real camera frames (I420) pushed by the hook,
 *  - **output** — composed avatar frames (RGBA_8888) pushed by the host.
 *
 * Both regions start with the same 64-byte header. The header is written last
 * (sequence is the commit marker) so the consumer can detect a complete frame
 * without locking. This is a single-producer/single-consumer ring of one
 * frame: if the consumer is slower it sees the newest state, never a queue
 * backlog, which is exactly what a real-time camera wants.
 */
object VcamProtocol {

    const val ACTION_BIND = "dev.liminspace.vcam.BIND"
    const val HOST_SERVICE_CLASS = "dev.liminspace.app.vcam.VcamHostService"
    const val HOST_PACKAGE = "limin.space.app"
    const val HOST_PACKAGE_DEBUG = "limin.space.app.debug"

    /** `getprop` readable by the hooked process; published by the host via root. */
    const val PROP_ENABLED = "liminspace.vcam.enabled"
    const val PROP_TOKEN = "liminspace.vcam.token"

    const val MSG_OPEN_SESSION = 1
    const val MSG_SESSION_OPENED = 2
    const val MSG_SESSION_FAILED = 3
    const val MSG_CLOSE_SESSION = 4

    const val KEY_TOKEN = "token"
    const val KEY_TARGET_PACKAGE = "target_package"
    const val KEY_INPUT = "input"
    const val KEY_OUTPUT = "output"
    const val KEY_ERROR = "error"
    const val KEY_STREAM_ID = "stream_id"
    const val KEY_VERSION = "version"

    const val HEADER_BYTES = 64
    const val MAGIC_INPUT = 0x4C535649 // "LSVI"
    const val MAGIC_OUTPUT = 0x4C53564F // "LSVO"
    const val VERSION = 2

    const val FORMAT_I420 = 1
    const val FORMAT_RGBA_8888 = 1

    const val MAX_INPUT_WIDTH = 1280
    const val MAX_INPUT_HEIGHT = 960
    const val MAX_OUTPUT_WIDTH = 1280
    const val MAX_OUTPUT_HEIGHT = 1280

    const val INPUT_CAPACITY = HEADER_BYTES + MAX_INPUT_WIDTH * MAX_INPUT_HEIGHT * 3 / 2
    const val OUTPUT_CAPACITY = HEADER_BYTES + MAX_OUTPUT_WIDTH * MAX_OUTPUT_HEIGHT * 4

    // Header offsets (ints unless noted).
    const val OFF_MAGIC = 0
    const val OFF_VERSION = 4
    const val OFF_SEQUENCE = 8
    const val OFF_WIDTH = 12
    const val OFF_HEIGHT = 16
    const val OFF_ROTATION = 20
    const val OFF_FLAGS = 24
    const val OFF_FORMAT = 28
    const val OFF_TIMESTAMP = 32 // long

    const val FLAG_FRONT_CAMERA = 1
    const val FLAG_MIRRORED = 1 shl 1
    const val FLAG_YUV_FULL_RANGE = 1 shl 2
    const val FLAG_YUV_BT709 = 1 shl 3

    /** I420 byte size for even dimensions. */
    fun i420Size(width: Int, height: Int): Int {
        val w = width and 1.inv()
        val h = height and 1.inv()
        return w * h * 3 / 2
    }

    fun rgbaSize(width: Int, height: Int): Int = width * height * 4
}

sealed interface VcamHostStatus {
    data object Idle : VcamHostStatus
    data object Listening : VcamHostStatus
    data class Active(
        val targetPackage: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val faceTracked: Boolean,
    ) : VcamHostStatus

    data class Error(val message: String) : VcamHostStatus
}

/**
 * Observable bridge between the exported renderer service and the UI.
 *
 * Lives in the app process only; the hook cannot see this object (different
 * process) and uses shared memory sequence numbers instead.
 */
object VcamHub {
    private val _status = MutableStateFlow<VcamHostStatus>(VcamHostStatus.Idle)
    val status: StateFlow<VcamHostStatus> = _status.asStateFlow()

    @Volatile
    var lastRenderMillis: Long = 0L
        private set

    fun markListening() {
        _status.value = VcamHostStatus.Listening
    }

    fun markActive(target: String, width: Int, height: Int, fps: Int, face: Boolean) {
        lastRenderMillis = System.currentTimeMillis()
        _status.value = VcamHostStatus.Active(target, width, height, fps, face)
    }

    fun markError(message: String) {
        _status.value = VcamHostStatus.Error(message)
    }

    fun markIdle() {
        _status.value = VcamHostStatus.Idle
    }
}
