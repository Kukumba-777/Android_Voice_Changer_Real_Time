package dev.liminspace.core.root

import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.io.SuFile
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * libsu-backed [RootAccess]. libsu transparently supports KernelSU, Magisk and
 * classic `su` — we only have to probe which provider is actually present so
 * the UI can show the right label and so we can choose the right install
 * strategy for the bundled module.
 */
@Singleton
class LibsuRootAccess @Inject constructor(
    private val dispatchers: DispatcherProvider,
) : RootAccess {

    private val _status = MutableStateFlow<RootStatus>(RootStatus.Unknown)
    override val status: StateFlow<RootStatus> = _status.asStateFlow()

    init {
        Shell.enableVerboseLogging = false
        Shell.setDefaultBuilder(
            Shell.Builder.create()
                .setFlags(Shell.FLAG_MOUNT_MASTER)
                .setTimeout(SHELL_TIMEOUT_SECONDS),
        )
    }

    override fun currentStatus(): RootStatus = _status.value

    override suspend fun requestAccess(): LiminSpaceResult<Unit> = withContext(dispatchers.io) {
        try {
            val shell = Shell.getShell()
            val granted = shell.isRoot
            val provider = if (granted) detectProvider() else RootProvider.GENERIC_SU
            _status.value = RootStatus.Available(provider, granted)
            if (granted) LiminSpaceResult.Success(Unit)
            else LiminSpaceResult.Failure(LiminSpaceError.RootDenied())
        } catch (t: Throwable) {
            Timber.e(t, "Failed to acquire root shell")
            _status.value = RootStatus.Unavailable
            LiminSpaceResult.Failure(LiminSpaceError.RootUnavailable())
        }
    }

    override suspend fun exec(command: String): LiminSpaceResult<String> = withContext(dispatchers.io) {
        runCatching {
            Shell.cmd(command).exec().asLiminSpaceResult()
        }.getOrElse { LiminSpaceResult.Failure(LiminSpaceError.Io("Command threw", it)) }
    }

    override suspend fun execBulkIo(command: String): LiminSpaceResult<String> = withContext(dispatchers.io) {
        try {
            Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER).setTimeout(SHELL_TIMEOUT_SECONDS)
                .build().use { shell ->
                    if (!shell.isRoot) LiminSpaceResult.Failure(LiminSpaceError.RootDenied())
                    else shell.newJob().add(command).to(mutableListOf(), mutableListOf()).exec().asLiminSpaceResult()
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LiminSpaceResult.Failure(LiminSpaceError.Io("Bulk root command threw", e))
        }
    }

    private fun Shell.Result.asLiminSpaceResult(): LiminSpaceResult<String> =
        if (isSuccess) LiminSpaceResult.Success(out.joinToString("\n"))
        else LiminSpaceResult.Failure(LiminSpaceError.Io("Command failed (code=$code): ${err.joinToString("\n")}"))

    override suspend fun writeFile(path: String, content: String, mode: String): LiminSpaceResult<Unit> =
        withContext(dispatchers.io) {
            runCatching {
                SuFile(path).parentFile?.let { parent ->
                    if (!parent.exists()) parent.mkdirs()
                }
                SuFile(path).newOutputStream().use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                }
                Shell.cmd("chmod $mode '$path'").exec()
                LiminSpaceResult.Success(Unit)
            }.getOrElse {
                LiminSpaceResult.Failure(LiminSpaceError.Io("Failed to write $path", it))
            }
        }

    override suspend fun readFile(path: String): LiminSpaceResult<String> = withContext(dispatchers.io) {
        runCatching {
            val text = SuFile(path).newInputStream().use { it.bufferedReader().readText() }
            LiminSpaceResult.Success(text)
        }.getOrElse { LiminSpaceResult.Failure(LiminSpaceError.Io("Failed to read $path", it)) }
    }

    override suspend fun fileExists(path: String): Boolean = withContext(dispatchers.io) {
        runCatching { SuFile(path).exists() }.getOrDefault(false)
    }

    private fun detectProvider(): RootProvider {
        val result = Shell.cmd("""
            if command -v magisk >/dev/null 2>&1 && [ "${'$'}(magisk -V 2>/dev/null)" -gt 0 ] 2>/dev/null; then
                echo magisk
            fi
            ${RootProvider.KSU_COMMAND}
            if [ -x "${'$'}ksu" ] && "${'$'}ksu" module list >/dev/null 2>&1; then
                echo ksu
            fi
        """.trimIndent()).exec()
        return when (result.out.toSet()) {
            setOf("magisk") -> RootProvider.MAGISK
            setOf("ksu") -> RootProvider.KERNELSU
            emptySet<String>() -> RootProvider.GENERIC_SU
            else -> RootProvider.UNKNOWN
        }
    }

    companion object {
        private const val SHELL_TIMEOUT_SECONDS = 20L
    }
}
