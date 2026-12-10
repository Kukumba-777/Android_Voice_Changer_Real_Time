package dev.liminspace.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.InstallMobile
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import dev.liminspace.core.common.LiminSpacePaths
import dev.liminspace.core.root.RootProvider
import dev.liminspace.core.root.RootStatus
import dev.liminspace.core.ui.LiminSpaceSpacing
import dev.liminspace.core.ui.components.LiminSpaceScreen
import dev.liminspace.core.ui.components.SectionHeader
import dev.liminspace.core.ui.components.SettingsRow
import dev.liminspace.domain.engine.EngineState
import dev.liminspace.domain.settings.AppLocale
import dev.liminspace.domain.settings.ThemeMode

@Composable
fun SettingsScreen(
    navController: NavController,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.consumeMessage()
        }
    }

    LiminSpaceScreen(
        title = stringResource(R.string.settings_title),
        snackbarHost = { SnackbarHost(snackbar) },
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = LiminSpaceSpacing.xxxl),
        ) {
            AppearanceSection(state, viewModel)
            LocaleSection(state, viewModel)
            ModuleSection(state, viewModel)
            RootSection(state.rootStatus)
            EngineSection(state, viewModel)
            ExperimentalSection(state, viewModel)
            AboutSection(context)
        }
    }
}

@Composable
private fun AppearanceSection(state: SettingsUiState, vm: SettingsViewModel) {
    SectionHeader(title = stringResource(R.string.settings_section_appearance))
    Card(
        modifier = Modifier
            .padding(horizontal = LiminSpaceSpacing.lg)
            .padding(bottom = LiminSpaceSpacing.sm),
    ) {
        Column {
            ThemeModeRows(current = state.settings.themeMode, onSelect = vm::onThemeMode)
            SettingsRow(
                title = stringResource(R.string.settings_dynamic_color_title),
                subtitle = stringResource(R.string.settings_dynamic_color_subtitle),
                trailing = {
                    Switch(
                        checked = state.settings.useDynamicColor,
                        onCheckedChange = vm::onDynamicColor,
                    )
                },
                onClick = { vm.onDynamicColor(!state.settings.useDynamicColor) },
            )
        }
    }
}

@Composable
private fun ThemeModeRows(current: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    val options = listOf(
        ThemeMode.SYSTEM to stringResource(R.string.settings_theme_mode_system),
        ThemeMode.LIGHT to stringResource(R.string.settings_theme_mode_light),
        ThemeMode.DARK to stringResource(R.string.settings_theme_mode_dark),
    )
    options.forEach { (mode, label) ->
        SettingsRow(
            title = label,
            trailing = {
                RadioButton(
                    selected = mode == current,
                    onClick = { onSelect(mode) },
                )
            },
            onClick = { onSelect(mode) },
        )
    }
}

@Composable
private fun LocaleSection(state: SettingsUiState, vm: SettingsViewModel) {
    SectionHeader(title = stringResource(R.string.settings_section_locale))
    Card(
        modifier = Modifier
            .padding(horizontal = LiminSpaceSpacing.lg)
            .padding(bottom = LiminSpaceSpacing.sm),
    ) {
        Column {
            val options = listOf(
                AppLocale.SYSTEM to stringResource(R.string.settings_locale_system),
                AppLocale.EN to stringResource(R.string.settings_locale_en),
                AppLocale.RU to stringResource(R.string.settings_locale_ru),
            )
            options.forEach { (loc, label) ->
                SettingsRow(
                    title = label,
                    trailing = {
                        RadioButton(
                            selected = loc == state.settings.locale,
                            onClick = { vm.onLocale(loc) },
                        )
                    },
                    onClick = { vm.onLocale(loc) },
                )
            }
        }
    }
}

@Composable
private fun ModuleSection(state: SettingsUiState, vm: SettingsViewModel) {
    SectionHeader(title = stringResource(R.string.settings_section_module))
    Card(
        modifier = Modifier
            .padding(horizontal = LiminSpaceSpacing.lg)
            .padding(bottom = LiminSpaceSpacing.sm),
    ) {
        Column {
            SettingsRow(
                title = stringResource(R.string.settings_module_title),
                subtitle = moduleStatusLabel(state.engine),
                leading = {
                    Icon(
                        if (state.engine is EngineState.Running || state.engine is EngineState.ReadyDisabled) {
                            Icons.Rounded.CheckCircle
                        } else {
                            Icons.Rounded.Memory
                        },
                        contentDescription = null,
                        tint = if (state.engine is EngineState.Running || state.engine is EngineState.ReadyDisabled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                },
                trailing = {
                    if (state.busy) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    }
                },
            )
            SettingsRow(
                title = stringResource(R.string.settings_module_id),
                subtitle = LiminSpacePaths.MODULE_ID,
            )
            ModuleActions(state, vm)
        }
    }
}

@Composable
private fun ModuleActions(state: SettingsUiState, vm: SettingsViewModel) {
    val rootGranted = (state.rootStatus as? RootStatus.Available)?.granted == true
    val recovery = state.engine is EngineState.ModuleNotStartedWithZygisk
    val needsInstall = state.engine is EngineState.ModuleNotInstalled ||
        state.engine is EngineState.Error || recovery
    val needsReboot = state.engine is EngineState.RebootRequired
    if (!needsInstall && !needsReboot) {
        SettingsRow(
            title = stringResource(R.string.settings_module_refresh),
            onClick = vm::refreshModule,
            trailing = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
        )
        return
    }
    HorizontalDivider(Modifier.padding(horizontal = LiminSpaceSpacing.lg))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(LiminSpaceSpacing.lg),
        horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
    ) {
        if (needsInstall) {
            Button(
                onClick = { vm.installModule(withoutZygisk = recovery) },
                enabled = rootGranted && !state.busy,
            ) {
                Icon(Icons.Rounded.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(
                    text = stringResource(
                        if (recovery) R.string.settings_module_install_cellular
                        else if (state.engine is EngineState.ModuleNotInstalled) R.string.settings_module_install
                        else R.string.settings_module_reinstall,
                    ),
                    modifier = Modifier.padding(start = LiminSpaceSpacing.sm),
                )
            }
        }
        if (needsReboot) {
            Button(onClick = vm::reboot, enabled = rootGranted && !state.busy) {
                Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(
                    text = stringResource(R.string.settings_module_reboot),
                    modifier = Modifier.padding(start = LiminSpaceSpacing.sm),
                )
            }
        }
        OutlinedButton(onClick = vm::refreshModule, enabled = !state.busy) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                text = stringResource(R.string.settings_module_refresh),
                modifier = Modifier.padding(start = LiminSpaceSpacing.sm),
            )
        }
    }
}

@Composable
private fun moduleStatusLabel(engine: EngineState): String = when (engine) {
    EngineState.Idle -> stringResource(R.string.settings_module_checking)
    EngineState.ModuleNotInstalled -> stringResource(R.string.settings_module_missing)
    EngineState.RebootRequired -> stringResource(R.string.settings_module_reboot_required)
    EngineState.ModuleNotStartedWithZygisk -> stringResource(R.string.settings_module_zygisk)
    is EngineState.Running, is EngineState.ReadyDisabled -> stringResource(R.string.settings_module_active)
    is EngineState.Error -> when (engine.reason) {
        EngineState.ErrorReason.MODULE_DISABLED -> stringResource(R.string.settings_module_disabled)
        EngineState.ErrorReason.SERVICE_NOT_STARTED -> stringResource(R.string.settings_module_service_not_started)
        EngineState.ErrorReason.EARLY_BOOT_ONLY -> stringResource(R.string.settings_module_early_boot)
        EngineState.ErrorReason.SERVICE_NOT_RUNNING -> stringResource(R.string.settings_module_service_not_running)
        EngineState.ErrorReason.STATUS_UNKNOWN -> stringResource(R.string.settings_module_unknown)
    }
}

@Composable
private fun EngineSection(state: SettingsUiState, vm: SettingsViewModel) {
    SectionHeader(title = stringResource(R.string.settings_section_engine))
    Card(
        modifier = Modifier
            .padding(horizontal = LiminSpaceSpacing.lg)
            .padding(bottom = LiminSpaceSpacing.sm),
    ) {
        SettingsRow(
            title = stringResource(R.string.settings_engine_enabled_title),
            subtitle = stringResource(R.string.settings_engine_enabled_subtitle),
            trailing = {
                Switch(
                    checked = state.settings.autoEnableOnLaunch,
                    onCheckedChange = vm::onAutoEnableOnLaunch,
                )
            },
            onClick = { vm.onAutoEnableOnLaunch(!state.settings.autoEnableOnLaunch) },
        )
    }
}

@Composable
private fun ExperimentalSection(state: SettingsUiState, vm: SettingsViewModel) {
    SectionHeader(title = stringResource(R.string.settings_section_experimental))
    Card(
        modifier = Modifier
            .padding(horizontal = LiminSpaceSpacing.lg)
            .padding(bottom = LiminSpaceSpacing.sm),
    ) {
        SettingsRow(
            title = stringResource(R.string.settings_experimental_title),
            subtitle = stringResource(R.string.settings_experimental_subtitle),
            trailing = {
                Switch(
                    checked = state.settings.experimentalEnabled,
                    onCheckedChange = vm::onExperimentalEnabled,
                )
            },
            onClick = { vm.onExperimentalEnabled(!state.settings.experimentalEnabled) },
        )
    }
}

@Composable
private fun RootSection(status: RootStatus) {
    SectionHeader(title = stringResource(R.string.settings_section_root))
    Card(
        modifier = Modifier
            .padding(horizontal = LiminSpaceSpacing.lg)
            .padding(bottom = LiminSpaceSpacing.sm),
    ) {
        SettingsRow(
            title = stringResource(R.string.settings_root_title),
            subtitle = rootLabel(status),
        )
    }
}

@Composable
private fun rootLabel(status: RootStatus): String = when (status) {
    RootStatus.Unknown -> stringResource(R.string.settings_root_checking)
    RootStatus.Unavailable -> stringResource(R.string.settings_root_unavailable)
    is RootStatus.Available -> {
        if (!status.granted) {
            stringResource(R.string.settings_root_denied)
        } else {
            val provider = when (status.provider) {
                RootProvider.KERNELSU -> "KernelSU"
                RootProvider.MAGISK -> "Magisk"
                RootProvider.GENERIC_SU -> "su"
                RootProvider.UNKNOWN -> "root"
            }
            stringResource(R.string.settings_root_granted, provider)
        }
    }
}

@Composable
private fun AboutSection(context: android.content.Context) {
    SectionHeader(title = stringResource(R.string.settings_section_about))
    Card(
        modifier = Modifier
            .padding(horizontal = LiminSpaceSpacing.lg)
            .padding(bottom = LiminSpaceSpacing.sm),
    ) {
        val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
        Column {
            SettingsRow(
                title = stringResource(R.string.settings_about_version),
                subtitle = pkg.versionName ?: "—",
            )
            SettingsRow(
                title = stringResource(R.string.settings_about_build),
                subtitle = pkg.longVersionCode.toString(),
            )
        }
    }
}
