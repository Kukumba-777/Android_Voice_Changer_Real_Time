package dev.avcrt.feature.converter

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.avcrt.core.ui.AvcrtSpacing
import dev.avcrt.core.ui.components.AvcrtScreen
import dev.avcrt.domain.converter.ConversionEngine
import dev.avcrt.domain.converter.LlvcSampleRates
import dev.avcrt.domain.converter.LiveConversionStatus
import dev.avcrt.domain.converter.VoiceInferenceBackend
import dev.avcrt.domain.converter.VoiceModelFile
import dev.avcrt.domain.converter.isRunning
import kotlin.math.roundToInt

@Composable
fun ConverterScreen(
    viewModel: ConverterViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val live by viewModel.systemStatus.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) viewModel.record() else viewModel.onPermissionDenied() }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importModel(uri)
    }
    val referenceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.registerMeanVc2Reference(uri)
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) viewModel.exportSelectedModel(uri)
    }
    var downloadUrl by rememberSaveable { mutableStateOf("") }
    var downloadName by rememberSaveable { mutableStateOf("") }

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

    AvcrtScreen(title = stringResource(R.string.converter_title)) { _ ->
        Box(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(AvcrtSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(AvcrtSpacing.lg),
            ) {
                val idle = state.phase == ConverterPhase.IDLE
                val liveRunning = live.isRunning
                val canEdit = idle && !liveRunning

                // 1 — models
                Card(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(AvcrtSpacing.lg),
                        verticalArrangement = Arrangement.spacedBy(AvcrtSpacing.sm),
                    ) {
                        Text(stringResource(R.string.converter_models_header), style = MaterialTheme.typography.titleMedium)
                        EnginePicker(state.engine, canEdit, viewModel::selectEngine)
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
                            ModelPicker(stringResource(R.string.converter_pick_encoder),
                                state.voices.filter { VoiceModelFile.isEncoderCandidate(it.id) }, state.selectedEncoderId,
                                canEdit, viewModel::selectEncoder)
                        }
                        if (state.voiceOptions.isEmpty()) {
                            Text(
                                    stringResource(when (state.engine) {
                                        ConversionEngine.RVC -> R.string.converter_no_voices
                                        ConversionEngine.LLVC -> R.string.converter_no_llvc
                                        ConversionEngine.MEANVC2 -> R.string.converter_no_meanvc2
                                    }),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        ModelPicker(stringResource(R.string.converter_pick_voice),
                            state.voiceOptions, state.selectedVoiceId, canEdit, viewModel::selectVoice)
                        if (state.engine == ConversionEngine.MEANVC2) {
                            Text(stringResource(R.string.converter_meanvc2_reference_hint), style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(onClick = { referenceLauncher.launch(arrayOf("audio/*", "application/octet-stream")) }, enabled = canEdit) {
                                Text(stringResource(R.string.converter_meanvc2_reference))
                            }
                            if (state.registeringReference) {
                                val percent = state.referenceDownloadPercent
                                Text(if (percent == null) stringResource(R.string.converter_meanvc2_preparing)
                                else stringResource(R.string.converter_meanvc2_downloading, percent))
                            }
                        }
                        OutlinedButton(onClick = { importLauncher.launch(arrayOf("*/*")) }, enabled = idle && !liveRunning) {
                            Text(stringResource(R.string.converter_import))
                        }
                        OutlinedButton(onClick = { state.selectedVoiceId?.let { exportLauncher.launch(it) } }, enabled = canEdit && state.selectedVoiceId != null) {
                            Text(stringResource(R.string.converter_export))
                        }
                        OutlinedTextField(downloadUrl, { downloadUrl = it }, Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.converter_download_url)) }, singleLine = true)
                        OutlinedTextField(downloadName, { downloadName = it }, Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.converter_download_name)) }, singleLine = true)
                        OutlinedButton(onClick = { viewModel.downloadModel(downloadUrl, downloadName) },
                            enabled = idle && !liveRunning && downloadUrl.isNotBlank()) {
                            Text(stringResource(R.string.converter_download))
                        }
                        if (state.phase == ConverterPhase.TRANSFERRING) CircularProgressIndicator()
                    }
                }

                // 2 — record your voice
                Card(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(AvcrtSpacing.lg),
                        verticalArrangement = Arrangement.spacedBy(AvcrtSpacing.sm),
                    ) {
                        Text(stringResource(R.string.converter_record_header), style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(AvcrtSpacing.sm)) {
                            if (state.phase == ConverterPhase.RECORDING) {
                                Button(onClick = { viewModel.stopRecord() }) {
                                    Text(stringResource(R.string.converter_stop))
                                }
                            } else {
                                Button(onClick = { startRecording() }, enabled = idle && !liveRunning) {
                                    Text(stringResource(R.string.converter_record))
                                }
                            }
                            OutlinedButton(
                                onClick = { viewModel.playOriginal() },
                                enabled = state.hasRecording && idle,
                            ) {
                                Text(stringResource(R.string.converter_play_original))
                            }
                        }
                    }
                }

                // 3 — transpose (key)
                if (state.engine.supportsTranspose) Card(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(AvcrtSpacing.lg),
                        verticalArrangement = Arrangement.spacedBy(AvcrtSpacing.xs),
                    ) {
                        Text(
                            stringResource(R.string.converter_transpose, state.transpose),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Slider(
                            value = state.transpose.toFloat(),
                            onValueChange = { viewModel.setTranspose(it.roundToInt()) },
                            valueRange = -12f..12f,
                            steps = 23,
                            enabled = idle && !liveRunning,
                        )
                        if (state.engine == ConversionEngine.MEANVC2) {
                            Text(stringResource(R.string.converter_meanvc2_pitch_hint), style = MaterialTheme.typography.bodySmall)
                            Text(stringResource(R.string.converter_meanvc2_steps, state.meanVc2Steps), style = MaterialTheme.typography.titleMedium)
                            Slider(
                                value = state.meanVc2Steps.toFloat(),
                                onValueChange = { viewModel.setMeanVc2Steps(it.roundToInt()) },
                                valueRange = 1f..3f,
                                steps = 1,
                                enabled = canEdit,
                            )
                            Text(stringResource(R.string.converter_meanvc2_steps_hint), style = MaterialTheme.typography.bodySmall)
                            Text(stringResource(R.string.converter_meanvc2_language_hint), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }

                // 4 — convert
                Button(
                    onClick = { viewModel.convert() },
                    enabled = canEdit && state.modelsReady && state.hasRecording,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.phase == ConverterPhase.CONVERTING) {
                        CircularProgressIndicator(Modifier.height(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(AvcrtSpacing.sm))
                        Text(stringResource(R.string.converter_converting))
                    } else {
                        Text(stringResource(R.string.converter_convert))
                    }
                }

                // 5 — result
                if (state.hasResult) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AvcrtSpacing.sm),
                    ) {
                        Button(
                            onClick = { viewModel.playResult() },
                            enabled = idle,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.converter_play_result))
                        }
                        OutlinedButton(
                            onClick = { viewModel.saveResult() },
                            enabled = idle,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.converter_save))
                        }
                    }
                }

                // 6 — system capture
                Card(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(AvcrtSpacing.lg),
                        verticalArrangement = Arrangement.spacedBy(AvcrtSpacing.sm),
                    ) {
                        Text(stringResource(R.string.converter_live_header, state.engine.label), style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(R.string.converter_live_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val backend = when (val status = live) {
                            is LiveConversionStatus.WaitingForCapture -> status.backend
                            is LiveConversionStatus.Converting -> status.backend
                            else -> null
                        }
                        when (val status = live) {
                            LiveConversionStatus.Preparing -> Text(stringResource(R.string.converter_live_preparing))
                            is LiveConversionStatus.WaitingForCapture -> Text(stringResource(R.string.converter_live_waiting))
                            is LiveConversionStatus.Converting -> Text(stringResource(R.string.converter_live_active))
                            is LiveConversionStatus.Failed -> Text(status.message, color = MaterialTheme.colorScheme.error)
                            LiveConversionStatus.Idle -> Unit
                        }
                        if (state.engine == ConversionEngine.RVC) {
                            val detail = when (backend) {
                                VoiceInferenceBackend.CPU -> R.string.converter_rvc_live_cpu
                                VoiceInferenceBackend.HEXAGON_INT8 -> R.string.converter_rvc_live_hexagon
                                null -> R.string.converter_rvc_live_backend_hint
                            }
                            Text(stringResource(detail), style = MaterialTheme.typography.bodySmall)
                        }
                        if (liveRunning) {
                            Button(onClick = { viewModel.toggleLive() }) {
                                Text(stringResource(R.string.converter_live_stop))
                            }
                        } else {
                            Button(
                                onClick = viewModel::toggleLive,
                                enabled = canEdit && state.modelsReady,
                            ) {
                                Text(stringResource(R.string.converter_live))
                            }
                        }
                    }
                }
            }

            SnackbarHost(snackbar, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun EnginePicker(engine: ConversionEngine, enabled: Boolean, select: (ConversionEngine) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled) {
            Text(stringResource(R.string.converter_engine, engine.label))
        }
        DropdownMenu(expanded && enabled, onDismissRequest = { expanded = false }) {
            ConversionEngine.entries.forEach { option ->
                DropdownMenuItem(text = { Text(option.label) }, onClick = { expanded = false; select(option) })
            }
        }
    }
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
private fun ModelPicker(label: String, models: List<VoiceOption>, selected: String?, enabled: Boolean, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled && models.isNotEmpty()) {
            val name = models.firstOrNull { it.id == selected }?.name
            Text(if (name == null) label else "$label: $name", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded && enabled, onDismissRequest = { expanded = false }) {
            models.forEach { model ->
                DropdownMenuItem(text = { Text(model.name) }, onClick = { expanded = false; select(model.id) })
            }
        }
    }
}
