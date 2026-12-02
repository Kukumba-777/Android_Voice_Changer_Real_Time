package dev.avcrt.feature.converter

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.avcrt.core.common.dispatcher.DispatcherProvider
import dev.avcrt.core.common.result.AvcrtError
import dev.avcrt.core.common.result.AvcrtResult
import dev.avcrt.core.common.result.UserMessage
import dev.avcrt.domain.converter.VoiceModelFile
import dev.avcrt.domain.media.MediaFolder
import dev.avcrt.domain.media.MediaRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import javax.inject.Inject

class ModelTransfer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val library: MediaRepository,
    private val dispatchers: DispatcherProvider,
) {
    suspend fun importDocument(uri: Uri): AvcrtResult<Unit> = withContext(dispatchers.io) {
        val resolver = context.contentResolver
        try {
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: uri.lastPathSegment.orEmpty()
            library.import(MediaFolder.MODELS, name) { checkNotNull(resolver.openInputStream(uri)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AvcrtResult.Failure(AvcrtError.Io("Model import failed", e, UserMessage(R.string.converter_import_failed)))
        }
    }

    suspend fun download(rawUrl: String, name: String): AvcrtResult<Unit> = withContext(dispatchers.io) {
        try {
            var url = URI(rawUrl.trim()).toURL()
            val fileName = name.trim().ifEmpty { Uri.parse(url.toString()).lastPathSegment.orEmpty() }
            require(VoiceModelFile.isModel(fileName))
            repeat(MAX_REDIRECTS + 1) {
                require(url.protocol == "https" && url.host.isNotBlank() && url.userInfo == null)
                val connection = (url.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                }
                try {
                    when (connection.responseCode) {
                        HttpURLConnection.HTTP_OK -> {
                            require(!connection.contentType.orEmpty().substringBefore(';').trim().equals("text/html", ignoreCase = true))
                            return@withContext library.import(MediaFolder.MODELS, fileName) { connection.inputStream }
                        }
                        301, 302, 303, 307, 308 -> {
                            val location = checkNotNull(connection.getHeaderField("Location"))
                            url = url.toURI().resolve(location).toURL()
                        }
                        else -> error("HTTP ${connection.responseCode}")
                    }
                } finally {
                    connection.disconnect()
                }
            }
            error("Too many redirects")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AvcrtResult.Failure(AvcrtError.Io("Model download failed", e, UserMessage(R.string.converter_download_failed)))
        }
    }

    suspend fun export(path: String, destination: Uri): AvcrtResult<Unit> = withContext(dispatchers.io) {
        try {
            File(path).inputStream().use { input ->
                checkNotNull(context.contentResolver.openOutputStream(destination, "wt")).use { output ->
                    input.copyTo(output)
                }
            }
            AvcrtResult.Success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AvcrtResult.Failure(AvcrtError.Io("Model export failed", e))
        }
    }

    private companion object {
        const val MAX_REDIRECTS = 5
        const val TIMEOUT_MS = 15000
    }
}
