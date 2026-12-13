package dev.aiharness.device

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.aiharness.engine.cloud.OnlineAudioApi
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AudioModule {

    @Provides
    @Singleton
    fun onlineAudioApi(): OnlineAudioApi = OnlineAudioApi()
}