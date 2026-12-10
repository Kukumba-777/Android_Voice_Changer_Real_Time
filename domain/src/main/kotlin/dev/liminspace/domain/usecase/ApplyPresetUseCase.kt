package dev.liminspace.domain.usecase

import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.domain.engine.VoiceEnginePort
import dev.liminspace.domain.preset.PresetRepository
import dev.liminspace.domain.settings.SettingsRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * Activates a preset both on disk (so the home tab can read it back) and on
 * the running engine (so it actually starts modifying audio if the engine is
 * already running). Order matters — settings first so a crash in [engine]
 * doesn't leave us with the wrong saved preset.
 */
class ApplyPresetUseCase @Inject constructor(
    private val engine: VoiceEnginePort,
    private val presets: PresetRepository,
    private val settings: SettingsRepository,
) {
    suspend operator fun invoke(presetId: String): LiminSpaceResult<Unit> {
        val preset = presets.observeAll().first()
            .firstOrNull { it.id == presetId }
            ?: return LiminSpaceResult.Failure(
                LiminSpaceError.Unknown("Preset not found: $presetId"),
            )
        settings.setActivePresetId(preset.id)
        presets.setActive(preset.id)
        return engine.applyPreset(preset)
    }
}
