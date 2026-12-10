package dev.liminspace.domain.preset

import dev.liminspace.core.common.result.LiminSpaceResult
import kotlinx.coroutines.flow.Flow

interface PresetRepository {

    /** All presets — built-in + user custom, sorted with built-in first. */
    fun observeAll(): Flow<List<Preset>>

    /** ID of the currently active preset, or null when none is selected. */
    fun observeActive(): Flow<String?>

    suspend fun setActive(id: String?): LiminSpaceResult<Unit>

    suspend fun upsertCustom(preset: Preset): LiminSpaceResult<Unit>

    suspend fun delete(id: String): LiminSpaceResult<Unit>

    /** Returns the bundled defaults — used on first launch / reset. */
    suspend fun builtIns(): List<Preset>
}
