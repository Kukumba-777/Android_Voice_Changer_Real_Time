package dev.liminspace.engine.avatar.vcam

import android.content.Context
import android.os.SharedMemory
import android.os.SystemClock
import dev.liminspace.core.common.LiminSpacePaths
import dev.liminspace.domain.settings.AppSettings
import dev.liminspace.engine.avatar.render.AvatarProcessor
import dev.liminspace.engine.avatar.render.AvatarRuntimeConfig
import dev.liminspace.engine.vcam.VcamHub
import dev.liminspace.engine.vcam.VcamProtocol
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Host-side render loop for one virtual-camera client.
 *
 * Consumes I420 frames from the shared input region, runs tracking and the
 * avatar pipeline, then publishes an RGBA_8888 frame into the output region.
 * The 64-byte header protocol is described in [VcamProtocol]; sequence numbers
 * are written last so both sides can detect complete frames without locking.
 */
class VcamRenderSession(
    private val context: Context,
    private val inputMemory: SharedMemory,
    private val outputMemory: SharedMemory,
    private val settingsProvider: () -> AppSettings,
    private val outputWidth: Int = 720,
    private val outputHeight: Int = 1280,
    private val targetFps: Int = 60,
    private val targetPackage: String = context.packageName,
    private val streamId: Int,
) {
    private val input: ByteBuffer = inputMemory.mapReadWrite().order(ByteOrder.LITTLE_ENDIAN)
    private val output: ByteBuffer = outputMemory.mapReadWrite().order(ByteOrder.LITTLE_ENDIAN)
    private val inputCopy = ByteArray(
        VcamProtocol.HEADER_BYTES + VcamProtocol.i420Size(
            VcamProtocol.MAX_INPUT_WIDTH,
            VcamProtocol.MAX_INPUT_HEIGHT,
        ),
    )
    private val outputPixels = output.duplicate().apply {
        position(VcamProtocol.HEADER_BYTES)
        limit(VcamProtocol.HEADER_BYTES + VcamProtocol.rgbaSize(outputWidth, outputHeight))
    }.slice()

    @Volatile private var running = false
    private var thread: Thread? = null
    private var startedAt = 0L
    private var lastInputSequence = -1
    private var outputSequence = 0
    private var processor: AvatarProcessor? = null
    private var configSettings: AppSettings? = null
    private var runtimeConfig: AvatarRuntimeConfig? = null
    private var lastStatusAt = 0L
    private var publishedFrames = 0
    private var trackedFrames = 0
    private var processingNanos = 0L
    private var decodeNanos = 0L
    private var trackingNanos = 0L
    private var avatarNanos = 0L
    private var firstInputSequence = 0

    fun start() {
        if (thread != null) return
        startedAt = SystemClock.elapsedRealtime()
        running = true
        output.putInt(VcamProtocol.OFF_MAGIC, VcamProtocol.MAGIC_OUTPUT)
        output.putInt(VcamProtocol.OFF_VERSION, VcamProtocol.VERSION)
        output.putInt(VcamProtocol.OFF_WIDTH, outputWidth)
        output.putInt(VcamProtocol.OFF_HEIGHT, outputHeight)
        output.putInt(VcamProtocol.OFF_FORMAT, VcamProtocol.FORMAT_RGBA_8888)
        output.putInt(VcamProtocol.OFF_SEQUENCE, 0)
        publishStartupFrame()
        thread = Thread({ loop() }, "liminspace-vcam-render").apply {
            isDaemon = true
            start()
        }
        Timber.i("Vcam stream %d started for %s (%dx%d, limit %d fps)", streamId, targetPackage, outputWidth, outputHeight, targetFps)
    }

    fun stop(): Boolean {
        running = false
        val worker = thread
        // Finish in-flight rendering before releasing the mappings. Interrupting
        // the worker here can break Filament's wait for a pending GPU readback.
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(5_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return worker == null || !worker.isAlive
    }

    private fun loop() {
        val minFrameNanos = 1_000_000_000L / max(1, targetFps)
        var lastRenderNanos = 0L
        try {
            while (running) {
                val now = SystemClock.elapsedRealtimeNanos()
                // Camera timestamps and the render worker are not phase-locked.
                // Allow small scheduler jitter instead of skipping every other 60 Hz frame.
                if (now - lastRenderNanos < minFrameNanos - 1_500_000L) {
                    Thread.sleep(1L)
                    continue
                }
                val settings = settingsProvider()
                if (!settings.virtualCameraEnabled) {
                    Thread.sleep(100L)
                    continue
                }
                val frame = readInputFrame()
                if (frame == null) {
                    Thread.sleep(1L)
                    continue
                }
                lastRenderNanos = SystemClock.elapsedRealtimeNanos()
                render(frame, settings)
            }
        } catch (_: InterruptedException) {
            // Normal shutdown.
        } catch (t: Throwable) {
            Timber.e(t, "Vcam render loop crashed")
            VcamHub.markError(t.message ?: "render loop crashed")
        } finally {
            processor?.let { runCatching { it.close() } }
            processor = null
            // Mappings outlive the descriptors and are released only after the worker stops.
            SharedMemory.unmap(input)
            SharedMemory.unmap(output)
            Timber.i("Vcam stream %d stopped for %s", streamId, targetPackage)
        }
    }

    private data class InputFrame(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val flags: Int,
        val timestampNanos: Long,
    )

    private fun readInputFrame(): InputFrame? {
        val sequence = input.getInt(VcamProtocol.OFF_SEQUENCE)
        if (sequence == 0 || sequence == lastInputSequence) return null
        if (input.getInt(VcamProtocol.OFF_MAGIC) != VcamProtocol.MAGIC_INPUT) return null
        if (input.getInt(VcamProtocol.OFF_VERSION) != VcamProtocol.VERSION) return null
        val width = input.getInt(VcamProtocol.OFF_WIDTH)
        val height = input.getInt(VcamProtocol.OFF_HEIGHT)
        if (width !in 2..VcamProtocol.MAX_INPUT_WIDTH) return null
        if (height !in 2..VcamProtocol.MAX_INPUT_HEIGHT) return null
        if (width and 1 == 1 || height and 1 == 1) return null
        val size = VcamProtocol.i420Size(width, height)
        if (VcamProtocol.HEADER_BYTES + size > input.capacity()) return null
        val rotation = input.getInt(VcamProtocol.OFF_ROTATION)
        val flags = input.getInt(VcamProtocol.OFF_FLAGS)
        val timestamp = input.getLong(VcamProtocol.OFF_TIMESTAMP)
        input.position(VcamProtocol.HEADER_BYTES)
        input.get(inputCopy, 0, size)
        // Seqlock: if the writer started a new frame while we were copying,
        // drop this one instead of rendering torn planes.
        if (input.getInt(VcamProtocol.OFF_SEQUENCE) != sequence) return null
        lastInputSequence = sequence
        return InputFrame(
            width = width,
            height = height,
            rotation = rotation,
            flags = flags,
            timestampNanos = timestamp,
        )
    }

    private fun render(frame: InputFrame, settings: AppSettings) {
        if (configSettings != settings || runtimeConfig == null) {
            configSettings = settings
            runtimeConfig = AvatarRuntimeConfig(
                style = settings.avatarStyle,
                background = settings.avatarBackground,
                mirror = settings.avatarMirror,
                positionX = settings.avatarPositionX,
                positionY = settings.avatarPositionY,
                lightIntensity = settings.avatarLightIntensity,
                cameraDistance = settings.avatarCameraDistance,
                faceWarpEffect = settings.faceWarpEffect,
                faceWarpIntensity = settings.faceWarpIntensity,
                modelPath = resolveModelPath(settings),
                overlayPath = resolveOverlayPath(settings),
            )
        }
        val config = checkNotNull(runtimeConfig)
        val processor = processor ?: AvatarProcessor(context, outputWidth, outputHeight, liveVcam = true)
            .also { processor = it }

        val started = System.nanoTime()
        val processed = processor.processI420(
            data = inputCopy,
            width = frame.width,
            height = frame.height,
            rotationDegrees = frame.rotation,
            frontCamera = frame.flags and VcamProtocol.FLAG_FRONT_CAMERA != 0,
            config = config,
            fullRange = frame.flags and VcamProtocol.FLAG_YUV_FULL_RANGE != 0,
            bt709 = frame.flags and VcamProtocol.FLAG_YUV_BT709 != 0,
        )
        val bitmap = processed.bitmap
        outputPixels.clear()
        output.putInt(VcamProtocol.OFF_SEQUENCE, 0)
        bitmap.copyPixelsToBuffer(outputPixels)

        val elapsed = System.nanoTime() - started
        val now = SystemClock.elapsedRealtime()

        output.putInt(VcamProtocol.OFF_MAGIC, VcamProtocol.MAGIC_OUTPUT)
        output.putInt(VcamProtocol.OFF_VERSION, VcamProtocol.VERSION)
        output.putInt(VcamProtocol.OFF_WIDTH, outputWidth)
        output.putInt(VcamProtocol.OFF_HEIGHT, outputHeight)
        output.putInt(VcamProtocol.OFF_ROTATION, frame.rotation)
        output.putInt(VcamProtocol.OFF_FLAGS, frame.flags and VcamProtocol.FLAG_FRONT_CAMERA)
        output.putInt(VcamProtocol.OFF_FORMAT, VcamProtocol.FORMAT_RGBA_8888)
        output.putLong(VcamProtocol.OFF_TIMESTAMP, frame.timestampNanos)
        outputSequence++
        output.putInt(VcamProtocol.OFF_SEQUENCE, outputSequence)

        if (lastStatusAt == 0L) {
            Timber.i("Vcam stream %d published first processed frame after %d ms for %s",
                streamId, now - startedAt, targetPackage)
            lastStatusAt = now
            firstInputSequence = lastInputSequence
        }
        publishedFrames++
        if (processed.faceTracked) trackedFrames++
        processingNanos += elapsed
        decodeNanos += processor.decodeNanos
        trackingNanos += processor.trackingNanos
        avatarNanos += processor.avatarNanos
        val window = now - lastStatusAt
        if (window >= 2_000L) {
            val fps = (1_000L * publishedFrames / window).toInt()
            val perFrameMs = publishedFrames * 1_000_000.0
            Timber.i("Vcam %s stream %d %s: input=%d fps, output=%d fps, tracked=%d/%d, avg ms: decode=%.1f tracking=%.1f avatar=%.1f total=%.1f",
                targetPackage, streamId, config.background, 1_000L * (lastInputSequence - firstInputSequence) / window,
                fps, trackedFrames, publishedFrames, decodeNanos / perFrameMs, trackingNanos / perFrameMs,
                avatarNanos / perFrameMs, processingNanos / perFrameMs)
            lastStatusAt = now
            firstInputSequence = lastInputSequence
            publishedFrames = 0
            trackedFrames = 0
            processingNanos = 0L
            decodeNanos = 0L
            trackingNanos = 0L
            avatarNanos = 0L
            VcamHub.markActive(
                target = targetPackage,
                width = outputWidth,
                height = outputHeight,
                fps = fps,
                face = processed.faceTracked,
            )
        }
    }

    /** Publish something immediately while the first MediaPipe frame starts. */
    private fun publishStartupFrame() {
        outputPixels.clear()
        for (y in 0 until outputHeight) {
            val t = y.toFloat() / outputHeight.coerceAtLeast(1)
            val red = (42 + 202 * t).toInt().coerceIn(0, 255)
            val green = (23 + 104 * t).toInt().coerceIn(0, 255)
            val blue = (71 + 105 * t).toInt().coerceIn(0, 255)
            repeat(outputWidth) {
                outputPixels.put(red.toByte())
                outputPixels.put(green.toByte())
                outputPixels.put(blue.toByte())
                outputPixels.put(0xFF.toByte())
            }
        }
        output.putInt(VcamProtocol.OFF_SEQUENCE, 1)
        outputSequence = 1
    }

    private fun avatarDirectory(): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, LiminSpacePaths.APP_AVATARS_DIR)

    private fun resolveModelPath(settings: AppSettings): String? {
        val id = settings.activeAvatarId ?: return null
        val extension = id.substringAfterLast('.', "").lowercase()
        if (extension !in MODEL_EXTENSIONS) return null
        val file = File(avatarDirectory(), id)
        return file.takeIf { it.isFile }?.absolutePath
    }

    private fun resolveOverlayPath(settings: AppSettings): String? {
        val id = settings.activeAvatarId ?: return null
        val extension = id.substringAfterLast('.', "").lowercase()
        if (extension !in IMAGE_EXTENSIONS) return null
        val file = File(avatarDirectory(), id)
        return file.takeIf { it.isFile }?.absolutePath
    }

    private companion object {
        val MODEL_EXTENSIONS = setOf("vrm", "glb", "gltf")
        val IMAGE_EXTENSIONS = setOf("png", "webp", "jpg", "jpeg")
    }
}
