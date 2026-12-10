package dev.liminspace.engine.rvc

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Build
import org.json.JSONArray
import timber.log.Timber
import java.io.File

internal object RvcHtp {
    private const val TAG = "liminspace-rvc"
    private const val QNN_PROVIDER = "QNNExecutionProvider"

    fun backend(context: Context): File? {
        val manufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else "unknown"
        val model = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "unknown"
        val hardware = listOf(manufacturer, Build.HARDWARE)
        val qualcomm = hardware.any { name ->
            listOf("qualcomm", "qti", "qcom").any { name.contains(it, ignoreCase = true) }
        }
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val backend = File(nativeDir, "libQnnHtp.so")
        val packaged = backend.isFile && nativeDir.list().orEmpty().any { it.matches(Regex("libQnnHtpV[0-9]+Skel\\.so")) }
        val provider = OrtProvider.QNN in OrtEnvironment.getAvailableProviders()
        Timber.tag(TAG).i("HTP detection: soc=%s manufacturer=%s hardware=%s qualcomm=%s qnn=%s packaged=%s",
            model, manufacturer, Build.HARDWARE, qualcomm, provider, packaged)
        if (!qualcomm || !provider || !packaged) return null
        check(RvcNative.configureDspSearch(nativeDir.absolutePath)) { "Cannot configure Hexagon library search" }
        return backend
    }

    fun options(options: OrtSession.SessionOptions, backend: File, profile: File) {
        options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING)
        options.enableProfiling(profile.absolutePath)
        options.addQnn(mapOf(
            "backend_path" to backend.absolutePath,
            "htp_performance_mode" to "sustained_high_performance",
        ))
    }

    fun verify(session: OrtSession) {
        val profile = File(session.endProfiling())
        try {
            val events = JSONArray(profile.readText())
            var acceleratedUs = 0L
            var totalUs = 0L
            var htpCalls = 0
            for (i in 0 until events.length()) {
                val event = events.getJSONObject(i)
                if (!event.optString("name").endsWith("_kernel_time")) continue
                val duration = event.optLong("dur")
                totalUs += duration
                if (event.optJSONObject("args")?.optString("provider") == QNN_PROVIDER) {
                    acceleratedUs += duration
                    htpCalls++
                }
            }
            check(htpCalls > 0 && acceleratedUs > totalUs / 2) { "No substantial Hexagon execution in the decoder probe" }
            Timber.tag(TAG).i("HTP verified: QNN kernel calls=%d, QNN kernel time=%d%%", htpCalls, 100 * acceleratedUs / totalUs)
        } finally {
            profile.delete()
        }
    }

    fun validateSplit(prefix: OrtSession, decoder: OrtSession) {
        require(prefix.outputNames == decoder.inputNames && decoder.outputNames == setOf("audio")) {
            "Invalid RVC split graph boundaries"
        }
    }

    fun decoderInputs(decoder: OrtSession, intermediate: OrtSession.Result): Map<String, OnnxTensor> =
        decoder.inputNames.associateWith { name -> intermediate.get(name).orElseThrow() as OnnxTensor }
}
