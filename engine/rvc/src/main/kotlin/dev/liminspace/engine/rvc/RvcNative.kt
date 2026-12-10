package dev.liminspace.engine.rvc

internal object RvcNative {
    init { System.loadLibrary("liminspace_rvc_bridge") }

    external fun configureDspSearch(nativeDirectory: String): Boolean
    external fun estimateF0(audio: FloatArray, pitch: FloatArray)
}
