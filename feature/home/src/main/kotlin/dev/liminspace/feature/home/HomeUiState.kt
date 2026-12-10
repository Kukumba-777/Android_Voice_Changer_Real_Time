package dev.liminspace.feature.home

import dev.liminspace.domain.engine.EngineState
import dev.liminspace.domain.preset.Preset
import dev.liminspace.domain.settings.AppSettings

data class HomeUiState(
    val engine: EngineState = EngineState.Idle,
    val activePreset: Preset? = null,
    val settings: AppSettings = AppSettings(),
    val isToggling: Boolean = false,
    val transientMessage: String? = null,
)
