package dev.liminspace.engine.rvc.meanvc2

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

internal class MeanVc2Ort(private val env: OrtEnvironment = OrtEnvironment.getEnvironment()) {
    fun open(file: File): OrtSession = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 2))
        options.addConfigEntry("session.intra_op.allow_spinning", "0")
        env.createSession(file.absolutePath, options)
    }

    fun run(session: OrtSession, feeds: Inputs.() -> Unit): Map<String, FloatArray> = Inputs(env).use { input ->
        input.feeds()
        session.run(input.tensors).use { result ->
            result.associate { (name, value) ->
                val buffer = (value as OnnxTensor).floatBuffer
                require(buffer.remaining() <= 65_536) { "Oversized MeanVC2 tensor: $name" }
                name to FloatArray(buffer.remaining()).also { buffer.get(it) }
            }
        }
    }

    class Inputs(private val env: OrtEnvironment) : AutoCloseable {
        val tensors = linkedMapOf<String, OnnxTensor>()

        fun floats(name: String, data: FloatArray, vararg shape: Long) {
            tensors[name] = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
        }

        fun scalar(name: String, value: Int) {
            tensors[name] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(value.toLong())), longArrayOf())
        }

        override fun close() = tensors.values.forEach(OnnxTensor::close)
    }
}

internal fun Map<String, FloatArray>.requireTensor(name: String, size: Int): FloatArray = getValue(name).also {
    check(it.size == size) { "Invalid MeanVC2 tensor size: $name (${it.size}, expected $size)" }
}
