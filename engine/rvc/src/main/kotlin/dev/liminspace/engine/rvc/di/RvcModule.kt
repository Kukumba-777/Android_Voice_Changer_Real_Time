package dev.liminspace.engine.rvc.di

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.liminspace.domain.converter.ConversionEngine
import dev.liminspace.domain.converter.MeanVc2VoiceRegistration
import dev.liminspace.domain.converter.SystemVoiceConversion
import dev.liminspace.domain.converter.VoiceConverterFactory
import dev.liminspace.engine.rvc.RvcVoiceConverter
import dev.liminspace.engine.rvc.llvc.LlvcVoiceConverter
import dev.liminspace.engine.rvc.live.RvcSystemController
import dev.liminspace.engine.rvc.meanvc2.MeanVc2VoiceConverter
import dev.liminspace.engine.rvc.meanvc2.MeanVc2Registrar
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
