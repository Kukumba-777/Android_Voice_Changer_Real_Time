package dev.liminspace.engine.hal

import dev.liminspace.core.common.LiminSpacePaths
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.common.result.map
import dev.liminspace.core.root.RootAccess
import dev.liminspace.core.root.RootStatus
import dev.liminspace.domain.engine.EngineState
import dev.liminspace.domain.engine.VoiceEnginePort
import dev.liminspace.domain.preset.Preset
import dev.liminspace.domain.preset.PresetRepository
import dev.liminspace.domain.settings.SettingsRepository
import dev.liminspace.engine.api.EngineConfigDto
import dev.liminspace.engine.api.EngineDspDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The high-level engine controller.
 *
 * Native DSP runs in the cellular daemon or the app-capture hook.
 * Our job here is to:
 *   - tell the module which preset is active by writing JSON config
 *   - flip the engine on/off via a sentinel file
 *   - bump a system property the native side polls so it reloads immediately
 *   - install / uninstall the bundled module zip when the user requests it
 */
@Singleton
class HalEngine @Inject constructor(
    private val rootAccess: RootAccess,
    private val moduleInstaller: ModuleInstaller,
    private val moduleRuntime: ModuleRuntime,
    private val presets: PresetRepository,
    private val settings: SettingsRepository,
    private val dispatchers: DispatcherProvider,
) : VoiceEnginePort {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val state = MutableStateFlow<EngineState>(EngineState.Idle)
    private val mutex = Mutex()
    private var revision = 0L

    // True while a live preview (editor "Apply & test") is overriding the runtime config; stopPreview
    // restores the persisted active preset. Any real apply / master-switch toggle clears it.
    @Volatile private var previewing = false

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)

    init {
        // Keep state aligned with persisted preset whenever it changes.
        combine(
            settings.observe(),
            presets.observeAll(),
            rootAccess.status,
        ) { s, all, root -> Triple(s, all, root) }
            .onEach { (s, all, _) -> reconcileState(s.engineEnabled, s.activePresetId, all) }
            .launchIn(scope)

        // One-shot runtime sync on the first root-grant: re-write the live config so the cellular
        // daemon + the Zygisk hook pick up the persisted "engine on" + active preset WITHOUT a
        // manual toggle. On a fresh install/reboot, customize.sh resets active_preset.json to
        // disabled (safe default), so the runtime was stale vs. the user's persisted intent until
        // they toggled the master switch off→on (which calls writeConfig). This reconciles it
        // automatically. (engineEnabled defaults to false, so a genuinely-off user stays off.)
        scope.launch {
            rootAccess.status.first { it is RootStatus.Available && it.granted }
            runCatching {
                if (settings.snapshot().engineEnabled) {
                    Timber.i("startup sync: re-applying persisted engine-on config")
                    val result = mutate(enable = true)
                    if (result is LiminSpaceResult.Failure) Timber.w("Startup config sync failed: %s", result.error.message)
                }
            }.onFailure { Timber.w(it, "startup config sync failed") }
        }

        // The DSP layer toggle must take effect immediately while the engine is running. The
        // native "bypass voice" flag is the pass-through contract; all other engine state is left
        // untouched, so the soundboard keeps working when DSP is off.
        scope.launch {
            settings.observe()
                .map { it.dspEnabled }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    val snapshot = settings.snapshot()
                    if (!snapshot.engineEnabled) return@collect
                    if ((rootAccess.currentStatus() as? RootStatus.Available)?.granted != true) return@collect
                    val presetId = snapshot.activePresetId ?: return@collect
                    val active = presets.observeAll().first()
                        .firstOrNull { preset -> preset.id == presetId } ?: return@collect
                    mutex.withLock {
                        // Re-check under the lock: a preview or a preset switch may have happened
                        // after the optimistic checks above and must keep the live config.
                        val current = settings.snapshot()
                        if (previewing || !current.engineEnabled || current.activePresetId != presetId) {
                            return@withLock
                        }
                        val result = writeConfig(enabled = true, preset = active)
                        if (result is LiminSpaceResult.Failure) {
                            Timber.w("DSP toggle sync failed: %s", result.error.message)
                        }
                    }
                }
        }
    }

    override fun observeState(): StateFlow<EngineState> = state.asStateFlow()

    override suspend fun refreshState(): LiminSpaceResult<EngineState> = withContext(dispatchers.io) {
        val module = moduleRuntime.inspect()
        val s = settings.snapshot()
        val all = presets.observeAll().first()
        val newState = computeState(
            engineEnabled = s.engineEnabled,
            activePresetId = s.activePresetId,
            allPresets = all,
            module = module,
        )
        state.value = newState
        LiminSpaceResult.Success(newState)
    }

    override suspend fun start(): LiminSpaceResult<Unit> = withRoot { mutate(enable = true) }

    override suspend fun stop(): LiminSpaceResult<Unit> = withRoot { mutate(enable = false) }

    override suspend fun applyPreset(preset: Preset): LiminSpaceResult<Unit> = withRoot {
        mutex.withLock {
            previewing = false
            settings.setActivePresetId(preset.id)
            writeConfig(enabled = settings.snapshot().engineEnabled, preset = preset)
        }
    }

    override suspend fun previewPreset(preset: Preset): LiminSpaceResult<Unit> = withRoot {
        // enabled = true so it's audible live even if the master switch is off; deliberately does NOT
        // touch settings (activePresetId / engineEnabled) — stopPreview puts the real config back.
        mutex.withLock {
            previewing = true
            writeConfig(enabled = true, preset = preset)
        }
    }

    override fun stopPreview() {
        if (!previewing) return
        previewing = false
        // The editor VM scope is gone by the time this runs (screen closed), so restore on the
        // engine's own @Singleton scope.
        scope.launch {
            runCatching {
                mutex.withLock {
                    if (!previewing) {
                        val s = settings.snapshot()
                        val all = presets.observeAll().first()
                        val active = s.activePresetId?.let { id -> all.firstOrNull { it.id == id } }
                            ?: all.firstOrNull()
                        if (active != null) writeConfig(enabled = s.engineEnabled, preset = active)
                    }
                }
            }.onFailure { Timber.w(it, "stopPreview restore failed") }
        }
    }

    override suspend fun installModule(withoutZygisk: Boolean): LiminSpaceResult<Unit> = withRoot {
        if (withoutZygisk && moduleRuntime.inspect() != ModuleRuntime.State.NOT_STARTED_WITH_ZYGISK) {
            return@withRoot LiminSpaceResult.Failure(LiminSpaceError.Io("Refresh module status before choosing recovery"))
        }
        moduleInstaller.installFromAssets(withoutZygisk).also { result ->
            if (result is LiminSpaceResult.Success) {
                state.value = EngineState.RebootRequired
            }
        }
    }

    override suspend fun uninstallModule(): LiminSpaceResult<Unit> = withRoot {
        moduleInstaller.uninstall().map { Unit }
    }

    override suspend fun reboot(): LiminSpaceResult<Unit> = withRoot {
        rootAccess.exec("svc power reboot")
        LiminSpaceResult.Success(Unit)
    }

    private suspend fun mutate(enable: Boolean): LiminSpaceResult<Unit> = mutex.withLock {
        previewing = false
        val s = settings.snapshot()
        val all = presets.observeAll().first()
        val preset = s.activePresetId?.let { id -> all.firstOrNull { it.id == id } }
            ?: all.firstOrNull()
            ?: return LiminSpaceResult.Failure(LiminSpaceError.Unknown("No preset available"))
        val res = writeConfig(enabled = enable, preset = preset)
        if (res is LiminSpaceResult.Success) {
            if (enable && s.activePresetId != preset.id) {
                settings.setActivePresetId(preset.id)
                presets.setActive(preset.id)
            }
            settings.setEngineEnabled(enable)
        }
        res
    }

    private suspend fun writeConfig(enabled: Boolean, preset: Preset): LiminSpaceResult<Unit> {
        // Native consumers survive the app process and the hook parses this as a signed int.
        // Seed from both published values in case a prior write stopped before setprop.
        if (revision == 0L) {
            val property = (rootAccess.exec("getprop ${LiminSpacePaths.RELOAD_PROPERTY}") as? LiminSpaceResult.Success)
                ?.value?.trim()?.toIntOrNull()?.toLong() ?: 0L
            val file = (rootAccess.readFile(LiminSpacePaths.ACTIVE_PRESET_FILE) as? LiminSpaceResult.Success)
                ?.value?.let { runCatching { json.decodeFromString(EngineConfigDto.serializer(), it).revision }.getOrNull() }
                ?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: 0L
            revision = maxOf(property, file)
            if (revision == Int.MAX_VALUE.toLong() && minOf(property, file) == 1L) revision = 1L
        }
        revision = if (revision == Int.MAX_VALUE.toLong()) 1L else revision + 1L
        // Keep the persisted preset intact, but translate the UI "DSP voice" layer switch into the
        // native pass-through flag. This also covers live preview and the startup sync path.
        val effectiveDsp = if (settings.snapshot().dspEnabled) {
            preset.dsp
        } else {
            preset.dsp.copy(bypassVoice = true)
        }
        val dto = EngineConfigDto(
            enabled = enabled,
            presetId = preset.id,
            dsp = EngineDspDto.from(effectiveDsp),
            revision = revision,
        )
        val payload = json.encodeToString(EngineConfigDto.serializer(), dto)
        val write = rootAccess.writeFile(LiminSpacePaths.ACTIVE_PRESET_FILE, payload, "0644")
        if (write is LiminSpaceResult.Failure) return write
        if (!enabled) rootAccess.exec("rm -f '${LiminSpacePaths.SOUNDBOARD_CLIP}'")
        // Sentinel file so the native module can fail-fast without parsing JSON.
        rootAccess.writeFile(LiminSpacePaths.ENGINE_STATE_FILE, if (enabled) "on" else "off", "0644")
        // Mirror the DSP config to system properties so the Zygisk app-capture
        // hook (which can't read the preset JSON from an app sandbox) sees it, then
        // bump the revision — both the cellular daemon and the hook re-read on this.
        val d = effectiveDsp
        val fx = d.fx
        fun b(x: Boolean) = if (x) 1 else 0
        val mirrored = rootAccess.exec(
            buildString {
                append("(failed=0; setprop() { command setprop \"\$@\" || failed=1; }; ")
                // Only the opt-in source-built AudioFlinger reads this atomic core snapshot.
                // Clear first so a failed write cannot leave the previous preset enabled.
                append("if [ \"\$(getprop debug.liminspace.af_capture)\" = 1 ]; then ")
                append("setprop debug.liminspace.af_config 0; ")
                if (enabled && !d.bypassVoice) {
                    append(
                        "setprop debug.liminspace.af_config " +
                            "'1,${d.pitchSemitones},${d.formantSemitones},${d.gainDb}," +
                            "${b(d.preserveFormants)},${d.crispness}'; ",
                    )
                }
                append("fi; ")
                append("setprop ${LiminSpacePaths.PROP_ENABLED} ${if (enabled) 1 else 0}; ")
                append("setprop ${LiminSpacePaths.PROP_BYPASS_VOICE} ${b(d.bypassVoice)}; ")
                append("setprop ${LiminSpacePaths.PROP_PITCH} ${d.pitchSemitones}; ")
                append("setprop ${LiminSpacePaths.PROP_FORMANT} ${d.formantSemitones}; ")
                append("setprop ${LiminSpacePaths.PROP_GAIN} ${d.gainDb}; ")
                append("setprop ${LiminSpacePaths.PROP_PRESERVE_FORMANTS} ${if (d.preserveFormants) 1 else 0}; ")
                append("setprop ${LiminSpacePaths.PROP_CRISPNESS} ${d.crispness}; ")
                // Phase-6 effect props (grouped CSV; field order = the native parse_fx_props contract).
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_GATE} " +
                        "\"${b(fx.gate.enabled)},${fx.gate.thresholdDb},${fx.gate.attackMs},${fx.gate.releaseMs}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_EQ} " +
                        "\"${b(fx.eq.enabled)},${fx.eq.lowDb},${fx.eq.midDb},${fx.eq.highDb},${b(fx.telephone.enabled)}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_MOD} " +
                        "\"${b(fx.ringmod.enabled)},${fx.ringmod.carrierHz},${fx.ringmod.mix}," +
                        "${b(fx.tremolo.enabled)},${fx.tremolo.rateHz},${fx.tremolo.depth},${fx.tremolo.shape}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_DRIVE} " +
                        "\"${b(fx.distortion.enabled)},${fx.distortion.drive},${fx.distortion.mix}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_TIME} " +
                        "\"${b(fx.echo.enabled)},${fx.echo.timeMs},${fx.echo.feedback},${fx.echo.mix}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_VERB} " +
                        "\"${b(fx.reverb.enabled)},${fx.reverb.roomSize},${fx.reverb.damping}," +
                        "${fx.reverb.wet},${fx.reverb.width}\"; ",
                )
                // ---- Tier-2 grouped props (field order = the native parse_fx_props contract) ----
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_FILTER} " +
                        "\"${b(fx.filter.enabled)},${fx.filter.hpHz},${fx.filter.lpHz},${fx.filter.q}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_MOD2} " +
                        "\"${b(fx.vibrato.enabled)},${fx.vibrato.rateHz},${fx.vibrato.depth}," +
                        "${b(fx.chorus.enabled)},${fx.chorus.rateHz},${fx.chorus.depth},${fx.chorus.mix}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_FLANGER} " +
                        "\"${b(fx.flanger.enabled)},${fx.flanger.rateHz},${fx.flanger.depth}," +
                        "${fx.flanger.feedback},${fx.flanger.mix}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_PHASER} " +
                        "\"${b(fx.phaser.enabled)},${fx.phaser.rateHz},${fx.phaser.depth}," +
                        "${fx.phaser.feedback},${fx.phaser.mix}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_WAH} " +
                        "\"${b(fx.autowah.enabled)},${fx.autowah.sensitivity},${fx.autowah.baseHz}," +
                        "${fx.autowah.rangeHz},${fx.autowah.mix}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_CRUSH} " +
                        "\"${b(fx.bitcrush.enabled)},${fx.bitcrush.bits},${fx.bitcrush.downsample}," +
                        "${fx.bitcrush.mix}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_COMP} " +
                        "\"${b(fx.compressor.enabled)},${fx.compressor.thresholdDb},${fx.compressor.ratio}," +
                        "${fx.compressor.attackMs},${fx.compressor.releaseMs},${fx.compressor.makeupDb}\"; ",
                )
                // ---- Tier-3 grouped props (field order = the native parse_fx_props contract) ----
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_FORMANT} " +
                        "\"${b(fx.formant.enabled)},${fx.formant.shift}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_VOCODER} " +
                        "\"${b(fx.vocoder.enabled)},${fx.vocoder.carrierHz},${fx.vocoder.carrierType},${fx.vocoder.mix}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_WHISPER} " +
                        "\"${b(fx.whisper.enabled)},${fx.whisper.mix}\"; ",
                )
                // ---- Phase 7 experimental spectral (field order = native parse_fx_props contract) ----
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_SPECTRAL} " +
                        "\"${b(fx.spectral.robot)},${b(fx.spectral.whisper)},${b(fx.spectral.freeze)}," +
                        "${b(fx.spectral.blur)},${fx.spectral.blurAmt},${fx.spectral.mix}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_AUTOTUNE} " +
                        "\"${b(fx.autotune.enabled)},${fx.autotune.strength}\"; ",
                )
                append(
                    "setprop ${LiminSpacePaths.PROP_FX_HARMON} " +
                        "\"${b(fx.harmonizer.enabled)},${fx.harmonizer.interval1},${fx.harmonizer.interval2}," +
                        "${fx.harmonizer.mix}\"; ",
                )
                // revision LAST so the native side sees a complete config when it reloads.
                append("setprop ${LiminSpacePaths.RELOAD_PROPERTY} ${dto.revision}; exit \"\$failed\")")
            },
        )
        if (mirrored is LiminSpaceResult.Failure) {
            // The cellular JSON has already been updated; report the app-path failure explicitly.
            Timber.w("App-capture DSP properties were not fully written: %s", mirrored.error.message)
        }
        return LiminSpaceResult.Success(Unit)
    }

    private suspend fun reconcileState(
        enabled: Boolean,
        activePresetId: String?,
        allPresets: List<Preset>,
    ) {
        state.value = computeState(enabled, activePresetId, allPresets, moduleRuntime.inspect())
    }

    private fun computeState(
        engineEnabled: Boolean,
        activePresetId: String?,
        allPresets: List<Preset>,
        module: ModuleRuntime.State,
    ): EngineState {
        val active = activePresetId?.let { id -> allPresets.firstOrNull { it.id == id } }
        return when {
            module == ModuleRuntime.State.MISSING -> EngineState.ModuleNotInstalled
            module == ModuleRuntime.State.REBOOT -> EngineState.RebootRequired
            module == ModuleRuntime.State.DISABLED -> EngineState.Error(EngineState.ErrorReason.MODULE_DISABLED)
            module == ModuleRuntime.State.NOT_STARTED_WITH_ZYGISK -> EngineState.ModuleNotStartedWithZygisk
            module == ModuleRuntime.State.NOT_STARTED -> EngineState.Error(EngineState.ErrorReason.SERVICE_NOT_STARTED)
            module == ModuleRuntime.State.EARLY_BOOT_ONLY -> EngineState.Error(EngineState.ErrorReason.EARLY_BOOT_ONLY)
            module == ModuleRuntime.State.SERVICE_SEEN -> EngineState.Error(EngineState.ErrorReason.SERVICE_NOT_RUNNING)
            module == ModuleRuntime.State.UNKNOWN -> EngineState.Error(EngineState.ErrorReason.STATUS_UNKNOWN)
            engineEnabled && active != null -> EngineState.Running(active)
            else -> EngineState.ReadyDisabled(active)
        }
    }

    private suspend inline fun withRoot(block: () -> LiminSpaceResult<Unit>): LiminSpaceResult<Unit> {
        if ((rootAccess.currentStatus() as? RootStatus.Available)?.granted != true) {
            val request = rootAccess.requestAccess()
            if (request is LiminSpaceResult.Failure) return request
        }
        return try {
            block()
        } catch (t: Throwable) {
            Timber.e(t, "HalEngine command failed")
            LiminSpaceResult.Failure(LiminSpaceError.Unknown(t.message ?: "Engine command failed", t))
        }
    }
}
