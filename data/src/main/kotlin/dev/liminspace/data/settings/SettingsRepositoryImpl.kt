package dev.liminspace.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.datastore.SettingsDataStore
import dev.liminspace.domain.settings.AppLocale
import dev.liminspace.domain.settings.AppSettings
import dev.liminspace.domain.settings.AvatarBackground
import dev.liminspace.domain.settings.AvatarStyle
import dev.liminspace.domain.settings.FaceWarpEffect
import dev.liminspace.domain.settings.SettingsRepository
import dev.liminspace.domain.settings.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import javax.inject.Inject
import javax.inject.Singleton

/**
 * DataStore-backed settings store.
 *
 * The mapping between domain enums and on-disk strings is the only place that
 * knows the wire format. Adding a new field = add a key here + extend
 * [AppSettings].
 */
@Singleton
class SettingsRepositoryImpl @Inject constructor(
    @SettingsDataStore private val dataStore: DataStore<Preferences>,
    private val dispatchers: DispatcherProvider,
) : SettingsRepository {

    private val settingsScope = CoroutineScope(SupervisorJob() + dispatchers.io)

    private val settingsFlow: StateFlow<AppSettings> = dataStore.data
        .map { prefs -> prefs.toAppSettings() }
        .stateIn(
            scope = settingsScope,
            started = SharingStarted.Eagerly,
            initialValue = AppSettings(),
        )

    override fun observe(): Flow<AppSettings> = settingsFlow

    override fun snapshot(): AppSettings = settingsFlow.value

    override suspend fun setThemeMode(mode: ThemeMode): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_THEME_MODE] = mode.name
    }

    override suspend fun setUseDynamicColor(enabled: Boolean): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_USE_DYNAMIC_COLOR] = enabled
    }

    override suspend fun setLocale(locale: AppLocale): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_LOCALE] = locale.name
    }

    override suspend fun setEngineEnabled(enabled: Boolean): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_ENGINE_ENABLED] = enabled
    }

    override suspend fun setAutoEnableOnLaunch(enabled: Boolean): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_AUTO_ENABLE_ON_LAUNCH] = enabled
    }

    override suspend fun setActivePresetId(id: String?): LiminSpaceResult<Unit> = mutate { prefs ->
        if (id == null) prefs.remove(KEY_ACTIVE_PRESET) else prefs[KEY_ACTIVE_PRESET] = id
    }

    override suspend fun setExperimentalEnabled(enabled: Boolean): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_EXPERIMENTAL] = enabled
    }

    override suspend fun setFloatingWindowEnabled(enabled: Boolean): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_FLOATING_WINDOW] = enabled
    }

    override suspend fun setDspEnabled(enabled: Boolean): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_DSP_ENABLED] = enabled
    }

    override suspend fun setAiVoiceEnabled(enabled: Boolean): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_AI_VOICE_ENABLED] = enabled
    }

    override suspend fun setAiVideoEnabled(enabled: Boolean): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_AI_VIDEO_ENABLED] = enabled
    }

    override suspend fun setAvatarEnabled(enabled: Boolean): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_AVATAR_ENABLED] = enabled
    }

    override suspend fun setActiveAvatarId(id: String?): LiminSpaceResult<Unit> = mutate { prefs ->
        if (id == null) prefs.remove(KEY_ACTIVE_AVATAR) else prefs[KEY_ACTIVE_AVATAR] = id
    }

    override suspend fun setAvatarStyle(style: AvatarStyle): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_AVATAR_STYLE] = style.name
    }

    override suspend fun setAvatarBackground(background: AvatarBackground): LiminSpaceResult<Unit> =
        mutate { prefs -> prefs[KEY_AVATAR_BACKGROUND] = background.name }

    override suspend fun setAvatarMirror(enabled: Boolean): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_AVATAR_MIRROR] = enabled
    }

    override suspend fun setAvatarPosition(x: Float, y: Float): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_AVATAR_POSITION_X] = x.coerceIn(-2f, 2f)
        prefs[KEY_AVATAR_POSITION_Y] = y.coerceIn(-2f, 2f)
    }

    override suspend fun setAvatarLightIntensity(intensity: Float): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_AVATAR_LIGHT] = intensity.coerceIn(0.1f, 8f)
    }

    override suspend fun setAvatarCameraDistance(distance: Float): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_AVATAR_DISTANCE] = distance.coerceIn(0.3f, 3f)
    }

    override suspend fun setFaceWarpEffect(effect: FaceWarpEffect): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_FACE_WARP_EFFECT] = effect.name
    }

    override suspend fun setFaceWarpIntensity(intensity: Float): LiminSpaceResult<Unit> = mutate { prefs ->
        prefs[KEY_FACE_WARP_INTENSITY] = intensity.coerceIn(0f, 1f)
    }

    override suspend fun setVirtualCameraEnabled(enabled: Boolean): LiminSpaceResult<Unit> =
        mutate { prefs -> prefs[KEY_VCAM_ENABLED] = enabled }

    override suspend fun setActiveConfigId(id: String?): LiminSpaceResult<Unit> = mutate { prefs ->
        if (id == null) prefs.remove(KEY_ACTIVE_CONFIG) else prefs[KEY_ACTIVE_CONFIG] = id
    }

    internal fun readSettings(prefs: Preferences): AppSettings = prefs.toAppSettings()

    // Restore UI preferences, not engine state, permissions or startup actions.
    internal fun restorePreferences(
        prefs: MutablePreferences,
        themeMode: ThemeMode,
        useDynamicColor: Boolean,
        locale: AppLocale,
        experimentalEnabled: Boolean,
    ) {
        prefs[KEY_THEME_MODE] = themeMode.name
        prefs[KEY_USE_DYNAMIC_COLOR] = useDynamicColor
        prefs[KEY_LOCALE] = locale.name
        prefs[KEY_EXPERIMENTAL] = experimentalEnabled
    }

    private fun Preferences.toAppSettings(): AppSettings = AppSettings(
        themeMode = this[KEY_THEME_MODE]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
            ?: ThemeMode.SYSTEM,
        useDynamicColor = this[KEY_USE_DYNAMIC_COLOR] ?: true,
        locale = this[KEY_LOCALE]?.let { runCatching { AppLocale.valueOf(it) }.getOrNull() }
            ?: AppLocale.SYSTEM,
        engineEnabled = this[KEY_ENGINE_ENABLED] ?: false,
        autoEnableOnLaunch = this[KEY_AUTO_ENABLE_ON_LAUNCH] ?: false,
        activePresetId = this[KEY_ACTIVE_PRESET],
        experimentalEnabled = this[KEY_EXPERIMENTAL] ?: false,
        floatingWindowEnabled = this[KEY_FLOATING_WINDOW] ?: false,
        dspEnabled = this[KEY_DSP_ENABLED] ?: true,
        aiVoiceEnabled = this[KEY_AI_VOICE_ENABLED] ?: false,
        aiVideoEnabled = this[KEY_AI_VIDEO_ENABLED] ?: false,
        avatarEnabled = this[KEY_AVATAR_ENABLED] ?: false,
        activeAvatarId = this[KEY_ACTIVE_AVATAR],
        avatarStyle = this[KEY_AVATAR_STYLE]
            ?.let { runCatching { AvatarStyle.valueOf(it) }.getOrNull() }
            ?: AvatarStyle.ANIME_FACE,
        avatarBackground = this[KEY_AVATAR_BACKGROUND]
            ?.let { runCatching { AvatarBackground.valueOf(it) }.getOrNull() }
            ?: AvatarBackground.CAMERA,
        avatarMirror = this[KEY_AVATAR_MIRROR] ?: true,
        avatarPositionX = this[KEY_AVATAR_POSITION_X] ?: 0f,
        avatarPositionY = this[KEY_AVATAR_POSITION_Y] ?: 0f,
        avatarLightIntensity = this[KEY_AVATAR_LIGHT] ?: 1f,
        avatarCameraDistance = this[KEY_AVATAR_DISTANCE] ?: 1f,
        faceWarpEffect = this[KEY_FACE_WARP_EFFECT]
            ?.let { runCatching { FaceWarpEffect.valueOf(it) }.getOrNull() }
            ?: FaceWarpEffect.NONE,
        faceWarpIntensity = this[KEY_FACE_WARP_INTENSITY] ?: 0.65f,
        virtualCameraEnabled = this[KEY_VCAM_ENABLED] ?: false,
        activeConfigId = this[KEY_ACTIVE_CONFIG],
    )

    private suspend inline fun mutate(crossinline block: (MutablePreferences) -> Unit): LiminSpaceResult<Unit> =
        runCatching {
            dataStore.edit { block(it) }
            LiminSpaceResult.Success(Unit)
        }.getOrElse { LiminSpaceResult.Failure(LiminSpaceError.Io("DataStore edit failed", it)) }

    /** Used by Hilt's eager-singletons to pre-warm the snapshot before MainActivity reads it. */
    fun primeBlocking() {
        runBlocking { settingsFlow.value }
    }

    private companion object {
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_USE_DYNAMIC_COLOR = booleanPreferencesKey("use_dynamic_color")
        val KEY_LOCALE = stringPreferencesKey("locale")
        val KEY_ENGINE_ENABLED = booleanPreferencesKey("engine_enabled")
        val KEY_AUTO_ENABLE_ON_LAUNCH = booleanPreferencesKey("auto_enable_on_launch")
        val KEY_ACTIVE_PRESET = stringPreferencesKey("active_preset_id")
        val KEY_EXPERIMENTAL = booleanPreferencesKey("experimental_enabled")
        val KEY_FLOATING_WINDOW = booleanPreferencesKey("floating_window_enabled")
        val KEY_DSP_ENABLED = booleanPreferencesKey("pipeline_dsp_enabled")
        val KEY_AI_VOICE_ENABLED = booleanPreferencesKey("pipeline_ai_voice_enabled")
        val KEY_AI_VIDEO_ENABLED = booleanPreferencesKey("pipeline_ai_video_enabled")
        val KEY_AVATAR_ENABLED = booleanPreferencesKey("pipeline_avatar_enabled")
        val KEY_ACTIVE_AVATAR = stringPreferencesKey("active_avatar_id")
        val KEY_AVATAR_STYLE = stringPreferencesKey("avatar_style")
        val KEY_AVATAR_BACKGROUND = stringPreferencesKey("avatar_background")
        val KEY_AVATAR_MIRROR = booleanPreferencesKey("avatar_mirror")
        val KEY_AVATAR_POSITION_X = floatPreferencesKey("avatar_position_x")
        val KEY_AVATAR_POSITION_Y = floatPreferencesKey("avatar_position_y")
        val KEY_AVATAR_LIGHT = floatPreferencesKey("avatar_light_intensity")
        val KEY_AVATAR_DISTANCE = floatPreferencesKey("avatar_camera_distance")
        val KEY_FACE_WARP_EFFECT = stringPreferencesKey("face_warp_effect")
        val KEY_FACE_WARP_INTENSITY = floatPreferencesKey("face_warp_intensity")
        val KEY_VCAM_ENABLED = booleanPreferencesKey("virtual_camera_enabled")
        val KEY_ACTIVE_CONFIG = stringPreferencesKey("active_config_id")
    }
}
