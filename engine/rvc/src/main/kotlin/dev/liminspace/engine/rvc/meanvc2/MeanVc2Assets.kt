package dev.liminspace.engine.rvc.meanvc2

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Downloads only the pinned ONNX exports, and publishes them after integrity verification. */
internal class MeanVc2Assets(private val directory: File) {
    suspend fun download(progress: (Int?) -> Unit): Map<String, File> {
        check(directory.isDirectory || directory.mkdirs())
        val total = assets.sumOf { it.size }
        var completed = 0L
        return assets.associate { asset ->
            currentCoroutineContext().ensureActive()
            val file = File(directory, asset.path.substringAfterLast('/'))
            if (file.length() != asset.size) fetch(asset, file) { progress(((completed + it) * 100 / total).toInt()) }
            completed += asset.size
            progress((completed * 100 / total).toInt())
            asset.path to file
        }
    }

    private suspend fun fetch(asset: Asset, file: File, report: (Long) -> Unit) {
        val temporary = File(directory, "${file.name}.partial")
        if (temporary.length() >= asset.size) temporary.delete()
        val resumeAt = temporary.length()
        val connection = URL("$BASE/${asset.path}").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 20_000
            connection.readTimeout = 25_000
            if (resumeAt > 0) connection.setRequestProperty("Range", "bytes=$resumeAt-")
            val append = when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_OK -> false
                HttpURLConnection.HTTP_PARTIAL -> {
                    require(resumeAt > 0 && connection.getHeaderField("Content-Range") ==
                        "bytes $resumeAt-${asset.size - 1}/${asset.size}") { "Unexpected partial MeanVC2 download" }
                    true
                }
                else -> error("Model download HTTP $code")
            }
            val buffer = ByteArray(128 * 1024)
            val scope = currentCoroutineContext()
            var count = if (append) resumeAt else 0L
            var reported = count
            connection.inputStream.use { input ->
                FileOutputStream(temporary, append).buffered().use { output ->
                    while (true) {
                        scope.ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        count += size
                        require(count <= asset.size) { "Unexpected download size: ${asset.path}" }
                        output.write(buffer, 0, size)
                        if (count - reported >= 1_048_576) {
                            report(count)
                            reported = count
                        }
                    }
                }
            }
            require(count == asset.size) { "Incomplete MeanVC2 download: ${asset.path}" }
            val digest = MessageDigest.getInstance("SHA-256")
            temporary.inputStream().use { input ->
                while (true) {
                    scope.ensureActive()
                    val size = input.read(buffer)
                    if (size < 0) break
                    digest.update(buffer, 0, size)
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (hash != asset.sha256) {
                temporary.delete()
                error("Download integrity check failed: ${asset.path}")
            }
            check(temporary.renameTo(file)) { "Could not save ${asset.path}" }
        } finally {
            connection.disconnect()
        }
    }

    private data class Asset(val path: String, val size: Long, val sha256: String)

    companion object {
        const val SPEAKER = "speaker/speaker.int8.onnx"
        const val TIMBRE_ENCODER = "gtm.onnx"
        private const val BASE = "https://huggingface.co/kiarina/MeanVC2-ONNX/resolve/2db97430c6e315a819daa30e255e14615205a3d1"
        val runtimeFiles = mapOf(
            "fbank.onnx" to "fbank.onnx",
            "asr.onnx" to "asr.int8.onnx",
            "dit.onnx" to "dit.int8.onnx",
            "vocos.onnx" to "vocos.int8.onnx",
        )
        private val assets = listOf(
            Asset("fbank.onnx", 908339, "ecbe193170abe98a8c0ba9299e8fe21b418145aca924e351c667b9257c3e28c8"),
            Asset("asr.int8.onnx", 28655587, "553869e3159af4497582072e66f09c16032a3b98ac2bad5c195b7443627616be"),
            Asset("dit.int8.onnx", 13849138, "52ac682ed1790b196333d1dbf99fa2806b6c52076c85e438c9dede968572675a"),
            Asset("vocos.int8.onnx", 12998461, "a0dbd4c83708f6e787ceebf1c1b0833398dbdea6af770887d27b19119bba2e16"),
            Asset(TIMBRE_ENCODER, 17441893, "f03ff1e9da3c373445f7518fa36fc99980fe4326447235fa89ea1923f57ee224"),
            Asset(SPEAKER, 387106790, "ccd31b45eb2162937b94921d6e64fdd2cf5bf77193ad6f738e85f06a914a95ca"),
        )
    }
}
