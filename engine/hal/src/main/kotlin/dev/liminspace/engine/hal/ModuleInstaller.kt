package dev.liminspace.engine.hal

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.core.common.LiminSpacePaths
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.root.RootAccess
import dev.liminspace.core.root.RootProvider
import dev.liminspace.core.root.RootStatus
import dev.liminspace.engine.api.EngineModuleInfo
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Installs / uninstalls the bundled KSU module zip and tracks whether a reboot
 * is still required for the audio HAL effect to be picked up.
 *
 * Install flow:
 *   1. extract `liminspace-module.zip` from APK assets into the app's cache dir
 *   2. run the root provider's module installer:
 *        - KernelSU  → `ksud module install <zip>`
 *        - Magisk    → `magisk --install-module <zip>`
 *   3. write a manifest under /data/local/tmp/liminspace with the version we shipped
 *      (best-effort, used for diagnostics + version diffs)
 *   4. The install script records the current boot ID for [ModuleRuntime].
 *
 * Uninstall delegates to `ksud module uninstall <id>` or removes the magisk
 * module directory + `.remove` flag.
 */
@Singleton
class ModuleInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
    private val rootAccess: RootAccess,
    private val dispatchers: DispatcherProvider,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun installFromAssets(withoutZygisk: Boolean): LiminSpaceResult<Unit> = withContext(dispatchers.io) {
        runCatching {
            val provider = (rootAccess.currentStatus() as? RootStatus.Available)?.provider
                ?: return@runCatching LiminSpaceResult.Failure(LiminSpaceError.RootUnavailable())

            val installer = when (provider) {
                RootProvider.KERNELSU -> "${RootProvider.KSU_COMMAND}; \"\$ksu\" module install"
                RootProvider.MAGISK -> "magisk --install-module"
                RootProvider.GENERIC_SU,
                RootProvider.UNKNOWN -> return@runCatching LiminSpaceResult.Failure(
                    LiminSpaceError.Unknown(
                        "Generic su without KernelSU/Magisk can't host the audio HAL module",
                    ),
                )
            }
            val asset = if (withoutZygisk) CELLULAR_ZIP_FILE else MODULE_ZIP_FILE
            val zip = extractBundledZip(asset) ?: return@runCatching LiminSpaceResult.Failure(
                LiminSpaceError.Io("Bundled module zip is missing — rebuild :ksu-module first"),
            )
            val installCmd = "$installer '${zip.absolutePath.replace("'", "'\\''")}'"

            when (val res = rootAccess.exec(installCmd)) {
                is LiminSpaceResult.Failure -> res
                is LiminSpaceResult.Success -> {
                    Timber.i("Module install command output:\n%s", res.value)
                    // Best-effort manifest write — used only for diagnostics
                    // (e.g. "what version is installed?"). The reboot check
                    // does NOT depend on this file.
                    writeManifest(
                        EngineModuleInfo(
                            moduleId = LiminSpacePaths.MODULE_ID,
                            moduleVersion = BundledModuleMeta.VERSION,
                            moduleVersionCode = BundledModuleMeta.VERSION_CODE,
                            installedAtMillis = System.currentTimeMillis(),
                            requiresReboot = true,
                        ),
                    )
                    LiminSpaceResult.Success(Unit)
                }
            }
        }.getOrElse { LiminSpaceResult.Failure(LiminSpaceError.Unknown("Install failed", it)) }
    }

    suspend fun uninstall(): LiminSpaceResult<EngineModuleInfo?> = withContext(dispatchers.io) {
        val provider = (rootAccess.currentStatus() as? RootStatus.Available)?.provider
            ?: return@withContext LiminSpaceResult.Failure(LiminSpaceError.RootUnavailable())
        val cmd = when (provider) {
            RootProvider.KERNELSU -> "${RootProvider.KSU_COMMAND}; \"\$ksu\" module uninstall ${LiminSpacePaths.MODULE_ID}"
            RootProvider.MAGISK -> "test -f '${LiminSpacePaths.MODULE_DIR}/module.prop' && touch '${LiminSpacePaths.MODULE_DIR}/remove'"
            RootProvider.GENERIC_SU, RootProvider.UNKNOWN -> return@withContext LiminSpaceResult.Failure(
                LiminSpaceError.Io("No supported module manager detected"),
            )
        }
        rootAccess.exec(cmd).let {
            when (it) {
                is LiminSpaceResult.Failure -> LiminSpaceResult.Failure(it.error)
                is LiminSpaceResult.Success -> {
                    rootAccess.exec("rm -f '${LiminSpacePaths.MODULE_MANIFEST_FILE}'")
                    LiminSpaceResult.Success(null)
                }
            }
        }
    }

    private fun extractBundledZip(asset: String): File? {
        val out = File(context.cacheDir, asset)
        return runCatching {
            context.assets.open(asset).use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
            out
        }.onFailure {
            Timber.e(it, "Failed to extract bundled module zip")
        }.getOrNull()
    }

    /** Diagnostic-only: returns the persisted manifest if present. */
    suspend fun readManifest(): EngineModuleInfo? = withContext(dispatchers.io) {
        val read = rootAccess.readFile(LiminSpacePaths.MODULE_MANIFEST_FILE)
        when (read) {
            is LiminSpaceResult.Failure -> null
            is LiminSpaceResult.Success -> runCatching {
                json.decodeFromString(EngineModuleInfo.serializer(), read.value)
            }.getOrNull()
        }
    }

    private suspend fun writeManifest(info: EngineModuleInfo) {
        val payload = json.encodeToString(EngineModuleInfo.serializer(), info)
        rootAccess.writeFile(LiminSpacePaths.MODULE_MANIFEST_FILE, payload, "0644")
    }

    private companion object {
        const val MODULE_ZIP_FILE = "liminspace-module.zip"
        const val CELLULAR_ZIP_FILE = "liminspace-module-cellular.zip"
    }
}
