package dev.aiharness.device

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.aiharness.agent.DeepSeekChatTools
import dev.aiharness.agent.MinimalWebSearchBackend
import dev.aiharness.agent.SearchBackend
import dev.aiharness.core.engine.OnlineAudioService
import dev.aiharness.feature.chat.MinimalChatSearch
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class DeepSeekToolsModule {

    @Binds
    @Singleton
    abstract fun deepSeekChatTools(impl: AppDeepSeekChatTools): DeepSeekChatTools

    @Binds
    @Singleton
    abstract fun webSearchBackend(impl: AppWebSearchBackend): SearchBackend

    @Binds
    @Singleton
    abstract fun onlineAudioService(impl: AppOnlineAudioService): OnlineAudioService

    @Binds @Singleton
    abstract fun speechSynthesis(impl:AppSpeechSynthesisService):dev.aiharness.core.engine.SpeechSynthesisService

    @Binds @Singleton
    abstract fun voiceClone(impl:ReservedVoiceCloneService):dev.aiharness.core.engine.VoiceCloneService

    companion object {
        @Provides
        @Singleton
        @MinimalChatSearch
        fun minimalWebSearchBackend(): SearchBackend = MinimalWebSearchBackend()
    }
}
