package dev.liminspace.feature.studio

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.liminspace.core.ui.LiminSpaceSpacing
import dev.liminspace.core.ui.components.LiminSpaceScreen
import dev.liminspace.domain.media.MediaFile
import dev.liminspace.domain.settings.AvatarBackground
import dev.liminspace.engine.vcam.VcamHostStatus

@Composable
internal fun StudioAvatarScreen(
    onBack: () -> Unit,
    viewModel: StudioViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val avatars by viewModel.avatars.collectAsStateWithLifecycle()
    val selectedModel = avatars.firstOrNull { it.id == settings.activeAvatarId }
    val preview by viewModel.preview.collectAsStateWithLifecycle()
    val previewBusy by viewModel.previewBusy.collectAsStateWithLifecycle()
    val previewError by viewModel.previewError.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val vcamStatus by viewModel.vcamStatus.collectAsStateWithLifecycle()
    val hostVisibility by viewModel.hostVisibility.collectAsStateWithLifecycle()
    val visibilityBusy by viewModel.visibilityBusy.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showCameraTest by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(viewModel::import) }

    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.consumeMessage()
        }
    }

    LiminSpaceScreen(
        title = stringResource(R.string.studio_avatars_title),
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.studio_back))
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = LiminSpaceSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.lg),
        ) {
            Spacer(Modifier.height(LiminSpaceSpacing.sm))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = { importLauncher.launch(arrayOf("*/*")) },
                    enabled = !busy,
                ) {
                    Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.studio_avatar_import))
                }
                Text(
                    text = stringResource(R.string.studio_avatar_import_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }

            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())

            if (selectedModel != null) {
                SectionTitle(stringResource(R.string.studio_avatar_background_title))
                Row(horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm)) {
                    AvatarBackground.entries.forEach { background ->
                        FilterChip(
                            selected = settings.avatarBackground == background,
                            onClick = { viewModel.selectBackground(background) },
                            label = { Text(stringResource(background.labelRes)) },
                        )
                    }
                }
                Text(
                    text = stringResource(
                        if (settings.avatarBackground == AvatarBackground.CAMERA) {
                            R.string.studio_avatar_background_face_hint
                        } else {
                            R.string.studio_avatar_background_character_hint
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(LiminSpaceSpacing.lg),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.lg),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.studio_avatar_mirror_title),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = stringResource(R.string.studio_avatar_mirror_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.avatarMirror,
                        onCheckedChange = viewModel::setMirror,
                    )
                }
            }

            VirtualCameraCard(
                enabled = settings.virtualCameraEnabled,
                busy = busy,
                canEnable = selectedModel != null && preview != null && !previewBusy,
                status = vcamStatus,
                hostVisible = hostVisibility,
                visibilityBusy = visibilityBusy,
                onToggle = viewModel::setVirtualCameraEnabled,
                onFixVisibility = viewModel::makeHostVisible,
                onTest = selectedModel?.let { { showCameraTest = true } },
            )

            SectionTitle(stringResource(R.string.studio_avatar_models_title))
            if (avatars.isEmpty()) {
                Text(
                    text = stringResource(R.string.studio_avatar_models_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                avatars.forEach { file ->
                    AvatarRow(
                        file = file,
                        selected = file.id == settings.activeAvatarId,
                        onClick = { viewModel.selectAvatar(file) },
                    )
                }
            }
            if (selectedModel != null) {
                PositionSlider(
                    label = stringResource(R.string.studio_avatar_position_x),
                    value = settings.avatarPositionX,
                    onValueChange = { viewModel.setAvatarPosition(it, settings.avatarPositionY) },
                    valueRange = -2f..2f,
                )
                PositionSlider(
                    label = stringResource(R.string.studio_avatar_position_y),
                    value = settings.avatarPositionY,
                    onValueChange = { viewModel.setAvatarPosition(settings.avatarPositionX, it) },
                    valueRange = -2f..2f,
                )
                PositionSlider(
                    label = stringResource(R.string.studio_avatar_light),
                    value = (settings.avatarLightIntensity - 0.1f) / 7.9f * 2f - 1f,
                    onValueChange = {
                        viewModel.setAvatarLightIntensity(0.1f + (it + 1f) * 3.95f)
                    },
                )
                PositionSlider(
                    label = stringResource(R.string.studio_avatar_distance),
                    value = (settings.avatarCameraDistance - 0.3f) / 2.7f * 2f - 1f,
                    onValueChange = {
                        viewModel.setAvatarCameraDistance(0.3f + (it + 1f) * 1.35f)
                    },
                )
                PreviewCard(preview, previewBusy, previewError)
            }
            Spacer(Modifier.height(LiminSpaceSpacing.xxl))
        }
    }
    if (showCameraTest && selectedModel != null) {
        StudioCameraTest(selectedModel.avatarConfig(settings), onClose = { showCameraTest = false })
    }
}

@Composable
private fun PositionSlider(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float> = -1f..1f,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Slider(value = value, onValueChange = onValueChange, valueRange = valueRange, steps = 199)
    }
}

@Composable
private fun PreviewCard(
    preview: androidx.compose.ui.graphics.ImageBitmap?,
    previewBusy: Boolean,
    previewError: Boolean,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(4f / 3f),
            contentAlignment = Alignment.Center,
        ) {
            if (preview != null) {
                Image(
                    bitmap = preview,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (!previewBusy) {
                Text(
                    text = stringResource(
                        if (previewError) R.string.studio_avatar_preview_failed else R.string.studio_avatar_preview_empty,
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(LiminSpaceSpacing.xl),
                )
            }
            if (previewBusy) {
                CircularProgressIndicator()
            }
        }
    }
}

@Composable
private fun VirtualCameraCard(
    enabled: Boolean,
    busy: Boolean,
    canEnable: Boolean,
    status: VcamHostStatus,
    hostVisible: Boolean?,
    visibilityBusy: Boolean,
    onToggle: (Boolean) -> Unit,
    onFixVisibility: () -> Unit,
    onTest: (() -> Unit)?,
) {
    var showVisibilityDialog by remember { mutableStateOf(false) }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier.padding(LiminSpaceSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
            ) {
                Icon(
                    Icons.Rounded.Videocam,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.studio_avatar_vcam_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(R.string.studio_avatar_vcam_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggle,
                    enabled = !busy && (enabled || canEnable),
                )
            }
            Text(
                text = stringResource(status.labelRes(), status.labelArg()),
                style = MaterialTheme.typography.bodySmall,
                color = when (status) {
                    is VcamHostStatus.Error -> MaterialTheme.colorScheme.error
                    is VcamHostStatus.Active -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text(
                text = stringResource(R.string.studio_avatar_vcam_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledTonalButton(onClick = { onTest?.invoke() }, enabled = onTest != null) {
                Text(stringResource(R.string.studio_camera_test_title))
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
            ) {
                Icon(
                    Icons.Rounded.Visibility,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = if (hostVisible == false) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Text(
                    text = stringResource(R.string.studio_avatar_vcam_visibility_title) + ": " +
                        stringResource(
                            when (hostVisible) {
                                true -> R.string.studio_avatar_vcam_visibility_visible
                                false -> R.string.studio_avatar_vcam_visibility_hidden
                                null -> R.string.studio_avatar_vcam_visibility_unknown
                            },
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hostVisible == false) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f),
                )
                if (hostVisible != true) {
                    TextButton(
                        onClick = { showVisibilityDialog = true },
                        enabled = !visibilityBusy,
                    ) {
                        if (visibilityBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Text(stringResource(R.string.studio_avatar_vcam_visibility_fix))
                        }
                    }
                }
            }
        }
    }
    if (showVisibilityDialog) {
        AlertDialog(
            onDismissRequest = { showVisibilityDialog = false },
            title = {
                Text(stringResource(R.string.studio_avatar_vcam_visibility_dialog_title))
            },
            text = {
                Text(stringResource(R.string.studio_avatar_vcam_visibility_dialog_message))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showVisibilityDialog = false
                        onFixVisibility()
                    },
                ) {
                    Text(stringResource(R.string.studio_avatar_vcam_visibility_fix))
                }
            },
            dismissButton = {
                TextButton(onClick = { showVisibilityDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun AvatarRow(file: MediaFile, selected: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    val isImage = file.extension.lowercase() in IMAGE_EXTENSIONS
    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = LiminSpaceSpacing.lg, vertical = LiminSpaceSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
        ) {
            Icon(
                imageVector = if (isImage) Icons.Rounded.Image else Icons.Rounded.ViewInAr,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = file.id,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${Formatter.formatFileSize(context, file.sizeBytes)} · " +
                        file.extension.uppercase(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            RadioButton(selected = selected, onClick = onClick)
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private val AvatarBackground.labelRes: Int
    get() = when (this) {
        AvatarBackground.CAMERA -> R.string.studio_avatar_background_camera
        AvatarBackground.GRADIENT -> R.string.studio_avatar_background_gradient
    }

private fun VcamHostStatus.labelRes(): Int = when (this) {
    VcamHostStatus.Idle -> R.string.studio_avatar_vcam_status_idle
    VcamHostStatus.Listening -> R.string.studio_avatar_vcam_status_listening
    is VcamHostStatus.Active -> R.string.studio_avatar_vcam_status_active
    is VcamHostStatus.Error -> R.string.studio_avatar_vcam_status_error
}

private fun VcamHostStatus.labelArg(): String = when (this) {
    is VcamHostStatus.Active -> "$targetPackage · ${width}×$height · ${fps} fps"
    is VcamHostStatus.Error -> message
    else -> ""
}

private val IMAGE_EXTENSIONS = setOf("png", "webp", "jpg", "jpeg")
