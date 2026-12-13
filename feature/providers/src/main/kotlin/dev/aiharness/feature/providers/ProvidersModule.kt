package dev.aiharness.feature.providers

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.aiharness.core.data.db.ModelDao
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.engine.cloud.DeepSeekApi
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object ProvidersModule {

    @Provides
    @Singleton
    fun modelDiscoverer(): ModelDiscoverer = CloudModelDiscoverer()

    @Provides
    @Singleton
    fun providersStore(
        repository: ProviderRepository,
        modelDao: ModelDao,
        settings: dev.aiharness.core.data.settings.SettingsStore,
    ): ProvidersStore = RoomProvidersStore(repository, modelDao, settings)

    @Provides
    @Singleton
    fun deepSeekApi(): DeepSeekApi = DeepSeekApi()
}
