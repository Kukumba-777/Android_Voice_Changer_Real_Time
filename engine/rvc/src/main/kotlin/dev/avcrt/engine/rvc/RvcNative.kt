package dev.avcrt.engine.rvc

internal object RvcNative {
    init { System.loadLibrary("avcrt_rvc_bridge") }

    external fun configureDspSearch(nativeDirectory: String): Boolean
    external fun estimateF0(audio: FloatArray, pitch: FloatArray)
}
