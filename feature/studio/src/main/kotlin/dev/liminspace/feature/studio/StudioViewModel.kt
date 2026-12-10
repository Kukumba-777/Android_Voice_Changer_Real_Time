package dev.liminspace.feature.studio

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.core.common.R as CommonR
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.common.result.userText
import dev.liminspace.core.root.RootAccess
import dev.liminspace.core.root.RootStatus
import dev.liminspace.domain.media.MediaFile
import dev.liminspace.domain.media.MediaFolder
import dev.liminspace.domain.media.MediaRepository
import dev.liminspace.domain.settings.AppSettings
import dev.liminspace.domain.settings.AvatarBackground
import dev.liminspace.domain.settings.AvatarStyle
import dev.liminspace.domain.settings.FaceWarpEffect
import dev.liminspace.domain.settings.SettingsRepository
import dev.liminspace.engine.avatar.render.AvatarProcessor
import dev.liminspace.engine.avatar.render.AvatarRuntimeConfig
import dev.liminspace.engine.vcam.VcamHostStatus
import dev.liminspace.engine.vcam.VcamHub
import dev.liminspace.engine.vcam.VcamProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.UUID
import javax.inject.Inject

@OptIn(FlowPreview::class)
@HiltViewModel
class StudioViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val library: MediaRepository,
    private val settingsRepository: SettingsRepository,
    private val rootAccess: RootAccess,
    private val dispatchers: DispatcherProvider,
) : ViewModel() {

    val settings: StateFlow<AppSettings> = settingsRepository.observe()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), AppSettings())

    val avatars: StateFlow<List<MediaFile>> = library.observe(MediaFolder.AVATAR_MODELS)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val vcamStatus: StateFlow<VcamHostStatus> = VcamHub.status

    private val _preview = MutableStateFlow<ImageBitmap?>(null)
    val preview = _preview.asStateFlow()

    private val _previewBusy = MutableStateFlow(false)
    val previewBusy = _previewBusy.asStateFlow()

    private val _previewError = MutableStateFlow(false)
    val previewError = _previewError.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message = _message.asStateFlow()

    private val _hostVisibility = MutableStateFlow<Boolean?>(null)
    val hostVisibility = _hostVisibility.asStateFlow()

    private val _visibilityBusy = MutableStateFlow(false)
    val visibilityBusy = _visibilityBusy.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                avatars,
                settings,
            ) { files, currentSettings ->
                files.firstOrNull { it.id == currentSettings.activeAvatarId } to currentSettings
            }
                .distinctUntilChanged()
                .debounce(250L)
                .collect { (file, currentSettings) ->
                    generatePreview(file, currentSettings)
                }
        }
        refreshHostVisibility()
    }

    fun selectAvatar(file: MediaFile) {
        viewModelScope.launch {
            settingsRepository.setActiveAvatarId(file.id)
            settingsRepository.setAvatarStyle(
                if (isImage(file)) AvatarStyle.CHARACTER_2D else AvatarStyle.MODEL_3D,
            )
        }
    }

    fun selectBackground(background: AvatarBackground) {
        viewModelScope.launch { settingsRepository.setAvatarBackground(background) }
    }

    fun setMirror(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAvatarMirror(enabled) }
    }

    fun setAvatarPosition(x: Float, y: Float) {
        viewModelScope.launch { settingsRepository.setAvatarPosition(x, y) }
    }

    fun setAvatarLightIntensity(intensity: Float) {
        viewModelScope.launch { settingsRepository.setAvatarLightIntensity(intensity) }
    }

    fun setAvatarCameraDistance(distance: Float) {
        viewModelScope.launch { settingsRepository.setAvatarCameraDistance(distance) }
    }

    fun setFaceWarpEffect(effect: FaceWarpEffect) {
        viewModelScope.launch { settingsRepository.setFaceWarpEffect(effect) }
    }

    fun setFaceWarpIntensity(intensity: Float) {
        viewModelScope.launch { settingsRepository.setFaceWarpIntensity(intensity) }
    }

    fun import(uri: Uri) {
        if (_busy.value) return
        _busy.value = true
        viewModelScope.launch {
            try {
                val name = withContext(dispatchers.io) {
                    context.contentResolver.query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                } ?: throw IOException("No display name")
                when (
                    val result = library.import(MediaFolder.AVATAR_MODELS, name) {
                        context.contentResolver.openInputStream(uri)
                            ?: throw IOException("Cannot open document")
                    }
                ) {
                    is LiminSpaceResult.Success -> {
                        val file = result.value
                        settingsRepository.setActiveAvatarId(file.id)
                        settingsRepository.setAvatarStyle(
                            if (isImage(file)) AvatarStyle.CHARACTER_2D else AvatarStyle.MODEL_3D,
                        )
                        _message.value = context.getString(R.string.studio_import_done, file.id)
                    }
                    is LiminSpaceResult.Failure -> {
                        _message.value = result.error.userText(context)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Exception) {
                Timber.w(t, "Avatar import failed")
                _message.value = context.getString(R.string.studio_import_failed)
            } finally {
                _busy.value = false
            }
        }
    }

    fun setVirtualCameraEnabled(enabled: Boolean) {
        if (_busy.value) return
        if (enabled && avatars.value.none { it.id == settings.value.activeAvatarId }) {
            _message.value = context.getString(R.string.studio_avatar_models_empty)
            return
        }
        _busy.value = true
        viewModelScope.launch {
            try {
                if (enabled) {
                    var status = rootAccess.currentStatus()
                    if (status !is RootStatus.Available) {
                        when (val result = rootAccess.requestAccess()) {
                            is LiminSpaceResult.Failure -> {
                                _message.value = result.error.userText(context)
                                return@launch
                            }
                            is LiminSpaceResult.Success -> status = rootAccess.currentStatus()
                        }
                    }
                    if (status !is RootStatus.Available) {
                        _message.value = context.getString(R.string.studio_root_required)
                        return@launch
                    }
                    val token = UUID.randomUUID().toString().replace("-", "")
                    val command = "setprop ${VcamProtocol.PROP_ENABLED} 0 && " +
                        "setprop ${VcamProtocol.PROP_TOKEN} $token && " +
                        "setprop ${VcamProtocol.PROP_ENABLED} 1"
                    when (val result = rootAccess.exec(command)) {
                        is LiminSpaceResult.Failure -> {
                            _message.value = result.error.userText(context)
                            return@launch
                        }
                        is LiminSpaceResult.Success -> Unit
                    }
                    settingsRepository.setVirtualCameraEnabled(true)
                    settingsRepository.setAvatarEnabled(true)
                    _message.value = context.getString(R.string.studio_vcam_enabled)
                } else {
                    settingsRepository.setVirtualCameraEnabled(false)
                    val result = rootAccess.exec("setprop ${VcamProtocol.PROP_ENABLED} 0")
                    _message.value = when (result) {
                        is LiminSpaceResult.Success ->
                            context.getString(R.string.studio_vcam_disabled)
                        is LiminSpaceResult.Failure -> result.error.userText(context)
                    }
                }
            } catch (t: Throwable) {
                Timber.w(t, "Virtual camera toggle failed")
                _message.value = context.getString(CommonR.string.error_generic)
            } finally {
                _busy.value = false
            }
        }
    }

    fun consumeMessage() {
        _message.value = null
    }

    /**
     * Re-reads the per-package `forceQueryable` flag. Android 11+ package
     * visibility hides LiminSpace from camera apps by default, which makes an
     * explicit bindService() fail even though the service is exported. The
     * flag can only be set by reinstalling the APK with --force-queryable.
     */
    fun refreshHostVisibility() {
        viewModelScope.launch {
            _hostVisibility.value = queryHostVisibility()
        }
    }

    /** One-time reinstall that makes the host package visible to other apps. */
    fun makeHostVisible() {
        if (_visibilityBusy.value) return
        _visibilityBusy.value = true
        viewModelScope.launch {
            try {
                var status = rootAccess.currentStatus()
                if (status !is RootStatus.Available) {
                    when (val result = rootAccess.requestAccess()) {
                        is LiminSpaceResult.Failure -> {
                            _message.value = result.error.userText(context)
                            _visibilityBusy.value = false
                            return@launch
                        }
                        is LiminSpaceResult.Success -> status = rootAccess.currentStatus()
                    }
                }
                if (status !is RootStatus.Available) {
                    _message.value = context.getString(R.string.studio_root_required)
                    _visibilityBusy.value = false
                    return@launch
                }

                val apks = buildList {
                    add(context.packageCodePath)
                    context.applicationInfo.splitSourceDirs?.forEach { add(it) }
                }
                val installer = if (apks.size > 1) "pm install-multiple" else "pm install"
                val paths = apks.joinToString(" ") { shellQuote(it) }
                // pm install kills this process, so the command must survive
                // our death: run it detached and let the hook pick up the flag
                // on the next app launch.
                val command = "nohup $installer --force-queryable -r $paths " +
                    "</dev/null >/data/local/tmp/liminspace-force-queryable.log 2>&1 &"
                when (val result = rootAccess.exec(command)) {
                    is LiminSpaceResult.Failure -> {
                        _message.value = result.error.userText(context)
                        _visibilityBusy.value = false
                        return@launch
                    }
                    is LiminSpaceResult.Success -> Unit
                }
                _message.value = context.getString(
                    R.string.studio_avatar_vcam_visibility_restart,
                )

                // The reinstall closes the app. If the process survives, the
                // command failed (for example, a signature mismatch) and the
                // user needs to see that instead of a permanent spinner.
                delay(6_000L)
                val visible = queryHostVisibility()
                _hostVisibility.value = visible
                if (visible != true) {
                    _visibilityBusy.value = false
                    _message.value = context.getString(
                        R.string.studio_avatar_vcam_visibility_failed,
                    )
                }
            } catch (t: Throwable) {
                Timber.w(t, "Visibility override failed")
                _message.value = context.getString(
                    R.string.studio_avatar_vcam_visibility_failed,
                )
            } finally {
                _visibilityBusy.value = false
            }
        }
    }

    private suspend fun queryHostVisibility(): Boolean? {
        if (rootAccess.currentStatus() !is RootStatus.Available) return null
        val dump = rootAccess.exec("dumpsys package ${context.packageName}")
        val output = (dump as? LiminSpaceResult.Success)?.value ?: return null
        if (output.isBlank()) return null
        val flag = output.lineSequence().firstOrNull { it.contains("forceQueryable") }
            ?: return false
        return flag.contains("forceQueryable=true") || flag.contains("override=true") ||
            output.lineSequence().any { it.trim() == context.packageName }
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private suspend fun generatePreview(file: MediaFile?, settings: AppSettings) {
        _preview.value = null
        _previewError.value = false
        if (file == null) return
        _previewBusy.value = true
        try {
            val bitmap = withContext(dispatchers.default) {
                AvatarProcessor(context, PREVIEW_WIDTH, PREVIEW_HEIGHT).use { processor ->
                    processor.renderPreview(file.avatarConfig(settings))?.copy(Bitmap.Config.ARGB_8888, false)
                }
            }
            _preview.value = bitmap?.asImageBitmap()
            _previewError.value = bitmap == null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "Preview render failed")
            _previewError.value = true
            _message.value = t.message ?: context.getString(R.string.studio_avatar_preview_failed)
        } finally {
            _previewBusy.value = false
        }
    }

    private companion object {
        const val PREVIEW_WIDTH = 480
        const val PREVIEW_HEIGHT = 854
    }
}

internal fun MediaFile.avatarConfig(settings: AppSettings = AppSettings()): AvatarRuntimeConfig {
    val image = isImage(this)
    return AvatarRuntimeConfig(
        style = if (image) AvatarStyle.CHARACTER_2D else AvatarStyle.MODEL_3D,
        background = settings.avatarBackground,
        mirror = settings.avatarMirror,
        positionX = settings.avatarPositionX,
        positionY = settings.avatarPositionY,
        lightIntensity = settings.avatarLightIntensity,
        cameraDistance = settings.avatarCameraDistance,
        faceWarpEffect = settings.faceWarpEffect,
        faceWarpIntensity = settings.faceWarpIntensity,
        modelPath = absolutePath.takeUnless { image },
        overlayPath = absolutePath.takeIf { image },
    )
}

private fun isImage(file: MediaFile): Boolean =
    file.extension.lowercase() in setOf("png", "webp", "jpg", "jpeg")

enum class StudioKind { AVATAR_MODELS, CONFIGS }
