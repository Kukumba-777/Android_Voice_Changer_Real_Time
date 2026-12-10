package dev.liminspace.engine.rvc.meanvc2

import android.content.Context
import ai.onnxruntime.OrtSession
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.common.result.UserMessage
import dev.liminspace.domain.converter.ConversionParams
import dev.liminspace.domain.converter.PreparedVoice
import dev.liminspace.domain.converter.SharedModels
import dev.liminspace.domain.converter.VoiceConverter
import dev.liminspace.domain.converter.VoiceModel
import dev.liminspace.engine.rvc.R
import dev.liminspace.engine.rvc.llvc.LlvcResampler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.nio.file.Files
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.roundToInt

internal class MeanVc2VoiceConverter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dispatchers: DispatcherProvider,
) : VoiceConverter {
    private var directory: File? = null
    private val sessions = linkedMapOf<String, OrtSession>()
    private lateinit var ort: MeanVc2Ort
    private var timbre: MeanVc2Timbre? = null
    private var stream: PcmStream? = null
    private var streamParams: ConversionParams? = null

    override suspend fun prepare(shared: SharedModels, voice: VoiceModel, live: Boolean) = withContext(dispatchers.default) {
        release()
        try {
            val workspace = Files.createTempDirectory(context.cacheDir.toPath(), "meanvc2-").toFile()
            directory = workspace
            val target = MeanVc2Package.unpack(File(voice.netGPath), workspace)
            ort = MeanVc2Ort()
            for (name in MeanVc2Package.graphs.keys) {
                currentCoroutineContext().ensureActive()
                sessions[name] = ort.open(File(workspace, name))
            }
            // Check that every graph runs before acquiring the live microphone transport.
            val warmup = MeanVc2Stream(ort, sessions, target)
            repeat(3) { warmup.process(FloatArray(MeanVc2Stream.BLOCK_SAMPLES)) }
            currentCoroutineContext().ensureActive()
            timbre = target
            Timber.tag(TAG).i("Prepared MeanVC2 backend=CPU live=%s inputBlock=160ms rate=16000", live)
            // A 160 ms input stride produces alternating 120/240 ms bursts. Build
            // a larger startup reserve than the capture transport's 160 ms minimum.
            LiminSpaceResult.Success(PreparedVoice(MeanVc2Stream.RATE, 0, true, initialLiveOutputMs = 320))
        } catch (e: Exception) {
            release()
            if (e is CancellationException) throw e
            failure(e)
        } catch (e: LinkageError) {
            release()
            throw e
        }
    }

    override suspend fun convert(
        inputPcm: ShortArray,
        inputSampleRate: Int,
        outputSampleRate: Int,
        params: ConversionParams,
    ): LiminSpaceResult<ShortArray> = withContext(dispatchers.default) {
        try {
            require(inputPcm.isNotEmpty() && inputSampleRate > 0 && outputSampleRate > 0)
            newStream(inputSampleRate, outputSampleRate, params).use { session ->
                val frames = inputPcm.size * outputSampleRate.toLong() / inputSampleRate
                require(frames in 1..Int.MAX_VALUE)
                val output = ShortArray(frames.toInt())
                var written = 0
                fun append(audio: ShortArray) {
                    val count = minOf(audio.size, output.size - written)
                    audio.copyInto(output, written, 0, count)
                    written += count
                }
                val slice = (inputSampleRate / 50).coerceAtLeast(1)
                for (start in inputPcm.indices step slice) {
                    currentCoroutineContext().ensureActive()
                    append(session.feed(inputPcm.copyOfRange(start, minOf(start + slice, inputPcm.size))))
                }
                // Drain model look-ahead and the vocoder tail, then release any buffered pitch output.
                val padding = ShortArray(inputSampleRate * 160 / 1000)
                repeat(4) {
                    currentCoroutineContext().ensureActive()
                    if (written < output.size) append(session.feed(padding))
                }
                if (written < output.size) append(session.finish())
                check(written == output.size) { "Incomplete MeanVC2 recording output" }
                LiminSpaceResult.Success(output)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            failure(e)
        }
    }

    override fun streamFeed(inPcm16: ShortArray, inRate: Int, outRate: Int, params: ConversionParams): ShortArray {
        val active = stream?.takeIf { it.inputRate == inRate && it.outputRate == outRate && streamParams == params }
            ?: run {
                streamReset()
                newStream(inRate, outRate, params).also { stream = it; streamParams = params }
            }
        return active.feed(inPcm16)
    }

    override fun streamReset() {
        stream?.close()
        stream = null
        streamParams = null
    }

    override suspend fun release() {
        streamReset()
        timbre = null
        try {
            sessions.values.forEach { runCatching { it.close() }.onFailure { Timber.tag(TAG).w(it) } }
        } finally {
            sessions.clear()
            directory?.deleteRecursively()
            directory = null
        }
    }

    private fun newStream(from: Int, to: Int, params: ConversionParams) = PcmStream(
        from, to, MeanVc2Stream(ort, sessions, checkNotNull(timbre), steps = params.meanVc2Steps),
        params.transposeSemitones.coerceIn(-12, 12),
    )

    private fun failure(e: Exception): LiminSpaceResult.Failure {
        Timber.tag(TAG).w(e, "MeanVC2 failed")
        val detail = (e.message ?: e.javaClass.simpleName).take(300)
        return LiminSpaceResult.Failure(LiminSpaceError.Io(detail, e, UserMessage(R.string.meanvc2_model_error, listOf(detail))))
    }

    internal class PcmStream(
        val inputRate: Int,
        val outputRate: Int,
        private val model: MeanVc2Stream,
        semitones: Int = 0,
    ) : AutoCloseable {
        private val toModel = LlvcResampler(inputRate, MeanVc2Stream.RATE)
        private val fromModel = LlvcResampler(MeanVc2Stream.RATE, outputRate)
        private val block = FloatArray(MeanVc2Stream.BLOCK_SAMPLES)
        private val pitch = if (semitones != 0) MeanVc2Pitch(semitones) else null
        private var filled = 0

        fun feed(input: ShortArray): ShortArray {
            val pcm = toModel.feed(FloatArray(input.size) { input[it] / 32768f })
            var consumed = 0
            var output = FloatArray(0)
            while (consumed < pcm.size) {
                val count = minOf(block.size - filled, pcm.size - consumed)
                pcm.copyInto(block, filled, consumed, consumed + count)
                consumed += count
                filled += count
                if (filled == block.size) {
                    output += model.process(block)
                    filled = 0
                }
            }
            return toPcm(pitch?.feed(output) ?: output)
        }

        fun finish(): ShortArray = toPcm(pitch?.feed(FloatArray(0), end = true) ?: FloatArray(0))

        override fun close() { pitch?.close() }

        private fun toPcm(output: FloatArray): ShortArray {
            val resampled = fromModel.feed(output)
            return ShortArray(resampled.size) { index ->
                val sample = resampled[index]
                val amplitude = abs(sample)
                // Vocos can overshoot full scale. Compress peaks smoothly before PCM16 quantization.
                val limited = if (amplitude <= 0.9f) sample else {
                    val excess = amplitude - 0.9f
                    val peak = 0.9f + 0.1f * (excess / (0.1f + excess))
                    if (sample < 0f) -peak else peak
                }
                (limited * 32767f).roundToInt().toShort()
            }
        }
    }

    private companion object { const val TAG = "liminspace-meanvc2" }
}
