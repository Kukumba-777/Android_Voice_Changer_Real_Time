package dev.liminspace.domain.usecase

import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.domain.engine.VoiceEnginePort
import dev.liminspace.domain.settings.SettingsRepository
import javax.inject.Inject

/**
 * Toggles the engine on/off and persists the user's intent so we resume the
 * right state on next launch.
 */
class ToggleEngineUseCase @Inject constructor(
    private val engine: VoiceEnginePort,
    private val settings: SettingsRepository,
) {
    suspend operator fun invoke(enable: Boolean): LiminSpaceResult<Unit> {
        settings.setEngineEnabled(enable)
        return if (enable) engine.start() else engine.stop()
    }
}
