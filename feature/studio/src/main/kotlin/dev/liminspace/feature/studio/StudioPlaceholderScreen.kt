package dev.liminspace.feature.studio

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.liminspace.core.ui.LiminSpaceSpacing
import dev.liminspace.core.ui.components.LiminSpaceScreen

@Composable
internal fun StudioPlaceholderScreen(
    kind: StudioKind,
    onBack: () -> Unit,
    viewModel: StudioViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val active = when (kind) {
        StudioKind.AVATAR_MODELS -> settings.activeAvatarId
        StudioKind.CONFIGS -> settings.activeConfigId
    }

    LiminSpaceScreen(
        title = stringResource(kind.titleRes),
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.studio_back))
            }
        },
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = LiminSpaceSpacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(LiminSpaceSpacing.xxl))
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(104.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = kind.icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(48.dp),
                    )
                }
            }
            Spacer(Modifier.height(LiminSpaceSpacing.lg))
            Text(
                text = stringResource(kind.titleRes),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(LiminSpaceSpacing.sm))
            Text(
                text = stringResource(kind.descriptionRes),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(LiminSpaceSpacing.xl))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(LiminSpaceSpacing.lg),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
                ) {
                    Icon(
                        Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.studio_active_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = active ?: stringResource(R.string.studio_none_selected),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
            }
            Spacer(Modifier.height(LiminSpaceSpacing.lg))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                ),
            ) {
                Column(
                    modifier = Modifier.padding(LiminSpaceSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
                    ) {
                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(20.dp))
                        Text(stringResource(R.string.studio_planned_title), style = MaterialTheme.typography.titleSmall)
                    }
                    kind.plannedFeatures.forEach { feature ->
                        Text(
                            text = "• ${stringResource(feature)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(LiminSpaceSpacing.xxl))
        }
    }
}

private val StudioKind.titleRes: Int
    get() = when (this) {
        StudioKind.AVATAR_MODELS -> R.string.studio_avatars_title
        StudioKind.CONFIGS -> R.string.studio_configs_title
    }

private val StudioKind.descriptionRes: Int
    get() = when (this) {
        StudioKind.AVATAR_MODELS -> R.string.studio_avatars_description
        StudioKind.CONFIGS -> R.string.studio_configs_description
    }

private val StudioKind.icon: ImageVector
    get() = when (this) {
        StudioKind.AVATAR_MODELS -> Icons.Rounded.ViewInAr
        StudioKind.CONFIGS -> Icons.Rounded.Tune
    }

private val StudioKind.plannedFeatures: List<Int>
    get() = when (this) {
        StudioKind.AVATAR_MODELS -> listOf(
            R.string.studio_avatars_feature_import,
            R.string.studio_avatars_feature_lipsync,
            R.string.studio_avatars_feature_preview,
        )
        StudioKind.CONFIGS -> listOf(
            R.string.studio_configs_feature_save,
            R.string.studio_configs_feature_apps,
            R.string.studio_configs_feature_switch,
        )
    }
