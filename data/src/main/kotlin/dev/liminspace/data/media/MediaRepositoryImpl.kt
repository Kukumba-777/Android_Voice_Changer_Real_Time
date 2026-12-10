package dev.liminspace.data.media

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.core.common.LiminSpacePaths
import dev.liminspace.core.common.R
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.common.result.UserMessage
import dev.liminspace.domain.converter.VoiceModelFile
import dev.liminspace.domain.media.MediaFile
import dev.liminspace.domain.media.MediaFolder
import dev.liminspace.domain.media.MediaRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MediaRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dispatchers: DispatcherProvider,
) : MediaRepository {
    private val entries = MediaFolder.entries.associateWith { MutableStateFlow<List<MediaFile>>(emptyList()) }
    private val lock = Mutex()

    override fun observe(folder: MediaFolder) = flow {
        refresh(folder)
        emitAll(entries.getValue(folder))
    }

    override suspend fun refresh(folder: MediaFolder) = withContext(dispatchers.io) {
        lock.withLock { scan(folder) }
    }

    override suspend fun import(folder: MediaFolder, name: String, open: () -> InputStream) = edit(folder) {
        val safeName = safeName(name)
        if (!isLibraryName(folder, safeName)) throw ImportError(R.string.error_media_file_type)
        val dir = directory(folder)
        if (!dir.isDirectory && !dir.mkdirs()) throw ImportError(R.string.error_media_io)
        val destination = File(dir, safeName)
        if (destination.exists()) throw ImportError(R.string.error_media_exists)
        val temporary = File.createTempFile(".import-", ".tmp", dir)
        try {
            val limit = maxBytes(folder)
            val scope = currentCoroutineContext()
            var total = 0L
            open().use { input ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        scope.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > limit) throw ImportError(R.string.error_media_too_large)
                        output.write(buffer, 0, count)
                    }
                }
            }
            if (total == 0L) throw ImportError(R.string.error_media_file_type)
            when (folder) {
                MediaFolder.SOUNDS -> validateMedia(temporary, "audio/")
                MediaFolder.VIDEOS -> validateMedia(temporary, "video/")
                else -> Unit
            }
            scope.ensureActive()
            if (!temporary.renameTo(destination)) throw ImportError(R.string.error_media_io)
            destination.toMediaFile()
        } finally {
            temporary.delete()
        }
    }

    override suspend fun rename(folder: MediaFolder, id: String, newName: String) = edit(folder) {
        val safeName = safeName(newName)
        if (safeName == id) return@edit
        if (!isLibraryName(folder, safeName)) throw ImportError(R.string.error_media_file_type)
        val dir = directory(folder)
        val source = dir.listFiles()?.firstOrNull { it.isFile && !it.isHidden && it.name == id }
            ?: throw ImportError(R.string.error_media_missing)
        val target = File(dir, safeName)
        if (target.exists()) throw ImportError(R.string.error_media_exists)
        if (!source.renameTo(target)) throw ImportError(R.string.error_media_io)
    }

    override suspend fun delete(folder: MediaFolder, id: String) = edit(folder) {
        val file = directory(folder).listFiles()?.firstOrNull { it.isFile && !it.isHidden && it.name == id }
            ?: throw ImportError(R.string.error_media_missing)
        if (!file.delete()) throw ImportError(R.string.error_media_io)
    }

    internal suspend fun <T> withLibraryFiles(action: suspend (Map<MediaFolder, List<MediaFile>>) -> T): T =
        lock.withLock { action(MediaFolder.entries.associateWith(::listFiles)) }

    internal data class RestoreFile(val folder: MediaFolder, val name: String, val copyTo: suspend (File) -> Unit)

    /** Validate and stage every file before publishing; never replace an existing library file. */
    internal suspend fun restoreFiles(files: List<RestoreFile>, saveMetadata: suspend () -> Unit) = lock.withLock {
        val staged = mutableListOf<Pair<File, File>>()
        val added = mutableListOf<File>()
        try {
            for (file in files) {
                if (!isLibraryName(file.folder, file.name)) throw ImportError(R.string.error_media_file_type)
                val dir = directory(file.folder)
                if (!dir.isDirectory && !dir.mkdirs()) throw ImportError(R.string.error_media_io)
                val target = File(dir, file.name)
                // Stage even collisions so corrupt entries are still rejected before applying metadata.
                val temporary = File.createTempFile(".restore-", ".tmp", dir)
                staged.add(temporary to target)
                file.copyTo(temporary)
                when (file.folder) {
                    MediaFolder.SOUNDS -> validateMedia(temporary, "audio/")
                    MediaFolder.VIDEOS -> validateMedia(temporary, "video/")
                    else -> Unit
                }
            }
            currentCoroutineContext().ensureActive()
            for ((temporary, target) in staged) {
                if (target.exists()) continue
                if (!temporary.renameTo(target)) throw ImportError(R.string.error_media_io)
                added.add(target)
            }
            withContext(NonCancellable) { saveMetadata() }
        } catch (e: Exception) {
            added.forEach { it.delete() }
            throw e
        } finally {
            staged.forEach { (temporary, _) -> temporary.delete() }
            MediaFolder.entries.forEach(::scan)
        }
    }

    private fun baseDirectory(): File = context.getExternalFilesDir(null) ?: context.filesDir

    private fun directory(folder: MediaFolder): File = when (folder) {
        // Keep existing manually-installed ONNX models visible to the converter.
        MediaFolder.VOICE_MODELS -> File(baseDirectory(), LiminSpacePaths.APP_MODELS_DIR)
        MediaFolder.SOUNDS -> File(context.filesDir, LiminSpacePaths.APP_SOUNDS_DIR)
        MediaFolder.VIDEO_MODELS -> File(baseDirectory(), LiminSpacePaths.APP_VIDEO_MODELS_DIR)
        MediaFolder.AVATAR_MODELS -> File(baseDirectory(), LiminSpacePaths.APP_AVATARS_DIR)
        MediaFolder.VIDEOS -> File(baseDirectory(), LiminSpacePaths.APP_VIDEOS_DIR)
    }

    private fun listFiles(folder: MediaFolder) = directory(folder).listFiles().orEmpty()
            .filter { it.isFile && !it.isHidden && isAllowedName(folder, it.name) }
            .map { it.toMediaFile() }

    private fun File.toMediaFile() = MediaFile(name, absolutePath, length(), lastModified())

    private fun scan(folder: MediaFolder) {
        entries.getValue(folder).value = listFiles(folder)
    }

    private suspend fun <T> edit(folder: MediaFolder, action: suspend () -> T): LiminSpaceResult<T> =
        withContext(dispatchers.io) {
            lock.withLock {
                try {
                    val result = action()
                    scan(folder)
                    LiminSpaceResult.Success(result)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ImportError) {
                    LiminSpaceResult.Failure(LiminSpaceError.Io("Media import rejected", e, UserMessage(e.messageRes)))
                } catch (e: Exception) {
                    LiminSpaceResult.Failure(LiminSpaceError.Io("Media library operation failed", e))
                }
            }
        }

    private fun validateMedia(file: File, mimePrefix: String) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            if ((0 until extractor.trackCount).none {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true
                }) throw ImportError(R.string.error_media_file_type)
        } catch (e: Exception) {
            throw ImportError(R.string.error_media_file_type)
        } finally {
            extractor.release()
        }
    }

    private class ImportError(val messageRes: Int) : Exception()

    internal companion object {
        private val VIDEO_MODEL_EXTENSIONS = setOf(
            "onnx", "tflite", "gguf", "safetensors", "pth", "pt", "ckpt", "bin",
        )
        private val AVATAR_EXTENSIONS = setOf(
            // Filament's gltfio supports glTF 2.0 / GLB; VRM is glTF with the
            // VRM extension, so both VRM 0.x and VRM 1.0 load through it.
            "vrm", "glb", "gltf",
            // 2D face/bust overlays used by the ANIME_FACE and CHARACTER_2D styles.
            "png", "webp", "jpg", "jpeg",
        )
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "ts", "flv", "ogv", "mts",
        )
        private const val MODEL_MAX_BYTES = 1L shl 30

        fun maxBytes(folder: MediaFolder): Long = when (folder) {
            MediaFolder.SOUNDS, MediaFolder.VIDEOS -> Long.MAX_VALUE
            else -> MODEL_MAX_BYTES
        }

        fun isLibraryName(folder: MediaFolder, name: String): Boolean {
            if (name.isBlank() || name.startsWith('.') || name.toByteArray().size > 240 ||
                '/' in name || '\\' in name || name.any { it.isISOControl() }
            ) return false
            return isAllowedName(folder, name)
        }

        private fun isAllowedName(folder: MediaFolder, name: String): Boolean {
            val extension = name.substringAfterLast('.', "").lowercase()
            return when (folder) {
                MediaFolder.VOICE_MODELS -> VoiceModelFile.isModel(name)
                MediaFolder.SOUNDS -> extension.isNotEmpty()
                MediaFolder.VIDEO_MODELS -> extension in VIDEO_MODEL_EXTENSIONS
                MediaFolder.AVATAR_MODELS -> extension in AVATAR_EXTENSIONS
                MediaFolder.VIDEOS -> extension in VIDEO_EXTENSIONS
            }
        }

        fun safeName(name: String): String = name.substringAfterLast('/').substringAfterLast('\\').trim()
            .replace(Regex("[\\p{Cntrl}]"), "_")
    }
}
