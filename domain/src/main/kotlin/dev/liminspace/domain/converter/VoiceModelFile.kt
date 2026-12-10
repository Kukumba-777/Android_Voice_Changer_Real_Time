package dev.liminspace.domain.converter

object VoiceModelFile {
    const val PACKAGE_EXTENSION = "rvcpack"

    fun isPackage(name: String) = name.endsWith(".$PACKAGE_EXTENSION", ignoreCase = true)

    fun isModel(name: String) = isPackage(name) || isMeanVc2(name) || name.endsWith(".onnx", ignoreCase = true)

    fun isEncoderCandidate(name: String) = name.endsWith(".onnx", ignoreCase = true) && !isLlvc(name)

    fun matchesEngine(name: String, engine: ConversionEngine) = when (engine) {
        ConversionEngine.RVC -> isPackage(name) || isEncoderCandidate(name)
        ConversionEngine.LLVC -> isLlvc(name)
        ConversionEngine.MEANVC2 -> isMeanVc2(name)
    }

    private fun isLlvc(name: String) = name.endsWith(".llvc.onnx", ignoreCase = true)
    private fun isMeanVc2(name: String) = name.endsWith(".meanvc2pack", ignoreCase = true)
}
