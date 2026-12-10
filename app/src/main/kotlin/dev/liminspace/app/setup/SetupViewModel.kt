package dev.liminspace.app.setup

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
import dev.liminspace.domain.usecase.ObserveEngineUseCase
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SetupUiState(
    val rootStatus: RootStatus = RootStatus.Unknown,
    val engine: EngineState = EngineState.Idle,
    val isInstalling: Boolean = false,
    val isRebooting: Boolean = false,
    val message: String? = null,
    val checking: Boolean = true,
) {
    val rootGranted: Boolean
        get() = (rootStatus as? RootStatus.Available)?.granted == true

    val rootDenied: Boolean
        get() = (rootStatus as? RootStatus.Available)?.granted == false || rootStatus is RootStatus.Unavailable

    val moduleInstalled: Boolean
        get() = engine !is EngineState.Idle && engine !is EngineState.ModuleNotInstalled

    val rebootDone: Boolean
        get() = engine is EngineState.Running || engine is EngineState.ReadyDisabled

    val ready: Boolean
        get() = !checking && rootGranted && rebootDone
}

@HiltViewModel
class SetupViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val rootAccess: RootAccess,
    private val engine: VoiceEnginePort,
    observeEngine: ObserveEngineUseCase,
) : ViewModel() {

    private val installing = MutableStateFlow(false)
    private val rebooting = MutableStateFlow(false)
    private val message = MutableStateFlow<String?>(null)
    private val checking = MutableStateFlow(true)
    private var probeJob: Job? = null

    private val steps: Flow<SetupUiState> = combine(
        rootAccess.status,
        observeEngine(),
        installing,
        rebooting,
        message,
    ) { root, engineState, isInstalling, isRebooting, msg ->
        SetupUiState(
            rootStatus = root,
            engine = engineState,
            isInstalling = isInstalling,
            isRebooting = isRebooting,
            message = msg,
        )
    }

    val state: StateFlow<SetupUiState> = combine(steps, checking) { current, isChecking ->
        current.copy(checking = isChecking)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), SetupUiState())

    init {
        // The gate is the app's first screen: ask for root and probe the module once per launch.
        refresh()
    }

    fun refresh() {
        // Never queue a second su probe behind the one that is already running: the gate would
        // otherwise flicker between loading and blocked while both shells settle.
        if (probeJob?.isActive == true) return
        probeJob = viewModelScope.launch {
            checking.value = true
            message.value = null
            try {
                rootAccess.requestAccess().onFailure { error ->
                    message.value = error.userText(context)
                }
                engine.refreshState()
            } finally {
                checking.value = false
            }
        }
    }

    fun grantRoot() {
        viewModelScope.launch {
            message.value = null
            rootAccess.requestAccess()
                .onFailure { error -> message.value = error.userText(context) }
            engine.refreshState()
        }
    }

    fun installModule(withoutZygisk: Boolean = false) {
        if (installing.value) return
        viewModelScope.launch {
            installing.value = true
            message.value = null
            when (val result = engine.installModule(withoutZygisk)) {
                is LiminSpaceResult.Success -> engine.refreshState()
                is LiminSpaceResult.Failure -> message.value = result.error.userText(context)
            }
            installing.value = false
        }
    }

    fun reboot() {
        if (rebooting.value) return
        viewModelScope.launch {
            rebooting.value = true
            engine.reboot().onFailure { error -> message.value = error.userText(context) }
            rebooting.value = false
        }
    }

    fun checkAgain() {
        message.value = null
        viewModelScope.launch { engine.refreshState() }
    }
}
