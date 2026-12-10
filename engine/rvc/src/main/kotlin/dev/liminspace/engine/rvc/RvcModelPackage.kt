package dev.liminspace.engine.rvc

import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipFile

/** A portable voice package: standard ONNX for CPU, plus a split live graph for Hexagon. */
internal class RvcModelPackage(private val file: File, cache: File) : AutoCloseable {
    private val directory = java.nio.file.Files.createTempDirectory(cache.toPath(), "rvc-model-").toFile()

    fun extractCpu(): String = extract(listOf(CPU)).single()

    fun extractHtp(): List<String> = extract(listOf(PREFIX, DECODER))

    private fun extract(names: List<String>): List<String> = ZipFile(file).use { archive ->
        val version = archive.getEntry("format")
        require(version?.size == FORMAT.length.toLong() && DataInputStream(archive.getInputStream(version)).use {
            val signature = ByteArray(FORMAT.length)
            it.readFully(signature)
            signature.decodeToString() == FORMAT && it.read() == -1
        }) { "Unsupported RVC package format" }
        names.map { name ->
            val entry = archive.getEntry(name)
            require(entry != null && !entry.isDirectory && entry.size in 1..MAX_GRAPH_BYTES) {
                "Missing or oversized RVC graph: $name"
            }
            // Only these fixed names are extracted. Limit actual bytes as well as ZIP metadata.
            val destination = File(directory, name)
            archive.getInputStream(entry).use { input ->
                destination.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= entry.size) { "Invalid RVC graph size: $name" }
                        output.write(buffer, 0, count)
                    }
                    require(total == entry.size) { "Truncated RVC graph: $name" }
                }
            }
            destination.absolutePath
        }
    }

    override fun close() { directory.deleteRecursively() }

    private companion object {
        const val FORMAT = "liminspace-rvc-htp-v1\n"
        const val CPU = "voice.onnx"
        const val PREFIX = "prefix.onnx"
        const val DECODER = "decoder.onnx"
        const val MAX_GRAPH_BYTES = 512L * 1024 * 1024
    }
}
