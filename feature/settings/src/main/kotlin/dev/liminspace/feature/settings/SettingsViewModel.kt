package dev.liminspace.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.common.result.onFailure
import dev.liminspace.core.common.result.userText
import dev.liminspace.core.root.RootAccess
import dev.liminspace.core.root.RootStatus
import dev.liminspace.domain.engine.EngineState
import dev.liminspace.domain.engine.VoiceEnginePort
import dev.liminspace.domain.settings.AppLocale
import dev.liminspace.domain.settings.AppSettings
import dev.liminspace.domain.settings.SettingsRepository
import dev.liminspace.domain.settings.ThemeMode
import dev.liminspace.domain.usecase.ObserveEngineUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SettingsUiState(
    val settings: AppSettings = AppSettings(),
    val rootStatus: RootStatus = RootStatus.Unknown,
    val engine: EngineState = EngineState.Idle,
    val busy: Boolean = false,
    val message: String? = null,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    rootAccess: RootAccess,
    private val engine: VoiceEnginePort,
    observeEngine: ObserveEngineUseCase,
) : ViewModel() {

    private val busy = MutableStateFlow(false)
    private val message = MutableStateFlow<String?>(null)

    val state: StateFlow<SettingsUiState> = combine(
        settings.observe(),
        rootAccess.status,
        observeEngine(),
        busy,
        message,
    ) { s, root, engineState, isBusy, msg ->
        SettingsUiState(s, root, engineState, isBusy, msg)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), SettingsUiState())

    fun onThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settings.setThemeMode(mode) }
    }

    fun onDynamicColor(enabled: Boolean) {
        viewModelScope.launch { settings.setUseDynamicColor(enabled) }
    }

    fun onLocale(locale: AppLocale) {
        viewModelScope.launch { settings.setLocale(locale) }
    }

    fun onAutoEnableOnLaunch(enabled: Boolean) {
        viewModelScope.launch { settings.setAutoEnableOnLaunch(enabled) }
    }

    fun onExperimentalEnabled(enabled: Boolean) {
        viewModelScope.launch { settings.setExperimentalEnabled(enabled) }
    }

    fun installModule(withoutZygisk: Boolean) {
        if (busy.value) return
        viewModelScope.launch {
            busy.value = true
            when (val result = engine.installModule(withoutZygisk)) {
                is LiminSpaceResult.Success -> engine.refreshState()
                is LiminSpaceResult.Failure -> message.value = result.error.userText(context)
            }
            busy.value = false
        }
    }

    fun reboot() {
        if (busy.value) return
        viewModelScope.launch {
            busy.value = true
            engine.reboot().onFailure { message.value = it.userText(context) }
            busy.value = false
        }
    }

    fun refreshModule() {
        if (busy.value) return
        viewModelScope.launch {
            busy.value = true
            engine.refreshState()
            busy.value = false
        }
    }

    fun consumeMessage() {
        message.value = null
    }
}
