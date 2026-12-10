package dev.liminspace.engine.rvc.llvc

import ai.onnxruntime.NodeInfo
import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import dev.liminspace.domain.converter.LlvcSampleRates
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** LLVC waveform graph with explicit recurrent state. No state survives a capture epoch. */
internal class LlvcModel(private val env: OrtEnvironment, private val session: OrtSession) : AutoCloseable {
    private val metadata = session.metadata.customMetadata
    private val inputs = session.inputInfo
    private val outputs = session.outputInfo
    private val states = listOf("encoder", "decoder", "synthesis", "prenet").filter { it in inputs }
    private val pcmShape = shape(inputs, "pcm")
    private val audioShape = shape(outputs, "audio")
    val left = metadata.getValue("left_samples").toInt()
    val right = metadata.getValue("right_samples").toInt()
    val block = audioShape.last().toInt()
    val rate: Int
    private val tensors = mutableListOf<OnnxTensor>()
    private val pcm: Slot
    private val audio: Slot
    private val caches: List<List<Slot>>
    private val feeds: List<Map<String, OnnxTensor>>
    private val fetches: List<Map<String, OnnxTensor>>
    private var activeCache = 0

    init {
        val modelRate = metadata["sample_rate"]?.toIntOrNull()
        require(metadata["liminspace_format"] == "llvc-stream-v1" && modelRate != null && modelRate in LlvcSampleRates.supported) {
            "Expected an LiminSpace LLVC export at 16, 32 or 48 kHz"
        }
        rate = modelRate
        require(states.size >= 3 && states.take(3) == listOf("encoder", "decoder", "synthesis") &&
            inputs.keys == (states + "pcm").toSet() && outputs.keys == (states.map { "next_$it" } + "audio").toSet()) {
            "Invalid LLVC cache tensor names"
        }
        require(block in rate / 50..rate * 160 / 1000 && left in 0..minOf(rate / 50, block / 2) &&
            right in 0..minOf(rate / 50, block / 2) &&
            audioShape.contentEquals(longArrayOf(1, 1, block.toLong())) &&
            pcmShape.contentEquals(longArrayOf(1, 1, (left + block + right).toLong()))) { "Invalid LLVC audio shape" }
        val stateShapes = states.map { name ->
            shape(inputs, name).also { require(it.contentEquals(shape(outputs, "next_$name"))) { "Invalid $name cache" } }
        }
        require(stateShapes.sumOf(::elements) <= MAX_CACHE_FLOATS) { "LLVC caches exceed memory limit" }
        try {
            pcm = slot(pcmShape)
            audio = slot(audioShape)
            // Pin outputs and alternate cache buffers. No cache copies through the Java heap.
            caches = List(2) { stateShapes.map(::slot) }
            feeds = caches.map { bank -> states.zip(bank.map { it.tensor }).toMap() + ("pcm" to pcm.tensor) }
            fetches = caches.map { bank -> states.map { "next_$it" }.zip(bank.map { it.tensor }).toMap() + ("audio" to audio.tensor) }
            run(FloatArray(left + block + right))
            reset()
        } catch (e: Exception) {
            tensors.forEach(OnnxTensor::close)
            throw e
        }
    }

    fun run(input: FloatArray): FloatArray {
        pcm.buffer.clear()
        pcm.buffer.put(input).rewind()
        val next = 1 - activeCache
        session.run(feeds[activeCache], fetches[next]).use {
            audio.buffer.rewind()
            val output = FloatArray(block)
            audio.buffer.get(output)
            check(output.all(Float::isFinite)) { "LLVC returned non-finite audio" }
            activeCache = next
            return output
        }
    }

    fun reset() {
        activeCache = 0
        // The other bank is exclusively an output until it has been overwritten.
        caches[0].forEach { slot ->
            val buffer = slot.buffer
            buffer.clear()
            var remaining = buffer.capacity()
            while (remaining > 0) {
                val count = minOf(remaining, zeros.size)
                buffer.put(zeros, 0, count)
                remaining -= count
            }
            buffer.rewind()
        }
    }

    override fun close() {
        try {
            tensors.forEach(OnnxTensor::close)
        } finally {
            session.close()
        }
    }

    private fun slot(shape: LongArray): Slot {
        val buffer = ByteBuffer.allocateDirect(elements(shape) * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val tensor = OnnxTensor.createTensor(env, buffer, shape).also(tensors::add)
        return Slot(buffer, tensor)
    }

    private data class Slot(val buffer: FloatBuffer, val tensor: OnnxTensor)

    companion object {
        private const val MAX_CACHE_FLOATS = 1_048_576
        private val zeros = FloatArray(4096)

        private fun shape(nodes: Map<String, NodeInfo>, name: String): LongArray {
            val info = nodes[name]?.info as? TensorInfo
            require(info != null && info.type == OnnxJavaType.FLOAT && info.shape.size in 1..4) { "Invalid $name tensor" }
            elements(info.shape)
            return info.shape
        }

        private fun elements(shape: LongArray): Int {
            var size = 1L
            for (axis in shape) {
                require(axis in 1..(MAX_CACHE_FLOATS / size)) { "Expected a bounded fixed tensor shape" }
                size *= axis
            }
            return size.toInt()
        }
    }
}
