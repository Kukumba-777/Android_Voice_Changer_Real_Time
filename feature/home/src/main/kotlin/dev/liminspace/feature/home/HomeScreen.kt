package dev.liminspace.feature.home

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.liminspace.core.ui.LiminSpaceSpacing
import dev.liminspace.core.ui.components.LiminSpaceScreen
import dev.liminspace.domain.engine.EngineState
import dev.liminspace.domain.settings.AppSettings

@Composable
fun HomeScreen(
    onOpenPresets: () -> Unit,
    onOpenAvatarModels: () -> Unit,
    onOpenConfigs: () -> Unit,
    onOpenVirtualCamera: () -> Unit,
    onOpenFaceEffects: () -> Unit,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current

    // Android 13+ hides the foreground notification without this runtime permission. The service
    // still runs when it is denied, so the callback enables the window either way.
    val notificationPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        viewModel.onSetFloatingWindow(true)
    }
    val needsNotificationPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    val enableFloating: () -> Unit = {
        if (needsNotificationPermission) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.onSetFloatingWindow(true)
        }
    }

    // Returning from the "draw over other apps" settings screen: if granted, enable the window.
    val overlayPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        if (Settings.canDrawOverlays(context)) enableFloating()
    }

    val onToggleFloating: (Boolean) -> Unit = { want ->
        when {
            !want -> viewModel.onSetFloatingWindow(false)
            Settings.canDrawOverlays(context) -> enableFloating()
            else -> overlayPermLauncher.launch(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
        }
    }

    LaunchedEffect(state.transientMessage) {
        state.transientMessage?.let {
            snackbar.showSnackbar(it)
            viewModel.consumeTransient()
        }
    }

    LiminSpaceScreen(title = stringResource(R.string.home_title)) { _ ->
        Box(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = LiminSpaceSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
            ) {
                Spacer(Modifier.height(LiminSpaceSpacing.xs))
                MasterSwitchCard(state, viewModel)
                PipelineCard(state.settings, viewModel, onOpenVirtualCamera, onOpenAvatarModels)
                DSPPresetsCard(
                    activePreset = state.activePreset?.displayName(localeTag = currentLocaleTag()),
                    onClick = onOpenPresets,
                )
                HomeActionCard(
                    icon = Icons.Rounded.AutoAwesome,
                    title = stringResource(R.string.home_face_effects_title),
                    subtitle = stringResource(R.string.home_face_effects_desc),
                    value = stringResource(R.string.home_face_effects_open),
                    onClick = onOpenFaceEffects,
                )
                HomeActionCard(
                    icon = Icons.Rounded.ViewInAr,
                    title = stringResource(R.string.home_avatar_models_title),
                    subtitle = stringResource(R.string.home_avatar_models_desc),
                    value = state.settings.activeAvatarId?.substringBeforeLast('.')
                        ?: stringResource(R.string.home_coming_soon),
                    onClick = onOpenAvatarModels,
                )
                HomeActionCard(
                    icon = Icons.Rounded.Tune,
                    title = stringResource(R.string.home_configs_title),
                    subtitle = stringResource(R.string.home_configs_desc),
                    value = state.settings.activeConfigId?.substringBeforeLast('.')
                        ?: stringResource(R.string.home_coming_soon),
                    onClick = onOpenConfigs,
                )
                FloatingWindowCard(state.settings.floatingWindowEnabled, onToggleFloating)
                Spacer(Modifier.height(LiminSpaceSpacing.xxl))
            }
            SnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun MasterSwitchCard(state: HomeUiState, vm: HomeViewModel) {
    val running = state.engine is EngineState.Running
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (running) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LiminSpaceSpacing.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (running) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.surfaceContainerHighest,
                modifier = Modifier.size(52.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = if (running) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_master_switch_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(
                        if (running) R.string.home_master_switch_on
                        else R.string.home_master_switch_off,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Fixed-size slot so the card doesn't jump when the Switch (which
            // reserves a 48dp touch target) swaps to the smaller spinner.
            Box(
                modifier = Modifier.size(width = 52.dp, height = 48.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (state.isToggling) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.5.dp,
                    )
                } else {
                    val canToggle = state.engine is EngineState.Running ||
                        state.engine is EngineState.ReadyDisabled
                    Switch(
                        checked = running,
                        enabled = canToggle,
                        onCheckedChange = { vm.onToggleEngine(it) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PipelineCard(
    settings: AppSettings,
    vm: HomeViewModel,
    onOpenVirtualCamera: () -> Unit,
    onOpenAvatarModels: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = LiminSpaceSpacing.lg,
                        end = LiminSpaceSpacing.lg,
                        top = LiminSpaceSpacing.lg,
                        bottom = LiminSpaceSpacing.sm,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
            ) {
                Icon(
                    Icons.Rounded.CheckBox,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.home_pipeline_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(R.string.home_pipeline_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            PipelineToggle(
                icon = Icons.Rounded.GraphicEq,
                title = stringResource(R.string.home_pipeline_dsp),
                subtitle = stringResource(R.string.home_pipeline_dsp_desc),
                checked = settings.dspEnabled,
                onCheckedChange = vm::onDspEnabled,
            )
            HorizontalDivider(Modifier.padding(horizontal = LiminSpaceSpacing.lg))
            PipelineToggle(
                icon = Icons.Rounded.AutoAwesome,
                title = stringResource(R.string.home_pipeline_ai_voice),
                subtitle = stringResource(R.string.home_pipeline_ai_voice_desc),
                checked = settings.aiVoiceEnabled,
                onCheckedChange = vm::onAiVoiceEnabled,
                enabled = false,
                badge = stringResource(R.string.home_pipeline_ai_functions),
            )
            HorizontalDivider(Modifier.padding(horizontal = LiminSpaceSpacing.lg))
            PipelineToggle(
                icon = Icons.Rounded.Movie,
                title = stringResource(R.string.home_pipeline_ai_video),
                subtitle = stringResource(R.string.home_pipeline_ai_video_desc),
                checked = settings.aiVideoEnabled,
                onCheckedChange = vm::onAiVideoEnabled,
                enabled = true,
                badge = null,
                onClick = onOpenVirtualCamera,
            )
            HorizontalDivider(Modifier.padding(horizontal = LiminSpaceSpacing.lg))
            PipelineToggle(
                icon = Icons.Rounded.ViewInAr,
                title = stringResource(R.string.home_pipeline_avatar),
                subtitle = stringResource(R.string.home_pipeline_avatar_desc),
                checked = settings.avatarEnabled,
                onCheckedChange = vm::onAvatarEnabled,
                enabled = true,
                badge = null,
                onClick = onOpenAvatarModels,
            )
        }
    }
}

@Composable
private fun PipelineToggle(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    badge: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val contentColor = if (enabled) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onClick?.invoke() ?: onCheckedChange(!checked) }
            .padding(
                start = LiminSpaceSpacing.lg,
                end = LiminSpaceSpacing.md,
                top = LiminSpaceSpacing.sm,
                bottom = LiminSpaceSpacing.sm,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else contentColor,
                )
                if (badge != null) {
                    Spacer(Modifier.size(8.dp))
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = badge,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
            )
        }
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

@Composable
private fun DSPPresetsCard(activePreset: String?, onClick: () -> Unit) {
    HomeActionCard(
        icon = Icons.Rounded.Equalizer,
        title = stringResource(R.string.home_dsp_presets_title),
        subtitle = stringResource(R.string.home_dsp_presets_desc),
        value = activePreset ?: stringResource(R.string.home_no_preset),
        onClick = onClick,
    )
}

@Composable
private fun HomeActionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    value: String,
    onClick: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LiminSpaceSpacing.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(23.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
                modifier = Modifier
                    .weight(0.45f)
                    .padding(start = LiminSpaceSpacing.sm),
            )
            Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FloatingWindowCard(enabled: Boolean, onToggle: (Boolean) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LiminSpaceSpacing.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(23.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_floating_window_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.home_floating_window_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box(
                modifier = Modifier.size(width = 52.dp, height = 48.dp),
                contentAlignment = Alignment.Center,
            ) {
                Switch(checked = enabled, onCheckedChange = onToggle)
            }
        }
    }
}

@Composable
private fun currentLocaleTag(): String {
    val context = LocalContext.current
    val locales = context.resources.configuration.locales
    return if (locales.isEmpty) "en" else locales[0].language.ifBlank { "en" }
}
