package dev.liminspace.engine.vcam.xposed

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.hardware.DataSpace
import android.media.Image
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SharedMemory
import android.util.Log
import dev.liminspace.engine.vcam.VcamProtocol
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap

/**
 * Client half of the virtual camera pipeline, running inside the hooked app.
 *
 * The bridge connects lazily to LiminSpace's exported renderer service,
 * receives two shared-memory regions and then acts as:
 *  - producer for real camera frames (input region), and
 *  - consumer for composed RGBA frames (output region).
 *
 * All work that may touch Binder / `getprop` is kept off the camera callback
 * thread. Frame copies are the only hot path and they are plain memory copies.
 */
internal object VcamBridge {

    private const val TAG = "LiminSpaceVcam"

    private val ipcExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "liminspace-vcam-ipc").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    // Camera session setup can wait on the app's main thread. Run both Binder
    // callbacks and replies elsewhere so that wait does not block the handshake.
    private val replyThread = HandlerThread("liminspace-vcam-reply").apply { start() }
    private val replyMessenger = Messenger(Handler(replyThread.looper) { msg ->
        when (msg.what) {
            VcamProtocol.MSG_SESSION_OPENED -> onSessionOpened(msg.data)
            VcamProtocol.MSG_SESSION_FAILED -> onSessionFailed(msg.data)
        }
        true
    })

    @Volatile private var appContext: Context? = null
    @Volatile private var host: Messenger? = null
    @Volatile private var bindAttemptAt = 0L
    @Volatile private var enabledCache = false
    @Volatile private var enabledReadAt = 0L
    private val connecting = AtomicBoolean(false)
    private val nextStreamId = AtomicInteger()
    private val streams = ConcurrentHashMap<Int, Stream>()
    private val activity = Object()

    internal class Stream internal constructor(val id: Int) {
        internal val lock = Any()
        internal var session: Session? = null
        internal var requestedFrom: Messenger? = null
        @Volatile internal var refused = false
    }

    internal class Session(
        val inputMemory: SharedMemory,
        val outputMemory: SharedMemory,
        val input: ByteBuffer,
        val output: ByteBuffer,
    ) {
        var inputSequence = 0
        var inputRotation = 0
        var lastOutputSequence = 0
        val planeRow = ByteArray(VcamProtocol.MAX_INPUT_WIDTH)

        fun close() {
            SharedMemory.unmap(input)
            SharedMemory.unmap(output)
            runCatching { inputMemory.close() }
            runCatching { outputMemory.close() }
        }
    }

    data class OutputFrame(
        val width: Int,
        val height: Int,
        val sequence: Int,
        val timestampNanos: Long,
    )

    // ---------------------------------------------------------------- state

    fun setContext(context: Context) {
        appContext = context.applicationContext
    }

    fun ensureStarted() {
        if (host != null) return
        val context = appContext ?: return
        if (!isEnabled()) return
        val now = System.currentTimeMillis()
        if (now - bindAttemptAt < 2_000L) return
        bindAttemptAt = now
        if (!connecting.compareAndSet(false, true)) return
        ipcExecutor.execute { bind(context) }
    }

    private fun bind(context: Context) {
        try {
            val candidates = listOf(
                VcamProtocol.HOST_PACKAGE_DEBUG,
                VcamProtocol.HOST_PACKAGE,
            )
            for (pkg in candidates) {
                // Do not pre-check with getPackageInfo(): Android 11 package
                // visibility hides LiminSpace from most target apps, so that
                // check fails even when an explicit bindService() is valid.
                val intent = Intent(VcamProtocol.ACTION_BIND).apply {
                    setClassName(pkg, VcamProtocol.HOST_SERVICE_CLASS)
                }
                val ok = runCatching {
                    context.bindService(intent, Context.BIND_AUTO_CREATE, ipcExecutor, connection)
                }.getOrDefault(false)
                if (ok) {
                    Log.i(TAG, "Binding to $pkg")
                    return
                }
            }
            Log.w(
                TAG,
                "LiminSpace host is not visible. Run the visibility fix in Studio " +
                    "(pm install --force-queryable -r ...).",
            )
        } catch (t: Throwable) {
            Log.e(TAG, "bind failed", t)
        }
        connecting.set(false)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.i(TAG, "Connected to $name")
            val messenger = service?.let { Messenger(it) } ?: return disconnect(rebind = true)
            host = messenger
            connecting.set(false)
            streams.values.forEach(::requestStream)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Host disconnected")
            // Android will reconnect this binding when the host returns.
            disconnect(rebind = false)
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, "Host binding died")
            disconnect(rebind = true)
        }

        override fun onNullBinding(name: ComponentName?) = disconnect(rebind = true)
    }

    private fun disconnect(rebind: Boolean) {
        host = null
        streams.values.forEach { stream ->
            synchronized(stream.lock) {
                stream.session?.close()
                stream.session = null
                stream.requestedFrom = null
                stream.refused = false
            }
        }
        connecting.set(!rebind)
        if (rebind) {
            runCatching { appContext?.unbindService(connection) }
            mainHandler.postDelayed({ if (streams.isNotEmpty()) ensureStarted() }, 2_000L)
        }
    }

    private fun requestStream(stream: Stream) {
        val service = host ?: return
        synchronized(stream.lock) {
            if (streams[stream.id] !== stream || stream.requestedFrom === service) return
            stream.requestedFrom = service
        }
        // requestStream runs on the IPC executor, serially with closes and reconnects.
        val message = Message.obtain(null, VcamProtocol.MSG_OPEN_SESSION).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putInt(VcamProtocol.KEY_STREAM_ID, stream.id)
                putInt(VcamProtocol.KEY_VERSION, VcamProtocol.VERSION)
                putString(VcamProtocol.KEY_TOKEN, readProperty(VcamProtocol.PROP_TOKEN))
                putString(VcamProtocol.KEY_TARGET_PACKAGE, appContext?.packageName)
            }
        }
        runCatching { service.send(message) }.onFailure { Log.w(TAG, "Handshake send failed", it) }
    }

    private fun onSessionOpened(data: Bundle?) {
        if (data == null) return
        val inputMemory = data.getParcelable(VcamProtocol.KEY_INPUT) as? SharedMemory
        val outputMemory = data.getParcelable(VcamProtocol.KEY_OUTPUT) as? SharedMemory
        if (inputMemory == null || outputMemory == null) {
            Log.e(TAG, "Handshake did not contain shared memory")
            inputMemory?.close()
            outputMemory?.close()
            return
        }
        val stream = streams[data.getInt(VcamProtocol.KEY_STREAM_ID)]
        val opened = if (stream == null) false else synchronized(stream.lock) {
            if (streams[stream.id] !== stream || stream.requestedFrom == null || stream.requestedFrom !== host) {
                false
            } else {
                val mapped = runCatching {
                    val input = inputMemory.mapReadWrite().order(ByteOrder.LITTLE_ENDIAN)
                    try {
                        val output = outputMemory.mapReadOnly().order(ByteOrder.LITTLE_ENDIAN)
                        Session(inputMemory, outputMemory, input, output)
                    } catch (error: Exception) {
                        SharedMemory.unmap(input)
                        throw error
                    }
                }.onFailure { Log.e(TAG, "Cannot map shared memory", it) }.getOrNull()
                if (mapped != null) {
                    stream.session?.close()
                    stream.session = mapped
                }
                mapped != null
            }
        }
        if (!opened) {
            inputMemory.close()
            outputMemory.close()
        } else Log.i(TAG, "Camera stream ${stream?.id} ready")
        synchronized(activity) { activity.notifyAll() }
    }

    private fun onSessionFailed(data: Bundle?) {
        val error = data?.getString(VcamProtocol.KEY_ERROR) ?: "unknown"
        Log.w(TAG, "Host refused session: $error")
        streams[data?.getInt(VcamProtocol.KEY_STREAM_ID) ?: 0]?.refused = true
        synchronized(activity) { activity.notifyAll() }
    }

    fun close(stream: Stream) {
        if (!streams.remove(stream.id, stream)) return
        synchronized(stream.lock) {
            stream.session?.close()
            stream.session = null
        }
        ipcExecutor.execute {
            val service = stream.requestedFrom ?: return@execute
            val message = Message.obtain(null, VcamProtocol.MSG_CLOSE_SESSION).apply {
                replyTo = replyMessenger
                data = Bundle().apply { putInt(VcamProtocol.KEY_STREAM_ID, stream.id) }
            }
            runCatching { service.send(message) }
        }
    }

    // ------------------------------------------------------------- frames in

    fun isEnabled(): Boolean {
        val now = System.currentTimeMillis()
        if (now - enabledReadAt > 2_000L) {
            enabledReadAt = now
            enabledCache = readProperty(VcamProtocol.PROP_ENABLED) == "1"
        }
        return enabledCache
    }

    /** Wait only while preparing a camera, never on a frame callback. */
    fun openStream(timeoutMs: Long): Stream? {
        if (!isEnabled()) return null
        val stream = Stream(nextStreamId.incrementAndGet())
        streams[stream.id] = stream
        ensureStarted()
        ipcExecutor.execute { requestStream(stream) }
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        try {
            synchronized(activity) {
                while (!stream.refused) {
                    if (synchronized(stream.lock) { stream.session != null }) return stream
                    val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                    if (remaining <= 0) break
                    activity.wait(remaining)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (!stream.refused) Log.w(TAG, "Camera stream ${stream.id} handshake timed out for ${appContext?.packageName}")
        close(stream)
        return null
    }

    private fun readProperty(name: String): String = runCatching {
        val process = ProcessBuilder("getprop", name).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().use { it.readText() }.trim()
        process.waitFor(200, TimeUnit.MILLISECONDS)
        text
    }.getOrDefault("")

    /**
     * Copies a YUV_420_888 camera frame into the input region. Called from the
     * camera's ImageReader listener, so it must not allocate needlessly.
     */
    fun submitImage(stream: Stream, image: Image, rotation: Int, front: Boolean) {
        try {
            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return
            if (width > VcamProtocol.MAX_INPUT_WIDTH || height > VcamProtocol.MAX_INPUT_HEIGHT) {
                // We always create the tracking reader at 640x480; anything else
                // is an app-provided reader and should not be forwarded.
                return
            }
            val planes = image.planes
            if (planes.size < 3) return
            val yPlane = planes[0]
            val uPlane = planes[1]
            val vPlane = planes[2]
            val yBuffer = yPlane.buffer
            val uBuffer = uPlane.buffer
            val vBuffer = vPlane.buffer
            val yRowStride = yPlane.rowStride
            val uRowStride = uPlane.rowStride
            val vRowStride = vPlane.rowStride
            val uvWidth = width / 2
            val uvHeight = height / 2
            val required = VcamProtocol.HEADER_BYTES + VcamProtocol.i420Size(width, height)
            synchronized(stream.lock) {
                val s = stream.session ?: return
                if (required > s.input.capacity()) return
                val dst = s.input
                dst.putInt(VcamProtocol.OFF_SEQUENCE, 0)
                val yOffset = VcamProtocol.HEADER_BYTES
                copyPlaneRows(yBuffer, yRowStride, yPlane.pixelStride, width, height, dst, yOffset, s.planeRow)
                val uOffset = yOffset + width * height
                copyPlaneRows(
                    uBuffer, uRowStride, uPlane.pixelStride, uvWidth, uvHeight,
                    dst, uOffset, s.planeRow,
                )
                val vOffset = uOffset + uvWidth * uvHeight
                copyPlaneRows(
                    vBuffer, vRowStride, vPlane.pixelStride, uvWidth, uvHeight,
                    dst, vOffset, s.planeRow,
                )
                dst.putInt(VcamProtocol.OFF_MAGIC, VcamProtocol.MAGIC_INPUT)
                dst.putInt(VcamProtocol.OFF_VERSION, VcamProtocol.VERSION)
                dst.putInt(VcamProtocol.OFF_WIDTH, width)
                dst.putInt(VcamProtocol.OFF_HEIGHT, height)
                dst.putInt(VcamProtocol.OFF_ROTATION, rotation)
                dst.putInt(
                    VcamProtocol.OFF_FLAGS,
                    (if (front) VcamProtocol.FLAG_FRONT_CAMERA else 0) or colorFlags(image),
                )
                dst.putInt(VcamProtocol.OFF_FORMAT, VcamProtocol.FORMAT_I420)
                dst.putLong(VcamProtocol.OFF_TIMESTAMP, image.timestamp)
                s.inputRotation = rotation
                s.inputSequence += 1
                dst.putInt(VcamProtocol.OFF_SEQUENCE, s.inputSequence)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "submitImage failed", t)
        } finally {
            runCatching { image.close() }
        }
    }

    private fun colorFlags(image: Image): Int {
        if (Build.VERSION.SDK_INT < 33) return 0
        val dataSpace = image.dataSpace
        val range = if (DataSpace.getRange(dataSpace) == DataSpace.RANGE_FULL) VcamProtocol.FLAG_YUV_FULL_RANGE else 0
        val standard = if (DataSpace.getStandard(dataSpace) == DataSpace.STANDARD_BT709) VcamProtocol.FLAG_YUV_BT709 else 0
        return range or standard
    }

    /** Packs supported Camera1 callback formats into the same I420 input region. */
    fun submitPreview(
        stream: Stream,
        data: ByteArray,
        preview: LegacyPreviewFrame,
        rotation: Int,
        front: Boolean,
    ) {
        if (data.size < preview.byteCount) return
        val scale = minOf(1f, VcamProtocol.MAX_INPUT_WIDTH.toFloat() / preview.width,
            VcamProtocol.MAX_INPUT_HEIGHT.toFloat() / preview.height)
        val width = (preview.width * scale).toInt().coerceAtLeast(2) and 1.inv()
        val height = (preview.height * scale).toInt().coerceAtLeast(2) and 1.inv()
        try {
            synchronized(stream.lock) {
                val s = stream.session ?: return
                val dst = s.input
                dst.putInt(VcamProtocol.OFF_SEQUENCE, 0)
                preview.copyI420(data, width, height, dst, VcamProtocol.HEADER_BYTES)
                dst.putInt(VcamProtocol.OFF_MAGIC, VcamProtocol.MAGIC_INPUT)
                dst.putInt(VcamProtocol.OFF_VERSION, VcamProtocol.VERSION)
                dst.putInt(VcamProtocol.OFF_WIDTH, width)
                dst.putInt(VcamProtocol.OFF_HEIGHT, height)
                dst.putInt(VcamProtocol.OFF_ROTATION, rotation)
                dst.putInt(VcamProtocol.OFF_FLAGS, if (front) VcamProtocol.FLAG_FRONT_CAMERA else 0)
                dst.putInt(VcamProtocol.OFF_FORMAT, VcamProtocol.FORMAT_I420)
                dst.putLong(VcamProtocol.OFF_TIMESTAMP, System.nanoTime())
                s.inputRotation = rotation
                s.inputSequence += 1
                dst.putInt(VcamProtocol.OFF_SEQUENCE, s.inputSequence)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "submitPreview failed", t)
        }
    }

    private fun copyPlaneRows(
        src: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        dst: ByteBuffer,
        dstOffset: Int,
        scratch: ByteArray,
    ) {
        val source = src.duplicate()
        val sourceStart = source.position()
        val sourceEnd = source.limit()
        if (pixelStride == 1) {
            for (row in 0 until height) {
                val rowStart = sourceStart + row * rowStride
                require(rowStart + width <= sourceEnd)
                source.limit(rowStart + width)
                source.position(rowStart)
                dst.position(dstOffset + row * width)
                dst.put(source)
            }
        } else {
            val rowBytes = (width - 1) * pixelStride + 1
            require(rowBytes <= scratch.size)
            for (row in 0 until height) {
                val rowStart = sourceStart + row * rowStride
                require(rowStart + rowBytes <= sourceEnd)
                source.position(rowStart)
                source.get(scratch, 0, rowBytes)
                for (col in 0 until width) {
                    scratch[col] = scratch[col * pixelStride]
                }
                dst.position(dstOffset + row * width)
                dst.put(scratch, 0, width)
            }
        }
    }

    // ------------------------------------------------------------ frames out

    /**
     * Copies the newest composed RGBA frame into [dst]. Returns null when no
     * new frame has been rendered since the previous call.
     */
    fun readLatestFrame(stream: Stream, dst: ByteBuffer): OutputFrame? {
        try {
            synchronized(stream.lock) {
                val s = stream.session ?: return null
                val out = s.output
                val sequence = out.getInt(VcamProtocol.OFF_SEQUENCE)
                if (sequence == 0 || sequence == s.lastOutputSequence) return null
                if (out.getInt(VcamProtocol.OFF_MAGIC) != VcamProtocol.MAGIC_OUTPUT) return null
                if (out.getInt(VcamProtocol.OFF_VERSION) != VcamProtocol.VERSION) return null
                if (out.getInt(VcamProtocol.OFF_ROTATION) != s.inputRotation) return null
                val width = out.getInt(VcamProtocol.OFF_WIDTH)
                val height = out.getInt(VcamProtocol.OFF_HEIGHT)
                if (width !in 2..VcamProtocol.MAX_OUTPUT_WIDTH) return null
                if (height !in 2..VcamProtocol.MAX_OUTPUT_HEIGHT) return null
                val bytes = width * height * 4
                if (VcamProtocol.HEADER_BYTES + bytes > out.capacity()) return null
                dst.clear()
                if (dst.capacity() < bytes) return null
                val source = out.duplicate()
                source.position(VcamProtocol.HEADER_BYTES)
                source.limit(VcamProtocol.HEADER_BYTES + bytes)
                dst.put(source)
                dst.flip()
                val timestamp = out.getLong(VcamProtocol.OFF_TIMESTAMP)
                // Seqlock: the host may have started the next frame while we
                // were copying; drop the torn frame.
                if (out.getInt(VcamProtocol.OFF_SEQUENCE) != sequence) return null
                s.lastOutputSequence = sequence
                return OutputFrame(
                    width = width,
                    height = height,
                    sequence = sequence,
                    timestampNanos = timestamp,
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "readLatestFrame failed", t)
            return null
        }
    }

    /** Encodes the latest composed frame as JPEG for photo capture. */
    fun encodeLatestJpeg(stream: Stream, quality: Int = 92): ByteArray? {
        return try {
            synchronized(stream.lock) {
                val s = stream.session ?: return null
                val out = s.output
                val sequence = out.getInt(VcamProtocol.OFF_SEQUENCE)
                if (sequence == 0 || out.getInt(VcamProtocol.OFF_ROTATION) != s.inputRotation) return null
                if (out.getInt(VcamProtocol.OFF_MAGIC) != VcamProtocol.MAGIC_OUTPUT) return null
                val width = out.getInt(VcamProtocol.OFF_WIDTH)
                val height = out.getInt(VcamProtocol.OFF_HEIGHT)
                if (width <= 0 || height <= 0) return null
                if (VcamProtocol.HEADER_BYTES + width * height * 4 > out.capacity()) return null
                val pixels = ByteBuffer.allocateDirect(width * height * 4)
                val source = out.duplicate()
                source.position(VcamProtocol.HEADER_BYTES)
                source.limit(VcamProtocol.HEADER_BYTES + width * height * 4)
                pixels.put(source)
                if (out.getInt(VcamProtocol.OFF_SEQUENCE) != sequence) return null
                pixels.flip()
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap.copyPixelsFromBuffer(pixels)
                val stream = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
                bitmap.recycle()
                stream.toByteArray()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "encodeLatestJpeg failed", t)
            null
        }
    }

    /** Used by Camera2 JPEG ImageReader injection. */
    fun injectJpegInto(stream: Stream, buffer: ByteBuffer): Boolean {
        val jpeg = encodeLatestJpeg(stream) ?: return false
        return try {
            if (buffer.capacity() < jpeg.size) return false
            buffer.clear()
            buffer.put(jpeg)
            buffer.flip()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "injectJpeg failed", t)
            false
        }
    }
}
