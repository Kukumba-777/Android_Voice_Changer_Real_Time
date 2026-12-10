package dev.liminspace.feature.home

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.core.common.result.onFailure
import dev.liminspace.core.common.result.userText
import dev.liminspace.domain.engine.VoiceEnginePort
import dev.liminspace.domain.preset.PresetRepository
import dev.liminspace.domain.settings.SettingsRepository
import dev.liminspace.domain.usecase.ObserveEngineUseCase
import dev.liminspace.domain.usecase.ToggleEngineUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val toggleEngine: ToggleEngineUseCase,
    private val settings: SettingsRepository,
    presets: PresetRepository,
    observeEngine: ObserveEngineUseCase,
) : ViewModel() {

    private val transient = MutableStateFlow<String?>(null)
    private val toggling = MutableStateFlow(false)

    val state: StateFlow<HomeUiState> = combine(
        observeEngine(),
        settings.observe(),
        presets.observeAll(),
        transient,
        toggling,
    ) { engine, appSettings, allPresets, msg, isToggling ->
        HomeUiState(
            engine = engine,
            activePreset = appSettings.activePresetId?.let { id -> allPresets.firstOrNull { it.id == id } },
            settings = appSettings,
            isToggling = isToggling,
            transientMessage = msg,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), HomeUiState())

    init {
        observeEngine()
            .onEach { Timber.tag(TAG).i("engine -> %s", it) }
            .launchIn(viewModelScope)
    }

    fun onToggleEngine(enable: Boolean) {
        viewModelScope.launch {
            toggling.value = true
            toggleEngine(enable).onFailure { err ->
                transient.value = err.userText(context)
            }
            toggling.value = false
        }
    }

    /**
     * Persists the floating-window preference. The app layer (MainActivity) observes this flag and
     * starts/stops the overlay service; the Home screen handles the overlay PERMISSION before
     * calling this with `true`.
     */
    fun onSetFloatingWindow(enabled: Boolean) {
        viewModelScope.launch { settings.setFloatingWindowEnabled(enabled) }
    }

    fun onDspEnabled(enabled: Boolean) {
        viewModelScope.launch { settings.setDspEnabled(enabled) }
    }

    fun onAiVoiceEnabled(enabled: Boolean) {
        viewModelScope.launch { settings.setAiVoiceEnabled(enabled) }
    }

    fun onAiVideoEnabled(enabled: Boolean) {
        viewModelScope.launch { settings.setAiVideoEnabled(enabled) }
    }

    fun onAvatarEnabled(enabled: Boolean) {
        viewModelScope.launch { settings.setAvatarEnabled(enabled) }
    }

    fun consumeTransient() {
        transient.value = null
    }

    private companion object {
        const val TAG = "HomeVM"
    }
}
