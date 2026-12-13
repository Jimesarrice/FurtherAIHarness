package dev.aiharness.device

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.aiharness.feature.chat.LocalChatModelSource
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object LocalChatModule {

    @Provides
    @Singleton
    fun localChatModelSource(impl: AppLocalChatModelSource): LocalChatModelSource = impl
}
