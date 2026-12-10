package dev.liminspace.engine.avatar

import android.content.Context
import java.nio.ByteBuffer

internal object MediaPipeModelAssets {
    private val models = mutableMapOf<String, ByteBuffer>()

    @Synchronized
    fun buffer(context: Context, asset: String): ByteBuffer {
        // MediaPipe's path loader can rewrite a cached file while another graph
        // still has it mapped. Share immutable model bytes instead of that file.
        val model = models.getOrPut(asset) {
            val bytes = context.assets.open(asset).use { it.readBytes() }
            ByteBuffer.allocateDirect(bytes.size).apply {
                put(bytes)
                flip()
            }.asReadOnlyBuffer()
        }
        return model.duplicate()
    }
}
