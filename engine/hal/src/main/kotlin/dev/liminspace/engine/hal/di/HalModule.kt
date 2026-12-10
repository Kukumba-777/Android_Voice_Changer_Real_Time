package dev.liminspace.engine.hal.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.liminspace.core.common.startup.Initializer
import dev.liminspace.domain.engine.VoiceEnginePort
import dev.liminspace.domain.media.Soundboard
import dev.liminspace.engine.api.EngineDiagnostics
import dev.liminspace.engine.hal.HalDiagnostics
import dev.liminspace.engine.hal.HalEngine
import dev.liminspace.engine.hal.sound.HalSoundboard
import dev.liminspace.engine.hal.sound.SoundboardCache
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class HalBindingsModule {

    @Binds
    @Singleton
    abstract fun bindVoiceEnginePort(impl: HalEngine): VoiceEnginePort

    @Binds
    @Singleton
    abstract fun bindSoundboard(impl: HalSoundboard): Soundboard

    @Binds
    @IntoSet
    abstract fun bindSoundboardInitializer(impl: SoundboardCache): Initializer

    @Binds
    @Singleton
    abstract fun bindEngineDiagnostics(impl: HalDiagnostics): EngineDiagnostics
}
