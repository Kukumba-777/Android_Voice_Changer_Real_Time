package dev.liminspace.domain.converter

import dev.liminspace.core.common.result.LiminSpaceResult

/** A converter instance belongs to one owner. Streaming calls run on its inference worker. */
interface VoiceConverter {
    suspend fun prepare(shared: SharedModels, voice: VoiceModel, live: Boolean = false): LiminSpaceResult<PreparedVoice>

    suspend fun convert(
        inputPcm: ShortArray,
        inputSampleRate: Int,
        outputSampleRate: Int,
        params: ConversionParams = ConversionParams(),
    ): LiminSpaceResult<ShortArray>

    fun streamReset()

    /** Returns only complete output blocks, or an empty array while accumulating input. */
    fun streamFeed(
        inPcm16: ShortArray,
        inRate: Int,
        outRate: Int,
        params: ConversionParams = ConversionParams(),
    ): ShortArray

    suspend fun release()
}

enum class ConversionEngine(val needsContentVec: Boolean, val supportsTranspose: Boolean) {
    RVC(true, true),
    LLVC(false, false),
    MEANVC2(false, true),
}

/** Each recording or live session owns its converter and its state. */
fun interface VoiceConverterFactory {
    fun create(engine: ConversionEngine): VoiceConverter
}

data class SharedModels(
    val contentVecPath: String? = null,
    val llvcSampleRate: Int = LlvcSampleRates.DEFAULT,
)

data class VoiceModel(val id: String, val name: String, val netGPath: String)

enum class VoiceInferenceBackend {
    CPU,
    HEXAGON_INT8,
}

data class PreparedVoice(
    val sampleRate: Int,
    val featureWidth: Int,
    val supportsLive: Boolean,
    /** Minimum audio to publish together at the start of each live capture epoch. */
    val initialLiveOutputMs: Int = 0,
    val backend: VoiceInferenceBackend = VoiceInferenceBackend.CPU,
)

data class ConversionParams(val transposeSemitones: Int = 0, val meanVc2Steps: Int = 2)
