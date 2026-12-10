package dev.liminspace.feature.converter

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.common.result.UserMessage
import dev.liminspace.core.common.result.userText
import dev.liminspace.domain.converter.ConversionEngine
import dev.liminspace.domain.converter.ConversionParams
import dev.liminspace.domain.converter.LlvcSampleRates
import dev.liminspace.domain.converter.MeanVc2VoiceRegistration
import dev.liminspace.domain.converter.SharedModels
import dev.liminspace.domain.converter.SystemVoiceConversion
import dev.liminspace.domain.converter.VoiceConverterFactory
import dev.liminspace.domain.converter.VoiceModel
import dev.liminspace.domain.converter.VoiceModelFile
import dev.liminspace.domain.converter.isRunning
import dev.liminspace.domain.media.MediaFile
import dev.liminspace.domain.media.MediaFolder
import dev.liminspace.domain.media.MediaRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject

enum class ConverterPhase { IDLE, RECORDING, CONVERTING, PLAYING, TRANSFERRING }

data class VoiceOption(val id: String, val name: String, val path: String)

data class ConverterUiState(
    val engine: ConversionEngine = ConversionEngine.RVC,
    val voices: List<VoiceOption> = emptyList(),
    val selectedEncoderId: String? = null,
    val selectedVoiceId: String? = null,
    val llvcSampleRate: Int = LlvcSampleRates.DEFAULT,
    val transpose: Int = 0,
    val meanVc2Steps: Int = 2,
    val phase: ConverterPhase = ConverterPhase.IDLE,
    val hasRecording: Boolean = false,
    val hasResult: Boolean = false,
    val registeringReference: Boolean = false,
    val referenceDownloadPercent: Int? = null,
    val message: String? = null,
) {
    val voiceOptions: List<VoiceOption>
        get() = voices.filter { VoiceModelFile.matchesEngine(it.id, engine) &&
            (!engine.needsContentVec || it.id != selectedEncoderId) }

    val modelsReady: Boolean
        get() = selectedVoiceId != null && (!engine.needsContentVec || selectedEncoderId != null)
}

@HiltViewModel
class ConverterViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val converters: VoiceConverterFactory,
    private val dispatchers: DispatcherProvider,
    private val library: MediaRepository,
    private val system: SystemVoiceConversion,
    private val transfer: ModelTransfer,
    private val referenceRegistration: MeanVc2VoiceRegistration,
    private val savedState: SavedStateHandle,
) : ViewModel() {

    private val audio = ConverterAudio(dispatchers)
    private val outputDir = File(context.getExternalFilesDir(null), "output").apply { mkdirs() }

    private var recorded: ShortArray? = null
    private var result: ShortArray? = null
    private var recordJob: Job? = null
    private var playJob: Job? = null
    private val initialEngine = ConversionEngine.entries.firstOrNull { it.name == savedState.get<String>(ENGINE_KEY) }
        ?: ConversionEngine.RVC
    private val _state = MutableStateFlow(ConverterUiState(
        engine = initialEngine,
        transpose = savedState.get<Int>(transposeKey(initialEngine)) ?: 0,
        llvcSampleRate = savedState.get<Int>(LLVC_RATE_KEY)?.takeIf { it in LlvcSampleRates.supported }
            ?: LlvcSampleRates.DEFAULT,
        meanVc2Steps = savedState.get<Int>(MEANVC2_STEPS_KEY) ?: 2,
    ))
    val state = _state.asStateFlow()
    val systemStatus = system.status

    init {
        viewModelScope.launch { library.observe(MediaFolder.VOICE_MODELS).collect(::updateModels) }
    }

    private fun updateModels(files: List<MediaFile>) {
        val voices = files
            .sortedBy { it.id.lowercase() }
            .map { VoiceOption(id = it.id, name = it.displayName, path = it.absolutePath) }
        val encoder = savedState.get<String>(ENCODER_KEY)
            ?.takeIf { id -> voices.any { it.id == id && VoiceModelFile.isEncoderCandidate(it.id) } }
            ?: voices.firstOrNull { it.id.equals(LEGACY_CONTENT_ENCODER, ignoreCase = true) }?.id
        val next = _state.value.copy(
            voices = voices,
            selectedEncoderId = encoder,
        )
        _state.value = next.copy(selectedVoiceId = restoredVoice(next))
    }

    private fun voiceKey(engine: ConversionEngine) = "voice_${engine.name}"

    private fun transposeKey(engine: ConversionEngine) = "transpose_${engine.name}"

    private fun restoredVoice(state: ConverterUiState): String? {
        val saved = savedState.get<String>(voiceKey(state.engine))
        return saved?.takeIf { id -> state.voiceOptions.any { it.id == id } }
    }

    fun selectEngine(engine: ConversionEngine) {
        if (!canEditModels() || engine == _state.value.engine) return
        savedState[ENGINE_KEY] = engine.name
        val next = _state.value.copy(engine = engine, transpose = savedState.get<Int>(transposeKey(engine)) ?: 0)
        result = null
        _state.value = next.copy(selectedVoiceId = restoredVoice(next), hasResult = false, message = null)
    }

    fun selectVoice(id: String) {
        val s = _state.value
        if (!canEditModels() || s.voiceOptions.none { it.id == id }) return
        savedState[voiceKey(s.engine)] = id
        _state.value = s.copy(selectedVoiceId = id)
    }

    fun selectLlvcRate(rate: Int) {
        val s = _state.value
        if (!canEditModels() || s.engine != ConversionEngine.LLVC ||
            rate !in LlvcSampleRates.supported || rate == s.llvcSampleRate) return
        savedState[LLVC_RATE_KEY] = rate
        result = null
        _state.value = s.copy(llvcSampleRate = rate, hasResult = false, message = null)
    }

    fun selectEncoder(id: String) {
        if (!canEditModels() || !VoiceModelFile.isEncoderCandidate(id) || _state.value.voices.none { it.id == id }) return
        savedState[ENCODER_KEY] = id
        _state.value = _state.value.copy(selectedEncoderId = id,
            selectedVoiceId = _state.value.selectedVoiceId?.takeUnless { it == id })
    }

    fun downloadModel(url: String, name: String) = transferModel {
        transfer.download(url, name)
    }

    fun importModel(uri: Uri) = transferModel {
        transfer.importDocument(uri)
    }

    fun registerMeanVc2Reference(uri: Uri) {
        if (!canEditModels() || _state.value.engine != ConversionEngine.MEANVC2) return
        _state.value = _state.value.copy(registeringReference = true, referenceDownloadPercent = null)
        transferModel {
            try {
                val fileName = "MeanVC2-${System.currentTimeMillis()}.meanvc2pack"
                val outcome = referenceRegistration.register(fileName, {
                    checkNotNull(context.contentResolver.openInputStream(uri))
                }) { percent ->
                    _state.update { it.copy(referenceDownloadPercent = percent) }
                }
                if (outcome is LiminSpaceResult.Success) {
                    savedState[voiceKey(ConversionEngine.MEANVC2)] = fileName
                    val current = _state.value
                    _state.value = current.copy(selectedVoiceId = restoredVoice(current))
                }
                outcome
            } finally {
                _state.value = _state.value.copy(registeringReference = false, referenceDownloadPercent = null)
            }
        }
    }

    fun exportSelectedModel(destination: Uri) = transferModel {
        val model = _state.value.voices.firstOrNull { it.id == _state.value.selectedVoiceId }
            ?: return@transferModel LiminSpaceResult.Failure(LiminSpaceError.Unknown("Select a voice model"))
        transfer.export(model.path, destination)
    }

    private fun transferModel(action: suspend () -> LiminSpaceResult<Unit>) {
        if (!canEditModels()) return
        _state.value = _state.value.copy(phase = ConverterPhase.TRANSFERRING)
        viewModelScope.launch {
            try {
                val result = action()
                if (result is LiminSpaceResult.Failure) {
                    _state.value = _state.value.copy(message = result.error.userText(context))
                }
            } finally {
                _state.value = _state.value.copy(phase = ConverterPhase.IDLE)
            }
        }
    }

    fun setTranspose(value: Int) {
        if (!canEditModels()) return
        val current = _state.value
        val semitones = value.coerceIn(-12, 12)
        savedState[transposeKey(current.engine)] = semitones
        _state.value = current.copy(transpose = semitones)
    }

    fun setMeanVc2Steps(steps: Int) {
        if (!canEditModels() || _state.value.engine != ConversionEngine.MEANVC2 || steps !in 1..3) return
        savedState[MEANVC2_STEPS_KEY] = steps
        _state.value = _state.value.copy(meanVc2Steps = steps)
    }

    fun record() {
        if (!canEditModels()) return
        recordJob = viewModelScope.launch {
            _state.value = _state.value.copy(phase = ConverterPhase.RECORDING, hasResult = false)
            result = null
            runCatching { audio.record(MAX_RECORD_SECONDS) }
                .onSuccess { pcm ->
                    recorded = pcm
                    _state.value = _state.value.copy(
                        phase = ConverterPhase.IDLE,
                        hasRecording = pcm.isNotEmpty(),
                    )
                }
                .onFailure { e ->
                    Timber.tag(TAG).e(e, "record failed")
                    _state.value = _state.value.copy(
                        phase = ConverterPhase.IDLE,
                        message = context.getString(R.string.converter_record_failed),
                    )
                }
        }
    }

    fun stopRecord() = audio.requestStop()

    fun onPermissionDenied() {
        _state.value = _state.value.copy(message = context.getString(R.string.converter_permission_denied))
    }

    fun convert() {
        if (!canEditModels()) return
        val s = _state.value
        val voice = s.voiceOptions.find { it.id == s.selectedVoiceId }
        val shared = sharedModels(s)
        if (shared == null) {
            _state.value = s.copy(message = context.getString(R.string.converter_models_missing_short))
            return
        }
        if (voice == null) {
            _state.value = s.copy(message = context.getString(R.string.converter_need_voice))
            return
        }
        val input = recorded
        if (input == null || input.isEmpty()) {
            _state.value = s.copy(message = context.getString(R.string.converter_need_recording))
            return
        }
        _state.value = s.copy(phase = ConverterPhase.CONVERTING)
        viewModelScope.launch {
            val converter = converters.create(s.engine)
            val outcome = try {
                when (val prep = converter.prepare(shared, VoiceModel(voice.id, voice.name, voice.path))) {
                    is LiminSpaceResult.Failure -> prep
                    is LiminSpaceResult.Success -> converter.convert(
                        inputPcm = input,
                        inputSampleRate = ConverterAudio.SAMPLE_RATE,
                        outputSampleRate = ConverterAudio.SAMPLE_RATE,
                        params = params(s),
                    )
                }
            } catch (e: LinkageError) {
                Timber.tag(TAG).w(e, "Voice runtime unavailable")
                LiminSpaceResult.Failure(LiminSpaceError.Unknown(
                    "Voice runtime unavailable", e, UserMessage(R.string.converter_runtime_unavailable),
                ))
            } finally {
                withContext(NonCancellable + dispatchers.default) { converter.release() }
            }
            when (outcome) {
                is LiminSpaceResult.Success -> {
                    result = outcome.value
                    _state.value = _state.value.copy(
                        phase = ConverterPhase.IDLE,
                        hasResult = result?.isNotEmpty() == true,
                    )
                }
                is LiminSpaceResult.Failure -> _state.value = _state.value.copy(
                    phase = ConverterPhase.IDLE,
                    message = outcome.error.userText(context),
                )
            }
        }
    }

    fun playOriginal() = play(recorded)

    fun playResult() = play(result)

    private fun play(pcm: ShortArray?) {
        if (pcm == null || pcm.isEmpty() || _state.value.phase != ConverterPhase.IDLE) return
        playJob = viewModelScope.launch {
            _state.value = _state.value.copy(phase = ConverterPhase.PLAYING)
            runCatching { audio.play(pcm) }
            _state.value = _state.value.copy(phase = ConverterPhase.IDLE)
        }
    }

    fun stopPlayback() {
        audio.stop()
        playJob?.cancel()
        if (_state.value.phase == ConverterPhase.PLAYING) {
            _state.value = _state.value.copy(phase = ConverterPhase.IDLE)
        }
    }

    fun toggleLive() {
        if (system.status.value.isRunning) {
            system.stop()
            return
        }
        val s = _state.value
        if (s.phase != ConverterPhase.IDLE) return
        val voice = s.voiceOptions.find { it.id == s.selectedVoiceId }
        val shared = sharedModels(s)
        if (shared == null) {
            _state.value = s.copy(message = context.getString(R.string.converter_models_missing_short)); return
        }
        if (voice == null) {
            _state.value = s.copy(message = context.getString(R.string.converter_need_voice)); return
        }
        system.start(s.engine, shared, VoiceModel(voice.id, voice.name, voice.path), params(s))
    }

    fun saveResult() {
        val pcm = result ?: return
        viewModelScope.launch {
            val path = withContext(dispatchers.io) {
                val file = File(outputDir, "liminspace_${System.currentTimeMillis()}.wav")
                writeWav(file, pcm, ConverterAudio.SAMPLE_RATE)
                file.absolutePath
            }
            _state.value = _state.value.copy(
                message = context.getString(R.string.converter_saved, path),
            )
        }
    }

    fun consumeMessage() {
        _state.value = _state.value.copy(message = null)
    }

    override fun onCleared() {
        audio.stop()
    }

    private fun canEditModels() = _state.value.phase == ConverterPhase.IDLE && !system.status.value.isRunning

    private fun sharedModels(state: ConverterUiState): SharedModels? =
        if (state.engine.needsContentVec) {
            state.voices.firstOrNull { it.id == state.selectedEncoderId }?.let { SharedModels(it.path) }
        } else if (state.engine == ConversionEngine.LLVC) {
            SharedModels(llvcSampleRate = state.llvcSampleRate)
        } else SharedModels()

    private fun params(state: ConverterUiState) =
        ConversionParams(
            transposeSemitones = if (state.engine.supportsTranspose) state.transpose else 0,
            meanVc2Steps = if (state.engine == ConversionEngine.MEANVC2) state.meanVc2Steps else 2,
        )

    /** Minimal 16-bit mono PCM → RIFF/WAVE writer. */
    private fun writeWav(file: File, pcm: ShortArray, sampleRate: Int) {
        val dataBytes = pcm.size * 2
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(36 + dataBytes)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16)                 // PCM fmt chunk size
            header.putShort(1)                // PCM
            header.putShort(1)                // mono
            header.putInt(sampleRate)
            header.putInt(sampleRate * 2)     // byte rate (mono 16-bit)
            header.putShort(2)                // block align
            header.putShort(16)               // bits per sample
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataBytes)
            raf.write(header.array())
            val body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (s in pcm) body.putShort(s)
            raf.write(body.array())
        }
    }

    private companion object {
        const val TAG = "liminspace-converter"
        const val MAX_RECORD_SECONDS = 8
        const val LEGACY_CONTENT_ENCODER = "contentvec.onnx"
        const val ENGINE_KEY = "conversion_engine"
        const val ENCODER_KEY = "contentvec_model"
        const val MEANVC2_STEPS_KEY = "meanvc2_steps"
        const val LLVC_RATE_KEY = "llvc_sample_rate"
    }
}
