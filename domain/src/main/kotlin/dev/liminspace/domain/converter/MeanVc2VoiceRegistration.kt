package dev.liminspace.domain.converter

import dev.liminspace.core.common.result.LiminSpaceResult
import java.io.InputStream

/** Prepare a portable MeanVC2 package from a PCM WAV reference. */
interface MeanVc2VoiceRegistration {
    suspend fun register(fileName: String, openReference: () -> InputStream, onProgress: (Int?) -> Unit): LiminSpaceResult<Unit>
}
