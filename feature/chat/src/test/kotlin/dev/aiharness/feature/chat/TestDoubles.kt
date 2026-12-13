package dev.aiharness.feature.chat

import dev.aiharness.agent.DeepSeekChatTools
import dev.aiharness.agent.SearchBudget
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.data.db.AssistantEntity
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.TextOnlyEngine
import dev.aiharness.core.engine.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow

class FakeChatStore(
    sessions: List<SessionEntity>,
    models: List<ModelEntity>,
    providers: List<ProviderEntity>,
    var appSettings: AppSettings = AppSettings(),
) : ChatStore {

    val sessionsFlow = MutableStateFlow(sessions)
    val modelsFlow = MutableStateFlow(models)
    val providersFlow = MutableStateFlow(providers)
    val providerPreferences = MutableStateFlow(dev.aiharness.core.data.settings.ProviderPreferences())
    override fun observeProviderPreferences() = providerPreferences
    val assistantsFlow = MutableStateFlow<List<AssistantEntity>>(emptyList())
    var apiKey: String? = "test-key"

    override fun observeSessions(): Flow<List<SessionEntity>> = sessionsFlow
    override fun observeEnabledModels(): Flow<List<ModelEntity>> = modelsFlow
    override fun observeProviders(): Flow<List<ProviderEntity>> = providersFlow
    override fun observeAssistants(): Flow<List<AssistantEntity>> = assistantsFlow

    override suspend fun providerById(id: String): ProviderEntity? =
        providersFlow.value.firstOrNull { it.id == id }

    override suspend fun modelById(id: String): ModelEntity? =
        modelsFlow.value.firstOrNull { it.id == id }

    override suspend fun apiKeyFor(provider: ProviderEntity): String? = apiKey
    override suspend fun settings(): AppSettings = appSettings

    override suspend fun createSession(
        title: String,
        modelRef: String?,
        assistantId: String?,
    ): SessionEntity {
        val session = SessionEntity(
            id = "new-session",
            assistantId = assistantId,
            title = title,
            temporary = true,
            modelRef = modelRef,
            createdAt = 1,
            updatedAt = 1,
        )
        sessionsFlow.value = sessionsFlow.value + session
        return session
    }

    override suspend fun renameSession(id: String, title: String) {
        sessionsFlow.value = sessionsFlow.value.map {
            if (it.id == id) it.copy(title = title) else it
        }
    }

    override suspend fun renameSessionIf(id: String, expected: String, title: String): Int {
        val current = sessionsFlow.value
        if (current.none { it.id == id && it.title == expected }) return 0
        return if (sessionsFlow.compareAndSet(current, current.map { if (it.id == id) it.copy(title = title) else it })) 1 else 0
    }

    override suspend fun setSessionModel(id: String, modelRef: String?) {
        sessionsFlow.value = sessionsFlow.value.map {
            if (it.id == id) it.copy(modelRef = modelRef) else it
        }
    }

    override suspend fun setSessionAssistant(id: String, assistantId: String?) {
        sessionsFlow.value = sessionsFlow.value.map {
            if (it.id == id) it.copy(assistantId = assistantId) else it
        }
    }

    override suspend fun touchSession(id: String) = Unit

    override suspend fun markSessionPermanent(id: String) {
        sessionsFlow.value = sessionsFlow.value.map { if (it.id == id) it.copy(temporary = false) else it }
    }

    override suspend fun commitSessionDraft(id: String) {
        sessionsFlow.value = sessionsFlow.value.map { if (it.id == id) it.copy(draftText = "", temporary = false) else it }
    }

    override suspend fun setSessionDraft(id: String, text: String) {
        sessionsFlow.value = sessionsFlow.value.map { if (it.id == id) it.copy(draftText = text) else it }
    }

    val draftSnapshots = mutableMapOf<String, dev.aiharness.core.session.SessionDraft>()
    var beforeDraftSave: suspend () -> Unit = {}
    var beforeDraftConsume: suspend () -> Unit = {}
    var failDraftSave = false

    override suspend fun sessionDraft(id: String): dev.aiharness.core.session.SessionDraft =
        draftSnapshots[id] ?: dev.aiharness.core.session.SessionDraft(sessionsFlow.value.firstOrNull { it.id == id }?.draftText.orEmpty())

    override suspend fun saveSessionDraft(id: String, draft: dev.aiharness.core.session.SessionDraft): dev.aiharness.core.session.SessionDraft {
        beforeDraftSave()
        return writeDraft(id, draft)
    }

    override suspend fun saveSessionDraftIfUnchanged(
        id: String, expected: dev.aiharness.core.session.SessionDraft, draft: dev.aiharness.core.session.SessionDraft,
    ): dev.aiharness.core.session.SessionDraft? {
        beforeDraftSave()
        if (sessionsFlow.value.none { it.id == id } || sessionDraft(id) != expected) return null
        return writeDraft(id, draft)
    }

    private suspend fun writeDraft(id: String, draft: dev.aiharness.core.session.SessionDraft): dev.aiharness.core.session.SessionDraft {
        check(!failDraftSave) { "synthetic source persistence failure" }
        val saved = draft.copy(localSources = if (draft.text.isEmpty()) emptySet() else sessionDraft(id).localSources + draft.localSources)
        draftSnapshots[id] = saved
        sessionsFlow.value = sessionsFlow.value.map { if (it.id == id) it.copy(draftText = saved.text) else it }
        return saved
    }

    override suspend fun consumeSessionDraft(id: String, expected: dev.aiharness.core.session.SessionDraft): Boolean {
        beforeDraftConsume()
        sessionsFlow.value = sessionsFlow.value.map { if (it.id == id) it.copy(temporary = false) else it }
        if (sessionDraft(id) != expected) return false
        draftSnapshots[id] = dev.aiharness.core.session.SessionDraft(revision = java.util.UUID.randomUUID().toString())
        sessionsFlow.value = sessionsFlow.value.map { if (it.id == id) it.copy(draftText = "") else it }
        return true
    }

    val nonEmptySessions = mutableSetOf<String>()
    override suspend fun deleteEmptyTemporarySession(id: String) {
        sessionsFlow.value = sessionsFlow.value.filterNot {
            it.id == id && it.temporary && it.draftText.isBlank() && id !in nonEmptySessions
        }
    }

    override suspend fun deleteSession(id: String) {
        sessionsFlow.value = sessionsFlow.value.filter { it.id != id }
        modelsFlow.value = modelsFlow.value.filter { it.providerId != id }
    }
}

class FakeDeepSeekChatTools(
    private val available: Boolean = false,
    private val defs: List<ToolDefinition> = emptyList(),
) : DeepSeekChatTools {
    override suspend fun isAvailable(): Boolean = available
    override fun definitions(): List<ToolDefinition> = defs
}

class FakeEngineFactory(private val engine: CompletionEngine) : ChatEngineFactory {
    override fun create(
        provider: ProviderEntity,
        apiKey: String?,
        modelId: String?,
        contextLimit: Int?,
    ): CompletionEngine = engine
}

class FakeLocalChatModelSource(
    models: List<LocalChatModel> = emptyList(),
    private val engine: CompletionEngine? = null,
) : LocalChatModelSource {

    val modelsFlow = MutableStateFlow(models)

    override fun observeModels(): Flow<List<LocalChatModel>> = modelsFlow

    override fun createEngine(fileName: String, contextLimit: Int): CompletionEngine =
        engine ?: error("未配置本机引擎：$fileName")
}

/** 记录请求的引擎，用于断言助手提示词/工具是否进入请求。 */
class CapturingEngine : CompletionEngine {
    val requests = mutableListOf<GenerateRequest>()

    override val id: String = "capturing"

    override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow {
        requests += request
        emit(StreamChunk.Finish(FinishReason.STOP))
    }

    override suspend fun stop() = Unit
}

class TextOnlyCapturingEngine : CompletionEngine, TextOnlyEngine {
    val requests = mutableListOf<GenerateRequest>()

    override val id: String = "text-only"

    override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow {
        requests += request
        emit(StreamChunk.Finish(FinishReason.STOP))
    }

    override suspend fun stop() = Unit
}

class ScriptedEngine(
    private val scripts: MutableList<List<StreamChunk>>,
) : CompletionEngine {
    constructor(vararg scripts: List<StreamChunk>) : this(scripts.toMutableList())

    var calls: Int = 0
        private set
    var stopCalls: Int = 0
        private set

    override val id: String = "fake"

    override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow {
        calls++
        val chunks = if (scripts.isNotEmpty()) scripts.removeAt(0)
        else listOf(StreamChunk.Finish(FinishReason.STOP))
        chunks.forEach { emit(it) }
    }

    override suspend fun stop() {
        stopCalls++
    }
}

/** 发出一个增量后挂起，stop() 才放行并收尾；用于停止路径测试。 */
class StoppableEngine : CompletionEngine {
    private val gate = CompletableDeferred<Unit>()
    var stopCalls: Int = 0
        private set

    override val id: String = "stoppable"

    override fun stream(request: GenerateRequest): Flow<StreamChunk> = flow {
        emit(StreamChunk.TextDelta(0, "部分"))
        gate.await()
        emit(StreamChunk.Finish(FinishReason.CANCELLED))
    }

    override suspend fun stop() {
        stopCalls++
        gate.complete(Unit)
    }
}

class FakeToolRegistryFactory(
    private val includeWriteTool: Boolean = false,
) : ChatToolRegistryFactory {
    override fun create(budget: SearchBudget): ToolRegistry {
        val tools = mutableListOf(
            ToolDefinition(
                schema = ToolSchema("calculate", "calc", """{"type":"object"}"""),
                isReadOnly = true,
                executor = ToolExecutor { ToolResult("4") },
            )
        )
        if (includeWriteTool) {
            tools += ToolDefinition(
                schema = ToolSchema("danger", "write something", """{"type":"object"}"""),
                isReadOnly = false,
                executor = ToolExecutor { ToolResult("written") },
            )
        }
        return ToolRegistry(tools)
    }
}
