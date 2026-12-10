package dev.liminspace.app.overlay

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import dev.liminspace.app.R
import dev.liminspace.domain.media.MediaFile
import dev.liminspace.domain.media.SoundboardState
import dev.liminspace.domain.preset.Preset
import dev.liminspace.domain.preset.PresetOrigin
import java.text.Collator
import kotlin.math.roundToInt

private enum class OverlayTab { PRESETS, SOUNDS }
private enum class SoundSort { NAME, RECENT }

/** Real-time layers the user can arm from the floating studio. */
internal enum class OverlayLayer { DSP, AI_VOICE, AI_VIDEO, AVATAR }

internal data class OverlayLayers(
    val dsp: Boolean = false,
    val aiVoice: Boolean = false,
    val aiVideo: Boolean = false,
    val avatar: Boolean = false,
) {
    fun isOn(layer: OverlayLayer): Boolean = when (layer) {
        OverlayLayer.DSP -> dsp
        OverlayLayer.AI_VOICE -> aiVoice
        OverlayLayer.AI_VIDEO -> aiVideo
        OverlayLayer.AVATAR -> avatar
    }
}

internal val BubbleSize = 54.dp

@Composable
internal fun OverlayRoot(
    expanded: Boolean,
    engineOn: Boolean,
    engineBusy: Boolean,
    layers: OverlayLayers,
    presets: List<Preset>,
    activeId: String?,
    sounds: List<MediaFile>,
    playback: SoundboardState,
    appIcon: ImageBitmap,
    availableWidth: Dp,
    availableHeight: Dp,
    onDrag: (Float, Float) -> Unit,
    onToggleExpand: () -> Unit,
    onToggleEngine: (Boolean) -> Unit,
    onToggleLayer: (OverlayLayer) -> Unit,
    onPickPreset: (String) -> Unit,
    onPlay: (String, Int) -> Unit,
    onStop: () -> Unit,
) {
    var tab by remember { mutableStateOf(OverlayTab.PRESETS) }
    var category by remember { mutableStateOf(PresetOrigin.BUILT_IN) }
    var sort by remember { mutableStateOf(SoundSort.NAME) }
    var clipVolume by remember { mutableFloatStateOf(100f) }
    val config = LocalConfiguration.current
    val locale = config.locales.takeUnless { it.isEmpty }?.get(0) ?: java.util.Locale.getDefault()
    val compact = availableHeight < 400.dp
    val shownPresets = remember(presets, category) { presets.filter { it.origin == category } }
    val sortedSounds = remember(sounds, sort, locale) {
        val collator = Collator.getInstance(locale)
        val byName = Comparator<MediaFile> { a, b -> collator.compare(a.id, b.id) }
        when (sort) {
            SoundSort.NAME -> sounds.sortedWith(byName)
            SoundSort.RECENT -> sounds.sortedWith(
                compareByDescending<MediaFile> { it.modifiedAtMillis }.then(byName),
            )
        }
    }
    MaterialTheme(colorScheme = darkColorScheme()) {
        if (!expanded) {
            Surface(
                onClick = onToggleExpand,
                shape = CircleShape,
                color = Color.Transparent,
                modifier = Modifier.size(BubbleSize).draggable(onDrag),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Image(appIcon, stringResource(R.string.overlay_expand), Modifier.size(50.dp).clip(CircleShape))
                    Box(
                        Modifier.align(Alignment.BottomEnd).size(15.dp)
                            .background(Color.White, CircleShape).padding(2.dp)
                            .background(if (engineOn) Color(0xFF4CAF50) else Color(0xFF9E9E9E), CircleShape),
                    )
                }
            }
        } else {
            Surface(
                modifier = Modifier.width(minOf(availableWidth, if (compact) 330.dp else 300.dp))
                    .heightIn(max = availableHeight),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shadowElevation = 8.dp,
            ) {
                // The entire panel scrolls as one lazy list. A fixed-height inner list would clip
                // the controls on landscape/short displays or with a large font scale.
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    item(key = "header") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.overlay_notification_title),
                                modifier = Modifier.weight(1f).draggable(onDrag)
                                    .padding(vertical = if (compact) 2.dp else 10.dp),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            if (compact) {
                                val engineLabel = stringResource(R.string.overlay_engine)
                                Switch(
                                    checked = engineOn,
                                    enabled = !engineBusy,
                                    onCheckedChange = onToggleEngine,
                                    modifier = Modifier.semantics { contentDescription = engineLabel },
                                )
                            }
                            IconButton(onClick = onToggleExpand, modifier = Modifier.size(44.dp)) {
                                Icon(Icons.Rounded.ExpandMore, stringResource(R.string.overlay_collapse))
                            }
                        }
                    }
                    item(key = "header-divider") { HorizontalDivider() }
                    if (!compact) {
                        item(key = "engine") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Mic, null, modifier = Modifier.size(20.dp))
                                Text(
                                    stringResource(R.string.overlay_engine),
                                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Switch(checked = engineOn, enabled = !engineBusy, onCheckedChange = onToggleEngine)
                            }
                        }
                    }
                    item(key = "layers") {
                        OverlayLayerControls(layers, enabled = !engineBusy, onToggleLayer)
                    }
                    item(key = "tabs-divider") {
                        HorizontalDivider(Modifier.padding(bottom = 6.dp))
                    }
                    item(key = "tabs") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OverlayTab.entries.forEach { entry ->
                                val presetsTab = entry == OverlayTab.PRESETS
                                FilterChip(
                                    selected = tab == entry,
                                    onClick = { tab = entry },
                                    label = {
                                        Text(
                                            stringResource(
                                                if (presetsTab) R.string.overlay_presets else R.string.overlay_sounds,
                                            ),
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            if (presetsTab) Icons.Rounded.Equalizer else Icons.Rounded.MusicNote,
                                            null,
                                            Modifier.size(18.dp),
                                        )
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    when (tab) {
                        OverlayTab.PRESETS -> {
                            item(key = "origins") {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    PresetOrigin.entries.forEach { origin ->
                                        FilterChip(
                                            selected = category == origin,
                                            onClick = { category = origin },
                                            label = {
                                                Text(
                                                    stringResource(
                                                        if (origin == PresetOrigin.BUILT_IN) {
                                                            R.string.overlay_builtin
                                                        } else {
                                                            R.string.overlay_custom
                                                        },
                                                    ),
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                            if (shownPresets.isEmpty()) {
                                item(key = "no-presets") { OverlayHint(R.string.overlay_no_presets) }
                            } else {
                                items(shownPresets, key = { "preset-${it.id}" }) { preset ->
                                    val selected = preset.id == activeId
                                    Row(
                                        modifier = Modifier.fillMaxWidth()
                                            .selectable(selected, enabled = !engineBusy, role = Role.RadioButton) {
                                                onPickPreset(preset.id)
                                            }
                                            .heightIn(min = 42.dp).padding(horizontal = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            preset.displayName(locale.language),
                                            Modifier.weight(1f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (selected) {
                                            Icon(Icons.Rounded.Check, null, tint = MaterialTheme.colorScheme.primary)
                                        }
                                    }
                                }
                            }
                        }
                        OverlayTab.SOUNDS -> {
                            if (!engineOn) {
                                item(key = "sound-enable") { OverlayHint(R.string.overlay_sound_enable) }
                            }
                            if (sounds.isEmpty()) {
                                item(key = "no-sounds") { OverlayHint(R.string.overlay_no_sounds) }
                            } else {
                                item(key = "sort") {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        SoundSort.entries.forEach { entry ->
                                            FilterChip(
                                                selected = sort == entry,
                                                onClick = { sort = entry },
                                                label = {
                                                    Text(
                                                        stringResource(
                                                            if (entry == SoundSort.NAME) {
                                                                R.string.overlay_sort_name
                                                            } else {
                                                                R.string.overlay_sort_recent
                                                            },
                                                        ),
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                                item(key = "volume") {
                                    val volumeLabel = stringResource(R.string.overlay_clip_volume, clipVolume.roundToInt())
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(volumeLabel, style = MaterialTheme.typography.labelMedium)
                                        Slider(
                                            value = clipVolume,
                                            onValueChange = { clipVolume = it },
                                            valueRange = 10f..100f,
                                            steps = 8,
                                            enabled = playback == SoundboardState.Idle,
                                            modifier = Modifier.weight(1f).padding(start = 8.dp)
                                                .semantics { contentDescription = volumeLabel },
                                        )
                                    }
                                }
                                items(sortedSounds, key = { "sound-${it.id}" }) { sound ->
                                    SoundRow(
                                        sound,
                                        engineOn && !engineBusy,
                                        playback,
                                        { id -> onPlay(id, clipVolume.roundToInt()) },
                                        onStop,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayLayerControls(
    layers: OverlayLayers,
    enabled: Boolean,
    onToggleLayer: (OverlayLayer) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        OverlayLayer.entries.chunked(2).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                row.forEach { layer ->
                    val available = layer == OverlayLayer.DSP
                    FilterChip(
                        selected = layers.isOn(layer),
                        onClick = { onToggleLayer(layer) },
                        enabled = enabled && available,
                        label = {
                            Text(
                                text = if (available) {
                                    stringResource(layer.labelRes)
                                } else {
                                    stringResource(layer.labelRes) + " · " +
                                        stringResource(R.string.overlay_layer_soon)
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = {
                            Icon(layer.icon, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private val OverlayLayer.labelRes: Int
    get() = when (this) {
        OverlayLayer.DSP -> R.string.overlay_layer_dsp
        OverlayLayer.AI_VOICE -> R.string.overlay_layer_ai_voice
        OverlayLayer.AI_VIDEO -> R.string.overlay_layer_ai_video
        OverlayLayer.AVATAR -> R.string.overlay_layer_avatar
    }

private val OverlayLayer.icon
    get() = when (this) {
        OverlayLayer.DSP -> Icons.Rounded.GraphicEq
        OverlayLayer.AI_VOICE -> Icons.Rounded.AutoAwesome
        OverlayLayer.AI_VIDEO -> Icons.Rounded.Movie
        OverlayLayer.AVATAR -> Icons.Rounded.ViewInAr
    }

@Composable
private fun SoundRow(
    sound: MediaFile,
    enabled: Boolean,
    state: SoundboardState,
    onPlay: (String) -> Unit,
    onStop: () -> Unit,
) {
    val preparing = state is SoundboardState.Preparing && state.id == sound.id
    val active = preparing || (state is SoundboardState.Playing && state.id == sound.id)
    Row(Modifier.fillMaxWidth().padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(sound.displayName, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton(
            onClick = { if (active) onStop() else onPlay(sound.id) },
            enabled = active || enabled,
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (preparing) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
                Icon(
                    if (active) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    stringResource(if (active) R.string.overlay_stop_clip else R.string.overlay_play_clip, sound.displayName),
                    Modifier.size(if (preparing) 18.dp else 24.dp),
                )
            }
        }
    }
}

@Composable
private fun OverlayHint(res: Int) {
    Text(stringResource(res), Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Modifier.draggable(onDrag: (Float, Float) -> Unit): Modifier {
    val callback by rememberUpdatedState(onDrag)
    return pointerInput(Unit) {
        detectDragGestures { change, drag ->
            change.consume()
            callback(drag.x, drag.y)
        }
    }
}
