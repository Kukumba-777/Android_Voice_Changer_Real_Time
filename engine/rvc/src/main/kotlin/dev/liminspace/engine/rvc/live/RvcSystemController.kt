package dev.liminspace.engine.rvc.live

import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.liminspace.domain.converter.ConversionParams
import dev.liminspace.domain.converter.ConversionEngine
import dev.liminspace.domain.converter.LiveConversionStatus
import dev.liminspace.domain.converter.SharedModels
import dev.liminspace.domain.converter.SystemVoiceConversion
import dev.liminspace.domain.converter.VoiceModel
import dev.liminspace.engine.rvc.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class RvcSystemController @Inject constructor(
    @ApplicationContext private val context: Context,
) : SystemVoiceConversion {
    internal data class Request(
        val engine: ConversionEngine,
        val shared: SharedModels,
        val voice: VoiceModel,
        val params: ConversionParams,
    )

    private val mutableStatus = MutableStateFlow<LiveConversionStatus>(LiveConversionStatus.Idle)
    override val status = mutableStatus.asStateFlow()
    internal var request: Request? = null
        private set

    override fun start(engine: ConversionEngine, shared: SharedModels, voice: VoiceModel, params: ConversionParams) {
        if (request != null) return
        request = Request(engine, shared, voice, params)
        update(LiveConversionStatus.Preparing)
        try {
            context.startForegroundService(Intent(context, RvcLiveService::class.java))
        } catch (e: RuntimeException) {
            finished(context.getString(R.string.rvc_live_start_failed))
        }
    }

    override fun stop() {
        context.stopService(Intent(context, RvcLiveService::class.java))
    }

    internal fun update(status: LiveConversionStatus) { mutableStatus.value = status }

    internal fun finished(error: String?) {
        request = null
        update(if (error == null) LiveConversionStatus.Idle else LiveConversionStatus.Failed(error))
    }
}
