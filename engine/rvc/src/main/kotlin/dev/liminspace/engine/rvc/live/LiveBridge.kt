package dev.liminspace.engine.rvc.live

internal object LiveBridge {
    init { System.loadLibrary("liminspace_rvc_bridge") }

    external fun open(): Long
    external fun attached(handle: Long): Boolean
    external fun status(handle: Long): Long
    external fun queueDepth(handle: Long): Long
    external fun read(handle: Long, input: ShortArray, epoch: Int): Int
    external fun reset(handle: Long)
    external fun write(handle: Long, output: ShortArray, epoch: Int): Boolean
    external fun close(handle: Long)
    external fun layout(): String
}
