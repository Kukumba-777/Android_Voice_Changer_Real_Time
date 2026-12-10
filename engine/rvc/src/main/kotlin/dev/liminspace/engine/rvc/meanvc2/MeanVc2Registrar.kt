package dev.liminspace.engine.rvc.meanvc2

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.core.common.dispatcher.DispatcherProvider
import dev.liminspace.core.common.result.LiminSpaceError
import dev.liminspace.core.common.result.LiminSpaceResult
import dev.liminspace.core.common.result.UserMessage
import dev.liminspace.core.common.result.map
import dev.liminspace.domain.converter.MeanVc2VoiceRegistration
import dev.liminspace.domain.media.MediaFolder
import dev.liminspace.domain.media.MediaRepository
import dev.liminspace.engine.rvc.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class MeanVc2Registrar @Inject constructor(
    @ApplicationContext private val context: Context,
    private val library: MediaRepository,
    private val dispatchers: DispatcherProvider,
) : MeanVc2VoiceRegistration {
    private val lock = Mutex()

    override suspend fun register(fileName: String, openReference: () -> InputStream, onProgress: (Int?) -> Unit) =
        withContext(dispatchers.io) {
            lock.withLock {
                try {
                    val waveform = openReference().use(MeanVc2ReferenceWav::read)
                    val assets = MeanVc2Assets(File(context.filesDir, "meanvc2-onnx-v1")).download(onProgress)
                    onProgress(null)
                    val ort = MeanVc2Ort()
                    val timbre = withContext(dispatchers.default) { extractTimbre(ort, assets, waveform) }
                    val temporary = File.createTempFile("meanvc2-voice-", ".tmp", context.cacheDir)
                    try {
                        writePackage(temporary, timbre, assets)
                        library.import(MediaFolder.VOICE_MODELS, fileName) { temporary.inputStream() }.map { Unit }
                    } finally {
                        temporary.delete()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure(e)
                } catch (e: LinkageError) {
                    failure(e)
                } catch (e: OutOfMemoryError) {
                    failure(e)
                }
            }
        }

    private fun extractTimbre(ort: MeanVc2Ort, assets: Map<String, File>, waveform: FloatArray): MeanVc2Timbre {
        val embedding = ort.open(assets.getValue(MeanVc2Assets.SPEAKER)).use { speaker ->
            ort.run(speaker) { floats("wav", waveform, 1, waveform.size.toLong()) }
                .requireTensor("embedding", MeanVc2Timbre.EMBEDDING)
        }
        val memory = ort.open(assets.getValue(MeanVc2Assets.TIMBRE_ENCODER)).use { encoder ->
            ort.run(encoder) { floats("spks", embedding, 1, 256) }
        }
        return MeanVc2Timbre(embedding,
            memory.requireTensor("k_mem", MeanVc2Timbre.MEMORY), memory.requireTensor("v_mem", MeanVc2Timbre.MEMORY))
    }

    private suspend fun writePackage(file: File, timbre: MeanVc2Timbre, assets: Map<String, File>) {
        val coroutine = currentCoroutineContext()
        val buffer = ByteArray(64 * 1024)
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            // ONNX weights are already compact; avoid recompressing them on the phone.
            zip.setLevel(0)
            zip.putNextEntry(ZipEntry("format"))
            zip.write(MeanVc2Package.FORMAT.encodeToByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(MeanVc2Package.TIMBRE))
            zip.write(timbre.encode())
            zip.closeEntry()
            for ((name, asset) in MeanVc2Assets.runtimeFiles) {
                zip.putNextEntry(ZipEntry(name))
                assets.getValue(asset).inputStream().use { input ->
                    while (true) {
                        coroutine.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        zip.write(buffer, 0, count)
                    }
                }
                zip.closeEntry()
            }
            for (path in listOf("NOTICE", "LICENSE", "MIT-Vocos.txt")) {
                zip.putNextEntry(ZipEntry(path))
                context.assets.open("meanvc2/$path").use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun failure(e: Throwable): LiminSpaceResult.Failure {
        Timber.tag("liminspace-meanvc2").w(e, "MeanVC2 voice registration failed")
        val detail = (e.message ?: e.javaClass.simpleName).take(300)
        return LiminSpaceResult.Failure(LiminSpaceError.Io(detail, e, UserMessage(R.string.meanvc2_registration_error, listOf(detail))))
    }
}
