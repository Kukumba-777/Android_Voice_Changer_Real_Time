package dev.liminspace.domain.settings

import kotlinx.serialization.Serializable

@Serializable
data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val useDynamicColor: Boolean = true,
    val locale: AppLocale = AppLocale.SYSTEM,
    /**
     * The user’s most-recent intent for the master switch on Home. Survives
     * process death but is NOT the same as “auto-start on launch” — see
     * [autoEnableOnLaunch] for that.
     */
    val engineEnabled: Boolean = false,
    /**
     * If true, the app starts the engine on cold launch regardless of what
     * [engineEnabled] was when the app was last killed. Lives in the Settings
     * tab; toggling the Home master switch must NOT change this.
     */
    val autoEnableOnLaunch: Boolean = false,
    val activePresetId: String? = null,
    /**
     * Unlocks the hidden "experimental / dangerous" effects (FFT spectral, auto-tune, harmonizer) in
     * the custom-preset editor. Off by default — these add latency (bad on calls) and can distort.
     */
    val experimentalEnabled: Boolean = false,
    /**
     * Shows a draggable floating overlay bubble with quick controls (voice on/off, preset picker,
     * soundboard) over other apps. Requires the SYSTEM_ALERT_WINDOW ("draw over other apps")
     * permission; the Home toggle guides the user to grant it. Off by default.
     */
    val floatingWindowEnabled: Boolean = false,
    /** DSP voice layer. On by default so the classic preset path works out of the box. */
    val dspEnabled: Boolean = true,
    /** On-device AI voice conversion layer. */
    val aiVoiceEnabled: Boolean = false,
    /** AI video transformation layer (preview/gateway only in this release). */
    val aiVideoEnabled: Boolean = false,
    /** 2D/3D character lip-sync layer. */
    val avatarEnabled: Boolean = false,
    /** Selected 2D/3D asset id from [dev.liminspace.domain.media.MediaFolder.AVATAR_MODELS]. */
    val activeAvatarId: String? = null,
    /** How the avatar pipeline replaces the camera image. */
    val avatarStyle: AvatarStyle = AvatarStyle.ANIME_FACE,
    /** What is drawn behind a 3D avatar (2D styles always keep the camera). */
    val avatarBackground: AvatarBackground = AvatarBackground.CAMERA,
    /** Mirrors the preview/output for front cameras, like a selfie view. */
    val avatarMirror: Boolean = true,
    /** User positioning offsets for the selected 2D/3D avatar, in normalized units. */
    val avatarPositionX: Float = 0f,
    val avatarPositionY: Float = 0f,
    /** Multiplier for directional and environment lighting on 3D models. */
    val avatarLightIntensity: Float = 1f,
    /** Camera distance multiplier for framing the 3D avatar. */
    val avatarCameraDistance: Float = 1f,
    val faceWarpEffect: FaceWarpEffect = FaceWarpEffect.NONE,
    val faceWarpIntensity: Float = 0.65f,
    /** Set by the Studio switch; the LSPosed hook reads it through getprop. */
    val virtualCameraEnabled: Boolean = false,
    /** Selected pipeline configuration id (reserved for the Configs feature). */
    val activeConfigId: String? = null,
)

enum class AvatarStyle {
    /** Large stylised anime eyes/face painted over the tracked face. */
    ANIME_FACE,

    /** A full 2D bust (custom PNG or the built-in character) that follows the head. */
    CHARACTER_2D,

    /** VRM/glTF model rendered offscreen with Filament and composited over the background. */
    MODEL_3D,
}

enum class AvatarBackground {
    /** Keep the real camera image behind the avatar. */
    CAMERA,

    /** Cute gradient; useful for streams and for checking the 3D render alone. */
    GRADIENT,
}

enum class FaceWarpEffect {
    NONE,
    SLIM,
    WIDE,
    PINCH,
    BIG_EYES,
}

enum class ThemeMode { SYSTEM, LIGHT, DARK }

enum class AppLocale(val tag: String?) {
    /** Use whatever locale the system reports. */
    SYSTEM(null),
    EN("en"),
    RU("ru"),
}
