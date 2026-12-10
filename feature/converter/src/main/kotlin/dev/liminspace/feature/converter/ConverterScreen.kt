package dev.liminspace.feature.converter

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.liminspace.core.ui.LiminSpaceSpacing
import dev.liminspace.core.ui.components.LiminSpaceScreen
import dev.liminspace.domain.converter.ConversionEngine
import dev.liminspace.domain.converter.LlvcSampleRates
import dev.liminspace.domain.converter.LiveConversionStatus
import dev.liminspace.domain.converter.VoiceInferenceBackend
import dev.liminspace.domain.converter.VoiceModelFile
import dev.liminspace.domain.converter.isRunning
import kotlin.math.roundToInt

private enum class AiTab { VOICE, VIDEO }

@Composable
fun ConverterScreen(
    onOpenAvatarModels: () -> Unit,
    startOnVideo: Boolean = false,
    viewModel: ConverterViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val live by viewModel.systemStatus.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    var tab by rememberSaveable(startOnVideo) {
        mutableStateOf(if (startOnVideo) AiTab.VIDEO else AiTab.VOICE)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) viewModel.record() else viewModel.onPermissionDenied() }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importModel(uri)
    }
    val referenceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.registerMeanVc2Reference(uri)
    }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri != null) viewModel.exportSelectedModel(uri)
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.consumeMessage()
        }
    }

    val startRecording = {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) viewModel.record() else permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    LiminSpaceScreen(
        title = stringResource(R.string.converter_title),
        snackbarHost = { SnackbarHost(snackbar) },
    ) { _ ->
        Column(Modifier.fillMaxSize()) {
            TabRow(selectedTabIndex = tab.ordinal) {
                Tab(
                    selected = tab == AiTab.VOICE,
                    onClick = { tab = AiTab.VOICE },
                    text = { Text(stringResource(R.string.converter_tab_voice), fontWeight = FontWeight.SemiBold) },
                    icon = { Icon(Icons.Rounded.GraphicEq, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
                Tab(
                    selected = tab == AiTab.VIDEO,
                    onClick = { tab = AiTab.VIDEO },
                    text = { Text(stringResource(R.string.converter_tab_video), fontWeight = FontWeight.SemiBold) },
                    icon = { Icon(Icons.Rounded.Movie, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
            }
            when (tab) {
                AiTab.VOICE -> AiVoiceTab(
                    state = state,
                    live = live,
                    viewModel = viewModel,
                    onStartRecording = startRecording,
                    onImport = { importLauncher.launch(arrayOf("*/*")) },
                    onReference = { referenceLauncher.launch(arrayOf("audio/*", "application/octet-stream")) },
                    onExport = {
                        state.selectedVoiceId?.let { exportLauncher.launch(it) }
                    },
                )
                AiTab.VIDEO -> AiVideoTab(onOpenAvatarModels)
            }
        }
    }
}

@Composable
private fun AiVoiceTab(
    state: ConverterUiState,
    live: LiveConversionStatus,
    viewModel: ConverterViewModel,
    onStartRecording: () -> Unit,
    onImport: () -> Unit,
    onReference: () -> Unit,
    onExport: () -> Unit,
) {
    val idle = state.phase == ConverterPhase.IDLE
    val liveRunning = live.isRunning
    val canEdit = idle && !liveRunning
    var showTransfer by rememberSaveable { mutableStateOf(false) }
    var downloadUrl by rememberSaveable { mutableStateOf("") }
    var downloadName by rememberSaveable { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = LiminSpaceSpacing.lg,
            end = LiminSpaceSpacing.lg,
            top = LiminSpaceSpacing.lg,
            bottom = LiminSpaceSpacing.xxxl,
        ),
        verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
    ) {
        item { LiveHeroCard(state, live, liveRunning, canEdit, viewModel) }
        item {
            VoiceModelCard(
                state = state,
                canEdit = canEdit,
                viewModel = viewModel,
                onImport = onImport,
                onExport = onExport,
                onReference = onReference,
                showTransfer = showTransfer,
                onToggleTransfer = { showTransfer = !showTransfer },
                downloadUrl = downloadUrl,
                onDownloadUrl = { downloadUrl = it },
                downloadName = downloadName,
                onDownloadName = { downloadName = it },
            )
        }
        item {
            VoiceLabCard(
                state = state,
                canEdit = canEdit,
                idle = idle,
                viewModel = viewModel,
                onStartRecording = onStartRecording,
            )
        }
    }
}

@Composable
private fun LiveHeroCard(
    state: ConverterUiState,
    live: LiveConversionStatus,
    liveRunning: Boolean,
    canEdit: Boolean,
    viewModel: ConverterViewModel,
) {
    val gradient = Brush.linearGradient(
        listOf(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.tertiaryContainer,
        ),
    )
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color.Transparent),
    ) {
        Box(Modifier.background(gradient)) {
            Column(
                modifier = Modifier.padding(LiminSpaceSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                        modifier = Modifier.size(46.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.Bolt,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(LiminSpaceSpacing.md))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.converter_hero_title),
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            text = stringResource(R.string.converter_hero_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Text(
                            text = state.engine.label,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    text = liveStatusText(live, state.modelsReady),
                    style = MaterialTheme.typography.bodyMedium,
                    color = when (live) {
                        is LiveConversionStatus.Failed -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
                if (live is LiveConversionStatus.Preparing) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                val backend = when (live) {
                    is LiveConversionStatus.WaitingForCapture -> live.backend
                    is LiveConversionStatus.Converting -> live.backend
                    else -> null
                }
                if (state.engine == ConversionEngine.RVC && backend != null) {
                    Text(
                        text = stringResource(
                            when (backend) {
                                VoiceInferenceBackend.CPU -> R.string.converter_rvc_live_cpu
                                VoiceInferenceBackend.HEXAGON_INT8 -> R.string.converter_rvc_live_hexagon
                            },
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(
                    onClick = viewModel::toggleLive,
                    enabled = liveRunning || (canEdit && state.modelsReady),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        if (liveRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(LiminSpaceSpacing.sm))
                    Text(stringResource(if (liveRunning) R.string.converter_live_stop else R.string.converter_live))
                }
            }
        }
    }
}

@Composable
private fun VoiceModelCard(
    state: ConverterUiState,
    canEdit: Boolean,
    viewModel: ConverterViewModel,
    onImport: () -> Unit,
    onExport: () -> Unit,
    onReference: () -> Unit,
    showTransfer: Boolean,
    onToggleTransfer: () -> Unit,
    downloadUrl: String,
    onDownloadUrl: (String) -> Unit,
    downloadName: String,
    onDownloadName: (String) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LiminSpaceSpacing.lg)
                .animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
        ) {
            SectionTitle(
                icon = Icons.Rounded.AutoAwesome,
                title = stringResource(R.string.converter_models_header),
                subtitle = stringResource(R.string.converter_models_subtitle),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.xs),
            ) {
                ConversionEngine.entries.forEach { engine ->
                    FilterChip(
                        selected = state.engine == engine,
                        onClick = { viewModel.selectEngine(engine) },
                        label = { Text(engine.label) },
                        enabled = canEdit,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            if (state.engine == ConversionEngine.LLVC) {
                LlvcRatePicker(state.llvcSampleRate, canEdit, viewModel::selectLlvcRate)
            }
            if (state.engine.needsContentVec) {
                if (state.selectedEncoderId == null) {
                    Text(
                        stringResource(R.string.converter_models_missing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                ModelPicker(
                    label = stringResource(R.string.converter_pick_encoder),
                    models = state.voices.filter { VoiceModelFile.isEncoderCandidate(it.id) },
                    selected = state.selectedEncoderId,
                    enabled = canEdit,
                    select = viewModel::selectEncoder,
                )
            }
            if (state.voiceOptions.isEmpty()) {
                Text(
                    stringResource(
                        when (state.engine) {
                            ConversionEngine.RVC -> R.string.converter_no_voices
                            ConversionEngine.LLVC -> R.string.converter_no_llvc
                            ConversionEngine.MEANVC2 -> R.string.converter_no_meanvc2
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ModelPicker(
                label = stringResource(R.string.converter_pick_voice),
                models = state.voiceOptions,
                selected = state.selectedVoiceId,
                enabled = canEdit,
                select = viewModel::selectVoice,
            )
            if (state.engine == ConversionEngine.MEANVC2) {
                Text(
                    stringResource(R.string.converter_meanvc2_reference_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onReference, enabled = canEdit) {
                    Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(LiminSpaceSpacing.sm))
                    Text(stringResource(R.string.converter_meanvc2_reference))
                }
                if (state.registeringReference) {
                    val percent = state.referenceDownloadPercent
                    Text(
                        if (percent == null) stringResource(R.string.converter_meanvc2_preparing)
                        else stringResource(R.string.converter_meanvc2_downloading, percent),
                    )
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
            ) {
                OutlinedButton(onClick = onImport, enabled = canEdit, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(LiminSpaceSpacing.xs))
                    Text(stringResource(R.string.converter_import))
                }
                OutlinedButton(
                    onClick = onExport,
                    enabled = canEdit && state.selectedVoiceId != null,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(LiminSpaceSpacing.xs))
                    Text(stringResource(R.string.converter_export_short))
                }
            }
            TextButton(onClick = onToggleTransfer) {
                Icon(
                    if (showTransfer) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                )
                Spacer(Modifier.width(LiminSpaceSpacing.xs))
                Text(stringResource(R.string.converter_download))
            }
            if (showTransfer) {
                OutlinedTextField(
                    value = downloadUrl,
                    onValueChange = onDownloadUrl,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.converter_download_url)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = downloadName,
                    onValueChange = onDownloadName,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.converter_download_name)) },
                    singleLine = true,
                )
                Button(
                    onClick = { viewModel.downloadModel(downloadUrl, downloadName) },
                    enabled = canEdit && downloadUrl.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.converter_download))
                }
            }
            if (state.phase == ConverterPhase.TRANSFERRING) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun VoiceLabCard(
    state: ConverterUiState,
    canEdit: Boolean,
    idle: Boolean,
    viewModel: ConverterViewModel,
    onStartRecording: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LiminSpaceSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
        ) {
            SectionTitle(
                icon = Icons.Rounded.GraphicEq,
                title = stringResource(R.string.converter_record_header),
                subtitle = stringResource(R.string.converter_lab_subtitle),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
            ) {
                if (state.phase == ConverterPhase.RECORDING) {
                    Button(onClick = viewModel::stopRecord, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(LiminSpaceSpacing.xs))
                        Text(stringResource(R.string.converter_stop))
                    }
                } else {
                    Button(
                        onClick = onStartRecording,
                        enabled = idle && !viewModel.systemStatus.value.isRunning,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(LiminSpaceSpacing.xs))
                        Text(stringResource(R.string.converter_record))
                    }
                }
                OutlinedButton(
                    onClick = viewModel::playOriginal,
                    enabled = state.hasRecording && idle,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(LiminSpaceSpacing.xs))
                    Text(stringResource(R.string.converter_play_original))
                }
            }
            if (state.phase == ConverterPhase.RECORDING) {
                Text(
                    stringResource(R.string.converter_recording_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (state.engine.supportsTranspose) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(
                        text = stringResource(R.string.converter_pitch_short),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f).padding(start = LiminSpaceSpacing.xs),
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = stringResource(R.string.converter_semitones, state.transpose),
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(horizontal = LiminSpaceSpacing.sm, vertical = 4.dp),
                        )
                    }
                }
                Slider(
                    value = state.transpose.toFloat(),
                    onValueChange = { viewModel.setTranspose(it.roundToInt()) },
                    valueRange = -12f..12f,
                    steps = 23,
                    enabled = canEdit,
                )
                if (state.engine == ConversionEngine.MEANVC2) {
                    Text(
                        stringResource(R.string.converter_meanvc2_pitch_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.converter_meanvc2_steps, state.meanVc2Steps),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = state.meanVc2Steps.toFloat(),
                        onValueChange = { viewModel.setMeanVc2Steps(it.roundToInt()) },
                        valueRange = 1f..3f,
                        steps = 1,
                        enabled = canEdit,
                    )
                    Text(
                        stringResource(R.string.converter_meanvc2_steps_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.converter_meanvc2_language_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(
                onClick = viewModel::convert,
                enabled = canEdit && state.modelsReady && state.hasRecording,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.phase == ConverterPhase.CONVERTING) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(LiminSpaceSpacing.sm))
                    Text(stringResource(R.string.converter_converting))
                } else {
                    Icon(Icons.Rounded.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(LiminSpaceSpacing.sm))
                    Text(stringResource(R.string.converter_convert))
                }
            }
            if (state.hasResult) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
                ) {
                    Button(onClick = viewModel::playResult, enabled = idle, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(LiminSpaceSpacing.xs))
                        Text(stringResource(R.string.converter_play_result))
                    }
                    OutlinedButton(onClick = viewModel::saveResult, enabled = idle, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(LiminSpaceSpacing.xs))
                        Text(stringResource(R.string.converter_save_short))
                    }
                }
            }
        }
    }
}

@Composable
private fun AiVideoTab(onOpenAvatarModels: () -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = LiminSpaceSpacing.lg,
            end = LiminSpaceSpacing.lg,
            top = LiminSpaceSpacing.xl,
            bottom = LiminSpaceSpacing.xxxl,
        ),
        verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
    ) {
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(LiminSpaceSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
                ) {
                    Text(stringResource(R.string.converter_video_title), style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = stringResource(R.string.converter_video_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onOpenAvatarModels) {
                        Text(stringResource(R.string.converter_video_open_studio))
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(icon: ImageVector, title: String, subtitle: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(21.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun liveStatusText(live: LiveConversionStatus, modelsReady: Boolean): String = when (live) {
    LiveConversionStatus.Idle -> stringResource(
        if (modelsReady) R.string.converter_live_ready else R.string.converter_live_need_model,
    )
    LiveConversionStatus.Preparing -> stringResource(R.string.converter_live_preparing)
    is LiveConversionStatus.WaitingForCapture -> stringResource(R.string.converter_live_waiting)
    is LiveConversionStatus.Converting -> stringResource(R.string.converter_live_active)
    is LiveConversionStatus.Failed -> live.message
}

@Composable
private fun LlvcRatePicker(rate: Int, enabled: Boolean, select: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled) {
            Text(stringResource(R.string.converter_llvc_rate, rate / 1000))
        }
        DropdownMenu(expanded && enabled, onDismissRequest = { expanded = false }) {
            LlvcSampleRates.supported.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.converter_llvc_rate, option / 1000)) },
                    onClick = { expanded = false; select(option) },
                )
            }
        }
    }
}

private val ConversionEngine.label: String
    get() = if (this == ConversionEngine.MEANVC2) "MeanVC2" else name

@Composable
private fun ModelPicker(
    label: String,
    models: List<VoiceOption>,
    selected: String?,
    enabled: Boolean,
    select: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled && models.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            val name = models.firstOrNull { it.id == selected }?.name
            Text(
                text = if (name == null) label else "$label: $name",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(expanded && enabled, onDismissRequest = { expanded = false }) {
            models.forEach { model ->
                DropdownMenuItem(
                    text = { Text(model.name) },
                    onClick = { expanded = false; select(model.id) },
                )
            }
        }
    }
}
