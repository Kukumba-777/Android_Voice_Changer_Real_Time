package dev.liminspace.domain.converter

import kotlinx.coroutines.flow.StateFlow

interface SystemVoiceConversion {
    val status: StateFlow<LiveConversionStatus>
    fun start(engine: ConversionEngine, shared: SharedModels, voice: VoiceModel, params: ConversionParams)
    fun stop()
}

val LiveConversionStatus.isRunning: Boolean
    get() = this !is LiveConversionStatus.Idle && this !is LiveConversionStatus.Failed

sealed interface LiveConversionStatus {
    data object Idle : LiveConversionStatus
    data object Preparing : LiveConversionStatus
    data class WaitingForCapture(val backend: VoiceInferenceBackend) : LiveConversionStatus
    data class Converting(val backend: VoiceInferenceBackend) : LiveConversionStatus
    data class Failed(val message: String) : LiveConversionStatus
}
