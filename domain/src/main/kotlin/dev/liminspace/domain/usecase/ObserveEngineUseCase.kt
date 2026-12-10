package dev.liminspace.domain.usecase

import dev.liminspace.domain.engine.EngineState
import dev.liminspace.domain.engine.VoiceEnginePort
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

class ObserveEngineUseCase @Inject constructor(
    private val engine: VoiceEnginePort,
) {
    operator fun invoke(): Flow<EngineState> = engine.observeState()
}
