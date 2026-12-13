package dev.aiharness.feature.chat

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.aiharness.core.data.db.AssistantDao
import dev.aiharness.core.data.db.ModelDao
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.repo.SessionRepository
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.workspace.WorkspaceStore
import dev.aiharness.agent.SearchBackend
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import javax.inject.Qualifier
import javax.inject.Singleton

@Qualifier
@Retention(AnnotationRetention.RUNTIME)
annotation class MinimalChatSearch

@Module
@InstallIn(SingletonComponent::class)
object ChatModule {

    @Provides
    @Singleton
    fun chatStore(
        providers: ProviderRepository,
        sessions: SessionRepository,
        modelDao: ModelDao,
        assistantDao: AssistantDao,
        settingsStore: SettingsStore,
    ): ChatStore = RoomChatStore(providers, sessions, modelDao, assistantDao, settingsStore)

    @Provides
    @Singleton
    fun engineFactory(localModels: LocalChatModelSource): ChatEngineFactory =
        CloudChatEngineFactory(localModels)

    @Provides
    @Singleton
    fun toolRegistryFactory(
        workspace: WorkspaceStore,
        searchBackend: SearchBackend,
        @MinimalChatSearch minimalSearchBackend: SearchBackend,
        hostTools: dev.aiharness.agent.HostTools,
    ): ChatToolRegistryFactory {
        return CloudChatToolRegistryFactory(
            workspace = workspace,
            // AndroidHostTools provides the permission-aware file definitions.
            searchBackend = searchBackend,
            hostTools = hostTools,
            minimalSearchBackend = minimalSearchBackend,
        )
    }

    @Provides
    @ChatIoDispatcher
    fun chatIoDispatcher(): CoroutineDispatcher = Dispatchers.IO
}
