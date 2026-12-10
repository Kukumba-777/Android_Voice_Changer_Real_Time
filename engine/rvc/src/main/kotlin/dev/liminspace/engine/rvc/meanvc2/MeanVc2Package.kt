package dev.liminspace.engine.rvc.meanvc2

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

internal object MeanVc2Package {
    const val FORMAT = "liminspace-meanvc2-120ms-v1\n"
    const val TIMBRE = "timbre.f32"
    val graphs = mapOf(
        "fbank.onnx" to (2L shl 20),
        "asr.onnx" to (80L shl 20),
        "dit.onnx" to (56L shl 20),
        "vocos.onnx" to (38L shl 20),
    )

    suspend fun unpack(file: File, directory: File): MeanVc2Timbre = ZipFile(file).use { archive ->
        val marker = checkNotNull(archive.getEntry("format")) { "Missing MeanVC2 package format" }
        require(marker.size == FORMAT.length.toLong() &&
            archive.readExactly(marker, FORMAT.length).decodeToString() == FORMAT) { "Unsupported MeanVC2 package format" }
        val timbre = checkNotNull(archive.getEntry(TIMBRE)) { "Missing MeanVC2 timbre" }
        require(timbre.size == MeanVc2Timbre.BYTE_SIZE.toLong()) { "Invalid MeanVC2 timbre size" }
        val voice = MeanVc2Timbre.decode(archive.readExactly(timbre, MeanVc2Timbre.BYTE_SIZE))
        val context = currentCoroutineContext()
        val buffer = ByteArray(64 * 1024)
        for ((name, limit) in graphs) {
            val entry = archive.getEntry(name)
            require(entry != null && !entry.isDirectory && entry.size in 1..limit) { "Missing or oversized MeanVC2 graph: $name" }
            archive.getInputStream(entry).use { input ->
                File(directory, name).outputStream().buffered().use { output ->
                    var written = 0L
                    while (true) {
                        context.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        written += count
                        require(written <= entry.size) { "Invalid MeanVC2 graph size: $name" }
                        output.write(buffer, 0, count)
                    }
                    require(written == entry.size) { "Truncated MeanVC2 graph: $name" }
                }
            }
        }
        voice
    }

    private fun ZipFile.readExactly(entry: java.util.zip.ZipEntry, size: Int): ByteArray =
        DataInputStream(getInputStream(entry)).use { input ->
            ByteArray(size).also { input.readFully(it); check(input.read() == -1) }
        }
}

internal data class MeanVc2Timbre(val embedding: FloatArray, val key: FloatArray, val value: FloatArray) {
    init {
        require(embedding.size == EMBEDDING && key.size == MEMORY && value.size == MEMORY &&
            embedding.all(Float::isFinite) && key.all(Float::isFinite) && value.all(Float::isFinite)) { "Invalid MeanVC2 timbre" }
    }

    fun encode(): ByteArray = ByteBuffer.allocate(BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
        val floats = asFloatBuffer()
        floats.put(embedding).put(key).put(value)
    }.array()

    companion object {
        const val EMBEDDING = 256
        const val MEMORY = 32 * EMBEDDING
        const val BYTE_SIZE = (EMBEDDING + 2 * MEMORY) * Float.SIZE_BYTES

        fun decode(bytes: ByteArray): MeanVc2Timbre {
            require(bytes.size == BYTE_SIZE) { "Truncated MeanVC2 timbre" }
            val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return MeanVc2Timbre(FloatArray(EMBEDDING).also { floats.get(it) },
                FloatArray(MEMORY).also { floats.get(it) }, FloatArray(MEMORY).also { floats.get(it) })
        }
    }
}
