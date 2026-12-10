package dev.liminspace.feature.files

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import dev.liminspace.core.ui.LiminSpaceSpacing
import dev.liminspace.core.ui.components.LiminSpaceScreen
import dev.liminspace.domain.media.MediaCategory
import dev.liminspace.domain.media.MediaFile
import dev.liminspace.domain.media.MediaFolder
import java.io.File
import java.text.Collator

object FilesRoute { const val path = "files" }

fun NavGraphBuilder.filesGraph() {
    composable(FilesRoute.path) { FilesScreen() }
}

private enum class FilesSection { VOICE, VIDEO }

private val voiceFolders = listOf(MediaFolder.VOICE_MODELS, MediaFolder.SOUNDS)
private val videoFolders = listOf(MediaFolder.VIDEO_MODELS, MediaFolder.AVATAR_MODELS, MediaFolder.VIDEOS)

@Composable
private fun FilesScreen(vm: FilesViewModel = hiltViewModel()) {
    var section by rememberSaveable { mutableStateOf(FilesSection.VOICE) }
    var folderName by rememberSaveable { mutableStateOf(MediaFolder.VOICE_MODELS.name) }
    val folders = if (section == FilesSection.VOICE) voiceFolders else videoFolders
    // Saved state can outlive enum changes; fall back instead of crashing on valueOf().
    val folder = folderByName(folderName).takeIf { it in folders } ?: folders.first()
    val filesByFolder = vm.files
    val files by filesByFolder.getValue(folder).collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    var showBackupMenu by remember { mutableStateOf(false) }
    var confirmRestore by rememberSaveable { mutableStateOf(false) }
    var importTargetName by rememberSaveable { mutableStateOf(MediaFolder.VOICE_MODELS.name) }
    var pendingDelete by remember { mutableStateOf<MediaFile?>(null) }
    var pendingRename by remember { mutableStateOf<MediaFile?>(null) }
    var renameText by remember { mutableStateOf("") }
    var localMessage by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        vm.import(folderByName(importTargetName), it)
    }
    val backupExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        it?.let(vm::exportBackup)
    }
    val backupRestore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let(vm::restoreBackup)
    }

    val locales = context.resources.configuration.locales
    val locale = if (locales.isEmpty) java.util.Locale.getDefault() else locales[0]
    val sorted = remember(files, locale) {
        val collator = Collator.getInstance(locale)
        files.sortedWith { a, b -> collator.compare(a.id, b.id) }
    }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message, localMessage) {
        val text = message ?: localMessage ?: return@LaunchedEffect
        snackbar.showSnackbar(text)
        if (message != null) vm.consumeMessage() else localMessage = null
    }

    fun share(file: MediaFile) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = file.mimeType()
            putExtra(Intent.EXTRA_STREAM, file.contentUri(context))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { context.startActivity(Intent.createChooser(intent, context.getString(R.string.files_share))) }
            .onFailure { localMessage = context.getString(R.string.files_open_failed) }
    }

    fun open(file: MediaFile) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(file.contentUri(context), file.mimeType())
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(Intent.createChooser(intent, context.getString(R.string.files_play)))
        } catch (e: ActivityNotFoundException) {
            localMessage = context.getString(R.string.files_open_failed)
        }
    }

    LiminSpaceScreen(
        title = stringResource(R.string.files_title),
        snackbarHost = { SnackbarHost(snackbar) },
        actions = {
            IconButton(onClick = { showBackupMenu = true }, enabled = !busy) {
                Icon(Icons.Outlined.MoreVert, stringResource(R.string.files_backup))
            }
            DropdownMenu(expanded = showBackupMenu, onDismissRequest = { showBackupMenu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.files_backup_export)) },
                    onClick = {
                        showBackupMenu = false
                        backupExport.launch("LiminSpace-backup.zip")
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.files_backup_restore)) },
                    onClick = {
                        showBackupMenu = false
                        confirmRestore = true
                    },
                )
            }
        },
    ) { _ ->
        Column(Modifier.fillMaxSize()) {
            TabRow(selectedTabIndex = section.ordinal) {
                FilesSection.entries.forEach { entry ->
                    Tab(
                        selected = section == entry,
                        onClick = {
                            section = entry
                            folderName = (if (entry == FilesSection.VOICE) voiceFolders else videoFolders)
                                .first().name
                        },
                        text = {
                            Text(
                                stringResource(
                                    if (entry == FilesSection.VOICE) R.string.files_tab_voice
                                    else R.string.files_tab_video,
                                ),
                                fontWeight = FontWeight.SemiBold,
                            )
                        },
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = LiminSpaceSpacing.lg, vertical = LiminSpaceSpacing.sm),
                horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
            ) {
                folders.forEach { entry ->
                    FilterChip(
                        selected = folder == entry,
                        onClick = { folderName = entry.name },
                        label = { Text(stringResource(entry.titleRes)) },
                        leadingIcon = {
                            Icon(entry.icon, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = LiminSpaceSpacing.lg),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
            ) {
                Text(
                    text = stringResource(folder.hintRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(
                    onClick = {
                        importTargetName = folder.name
                        picker.launch(arrayOf("*/*"))
                    },
                    enabled = !busy,
                ) {
                    Icon(Icons.Outlined.FileUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(LiminSpaceSpacing.xs))
                    Text(stringResource(R.string.files_import))
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = LiminSpaceSpacing.sm))
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = LiminSpaceSpacing.lg),
                contentPadding = PaddingValues(top = LiminSpaceSpacing.md, bottom = LiminSpaceSpacing.xxl),
                verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
            ) {
                if (sorted.isEmpty() && !busy) item {
                    EmptyState(folder)
                }
                items(sorted, key = { it.id }) { file ->
                    FileCard(
                        file = file,
                        folder = folder,
                        enabled = !busy,
                        onOpen = { open(file) },
                        onShare = { share(file) },
                        onRename = {
                            renameText = file.id
                            pendingRename = file
                        },
                        onDelete = { pendingDelete = file },
                    )
                }
            }
        }
    }

    if (confirmRestore) AlertDialog(
        onDismissRequest = { confirmRestore = false },
        title = { Text(stringResource(R.string.files_backup_restore)) },
        text = { Text(stringResource(R.string.files_backup_restore_hint)) },
        confirmButton = {
            TextButton(onClick = {
                confirmRestore = false
                backupRestore.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed"))
            }) { Text(stringResource(R.string.files_backup_choose)) }
        },
        dismissButton = {
            TextButton(onClick = { confirmRestore = false }) { Text(stringResource(android.R.string.cancel)) }
        },
    )

    pendingDelete?.let { file ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.files_delete_title)) },
            text = { Text(file.id) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    vm.delete(folder, file.id)
                }) { Text(stringResource(R.string.files_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }

    pendingRename?.let { file ->
        AlertDialog(
            onDismissRequest = { pendingRename = null },
            title = { Text(stringResource(R.string.files_rename_title)) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text(stringResource(R.string.files_rename_label)) },
                    supportingText = { Text(stringResource(R.string.files_rename_hint)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val name = renameText.trim()
                        if (name.isNotBlank()) {
                            vm.rename(folder, file.id, name)
                            pendingRename = null
                        }
                    },
                    enabled = renameText.isNotBlank(),
                ) { Text(stringResource(R.string.files_rename)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRename = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileCard(
    file: MediaFile,
    folder: MediaFolder,
    enabled: Boolean,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val playable = folder.category == MediaCategory.AUDIO || folder.category == MediaCategory.VIDEO
    val context = LocalContext.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                enabled = enabled,
                onClick = { if (playable) onOpen() },
                onLongClick = { menu = true },
            ),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = LiminSpaceSpacing.md, end = LiminSpaceSpacing.xs, top = LiminSpaceSpacing.md, bottom = LiminSpaceSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.md),
        ) {
            Surface(
                shape = RoundedCornerShape(13.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = folder.icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(23.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = file.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (file.extension.isNotEmpty()) {
                        Spacer(Modifier.width(LiminSpaceSpacing.sm))
                        Text(
                            text = file.extension.uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = Formatter.formatFileSize(context, file.sizeBytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                IconButton(onClick = { menu = true }, enabled = enabled) {
                    Icon(Icons.Outlined.MoreVert, stringResource(R.string.files_actions))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (playable) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.files_play)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.PlayArrow,
                                    contentDescription = null,
                                )
                            },
                            onClick = {
                                menu = false
                                onOpen()
                            },
                        )
                        HorizontalDivider()
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_share)) },
                        leadingIcon = { Icon(Icons.Outlined.Share, contentDescription = null) },
                        onClick = {
                            menu = false
                            onShare()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_rename)) },
                        leadingIcon = { Icon(Icons.Outlined.DriveFileRenameOutline, contentDescription = null) },
                        onClick = {
                            menu = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(R.string.files_delete),
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Outlined.DeleteOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            menu = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyState(folder: MediaFolder) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = LiminSpaceSpacing.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(LiminSpaceSpacing.sm),
    ) {
        Icon(
            Icons.Outlined.FolderOpen,
            contentDescription = null,
            modifier = Modifier.size(52.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(stringResource(R.string.files_empty), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(folder.hintRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun MediaFile.mimeType(): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase()) ?: "application/octet-stream"

private fun MediaFile.contentUri(context: Context): Uri = FileProvider.getUriForFile(
    context,
    "${context.packageName}.fileprovider",
    File(absolutePath),
)

private fun folderByName(name: String?): MediaFolder =
    MediaFolder.entries.firstOrNull { it.name == name } ?: MediaFolder.VOICE_MODELS

private val MediaFolder.titleRes: Int
    get() = when (this) {
        MediaFolder.VOICE_MODELS, MediaFolder.VIDEO_MODELS -> R.string.files_models
        MediaFolder.SOUNDS -> R.string.files_sounds
        MediaFolder.AVATAR_MODELS -> R.string.files_avatar_models
        MediaFolder.VIDEOS -> R.string.files_videos
    }

private val MediaFolder.hintRes: Int
    get() = when (this) {
        MediaFolder.VOICE_MODELS -> R.string.files_models_hint
        MediaFolder.SOUNDS -> R.string.files_sounds_hint
        MediaFolder.VIDEO_MODELS -> R.string.files_video_models_hint
        MediaFolder.AVATAR_MODELS -> R.string.files_avatar_models_hint
        MediaFolder.VIDEOS -> R.string.files_videos_hint
    }

private val MediaFolder.icon: ImageVector
    get() = when (category) {
        MediaCategory.AI_MODEL -> Icons.Rounded.AutoAwesome
        MediaCategory.AUDIO -> Icons.Rounded.AudioFile
        MediaCategory.MODEL_3D -> Icons.Rounded.ViewInAr
        MediaCategory.VIDEO -> Icons.Rounded.Movie
    }
