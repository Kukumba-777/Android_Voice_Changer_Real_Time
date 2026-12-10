package dev.liminspace.data.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.liminspace.data.backup.UserBackupImpl
import dev.liminspace.data.log.ExternalLogReaderImpl
import dev.liminspace.data.log.LogRepositoryImpl
import dev.liminspace.data.media.MediaRepositoryImpl
import dev.liminspace.data.preset.PresetRepositoryImpl
import dev.liminspace.data.settings.SettingsRepositoryImpl
import dev.liminspace.domain.log.ExternalLogReader
import dev.liminspace.domain.log.LogRepository
import dev.liminspace.domain.media.MediaRepository
import dev.liminspace.domain.media.UserBackup
import dev.liminspace.domain.preset.PresetRepository
import dev.liminspace.domain.settings.SettingsRepository
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class DataBindingsModule {

    @Binds
    @Singleton
    abstract fun bindMediaRepository(impl: MediaRepositoryImpl): MediaRepository

    @Binds
    abstract fun bindUserBackup(impl: UserBackupImpl): UserBackup

    @Binds
    @Singleton
    abstract fun bindSettingsRepository(impl: SettingsRepositoryImpl): SettingsRepository

    @Binds
    @Singleton
    abstract fun bindPresetRepository(impl: PresetRepositoryImpl): PresetRepository

    @Binds
    @Singleton
    abstract fun bindLogRepository(impl: LogRepositoryImpl): LogRepository

    @Binds
    @Singleton
    abstract fun bindExternalLogReader(impl: ExternalLogReaderImpl): ExternalLogReader
}
