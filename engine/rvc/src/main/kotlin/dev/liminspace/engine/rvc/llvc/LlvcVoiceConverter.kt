package dev.liminspace.engine.rvc.llvc

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import kotlin.math.roundToInt

internal class LlvcVoiceConverter @Inject constructor(private val dispatchers: DispatcherProvider) : VoiceConverter {
    private var model: LlvcModel? = null
    private var stream: Stream? = null

    override suspend fun prepare(shared: SharedModels, voice: VoiceModel, live: Boolean): LiminSpaceResult<PreparedVoice> =
        withContext(dispatchers.default) {
            release()
            try {
                val file = File(voice.netGPath)
                require(file.length() in 1..MAX_MODEL_BYTES) { "Missing or excessive LLVC model" }
                val env = OrtEnvironment.getEnvironment()
                val session = OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 2))
                    options.addConfigEntry("session.intra_op.allow_spinning", "0")
                    // This format is a single ONNX file, with no external tensor data.
                    env.createSession(file.readBytes(), options)
                }
                val prepared = try {
                    LlvcModel(env, session)
                } catch (e: Exception) {
                    session.close()
                    throw e
                }
                model = prepared
                if (prepared.rate != shared.llvcSampleRate) {
                    release()
                    val detail = "Selected LLVC rate: ${shared.llvcSampleRate} Hz; model: ${prepared.rate} Hz"
                    return@withContext LiminSpaceResult.Failure(LiminSpaceError.Io(detail, userMessage = UserMessage(
                        R.string.llvc_rate_mismatch, listOf((prepared.rate / 1000).toString()),
                    )))
                }
                currentCoroutineContext().ensureActive()
                Timber.tag(TAG).i("Prepared backend=CPU live=%s block=%.1fms rate=%d", live, prepared.block * 1000f / prepared.rate, prepared.rate)
                LiminSpaceResult.Success(PreparedVoice(prepared.rate, 0, true))
            } catch (e: Exception) {
                release()
                if (e is CancellationException) throw e
                failure(e)
            }
        }

    override suspend fun convert(
        inputPcm: ShortArray,
        inputSampleRate: Int,
        outputSampleRate: Int,
        params: ConversionParams,
    ): LiminSpaceResult<ShortArray> = withContext(dispatchers.default) {
        try {
            val prepared = checkNotNull(model) { "LLVC is not prepared" }
            require(inputPcm.isNotEmpty() && inputSampleRate > 0 && outputSampleRate > 0) { "Invalid recording or sample rate" }
            streamReset()
            val session = Stream(prepared, inputSampleRate, outputSampleRate)
            val count = (inputPcm.size * outputSampleRate.toLong() / inputSampleRate).toInt()
            val output = ShortArray(count)
            var written = 0
            val slice = (inputSampleRate / 50).coerceAtLeast(1)
            fun append(audio: ShortArray) {
                val length = minOf(audio.size, count - written)
                audio.copyInto(output, written, 0, length)
                written += length
            }
            for (start in inputPcm.indices step slice) {
                currentCoroutineContext().ensureActive()
                append(session.feed(inputPcm.copyOfRange(start, minOf(start + slice, inputPcm.size))))
            }
            // Flush lookahead, the partial block and the resampler's final interpolation sample.
            val padding = (prepared.block * 2 + prepared.right + 2) * inputSampleRate.toLong() / prepared.rate + 2
            append(session.feed(ShortArray(padding.toInt())))
            check(written == count) { "Incomplete LLVC recording output" }
            LiminSpaceResult.Success(output)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure(e)
        } finally {
            streamReset()
        }
    }

    override fun streamReset() {
        model?.reset()
        stream = null
    }

    override fun streamFeed(inPcm16: ShortArray, inRate: Int, outRate: Int, params: ConversionParams): ShortArray {
        val prepared = checkNotNull(model) { "LLVC is not prepared" }
        val active = stream?.takeIf { it.inputRate == inRate && it.outputRate == outRate } ?: run {
            streamReset()
            Stream(prepared, inRate, outRate).also { stream = it }
        }
        return active.feed(inPcm16)
    }

    override suspend fun release() {
        stream = null
        val prepared = model
        model = null
        prepared?.close()
    }

    private fun failure(e: Exception): LiminSpaceResult.Failure {
        Timber.tag(TAG).w(e, "LLVC failed")
        val detail = (e.message ?: e.javaClass.simpleName).take(300)
        return LiminSpaceResult.Failure(LiminSpaceError.Io(detail, e, UserMessage(R.string.llvc_model_error, listOf(detail))))
    }

    private class Stream(model: LlvcModel, val inputRate: Int, val outputRate: Int) {
        private val step = model::run
        private val toModel = LlvcResampler(inputRate, model.rate)
        private val fromModel = LlvcResampler(model.rate, outputRate)
        private val window = LlvcWindow(model.block, model.left, model.right)

        fun feed(input: ShortArray): ShortArray {
            val pcm = toModel.feed(FloatArray(input.size) { input[it] / 32768f })
            val output = fromModel.feed(window.feed(pcm, step))
            return ShortArray(output.size) { (output[it] * 32768f).roundToInt().coerceIn(-32768, 32767).toShort() }
        }
    }

    private companion object {
        const val TAG = "liminspace-llvc"
        const val MAX_MODEL_BYTES = 64L * 1024 * 1024
    }
}
