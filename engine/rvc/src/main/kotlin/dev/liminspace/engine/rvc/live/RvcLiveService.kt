package dev.liminspace.engine.rvc.live

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.system.Os
import dagger.hilt.android.AndroidEntryPoint
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.common.result.userText
import dev.liminspace.core.root.RootAccess
import dev.liminspace.domain.converter.ConversionEngine
import dev.liminspace.domain.converter.ConversionParams
import dev.liminspace.domain.converter.LiveConversionStatus
import dev.liminspace.domain.converter.PreparedVoice
import dev.liminspace.domain.converter.VoiceConverter
import dev.liminspace.domain.converter.VoiceConverterFactory
import dev.liminspace.engine.rvc.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class RvcLiveService : Service() {
    @Inject internal lateinit var controller: RvcSystemController
    @Inject lateinit var converters: VoiceConverterFactory
    @Inject lateinit var root: RootAccess
    @Inject lateinit var dispatchers: DispatcherProvider
    private val scope = CoroutineScope(Job() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private var session: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val request = controller.request
        if (request == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (session != null) return START_NOT_STICKY
        try {
            startForeground(NOTIFICATION_ID, notification())
        } catch (e: RuntimeException) {
            Timber.w(e, "Could not start RVC foreground service")
            controller.finished(getString(R.string.rvc_live_start_failed))
            stopSelf()
            return START_NOT_STICKY
        }
        session = scope.launch {
            val converter = converters.create(request.engine)
            var error: String? = null
            try {
                runSession(request, converter)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "System voice conversion stopped (%s)", request.engine)
                error = e.message ?: getString(R.string.rvc_live_start_failed)
            } catch (e: LinkageError) {
                Timber.w(e, "Voice runtime or capture bridge unavailable")
                error = getString(R.string.rvc_live_start_failed)
            } finally {
                try {
                    withContext(NonCancellable + dispatchers.default) { converter.release() }
                } finally {
                    controller.finished(error)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runSession(request: RvcSystemController.Request, converter: VoiceConverter) = withContext(dispatchers.default) {
        val checkBackend = "claim=\$(getprop sys.audio.liminspace.afhook.active); " +
            "server=\$(getprop init.svc_debug_pid.audioserver); " +
            "[ -n \"\$claim\" ] && [ \"\$claim\" = \"\$server\" ] && [ \"\$claim\" -gt 2 ]"
        check(root.exec(checkBackend) is LiminSpaceResult.Success) { getString(R.string.rvc_live_backend_missing) }
        val prepared = when (val result = converter.prepare(request.shared, request.voice, live = true)) {
            is LiminSpaceResult.Failure -> error(result.error.userText(this@RvcLiveService))
            is LiminSpaceResult.Success -> result.value
        }
        check(prepared.supportsLive) { getString(R.string.rvc_live_incompatible) }
        val (path, bytes) = LiveBridge.layout().split(':')
        val directory = path.substringBeforeLast('/')
        val staging = "$directory/.pending-v1"
        val appGroup = Os.getgid()
        // The root-owned directory protects the staging and publication paths from other apps.
        // audioserver runs as the audioserver UID but its group can be audio, not audioserver.
        // Own the file by that UID and grant group access to the app's private GID.
        try {
            withContext(NonCancellable) {
                val stagingCommand = "umask 077 && mkdir -p '$directory' && chmod 0711 '$directory' && " +
                    "chcon u:object_r:liminspace_rvc_file:s0 '$directory' && rm -f '$staging' && " +
                    "truncate -s $bytes '$staging' && chown audioserver:$appGroup '$staging' && chmod 0660 '$staging' && " +
                    "chcon u:object_r:liminspace_rvc_file:s0 '$staging'"
                transportCommand("prepare", stagingCommand)
            }
            val handle = LiveBridge.open()
            check(handle != 0L) { getString(R.string.rvc_live_transport_denied) }
            try {
                transportCommand("publish", "mv -f '$staging' '$path'")
                val deadline = SystemClock.elapsedRealtime() + ATTACH_TIMEOUT_MS
                while (!LiveBridge.attached(handle)) {
                    check(SystemClock.elapsedRealtime() < deadline) { getString(R.string.rvc_live_transport_timeout) }
                    delay(50)
                }
                Timber.tag("liminspace-rvc-live").i("AudioFlinger transport attached: engine=%s backend=%s", request.engine, prepared.backend)
                val timings = RvcLiveTimings()
                try {
                    processBlocks(handle, converter, request.params, timings, prepared, request.engine)
                } finally {
                    timings.log("session ended")
                }
            } finally {
                LiveBridge.close(handle)
            }
        } finally {
            withContext(NonCancellable) { root.exec("rm -f '$path' '$staging'") }
        }
    }

    private suspend fun transportCommand(step: String, command: String) {
        val result = root.exec(command)
        if (result is LiminSpaceResult.Failure) {
            Timber.w("RVC transport %s failed: %s", step, result.error.message)
            error(getString(R.string.rvc_live_transport_failed))
        }
    }

    private suspend fun processBlocks(
        handle: Long,
        converter: VoiceConverter,
        params: ConversionParams,
        timings: RvcLiveTimings,
        prepared: PreparedVoice,
        engine: ConversionEngine,
    ) {
        var epoch = 0
        var rate = 0
        var input = ShortArray(0)
        var initialOutput: ShortArray? = null
        var missedBudgets = 0
        var firstCaptureAt = 0L
        var firstPublishMs = -1L
        var published = false
        var epochBlocks = 0
        var epochInputFeeds = 0
        var epochOverBudget = 0
        var epochInputQueueMaxMs = 0
        var epochOutputQueueMinMs = Int.MAX_VALUE
        var epochOutputQueueMaxMs = 0
        val waiting = LiveConversionStatus.WaitingForCapture(prepared.backend)
        val converting = LiveConversionStatus.Converting(prepared.backend)
        val initialOutputMs = prepared.initialLiveOutputMs
        controller.update(waiting)
        while (currentCoroutineContext().isActive) {
            val status = LiveBridge.status(handle)
            val nextEpoch = (status ushr 32).toInt()
            val nextRate = status.toInt()
            if (epoch != nextEpoch || rate != nextRate) {
                if (rate != 0) {
                    val depth = LiveBridge.queueDepth(handle)
                    val inputQueueMs = (depth ushr 32).toInt() * 1000 / rate
                    val outputQueueMs = depth.toInt() * 1000 / rate
                    Timber.tag("liminspace-rvc-live").i(
                        "Capture epoch summary: epoch=%d reason=%s duration=%dms blocks=%d over_budget=%d first_publish=%dms " +
                            "input_feeds=%d input_queue_max=%dms output_queue_min/max=%s final_in/out=%d/%dms",
                        epoch, when {
                            nextRate == 0 -> "capture_idle"
                            nextRate != rate -> "rate_change"
                            else -> "capture_epoch_changed_same_rate"
                        },
                        SystemClock.elapsedRealtime() - firstCaptureAt, epochBlocks, epochOverBudget,
                        firstPublishMs, epochInputFeeds, epochInputQueueMaxMs,
                        if (epochOutputQueueMinMs == Int.MAX_VALUE) "n/a" else "$epochOutputQueueMinMs/$epochOutputQueueMaxMs ms",
                        inputQueueMs, outputQueueMs,
                    )
                    Timber.tag("liminspace-rvc-live").i("Capture transition: epoch=%d->%d rate=%d->%d queued_in/out=%d/%d samples",
                        epoch, nextEpoch, rate, nextRate, depth ushr 32, depth.toInt())
                }
                if (epoch != nextEpoch) LiveBridge.reset(handle)
                converter.streamReset()
                epoch = nextEpoch
                rate = nextRate
                if (rate == 0) missedBudgets = 0
                Timber.tag("liminspace-rvc-live").i("Capture epoch=%d rate=%d", epoch, rate)
                input = ShortArray(rate * INPUT_SLICE_MS / 1000)
                initialOutput = if (initialOutputMs > 0) ShortArray(0) else null
                firstCaptureAt = SystemClock.elapsedRealtime()
                firstPublishMs = -1
                published = false
                epochBlocks = 0
                epochInputFeeds = 0
                epochOverBudget = 0
                epochInputQueueMaxMs = 0
                epochOutputQueueMinMs = Int.MAX_VALUE
                epochOutputQueueMaxMs = 0
                controller.update(waiting)
            }
            if (input.isEmpty() || LiveBridge.read(handle, input, epoch) == 0) {
                delay(POLL_MS)
                continue
            }
            val inputDepth = LiveBridge.queueDepth(handle)
            timings.queues(inputDepth, rate, published)
            epochInputQueueMaxMs = maxOf(epochInputQueueMaxMs, (inputDepth ushr 32).toInt() * 1000 / rate)
            val start = SystemClock.elapsedRealtime()
            epochInputFeeds++
            val output = converter.streamFeed(input, rate, rate, params)
            currentCoroutineContext().ensureActive()
            if (output.isEmpty()) continue
            val outputDepth = LiveBridge.queueDepth(handle)
            timings.queues(outputDepth, rate, published)
            val outputQueueMs = outputDepth.toInt() * 1000 / rate
            if (published) {
                epochOutputQueueMinMs = minOf(epochOutputQueueMinMs, outputQueueMs)
                epochOutputQueueMaxMs = maxOf(epochOutputQueueMaxMs, outputQueueMs)
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            // A feed may produce multiple blocks; compare against the duration it actually returned.
            val overBudget = elapsed * rate > output.size * 1000L
            timings.add(elapsed, overBudget)
            epochBlocks++
            if (overBudget) epochOverBudget++
            if (overBudget) missedBudgets++ else missedBudgets = (missedBudgets - 1).coerceAtLeast(0)
            if (missedBudgets == MAX_MISSED_BUDGETS) {
                Timber.tag("liminspace-rvc-live").w("Processing watchdog: last block=%dms epoch=%d", elapsed, epoch)
            }
            check(missedBudgets < MAX_MISSED_BUDGETS) { getString(R.string.rvc_live_too_slow) }
            val publish = initialOutput?.let { it + output } ?: output
            if (initialOutput != null && publish.size < rate * initialOutputMs / 1000) {
                initialOutput = publish
                continue
            }
            initialOutput = null
            // An early (often quiet) first block is not a good measure of steady speech speed.
            // Set a bounded startup reserve relative to capture start, once per epoch.
            val leadInSamples = if (published || engine != ConversionEngine.RVC) 0 else {
                val sinceCaptureMs = SystemClock.elapsedRealtime() - firstCaptureAt
                val reserveMs = (RVC_STARTUP_TARGET_MS - sinceCaptureMs)
                    .coerceIn(RVC_MIN_RESERVE_MS, RVC_MAX_RESERVE_MS)
                (rate * reserveMs / 1000).toInt()
            }
            val queued = if (leadInSamples == 0) publish else
                publish.copyInto(ShortArray(leadInSamples + publish.size), destinationOffset = leadInSamples)
            if (LiveBridge.write(handle, queued, epoch)) {
                if (!published) {
                    firstPublishMs = SystemClock.elapsedRealtime() - firstCaptureAt
                    Timber.tag("liminspace-rvc-live").i("First publish: epoch=%d time_since_epoch_seen=%dms audio=%dms output_reserve=%dms",
                        epoch, firstPublishMs, publish.size * 1000 / rate, leadInSamples * 1000 / rate)
                    published = true
                }
                controller.update(converting)
            } else {
                // A new epoch invalidates this block. A full queue within the same epoch
                // must not silently drop a block and shift the stream's timeline.
                check((LiveBridge.status(handle) ushr 32).toInt() != epoch) {
                    Timber.tag("liminspace-rvc-live").w("Output queue rejected a block in epoch=%d", epoch)
                    getString(R.string.rvc_live_too_slow)
                }
            }
        }
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.rvc_live_title), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, RvcLiveService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.rvc_live_title))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.rvc_live_stop), stop).build())
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        if (session == null && controller.request != null) controller.finished(null)
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "rvc-live"
        const val STOP = "dev.liminspace.rvc.STOP"
        const val NOTIFICATION_ID = 0x525643
        const val INPUT_SLICE_MS = 20
        const val RVC_STARTUP_TARGET_MS = 420L
        const val RVC_MIN_RESERVE_MS = 60L
        const val RVC_MAX_RESERVE_MS = 240L
        const val POLL_MS = 4L
        const val MAX_MISSED_BUDGETS = 5
        const val ATTACH_TIMEOUT_MS = 2000L
    }
}
