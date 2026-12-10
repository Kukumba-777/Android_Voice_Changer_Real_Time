package dev.liminspace.engine.rvc

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.R
import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.common.result.UserMessage
import dev.liminspace.domain.converter.ConversionParams
import dev.liminspace.domain.converter.PreparedVoice
import dev.liminspace.domain.converter.SharedModels
import dev.liminspace.domain.converter.VoiceConverter
import dev.liminspace.domain.converter.VoiceInferenceBackend
import dev.liminspace.domain.converter.VoiceModel
import dev.liminspace.domain.converter.VoiceModelFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer
import java.util.Random
import javax.inject.Inject
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt

internal fun rvcWorkerCount(availableProcessors: Int, requested: Int): Int =
    availableProcessors.coerceAtLeast(1).coerceAtMost(requested.coerceAtLeast(1))

/** ContentVec, YIN pitch tracking and the RVC ONNX generator. */
class RvcVoiceConverter internal constructor(
    private val dispatchers: DispatcherProvider,
    private val app: Context,
    private val liveCpuThreads: Int,
    private val spinMicros: Int,
    private val contentVecThreads: Int,
) : VoiceConverter {
    @Inject constructor(dispatchers: DispatcherProvider, @ApplicationContext app: Context) :
        this(dispatchers, app, 5, 1000, 4)

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private val lock = Any()

    private var contentVec: OrtSession? = null
    private var netG: OrtSession? = null
    private var decoder: OrtSession? = null
    private var voice: PreparedVoice? = null
    private var fixedFrames: Int? = null
    private val rng = Random()
    private data class ModelFile(val path: String, val bytes: Long, val modifiedAt: Long) {
        constructor(file: File) : this(file.path, file.length(), file.lastModified())
    }

    private var fingerprint: List<ModelFile>? = null
    private var preparedForLive = false
    // Each named buffer remains valid until the synchronous ORT call finishes under lock.
    private val inputBuffers = mutableMapOf<String, ByteBuffer>()

    override suspend fun prepare(shared: SharedModels, voice: VoiceModel, live: Boolean): LiminSpaceResult<PreparedVoice> =
        withContext(dispatchers.default) {
            val context = currentCoroutineContext()
            synchronized(lock) {
                val encoderPath = shared.contentVecPath ?: return@synchronized LiminSpaceResult.Failure(
                    LiminSpaceError.Unknown("RVC requires a ContentVec encoder"),
                )
                val files = listOf(encoderPath, voice.netGPath).map { ModelFile(File(it)) }
                this@RvcVoiceConverter.voice?.takeIf { files == fingerprint && preparedForLive == live }?.let {
                    return@synchronized LiminSpaceResult.Success(it)
                }
                releaseLocked()
                try {
                    val cv = makeContentVecSession(encoderPath, live).also { contentVec = it }
                    val model = File(voice.netGPath)
                    val info = if (VoiceModelFile.isPackage(model.name)) {
                        RvcModelPackage(model, app.cacheDir).use { bundle ->
                            val accelerated = if (live) prepareHtp(cv, bundle) else null
                            accelerated ?: prepareCpu(cv, bundle.extractCpu(), live)
                        }
                    } else {
                        prepareCpu(cv, model.absolutePath, live)
                    }
                    context.ensureActive()
                    this@RvcVoiceConverter.voice = info
                    fingerprint = files
                    preparedForLive = live
                    streamReset()
                    Timber.tag(TAG).i("Prepared backend=%s live=%s frames=%s rate=%d threads(generator/contentvec)=%d/%d",
                        info.backend, live, fixedFrames, info.sampleRate, threads(live), currentContentVecWorkerCount())
                    LiminSpaceResult.Success(info)
                } catch (e: Exception) {
                    releaseLocked()
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Model preparation failed")
                    val detail = (e.message ?: e.javaClass.simpleName).take(MAX_ERROR_LENGTH)
                    LiminSpaceResult.Failure(LiminSpaceError.Io(detail, e, UserMessage(R.string.error_rvc_model, listOf(detail))))
                }
            }
        }

    private fun prepareCpu(cv: OrtSession, path: String, live: Boolean): PreparedVoice {
        val generator = makeSession(path, live).also { netG = it }
        return inspect(cv, generator)
    }

    private fun prepareHtp(cv: OrtSession, bundle: RvcModelPackage): PreparedVoice? {
        var prefix: OrtSession? = null
        var splitDecoder: OrtSession? = null
        val profile = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "rvc-profile-").toFile()
        try {
            val backend = RvcHtp.backend(app) ?: return null
            val (prefixPath, decoderPath) = bundle.extractHtp()
            prefix = makeSession(prefixPath, true)
            splitDecoder = OrtSession.SessionOptions().use { options ->
                // The CPU islands in this graph are small; keep them on the calling thread.
                options.setIntraOpNumThreads(1)
                RvcHtp.options(options, backend, File(profile, "decoder"))
                env.createSession(decoderPath, options)
            }
            RvcHtp.validateSplit(prefix, splitDecoder)
            val info = inspect(cv, prefix, splitDecoder)
            check(info.supportsLive) { "Unsupported HTP live window" }
            RvcHtp.verify(splitDecoder)
            netG = prefix
            decoder = splitDecoder
            return info.copy(backend = VoiceInferenceBackend.HEXAGON_INT8)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "HTP unavailable; using CPU generator")
            return null
        } catch (e: LinkageError) {
            Timber.tag(TAG).w(e, "HTP runtime unavailable; using CPU generator")
            return null
        } finally {
            if (decoder == null) {
                runCatching { splitDecoder?.close() }
                runCatching { prefix?.close() }
            }
            profile.deleteRecursively()
        }
    }

    private fun inspect(cv: OrtSession, ng: OrtSession, splitDecoder: OrtSession? = null): PreparedVoice {
        require(ng.inputNames == NET_G_INPUTS && (splitDecoder != null || ng.outputNames == setOf("audio"))) {
            "Expected a pitch-conditioned RVC generator with inputs ${NET_G_INPUTS.joinToString()} and output audio"
        }
        fun input(name: String, type: OnnxJavaType, vararg dimensions: Long): TensorInfo {
            val info = ng.inputInfo.getValue(name).info as? TensorInfo
            require(info != null && info.type == type && info.shape.size == dimensions.size &&
                dimensions.indices.all { dimensions[it] < 0 || info.shape[it] < 0 || dimensions[it] == info.shape[it] }
            ) { "Unexpected RVC input type or shape for $name" }
            return info
        }
        val phone = input("phone", OnnxJavaType.FLOAT, 1, -1, -1)
        val width = phone.shape[2].toInt()
        require(width == 256 || width == 768) { "Expected 256 (RVC v1) or 768 (RVC v2) content features" }
        input("phone_lengths", OnnxJavaType.INT64, 1)
        input("ds", OnnxJavaType.INT64, 1)
        val pitch = input("pitch", OnnxJavaType.INT64, 1, -1)
        val pitchf = input("pitchf", OnnxJavaType.FLOAT, 1, -1)
        val noise = input("rnd", OnnxJavaType.FLOAT, 1, NOISE_CHANNELS.toLong(), -1)
        val lengths = listOf(phone.shape[1], pitch.shape[1], pitchf.shape[1], noise.shape[2])
            .filter { it >= 0 }.distinct()
        require(lengths.size <= 1 && lengths.all { it in 1..MAX_GENERATOR_FRAMES.toLong() }) {
            "Inconsistent or excessive generator frame dimensions"
        }
        val declared = lengths.singleOrNull()?.toInt()
        val probeFrames = declared?.takeIf(::isLiveWindow) ?: liveFrames() + 2 * CONTEXT_FRAMES
        val features = runContentVec(cv, FloatArray(probeFrames * FEATURE_HOP), width)
        val expectedEncoderFrames = probeFrames / 2
        require(features.size in (expectedEncoderFrames - 1)..expectedEncoderFrames) {
            "Expected a 50 Hz ContentVec encoder; got ${features.size} feature frames for $probeFrames RVC frames"
        }
        fun probe(frames: Int): Int {
            val audio = runNetG(ng, Array(frames) { FloatArray(width) }, FloatArray(frames), LongArray(frames) { 1 }, width, splitDecoder)
            val samplesPerFrame = audio.size / frames
            require(audio.size % frames == 0 && samplesPerFrame * FRAME_RATE in MODEL_RATES && audio.all(Float::isFinite)) {
                "Unexpected generator output; expected finite 32/40/48 kHz PCM"
            }
            return samplesPerFrame * FRAME_RATE
        }
        if (declared != null) {
            fixedFrames = declared
            return PreparedVoice(probe(declared), width, isLiveWindow(declared))
        }
        // Some exports declare a dynamic axis but bake attention at the export length.
        val liveRate = runCatching { probe(probeFrames) }.getOrNull()
        if (liveRate != null) {
            val otherRate = runCatching { probe(LEGACY_EXPORT_FRAMES) }.getOrNull()
            fixedFrames = if (otherRate == liveRate) null else probeFrames
            return PreparedVoice(liveRate, width, true)
        }
        val batchRate = probe(LEGACY_EXPORT_FRAMES)
        fixedFrames = LEGACY_EXPORT_FRAMES
        return PreparedVoice(batchRate, width, false)
    }

    override suspend fun convert(
        inputPcm: ShortArray,
        inputSampleRate: Int,
        outputSampleRate: Int,
        params: ConversionParams,
    ): LiminSpaceResult<ShortArray> = withContext(dispatchers.default) {
        synchronized(lock) {
            val cv = contentVec
            val ng = netG
            val v = voice
            if (cv == null || ng == null || v == null) {
                return@synchronized LiminSpaceResult.Failure(
                    LiminSpaceError.Unknown("Converter is not prepared; call prepare() first"),
                )
            }
            if (inputPcm.isEmpty() || inputSampleRate <= 0 || outputSampleRate <= 0) {
                return@synchronized LiminSpaceResult.Failure(LiminSpaceError.Unknown("Invalid recording or sample rate"))
            }
            runCatching {
                val tStart = System.nanoTime()
                val durMs = (inputPcm.size * 1000L / inputSampleRate).coerceAtLeast(1)
                 val mono16k = RvcResampler(inputSampleRate, FEATURE_RATE, live = false).feed(toFloat(inputPcm))
                val tA = System.nanoTime()
                val feats = features(cv, mono16k, v.featureWidth, (mono16k.size / FEATURE_HOP).coerceAtLeast(1))
                val cvMs = (System.nanoTime() - tA) / 1_000_000
                val t = feats.size
                require(t > 0) { "Content features are empty" }

                val tB = System.nanoTime()
                 val f0 = FloatArray(t).also { RvcNative.estimateF0(mono16k, it) }
                val yinMs = (System.nanoTime() - tB) / 1_000_000
                if (params.transposeSemitones != 0) {
                    val shift = Math.pow(2.0, params.transposeSemitones / 12.0).toFloat()
                    for (i in f0.indices) f0[i] *= shift
                }
                val pitch = LongArray(t) { coarseF0(f0[it]) }

                val tC = System.nanoTime()
                val block = fixedFrames ?: LEGACY_EXPORT_FRAMES
                val audio = runNetGChunked(ng, feats, f0, pitch, v.featureWidth, block)
                val netgMs = (System.nanoTime() - tC) / 1_000_000
                 val rendered = RvcResampler(v.sampleRate, outputSampleRate, live = false).feed(audio)
                val pcm = toPcm16(normalizePeak(rendered))
                val totalMs = (System.nanoTime() - tStart) / 1_000_000
                val stride = block - minOf(NETG_OVERLAP, block / 4)
                val blocks = 1 + ((t - block).coerceAtLeast(0) + stride - 1) / stride
                Timber.tag(TAG).i(
                    "BENCH audio=%dms T=%d blocks=%d | contentvec=%dms yin=%dms netg=%dms (per-block~%dms) total=%dms | RTF=%.2fx",
                    durMs, t, blocks, cvMs, yinMs, netgMs, if (blocks > 0) netgMs / blocks else netgMs,
                    totalMs, totalMs.toFloat() / durMs,
                )
                pcm
            }.fold(
                onSuccess = { LiminSpaceResult.Success(it) },
                onFailure = { e ->
                    Timber.tag(TAG).e(e, "convert failed")
                    LiminSpaceResult.Failure(
                        LiminSpaceError.Io(
                            "Voice conversion failed: ${e.message}",
                            e,
                            UserMessage(R.string.error_converter_failed),
                        ),
                    )
                },
            )
        }
    }

    private var stream = RvcStreamWindow(liveFrames(), CONTEXT_FRAMES, FEATURE_HOP, gateQuietInput = true)
    private data class StreamRates(val input: Int, val model: Int, val output: Int) {
        val down = RvcResampler(input, FEATURE_RATE, live = true)
        val up = RvcResampler(model, output, live = true)
    }
    private var streamRates: StreamRates? = null
    private var stageTimings = RvcStageTimings()

    override fun streamReset() = synchronized(lock) {
        if (stream.quietBlocks + stream.inferredBlocks > 0) {
            Timber.tag(TAG).i("Live blocks: inferred=%d quiet=%d", stream.inferredBlocks, stream.quietBlocks)
        }
        stageTimings.logRemainder()
        stageTimings = RvcStageTimings()
        val context = fixedFrames?.takeIf(::isLiveWindow)?.let { (it - liveFrames()) / 2 } ?: CONTEXT_FRAMES
        stream = RvcStreamWindow(liveFrames(), context, FEATURE_HOP, gateQuietInput = true)
        streamRates = null
    }

    override fun streamFeed(inPcm16: ShortArray, inRate: Int, outRate: Int, params: ConversionParams): ShortArray {
        return synchronized(lock) {
            val cv = checkNotNull(contentVec)
            val ng = checkNotNull(netG)
            val v = checkNotNull(voice)
            check(v.supportsLive) { "This ONNX export does not support the live window" }
            require(inRate > 0 && outRate > 0)
            val rates = streamRates?.takeIf { it.input == inRate && it.output == outRate && it.model == v.sampleRate }
                ?: run {
                    if (streamRates != null) streamReset()
                    StreamRates(inRate, v.sampleRate, outRate).also { streamRates = it }
                }
            val input = rates.down.feed(toFloat(inPcm16))
            stream.process(input, v.sampleRate / FRAME_RATE, SEAM_FRAMES) { window, frames ->
                val start = System.nanoTime()
                val feats = features(cv, window, v.featureWidth, frames)
                val content = System.nanoTime()
                val f0 = FloatArray(frames).also { RvcNative.estimateF0(window, it) }
                if (params.transposeSemitones != 0) {
                    val shift = Math.pow(2.0, params.transposeSemitones / 12.0).toFloat()
                    for (i in f0.indices) f0[i] *= shift
                }
                val pitch = LongArray(frames) { coarseF0(f0[it]) }
                val pitchEnd = System.nanoTime()
                val audio = runNetG(ng, feats, f0, pitch, v.featureWidth, decoder) { prefixStart, prefixEnd, decoderStart, end ->
                    stageTimings.record(start, content, pitchEnd, prefixStart, prefixEnd, decoderStart, end)
                }
                check(audio.size == frames * (v.sampleRate / FRAME_RATE) && audio.all(Float::isFinite)) {
                    "Invalid live generator output"
                }
                audio
            }.let { toPcm16(normalizePeak(rates.up.feed(it))) }
        }
    }

    override suspend fun release() = withContext(dispatchers.io) { synchronized(lock) { releaseLocked() } }

    private fun releaseLocked() {
        runCatching { decoder?.close() }; decoder = null
        runCatching { contentVec?.close() }; contentVec = null
        runCatching { netG?.close() }; netG = null
        voice = null
        fixedFrames = null
        fingerprint = null
        inputBuffers.clear()
        streamReset()
    }

    private fun threads(live: Boolean) = Runtime.getRuntime().availableProcessors()
        .coerceAtMost(if (live) liveCpuThreads else 4)

    private fun makeContentVecSession(path: String, live: Boolean): OrtSession =
        makeSession(path, live, if (live) contentVecThreads else 4)

    private fun currentContentVecWorkerCount(): Int = rvcWorkerCount(
        Runtime.getRuntime().availableProcessors(), contentVecThreads,
    )

    private fun makeSession(path: String, live: Boolean, workerThreads: Int = threads(live)): OrtSession =
        OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(rvcWorkerCount(Runtime.getRuntime().availableProcessors(), workerThreads))
        options.addConfigEntry("session.intra_op.allow_spinning", if (live && spinMicros > 0) "1" else "0")
        // Keep response times short without leaving workers spinning indefinitely between blocks.
        if (live && spinMicros > 0) options.addConfigEntry("session.intra_op.spin_duration_us", spinMicros.toString())
        env.createSession(path, options)
    }

    // ───────────────────────── ORT calls ─────────────────────────

    /** ContentVec: 16 kHz mono waveform to [1, T, C] content features. */
    private fun runContentVec(s: OrtSession, audio16k: FloatArray, ch: Int): Array<FloatArray> {
        val inName = s.inputNames.singleOrNull() ?: error("Expected one waveform input in ContentVec")
        val info = s.inputInfo.getValue(inName).info as? TensorInfo
        require(info?.type == OnnxJavaType.FLOAT) { "Expected a float32 ContentVec waveform input" }
        val shape = when (info.shape.size) {
            3 -> longArrayOf(1, 1, audio16k.size.toLong())
            2 -> longArrayOf(1, audio16k.size.toLong())
            else -> error("Unsupported ContentVec input rank")
        }
        val samples = inputBuffer("waveform", audio16k.size * Float.SIZE_BYTES).asFloatBuffer()
        samples.put(audio16k).rewind()
        return OnnxTensor.createTensor(env, samples, shape).use { input ->
            s.run(mapOf(inName to input)).use { r ->
                val tensor = r.get(0) as? OnnxTensor ?: error("ContentVec output is not a tensor")
                val dims = tensor.info.shape
                require(tensor.info.type == OnnxJavaType.FLOAT && dims.size == 3 && dims[0] == 1L && dims[2] == ch.toLong()) {
                    "ContentVec output must be float32 [1, frames, $ch]; choose a matching encoder"
                }
                val data = tensor.floatBuffer
                Array(dims[1].toInt()) { FloatArray(ch).also(data::get) }
            }
        }
    }

    private fun runNetG(
        s: OrtSession,
        feats: Array<FloatArray>,
        pitchf: FloatArray,
        pitch: LongArray,
        ch: Int,
        splitDecoder: OrtSession? = null,
        timing: ((Long, Long, Long, Long) -> Unit)? = null,
    ): FloatArray {
        val t = feats.size
        val phone = inputBuffer("phone", t * ch * Float.SIZE_BYTES).asFloatBuffer()
        feats.forEach { phone.put(it) }
        phone.rewind()
        // The ONNX graph consumes scaled noise; upstream PyTorch infer() uses 0.66666.
        val rnd = inputBuffer("rnd", NOISE_CHANNELS * t * Float.SIZE_BYTES).asFloatBuffer()
        repeat(NOISE_CHANNELS * t) { rnd.put((rng.nextGaussian() * 0.66666).toFloat()) }
        rnd.rewind()

        val feeds = LinkedHashMap<String, OnnxTensor>()
        try {
            feeds["phone"] = OnnxTensor.createTensor(env, phone, longArrayOf(1, t.toLong(), ch.toLong()))
            feeds["phone_lengths"] = OnnxTensor.createTensor(env, directLong("phone_lengths", longArrayOf(t.toLong())), longArrayOf(1))
            feeds["pitch"] = OnnxTensor.createTensor(env, directLong("pitch", pitch), longArrayOf(1, t.toLong()))
            val pitchHz = inputBuffer("pitchf", pitchf.size * Float.SIZE_BYTES).asFloatBuffer()
            pitchHz.put(pitchf).rewind()
            feeds["pitchf"] = OnnxTensor.createTensor(env, pitchHz, longArrayOf(1, t.toLong()))
            feeds["ds"] = OnnxTensor.createTensor(env, directLong("ds", longArrayOf(0L)), longArrayOf(1))
            feeds["rnd"] = OnnxTensor.createTensor(env, rnd, longArrayOf(1, NOISE_CHANNELS.toLong(), t.toLong()))
            fun readAudio(r: OrtSession.Result): FloatArray {
                val tensor = r.get(0) as? OnnxTensor ?: error("Generator output is not a tensor")
                require(tensor.info.type == OnnxJavaType.FLOAT && tensor.info.shape.dropLast(1).all { it == 1L }) {
                    "Expected mono float32 audio"
                }
                val data = tensor.floatBuffer
                return FloatArray(data.remaining()).also(data::get)
            }
            val prefixStart = if (timing != null) System.nanoTime() else 0L
            return s.run(feeds).use { result ->
                val prefixEnd = if (timing != null) System.nanoTime() else 0L
                val decoderInputs = splitDecoder?.let { RvcHtp.decoderInputs(it, result) }
                val decoderStart = if (timing != null) System.nanoTime() else 0L
                val audio = if (splitDecoder == null) readAudio(result) else splitDecoder.run(decoderInputs!!).use(::readAudio)
                timing?.invoke(prefixStart, prefixEnd, decoderStart, System.nanoTime())
                audio
            }
        } finally {
            feeds.values.forEach { runCatching { it.close() } }
        }
    }

    /** Pads the final offline block and joins overlapping predictions of the same samples. */
    private fun runNetGChunked(
        s: OrtSession,
        feats: Array<FloatArray>,
        pitchf: FloatArray,
        pitch: LongArray,
        ch: Int,
        block: Int,
    ): FloatArray {
        val t = feats.size
        if (t <= block) {
            // The final block is padded for fixed-shape models and then trimmed.
            val fChunk = Array(block) { i -> if (i < t) feats[i] else FloatArray(ch) }
            val pfChunk = FloatArray(block) { i -> if (i < t) pitchf[i] else 0f }
            val pChunk = LongArray(block) { i -> if (i < t) pitch[i] else 1L }
            val outChunk = runNetG(s, fChunk, pfChunk, pChunk, ch)
            val keep = if (t == block) outChunk.size else (outChunk.size.toLong() * t / block).toInt()
            return if (keep < outChunk.size) outChunk.copyOf(keep) else outChunk
        }
        // Overlapping blocks + linear crossfade in the overlap region → no seam clicks.
        val overlap = minOf(NETG_OVERLAP, block / 4)
        val stride = block - overlap
        var out = FloatArray(0)
        var cursor = 0
        var sPerFrame = 0
        var start = 0
        var firstBlock = true
        while (start < t) {
            val n = minOf(block, t - start)
            val fChunk = Array(block) { i -> if (start + i < t) feats[start + i] else FloatArray(ch) }
            val pfChunk = FloatArray(block) { i -> if (start + i < t) pitchf[start + i] else 0f }
            val pChunk = LongArray(block) { i -> if (start + i < t) pitch[start + i] else 1L }
            val chunk = runNetG(s, fChunk, pfChunk, pChunk, ch)
            if (firstBlock) {
                sPerFrame = (chunk.size / block).coerceAtLeast(1)
                out = FloatArray((t + 2 * block) * sPerFrame)   // generous; trimmed at the end
            }
            val realSamples = if (n == block) chunk.size else (sPerFrame * n).coerceAtMost(chunk.size)
            if (firstBlock) {
                System.arraycopy(chunk, 0, out, 0, realSamples)
                cursor = realSamples
                firstBlock = false
            } else {
                val cf = minOf(overlap * sPerFrame, realSamples, cursor)
                for (i in 0 until cf) {
                    val w = (i + 1f) / (cf + 1f)
                    val idx = cursor - cf + i
                    out[idx] = out[idx] * (1f - w) + chunk[i] * w
                }
                val rest = realSamples - cf
                if (rest > 0) {
                    System.arraycopy(chunk, cf, out, cursor, rest)
                    cursor += rest
                }
            }
            if (start + n == t) break
            start += stride
        }
        return out.copyOf(cursor)
    }

    // ───────────────────────── DSP helpers ─────────────────────────

    private fun toFloat(pcm: ShortArray) = FloatArray(pcm.size) { pcm[it] / 32768f }

    private fun toPcm16(f: FloatArray) = ShortArray(f.size) {
        (f[it].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
    }

    /** Soft anti-clip: scale down only if the peak exceeds 0.99 (leaves quieter audio untouched). */
    private fun normalizePeak(x: FloatArray): FloatArray {
        var peak = 0f
        for (v in x) {
            val a = if (v < 0f) -v else v
            if (a > peak) peak = a
        }
        if (peak <= 0.99f) return x
        val g = 0.99f / peak
        return FloatArray(x.size) { x[it] * g }
    }

    private fun features(s: OrtSession, audio: FloatArray, width: Int, frames: Int): Array<FloatArray> {
        val encoded = runContentVec(s, if (audio.size < MIN_ENCODER_SAMPLES) audio.copyOf(MIN_ENCODER_SAMPLES) else audio, width)
        require(encoded.isNotEmpty()) { "Content encoder returned no frames" }
        // Upstream RVC uses nearest-neighbor 2× interpolation and trims to the pitch length.
        return Array(frames) { encoded[min(it / 2, encoded.lastIndex)] }
    }

    /** RVC f0 → coarse pitch bin (1..255) via the mel scale; unvoiced (f0≤0) → 1. */
    private fun coarseF0(f0: Float): Long {
        if (f0 <= 0f) return 1L
        val mel = 1127.0 * ln(1.0 + f0 / 700.0)
        val scaled = (mel - F0_MEL_MIN) * 254.0 / (F0_MEL_MAX - F0_MEL_MIN) + 1.0
        return scaled.roundToInt().coerceIn(1, 255).toLong()
    }

    private fun inputBuffer(name: String, bytes: Int): ByteBuffer {
        val buffer = inputBuffers[name]?.takeIf { it.capacity() >= bytes }
            ?: ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).also { inputBuffers[name] = it }
        buffer.clear()
        buffer.limit(bytes)
        return buffer
    }

    private fun directLong(name: String, a: LongArray): LongBuffer {
        val lb = inputBuffer(name, a.size * Long.SIZE_BYTES).asLongBuffer()
        lb.put(a); lb.rewind()
        return lb
    }

    private companion object {
        const val TAG = "liminspace-rvc"
        const val FEATURE_RATE = 16000
        const val FRAME_RATE = 100
        const val FEATURE_HOP = FEATURE_RATE / FRAME_RATE
        const val MIN_ENCODER_SAMPLES = 400
        const val NOISE_CHANNELS = 192
        const val MAX_GENERATOR_FRAMES = 400
        const val MAX_ERROR_LENGTH = 280
        const val F0_MIN = 50.0
        const val F0_MAX = 1100.0
        val F0_MEL_MIN = 1127.0 * ln(1.0 + F0_MIN / 700.0)
        val F0_MEL_MAX = 1127.0 * ln(1.0 + F0_MAX / 700.0)
        val NET_G_INPUTS = setOf("phone", "phone_lengths", "pitch", "pitchf", "ds", "rnd")
        val MODEL_RATES = setOf(32000, 40000, 48000)
        const val LEGACY_EXPORT_FRAMES = 200
        const val NETG_OVERLAP = 16
        const val CONTEXT_FRAMES = 12
        const val SEAM_FRAMES = 2
        fun liveFrames() = RvcLiveProfile.BLOCK_MS * FRAME_RATE / 1000
        fun isLiveWindow(frames: Int) = frames == liveFrames() + 8 || frames == liveFrames() + 2 * CONTEXT_FRAMES
    }
}
