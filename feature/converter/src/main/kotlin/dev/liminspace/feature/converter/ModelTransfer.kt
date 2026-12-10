package dev.liminspace.feature.converter

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.common.result.UserMessage
import dev.liminspace.core.common.result.map
import dev.liminspace.domain.converter.VoiceModelFile
import dev.liminspace.domain.media.MediaFolder
import dev.liminspace.domain.media.MediaRepository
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
    suspend fun importDocument(uri: Uri): LiminSpaceResult<Unit> = withContext(dispatchers.io) {
        val resolver = context.contentResolver
        try {
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: uri.lastPathSegment.orEmpty()
            library.import(MediaFolder.VOICE_MODELS, name) { checkNotNull(resolver.openInputStream(uri)) }.map { Unit }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LiminSpaceResult.Failure(LiminSpaceError.Io("Model import failed", e, UserMessage(R.string.converter_import_failed)))
        }
    }

    suspend fun download(rawUrl: String, name: String): LiminSpaceResult<Unit> = withContext(dispatchers.io) {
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
                            return@withContext library.import(MediaFolder.VOICE_MODELS, fileName) {
                                connection.inputStream
                            }.map { Unit }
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
            LiminSpaceResult.Failure(LiminSpaceError.Io("Model download failed", e, UserMessage(R.string.converter_download_failed)))
        }
    }

    suspend fun export(path: String, destination: Uri): LiminSpaceResult<Unit> = withContext(dispatchers.io) {
        try {
            File(path).inputStream().use { input ->
                checkNotNull(context.contentResolver.openOutputStream(destination, "wt")).use { output ->
                    input.copyTo(output)
                }
            }
            LiminSpaceResult.Success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LiminSpaceResult.Failure(LiminSpaceError.Io("Model export failed", e))
        }
    }

    private companion object {
        const val MAX_REDIRECTS = 5
        const val TIMEOUT_MS = 15000
    }
}
