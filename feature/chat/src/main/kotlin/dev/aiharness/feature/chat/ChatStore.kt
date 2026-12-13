package dev.aiharness.feature.chat

import dev.aiharness.core.data.db.AssistantDao
import dev.aiharness.core.data.db.ModelDao
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.db.SessionGroupEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.repo.SessionRepository
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.FlatSessionSort
import dev.aiharness.core.data.settings.SessionListPreferences
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.session.SessionDraft
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/** 聊天层依赖的最小数据接口；测试用内存 fake。 */
interface ChatStore {
    fun observeSessions(): Flow<List<SessionEntity>>
    fun observeSessionHistory(): Flow<List<SessionEntity>> = observeSessions()
    fun observeSessionGroups(): Flow<List<SessionGroupEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
    fun observeSessionListPreferences(): Flow<SessionListPreferences> =
        kotlinx.coroutines.flow.flowOf(SessionListPreferences())

    suspend fun createSessionGroup(name: String): SessionGroupEntity = error("Session groups unavailable")
    suspend fun renameSessionGroup(id: String, name: String): Int = 0
    suspend fun deleteSessionGroup(id: String): Int = 0
    suspend fun setSessionGroup(id: String, groupId: String?): Int = 0
    fun observeHasUserInput(id: String): Flow<Boolean> = kotlinx.coroutines.flow.emptyFlow()
    suspend fun setSessionGroupBeforeFirstInput(id: String, groupId: String?): Int = 0
    suspend fun saveSessionOrder(ids: List<String>): Boolean = false
    suspend fun saveSessionGroupOrder(ids: List<String>): Boolean = false
    suspend fun setSessionGroupingEnabled(enabled: Boolean) = Unit
    suspend fun setFlatSessionSort(sort: FlatSessionSort) = Unit
    suspend fun setSessionGroupCollapsed(id: String, collapsed: Boolean) = Unit
    suspend fun markSessionUsed(id: String) = Unit

    fun observeEnabledModels(): Flow<List<ModelEntity>>
    fun observeProviderPreferences(): Flow<dev.aiharness.core.data.settings.ProviderPreferences> =
        kotlinx.coroutines.flow.flowOf(dev.aiharness.core.data.settings.ProviderPreferences())
    fun observeProviders(): Flow<List<ProviderEntity>>
    fun observeAssistants(): Flow<List<dev.aiharness.core.data.db.AssistantEntity>>
    suspend fun providerById(id: String): ProviderEntity?
    suspend fun modelById(id: String): ModelEntity?
    suspend fun apiKeyFor(provider: ProviderEntity): String?
    suspend fun settings(): AppSettings
    suspend fun createSession(title: String, modelRef: String?, assistantId: String? = null): SessionEntity
    suspend fun createReservedSession(title: String, modelRef: String?, assistantId: String?): Pair<SessionEntity, AutoCloseable> {
        val session = createSession(title, modelRef, assistantId)
        val lease = dev.aiharness.core.data.archive.SessionWriteBarrier.tryWrite(session.id)
            ?: throw dev.aiharness.core.data.archive.SessionWriteBarrier.Busy()
        return session to lease
    }
    suspend fun renameSession(id: String, title: String)
    suspend fun renameSessionIf(id: String, expected: String, title: String): Int
    suspend fun setSessionModel(id: String, modelRef: String?)
    suspend fun setSessionAssistant(id: String, assistantId: String?)
    suspend fun touchSession(id: String)
    suspend fun markSessionPermanent(id: String)
    suspend fun commitSessionDraft(id: String)
    suspend fun setSessionDraft(id: String, text: String)
    suspend fun hasActiveSession(id: String): Boolean = observeSessions().first().any { it.id == id }
    suspend fun sessionDraft(id: String): dev.aiharness.core.session.SessionDraft
    suspend fun saveSessionDraft(id: String, draft: SessionDraft): SessionDraft
    suspend fun saveSessionDraftIfUnchanged(id: String, expected: SessionDraft, draft: SessionDraft): SessionDraft? = null
    suspend fun consumeSessionDraft(id: String, expected: dev.aiharness.core.session.SessionDraft): Boolean
    suspend fun deleteEmptyTemporarySession(id: String)
    suspend fun deleteSession(id: String)
    suspend fun previewDeletion(id:String):dev.aiharness.core.data.repo.SessionDeletionPreview = dev.aiharness.core.data.repo.SessionDeletionPreview()
    suspend fun deleteConfirmed(id:String,fingerprint:String)=deleteSession(id)

    /** 极客模式：模型创建的 Skill / MCP 配置写回设置；默认实现供测试替身忽略。 */
    suspend fun addCustomSkill(skill: dev.aiharness.agent.CustomSkill) = Unit

    suspend fun addMcpServer(server: dev.aiharness.agent.McpServerConfig) = Unit
}

class RoomChatStore(
    private val providers: ProviderRepository,
    private val sessions: SessionRepository,
    private val modelDao: ModelDao,
    private val assistantDao: AssistantDao,
    private val settingsStore: SettingsStore,
) : ChatStore {

    override fun observeSessions(): Flow<List<SessionEntity>> = sessions.observeAll()
    override fun observeSessionHistory(): Flow<List<SessionEntity>> = sessions.observeHistory()

    override fun observeSessionGroups() = sessions.observeGroups()
    override fun observeSessionListPreferences() = settingsStore.sessionListPreferences
    override suspend fun createSessionGroup(name: String) = sessions.createGroup(name)
    override suspend fun renameSessionGroup(id: String, name: String) = sessions.renameGroup(id, name)
    override suspend fun deleteSessionGroup(id: String) = sessions.deleteGroup(id)
    override suspend fun setSessionGroup(id: String, groupId: String?) = sessions.setGroup(id, groupId)
    override fun observeHasUserInput(id: String) = sessions.observeHasUserInput(id)
    override suspend fun setSessionGroupBeforeFirstInput(id: String, groupId: String?) = sessions.setGroupBeforeFirstInput(id, groupId)
    override suspend fun saveSessionOrder(ids: List<String>) = sessions.saveSessionOrder(ids)
    override suspend fun saveSessionGroupOrder(ids: List<String>) = sessions.saveGroupOrder(ids)
    override suspend fun setSessionGroupingEnabled(enabled: Boolean) = settingsStore.setSessionGroupingEnabled(enabled)
    override suspend fun setFlatSessionSort(sort: FlatSessionSort) = settingsStore.setFlatSessionSort(sort)
    override suspend fun setSessionGroupCollapsed(id: String, collapsed: Boolean) = settingsStore.setSessionGroupCollapsed(id, collapsed)
    override suspend fun markSessionUsed(id: String) = sessions.markUsed(id)

    override fun observeEnabledModels(): Flow<List<ModelEntity>> = providers.observeEnabledModels()

    override fun observeProviderPreferences() = providers.preferences

    override fun observeProviders(): Flow<List<ProviderEntity>> = providers.observeProviders()

    override fun observeAssistants(): Flow<List<dev.aiharness.core.data.db.AssistantEntity>> =
        assistantDao.observeAll()

    override suspend fun providerById(id: String): ProviderEntity? = providers.byId(id)

    override suspend fun modelById(id: String): ModelEntity? = modelDao.byId(id)

    override suspend fun apiKeyFor(provider: ProviderEntity): String? = providers.apiKeyFor(provider)

    override suspend fun settings(): AppSettings = settingsStore.settings.first()

    override suspend fun createSession(
        title: String,
        modelRef: String?,
        assistantId: String?,
    ): SessionEntity = sessions.create(title, assistantId = assistantId, modelRef = modelRef, temporary = true)

    override suspend fun createReservedSession(title: String, modelRef: String?, assistantId: String?): Pair<SessionEntity, AutoCloseable> {
        val id = java.util.UUID.randomUUID().toString()
        val lease = dev.aiharness.core.data.archive.SessionWriteBarrier.tryWrite(id)
            ?: throw dev.aiharness.core.data.archive.SessionWriteBarrier.Busy()
        try {
            return sessions.create(title, assistantId, modelRef, temporary = true, id = id) to lease
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
    }

    override suspend fun renameSession(id: String, title: String) = sessions.rename(id, title)

    override suspend fun renameSessionIf(id: String, expected: String, title: String): Int = sessions.renameIf(id, expected, title)

    override suspend fun setSessionModel(id: String, modelRef: String?) = sessions.setModel(id, modelRef)

    override suspend fun setSessionAssistant(id: String, assistantId: String?) =
        sessions.setAssistant(id, assistantId)

    override suspend fun touchSession(id: String) = sessions.touch(id)

    override suspend fun markSessionPermanent(id: String) = sessions.markPermanent(id)

    override suspend fun commitSessionDraft(id: String) = sessions.commitDraft(id)

    override suspend fun setSessionDraft(id: String, text: String) = sessions.setDraft(id, text)

    override suspend fun hasActiveSession(id: String): Boolean = sessions.byId(id) != null

    override suspend fun sessionDraft(id: String) = sessions.draft(id)

    override suspend fun saveSessionDraft(id: String, draft: dev.aiharness.core.session.SessionDraft) =
        sessions.saveDraft(id, draft.text, draft.localSources, draft.revision)

    override suspend fun saveSessionDraftIfUnchanged(id: String, expected: SessionDraft, draft: SessionDraft) =
        sessions.saveDraftIfUnchanged(id, expected, draft)

    override suspend fun consumeSessionDraft(id: String, expected: dev.aiharness.core.session.SessionDraft) =
        sessions.consumeDraft(id, expected)

    override suspend fun deleteEmptyTemporarySession(id: String) = sessions.deleteEmptyTemporary(id)

    override suspend fun deleteSession(id: String) = sessions.delete(id)

    override suspend fun previewDeletion(id: String) = sessions.previewDeletion(id)

    override suspend fun deleteConfirmed(id: String, fingerprint: String) = sessions.delete(id, fingerprint)

    override suspend fun addCustomSkill(skill: dev.aiharness.agent.CustomSkill) {
        val current = dev.aiharness.agent.CustomSkillCodec.decode(settingsStore.settings.first().customSkillsJson)
        settingsStore.setCustomSkillsJson(
            dev.aiharness.agent.CustomSkillCodec.encode(current + skill)
        )
    }

    override suspend fun addMcpServer(server: dev.aiharness.agent.McpServerConfig) {
        check(settingsStore.updateMcpServersJson { raw ->
            dev.aiharness.agent.McpConfigCodec.edit(raw, server.id, matchesCurrent = { it == null }) { server }
        }) { "MCP configuration changed" }
    }
}
