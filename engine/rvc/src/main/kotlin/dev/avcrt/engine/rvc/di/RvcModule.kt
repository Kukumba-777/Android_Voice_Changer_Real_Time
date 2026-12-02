package dev.avcrt.engine.rvc.di

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.avcrt.domain.converter.ConversionEngine
import dev.avcrt.domain.converter.MeanVc2VoiceRegistration
import dev.avcrt.domain.converter.SystemVoiceConversion
import dev.avcrt.domain.converter.VoiceConverterFactory
import dev.avcrt.engine.rvc.RvcVoiceConverter
import dev.avcrt.engine.rvc.llvc.LlvcVoiceConverter
import dev.avcrt.engine.rvc.live.RvcSystemController
import dev.avcrt.engine.rvc.meanvc2.MeanVc2VoiceConverter
import dev.avcrt.engine.rvc.meanvc2.MeanVc2Registrar
import javax.inject.Provider

@Module
@InstallIn(SingletonComponent::class)
internal abstract class RvcBindingsModule {

    @Binds
    abstract fun bindSystemVoiceConversion(impl: RvcSystemController): SystemVoiceConversion

    @Binds
    abstract fun bindMeanVc2Registration(impl: MeanVc2Registrar): MeanVc2VoiceRegistration

    companion object {
        @Provides
        fun provideConverterFactory(
            rvc: Provider<RvcVoiceConverter>,
            llvc: Provider<LlvcVoiceConverter>,
            meanVc2: Provider<MeanVc2VoiceConverter>,
        ): VoiceConverterFactory = VoiceConverterFactory { engine ->
            when (engine) {
                ConversionEngine.RVC -> rvc.get()
                ConversionEngine.LLVC -> llvc.get()
                ConversionEngine.MEANVC2 -> meanVc2.get()
            }
        }
    }
}
