package dev.liminspace.domain.settings

import dev.liminspace.core.common.result.LiminSpaceResult
import kotlinx.coroutines.flow.Flow

interface SettingsRepository {

    fun observe(): Flow<AppSettings>

    /**
     * Cheap synchronous read of the last cached settings. Use only when a Flow
     * is impractical (e.g. setting the initial Compose state before the first
     * Flow emission lands).
     */
    fun snapshot(): AppSettings

    suspend fun setThemeMode(mode: ThemeMode): LiminSpaceResult<Unit>
    suspend fun setUseDynamicColor(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setLocale(locale: AppLocale): LiminSpaceResult<Unit>
    suspend fun setEngineEnabled(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setAutoEnableOnLaunch(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setActivePresetId(id: String?): LiminSpaceResult<Unit>
    suspend fun setExperimentalEnabled(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setFloatingWindowEnabled(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setDspEnabled(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setAiVoiceEnabled(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setAiVideoEnabled(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setAvatarEnabled(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setActiveAvatarId(id: String?): LiminSpaceResult<Unit>
    suspend fun setAvatarStyle(style: AvatarStyle): LiminSpaceResult<Unit>
    suspend fun setAvatarBackground(background: AvatarBackground): LiminSpaceResult<Unit>
    suspend fun setAvatarMirror(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setAvatarPosition(x: Float, y: Float): LiminSpaceResult<Unit>
    suspend fun setAvatarLightIntensity(intensity: Float): LiminSpaceResult<Unit>
    suspend fun setAvatarCameraDistance(distance: Float): LiminSpaceResult<Unit>
    suspend fun setFaceWarpEffect(effect: FaceWarpEffect): LiminSpaceResult<Unit>
    suspend fun setFaceWarpIntensity(intensity: Float): LiminSpaceResult<Unit>
    suspend fun setVirtualCameraEnabled(enabled: Boolean): LiminSpaceResult<Unit>
    suspend fun setActiveConfigId(id: String?): LiminSpaceResult<Unit>
}
