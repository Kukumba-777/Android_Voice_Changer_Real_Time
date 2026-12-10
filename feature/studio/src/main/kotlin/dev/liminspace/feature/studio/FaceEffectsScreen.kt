package dev.liminspace.feature.studio

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.liminspace.core.ui.LiminSpaceSpacing
import dev.liminspace.core.ui.components.LiminSpaceScreen
import dev.liminspace.domain.settings.FaceWarpEffect

@Composable
internal fun FaceEffectsScreen(
    onBack: () -> Unit,
    viewModel: StudioViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    LiminSpaceScreen(
        title = stringResource(R.string.studio_face_effects_title),
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.studio_back))
            }
        },
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = LiminSpaceSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.lg),
        ) {
            Spacer(Modifier.height(LiminSpaceSpacing.sm))
            Text(
                stringResource(R.string.studio_face_effects_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm)) {
                FaceWarpEffect.entries.chunked(2).forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
                    ) {
                        row.forEach { effect ->
                            FilterChip(
                                selected = settings.faceWarpEffect == effect,
                                onClick = { viewModel.setFaceWarpEffect(effect) },
                                label = { Text(stringResource(effect.labelRes())) },
                            )
                        }
                    }
                }
            }
            Text(
                stringResource(R.string.studio_face_effects_intensity),
                style = MaterialTheme.typography.bodyMedium,
            )
            Slider(
                value = settings.faceWarpIntensity,
                onValueChange = viewModel::setFaceWarpIntensity,
                valueRange = 0f..1f,
                steps = 99,
                enabled = settings.faceWarpEffect != FaceWarpEffect.NONE,
            )
        }
    }
}

private fun FaceWarpEffect.labelRes(): Int = when (this) {
    FaceWarpEffect.NONE -> R.string.studio_face_effect_none
    FaceWarpEffect.SLIM -> R.string.studio_face_effect_slim
    FaceWarpEffect.WIDE -> R.string.studio_face_effect_wide
    FaceWarpEffect.PINCH -> R.string.studio_face_effect_pinch
    FaceWarpEffect.BIG_EYES -> R.string.studio_face_effect_big_eyes
}
