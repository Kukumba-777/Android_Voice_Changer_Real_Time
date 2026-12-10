package dev.liminspace.app.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.liminspace.app.R
import dev.liminspace.core.root.RootProvider
import dev.liminspace.core.root.RootStatus
import dev.liminspace.domain.engine.EngineState

@Composable
fun SetupGate(
    viewModel: SetupViewModel = hiltViewModel(),
    content: @Composable () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    if (state.checking) {
        SetupCheckingScreen()
        return
    }
    if (state.ready) {
        content()
    } else {
        SetupDialog(state = state, viewModel = viewModel)
    }
}

@Composable
private fun SetupCheckingScreen() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CircularProgressIndicator()
            Text(
                text = stringResource(R.string.setup_title),
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                text = stringResource(R.string.setup_checking),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SetupDialog(state: SetupUiState, viewModel: SetupViewModel) {
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        val dark = isSystemInDarkTheme()
        val success = if (dark) Color(0xFF81C784) else Color(0xFF2E7D32)
        val waiting = MaterialTheme.colorScheme.primary
        val blocked = MaterialTheme.colorScheme.error

        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    Column {
                        Text(
                            text = stringResource(R.string.setup_title),
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        Text(
                            text = stringResource(R.string.setup_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                SetupStep(
                    icon = { SetupStatusIcon(rootStatus(state), success, waiting, blocked) },
                    title = stringResource(R.string.setup_step_root),
                    status = rootStatusText(state),
                    statusColor = rootStatusColor(state, success, waiting, blocked),
                    action = {
                        if (!state.rootGranted) {
                            Button(
                                onClick = viewModel::grantRoot,
                                enabled = !state.rootGranted && state.rootStatus != RootStatus.Unknown,
                            ) {
                                Text(stringResource(R.string.setup_root_action))
                            }
                        }
                    },
                )

                HorizontalDivider()

                SetupStep(
                    icon = { SetupStatusIcon(moduleStatus(state), success, waiting, blocked) },
                    title = stringResource(R.string.setup_step_module),
                    status = moduleStatusText(state),
                    statusColor = moduleStatusColor(state, success, waiting, blocked),
                    action = {
                        when {
                            state.engine is EngineState.ModuleNotInstalled -> {
                                Button(
                                    onClick = { viewModel.installModule(withoutZygisk = false) },
                                    enabled = state.rootGranted && !state.isInstalling,
                                ) {
                                    InstallLabel(state.isInstalling, R.string.setup_module_install)
                                }
                            }
                            state.engine is EngineState.ModuleNotStartedWithZygisk -> {
                                Button(
                                    onClick = { viewModel.installModule(withoutZygisk = true) },
                                    enabled = state.rootGranted && !state.isInstalling,
                                ) {
                                    InstallLabel(state.isInstalling, R.string.setup_module_install_cellular)
                                }
                            }
                            state.engine is EngineState.Error -> {
                                OutlinedButton(
                                    onClick = { viewModel.installModule(withoutZygisk = false) },
                                    enabled = state.rootGranted && !state.isInstalling,
                                ) {
                                    InstallLabel(state.isInstalling, R.string.setup_module_reinstall)
                                }
                            }
                        }
                    },
                )

                HorizontalDivider()

                SetupStep(
                    icon = { SetupStatusIcon(rebootStatus(state), success, waiting, blocked) },
                    title = stringResource(R.string.setup_step_reboot),
                    status = rebootStatusText(state),
                    statusColor = rebootStatusColor(state, success, waiting, blocked),
                    action = {
                        if (state.rebootNeeded && state.rootGranted) {
                            Button(
                                onClick = viewModel::reboot,
                                enabled = !state.isRebooting,
                            ) {
                                if (state.isRebooting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(
                                        Icons.Rounded.RestartAlt,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                Spacer(Modifier.size(8.dp))
                                Text(stringResource(R.string.setup_reboot_action))
                            }
                        }
                    },
                )

                state.message?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(onClick = viewModel::checkAgain) {
                        Text(stringResource(R.string.setup_check_again))
                    }
                    Text(
                        text = stringResource(R.string.setup_footer),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupStep(
    icon: @Composable () -> Unit,
    title: String,
    status: String,
    statusColor: Color,
    action: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        icon()
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = statusColor,
            )
            action()
        }
    }
}

@Composable
private fun SetupStatusIcon(status: StepStatus, success: Color, waiting: Color, blocked: Color) {
    val color = when (status) {
        StepStatus.DONE -> success
        StepStatus.WAITING -> waiting
        StepStatus.BLOCKED -> blocked
        StepStatus.LOADING -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .size(34.dp)
            .background(color.copy(alpha = 0.14f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        when (status) {
            StepStatus.DONE -> Icon(Icons.Rounded.Check, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
            StepStatus.BLOCKED -> Icon(Icons.Rounded.Close, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
            StepStatus.WAITING -> Icon(Icons.Rounded.HourglassTop, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
            StepStatus.LOADING -> CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = color,
            )
        }
    }
}

@Composable
private fun InstallLabel(installing: Boolean, @androidx.annotation.StringRes label: Int) {
    if (installing) {
        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
    } else {
        Text(stringResource(label))
    }
}

private enum class StepStatus { DONE, WAITING, BLOCKED, LOADING }

private val SetupUiState.rebootNeeded: Boolean
    get() = engine is EngineState.RebootRequired

private fun rootStatus(state: SetupUiState): StepStatus = when {
    state.rootGranted -> StepStatus.DONE
    state.rootDenied -> StepStatus.BLOCKED
    else -> StepStatus.LOADING
}

private fun moduleStatus(state: SetupUiState): StepStatus = when {
    state.rebootDone -> StepStatus.DONE
    state.rootStatus is RootStatus.Unknown || state.engine is EngineState.Idle -> StepStatus.LOADING
    state.engine is EngineState.ModuleNotInstalled -> if (state.rootGranted) StepStatus.WAITING else StepStatus.BLOCKED
    state.engine is EngineState.RebootRequired -> StepStatus.WAITING
    state.engine is EngineState.ModuleNotStartedWithZygisk -> StepStatus.BLOCKED
    state.engine is EngineState.Error -> StepStatus.BLOCKED
    else -> StepStatus.LOADING
}

private fun rebootStatus(state: SetupUiState): StepStatus = when {
    state.rebootDone -> StepStatus.DONE
    state.rootStatus is RootStatus.Unknown || state.engine is EngineState.Idle -> StepStatus.LOADING
    state.rebootNeeded && state.rootGranted -> StepStatus.WAITING
    else -> StepStatus.BLOCKED
}

private fun rootStatusColor(state: SetupUiState, success: Color, waiting: Color, blocked: Color): Color =
    when (rootStatus(state)) {
        StepStatus.DONE -> success
        StepStatus.BLOCKED -> blocked
        else -> waiting
    }

private fun moduleStatusColor(state: SetupUiState, success: Color, waiting: Color, blocked: Color): Color =
    when (moduleStatus(state)) {
        StepStatus.DONE -> success
        StepStatus.BLOCKED -> blocked
        else -> waiting
    }

private fun rebootStatusColor(state: SetupUiState, success: Color, waiting: Color, blocked: Color): Color =
    when (rebootStatus(state)) {
        StepStatus.DONE -> success
        StepStatus.BLOCKED -> blocked
        else -> waiting
    }

@Composable
private fun rootStatusText(state: SetupUiState): String = when (val root = state.rootStatus) {
    RootStatus.Unknown -> stringResource(R.string.setup_root_checking)
    RootStatus.Unavailable -> stringResource(R.string.setup_root_unavailable)
    is RootStatus.Available -> if (root.granted) {
        val provider = when (root.provider) {
            RootProvider.KERNELSU -> "KernelSU"
            RootProvider.MAGISK -> "Magisk"
            RootProvider.GENERIC_SU -> "su"
            RootProvider.UNKNOWN -> "root"
        }
        stringResource(R.string.setup_root_granted, provider)
    } else {
        stringResource(R.string.setup_root_denied)
    }
}

@Composable
private fun moduleStatusText(state: SetupUiState): String {
    if (state.rebootDone) return stringResource(R.string.setup_module_ready)
    if (state.rootStatus is RootStatus.Unknown) return stringResource(R.string.setup_checking)
    return when (val engine = state.engine) {
        EngineState.Idle -> stringResource(R.string.setup_checking)
        EngineState.ModuleNotInstalled -> if (state.rootGranted) {
            stringResource(R.string.setup_module_missing)
        } else {
            stringResource(R.string.setup_module_waiting_root)
        }
        EngineState.RebootRequired -> stringResource(R.string.setup_module_installed)
        EngineState.ModuleNotStartedWithZygisk -> stringResource(R.string.setup_module_zygisk)
        is EngineState.Error -> when (engine.reason) {
            EngineState.ErrorReason.MODULE_DISABLED -> stringResource(R.string.setup_module_disabled)
            EngineState.ErrorReason.SERVICE_NOT_STARTED -> stringResource(R.string.setup_module_not_started)
            EngineState.ErrorReason.EARLY_BOOT_ONLY -> stringResource(R.string.setup_module_early_boot)
            EngineState.ErrorReason.SERVICE_NOT_RUNNING -> stringResource(R.string.setup_module_not_running)
            EngineState.ErrorReason.STATUS_UNKNOWN -> stringResource(R.string.setup_module_unknown)
        }
        else -> stringResource(R.string.setup_module_installed)
    }
}

@Composable
private fun rebootStatusText(state: SetupUiState): String = when {
    state.rebootDone -> stringResource(R.string.setup_reboot_done)
    state.rootStatus is RootStatus.Unknown || state.engine is EngineState.Idle ->
        stringResource(R.string.setup_checking)
    state.rebootNeeded -> stringResource(R.string.setup_reboot_needed)
    else -> stringResource(R.string.setup_reboot_locked)
}
