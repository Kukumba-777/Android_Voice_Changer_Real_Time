package dev.liminspace.domain.media

import dev.liminspace.core.common.result.LiminSpaceResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.InputStream

/**
 * Every managed media bucket. [category] drives presentation (icon, hint) while the data layer owns
 * the accepted extensions and on-disk location.
 */
enum class MediaFolder(val category: MediaCategory) {
    /** ContentVec encoders, RVC packages, LLVC graphs and MeanVC2 voices. */
    VOICE_MODELS(MediaCategory.AI_MODEL),
    SOUNDS(MediaCategory.AUDIO),
    /** AI video models reserved for the video pipeline. */
    VIDEO_MODELS(MediaCategory.AI_MODEL),
    /** 2D/3D character assets (VRM, glTF, FBX, …). */
    AVATAR_MODELS(MediaCategory.MODEL_3D),
    /** Clips for the video pipeline. */
    VIDEOS(MediaCategory.VIDEO),
}

enum class MediaCategory { AI_MODEL, AUDIO, MODEL_3D, VIDEO }

/** A file managed by the in-app media library. */
data class MediaFile(
    val id: String,
    val absolutePath: String,
    val sizeBytes: Long,
    val modifiedAtMillis: Long,
) {
    /** Name without its final extension, e.g. `my_voice` for `my_voice.rvcpack`. */
    val displayName: String get() = id.substringBeforeLast('.', id)

    /** Final extension without the dot, or an empty string when the name has none. */
    val extension: String get() = id.substringAfterLast('.', "")
}

interface MediaRepository {
    fun observe(folder: MediaFolder): Flow<List<MediaFile>>
    suspend fun refresh(folder: MediaFolder)
    /** Opens and closes the source on IO and returns the stored entry with its final name. */
    suspend fun import(folder: MediaFolder, name: String, open: () -> InputStream): LiminSpaceResult<MediaFile>
    suspend fun rename(folder: MediaFolder, id: String, newName: String): LiminSpaceResult<Unit>
    suspend fun delete(folder: MediaFolder, id: String): LiminSpaceResult<Unit>
}

sealed interface SoundboardState {
    data object Idle : SoundboardState
    data class Preparing(val id: String) : SoundboardState
    data class Playing(val id: String) : SoundboardState
}

interface Soundboard {
    val state: StateFlow<SoundboardState>
    suspend fun play(id: String, clipVolumePercent: Int = 100): LiminSpaceResult<Unit>
    suspend fun stop(): LiminSpaceResult<Unit>
}
