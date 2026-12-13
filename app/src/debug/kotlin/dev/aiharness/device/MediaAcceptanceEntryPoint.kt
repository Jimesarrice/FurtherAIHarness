package dev.aiharness.device

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.aiharness.core.data.repo.SessionRepository
import dev.aiharness.core.session.EventStore

/** Device acceptance uses the same service and conversation store as the debug app. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface MediaAcceptanceEntryPoint {
    fun modelDiscovery(): MediaModelDiscovery
    fun mediaDocs(): MediaProviderDocs
    fun mediaStore(): MediaServiceStore
    fun mediaHostTools(): AndroidHostTools
    fun chatToolRegistry(): dev.aiharness.feature.chat.ChatToolRegistryFactory
    fun deepSeekChatTools(): dev.aiharness.agent.DeepSeekChatTools
    fun speech(): dev.aiharness.core.engine.SpeechSynthesisService
    fun sessions(): SessionRepository
    fun events(): EventStore
}
