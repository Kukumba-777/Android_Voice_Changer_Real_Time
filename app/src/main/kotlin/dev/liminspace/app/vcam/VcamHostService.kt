package dev.liminspace.app.vcam

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SharedMemory
import dev.liminspace.domain.settings.SettingsRepository
import dev.liminspace.engine.avatar.vcam.VcamRenderSession
import dev.liminspace.engine.vcam.VcamHub
import dev.liminspace.engine.vcam.VcamProtocol
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import javax.inject.Inject

/**
 * Exported, token-guarded renderer service.
 *
 * The LSPosed hook lives in the target app's process and binds here once per
 * process. Frames never cross Binder: the service hands out two [SharedMemory]
 * regions and both sides map them.
 *
 * Security: the hook reads `liminspace.vcam.token` (published by the Studio
 * switch through root) and sends it in the handshake. Sessions require the
 * feature to be enabled and a non-empty matching token.
 */
@AndroidEntryPoint
class VcamHostService : Service() {

    @Inject lateinit var settings: SettingsRepository

    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "liminspace-vcam-service").apply { isDaemon = true }
    }
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        @Suppress("UNCHECKED_CAST")
        when (message.what) {
            VcamProtocol.MSG_OPEN_SESSION -> {
                val data = message.data
                val reply = message.replyTo
                val uid = message.sendingUid
                io.execute { openSession(data, reply, uid) }
            }
            VcamProtocol.MSG_CLOSE_SESSION -> {
                val binder = message.replyTo?.binder
                val id = message.data.getInt(VcamProtocol.KEY_STREAM_ID)
                val uid = message.sendingUid
                if (binder != null) io.execute {
                    val key = StreamKey(binder, id)
                    if (streams[key]?.uid == uid) closeStream(key)
                }
            }
            else -> Timber.w("Unknown vcam message ${message.what}")
        }
        true
    })

    private data class StreamKey(val binder: IBinder, val id: Int)
    private class Stream(val uid: Int, val death: IBinder.DeathRecipient) {
        var renderer: VcamRenderSession? = null
        var input: SharedMemory? = null
        var output: SharedMemory? = null
    }

    // Accessed only by the service executor. The binder identifies a process,
    // not a package: a package can use multiple camera processes.
    private val streams = mutableMapOf<StreamKey, Stream>()

    override fun onCreate() {
        super.onCreate()
        VcamHub.markListening()
        Timber.i("Vcam host service created")
    }

    override fun onBind(intent: Intent?): IBinder {
        Timber.i("Vcam binder requested action=%s", intent?.action)
        return messenger.binder
    }

    private fun openSession(data: Bundle?, reply: Messenger?, uid: Int) {
        if (reply == null) return
        val id = data?.getInt(VcamProtocol.KEY_STREAM_ID) ?: 0
        val key = StreamKey(reply.binder, id)
        var stream: Stream? = null
        try {
            if (data == null || id == 0 || data.getInt(VcamProtocol.KEY_VERSION) != VcamProtocol.VERSION) {
                reply.sendFailure(id, "camera module version changed; reopen the client process")
                return
            }
            val token = data.getString(VcamProtocol.KEY_TOKEN).orEmpty()
            val expected = readProperty(VcamProtocol.PROP_TOKEN)
            if (expected.isEmpty() || token != expected || readProperty(VcamProtocol.PROP_ENABLED) != "1") {
                reply.sendFailure(id, "virtual camera disabled or invalid token")
                return
            }
            val target = data.getString(VcamProtocol.KEY_TARGET_PACKAGE).orEmpty()
            if (target !in packageManager.getPackagesForUid(uid).orEmpty()) {
                reply.sendFailure(id, "camera client package does not match sender")
                return
            }
            val existing = streams[key]
            if (existing != null && existing.uid != uid) return
            if (existing == null && (streams.size >= 12 || streams.values.count { it.uid == uid } >= 4)) {
                reply.sendFailure(id, "too many camera streams")
                return
            }
            closeStream(key)
            val death = IBinder.DeathRecipient {
                try { io.execute { closeStream(key) } } catch (_: RejectedExecutionException) { }
            }
            stream = Stream(uid, death).also { streams[key] = it }
            reply.binder.linkToDeath(death, 0)

            val input = SharedMemory.create("liminspace-vcam-in", VcamProtocol.INPUT_CAPACITY)
            stream.input = input
            val output = SharedMemory.create("liminspace-vcam-out", VcamProtocol.OUTPUT_CAPACITY)
            stream.output = output
            val renderSession = VcamRenderSession(
                context = applicationContext,
                inputMemory = input,
                outputMemory = output,
                settingsProvider = { settings.snapshot() },
                targetPackage = target.ifBlank { "unknown" },
                streamId = id,
            )
            stream.renderer = renderSession
            renderSession.start()

            val response = Bundle().apply {
                putInt(VcamProtocol.KEY_STREAM_ID, id)
                putParcelable(VcamProtocol.KEY_INPUT, input)
                putParcelable(VcamProtocol.KEY_OUTPUT, output)
            }
            reply.send(Message.obtain(null, VcamProtocol.MSG_SESSION_OPENED).apply {
                setData(response)
            })
            Timber.i("Vcam session opened for %s: stream=%d, total=%d", target, id, streams.size)
        } catch (t: Throwable) {
            Timber.e(t, "Vcam handshake failed")
            if (stream != null) closeStream(key)
            reply.sendFailure(id, "handshake failed")
        }
    }

    private fun closeStream(key: StreamKey) {
        val stream = streams.remove(key) ?: return
        runCatching { key.binder.unlinkToDeath(stream.death, 0) }
        // VcamRenderSession.stop() waits until its worker has unmapped both
        // regions. Only then is it safe to close the SharedMemory descriptors.
        val stopped = stream.renderer?.stop() ?: true
        if (stopped) {
            stream.input?.close()
            stream.output?.close()
        } else {
            // Never close a mapped region while the native tracker may still
            // be using it. The worker will release it when it unwinds.
            Timber.e("Vcam stream did not stop in time; keeping shared memory alive")
        }
        if (streams.isEmpty()) VcamHub.markListening()
    }

    private fun Messenger.sendFailure(id: Int, message: String) {
        val response = Bundle().apply {
            putInt(VcamProtocol.KEY_STREAM_ID, id)
            putString(VcamProtocol.KEY_ERROR, message)
        }
        runCatching {
            send(Message.obtain(null, VcamProtocol.MSG_SESSION_FAILED).apply { data = response })
        }
    }

    private fun readProperty(name: String): String = runCatching {
        val process = ProcessBuilder("getprop", name).redirectErrorStream(true).start()
        val value = process.inputStream.bufferedReader().use { it.readText() }.trim()
        process.waitFor()
        value
    }.getOrDefault("")

    override fun onDestroy() {
        io.execute {
            streams.keys.toList().forEach(::closeStream)
            VcamHub.markIdle()
        }
        io.shutdown()
        Timber.i("Vcam host service destroyed")
        super.onDestroy()
    }
}
