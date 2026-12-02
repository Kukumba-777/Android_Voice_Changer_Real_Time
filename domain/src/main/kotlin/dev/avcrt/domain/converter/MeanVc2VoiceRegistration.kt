package dev.avcrt.domain.converter

import dev.avcrt.core.common.result.AvcrtResult
import java.io.InputStream

/** Prepare a portable MeanVC2 package from a PCM WAV reference. */
interface MeanVc2VoiceRegistration {
    suspend fun register(fileName: String, openReference: () -> InputStream, onProgress: (Int?) -> Unit): AvcrtResult<Unit>
}
