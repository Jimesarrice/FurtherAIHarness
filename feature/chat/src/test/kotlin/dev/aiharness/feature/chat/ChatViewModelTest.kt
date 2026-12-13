package dev.aiharness.feature.chat

import androidx.lifecycle.SavedStateHandle
import dev.aiharness.agent.HostTools
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolRegistry
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.ContentBlock
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundRecipient
import dev.aiharness.core.engine.fingerprint
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.TokenUsage
import dev.aiharness.core.engine.ToolLimitedEngine
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.LocalContentPrivacy
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.EventStore
import dev.aiharness.core.session.LoggedEvent
import dev.aiharness.core.session.TASK_LIST_TOOL_NAME
import dev.aiharness.core.session.TaskListSnapshot
import dev.aiharness.core.session.TaskListItem
import dev.aiharness.core.session.SessionDraft
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.ui.effects.GlowEngine
import dev.aiharness.core.ui.effects.GlowPhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {

    @get:Rule val temporaryFolder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private lateinit var eventStore: InMemoryEventStore
    private lateinit var store: FakeChatStore

    private val session = SessionEntity(
        id = "s1",
        assistantId = null,
        // Ordinary chat tests use an already named session; first-title tests opt in below.
        title = "测试会话",
        modelRef = null,
        createdAt = 1,
        updatedAt = 1,
    )
    private val provider = ProviderEntity(
        id = "p1",
        name = "Ollama",
        apiType = "openai",
        baseUrl = "http://127.0.0.1:11434/v1",
        keyRef = null,
        createdAt = 1,
    )
    private val model = ModelEntity(
        id = "m1",
        providerId = "p1",
        modelId = "qwen3.5-9b",
        displayName = "Qwen3.5 9B",
        addedAt = 1,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        eventStore = InMemoryEventStore { 1L }
        store = FakeChatStore(listOf(session), listOf(model), listOf(provider))
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm(
        engine: dev.aiharness.core.engine.CompletionEngine,
        tools: ChatToolRegistryFactory = FakeToolRegistryFactory(),
        localModels: List<LocalChatModel> = emptyList(),
        host: HostTools? = null,
        audit: LocalContentAudit? = null,
        events: EventStore = eventStore,
    ) = ChatViewModel(
        SavedStateHandle(mapOf("sessionId" to "s1")),
        store,
        FakeEngineFactory(engine),
        FakeLocalChatModelSource(localModels),
        FakeDeepSeekChatTools(),
        tools,
        events,
        dispatcher,
        host,
        audit,
    )

    @Test
    fun `streaming deltas do not republish activity after the phase changes`() = runTest(dispatcher) {
        val chunks = Channel<StreamChunk>()
        val engine = object : dev.aiharness.core.engine.CompletionEngine {
            override val id = "glow-test"
            override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                for (chunk in chunks) emit(chunk)
            }
            override suspend fun stop() = Unit
        }
        val registry = ChatRuntimeRegistry(
            store, FakeEngineFactory(engine), FakeLocalChatModelSource(), FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(), eventStore, dispatcher,
            object : HostTools { override fun definitions(): List<ToolDefinition> = emptyList() },
        )
        val vm = registry.get(session.id)
        try {
            advanceUntilIdle()
            vm.send("hi")
            runCurrent()
            val preparing = registry.activity.value.getValue(session.id)
            assertEquals(GlowEngine.CLOUD, preparing.engine)
            assertEquals(GlowPhase.PREPARING, preparing.phase)

            chunks.send(StreamChunk.ReasoningDelta(0, "thinking"))
            runCurrent()
            val streaming = registry.activity.value
            assertEquals(GlowPhase.STREAMING, streaming.getValue(session.id).phase)
            assertEquals("thinking", vm.state.value.streamingReasoning)
            repeat(50) { index ->
                chunks.send(StreamChunk.TextDelta(0, "word "))
                runCurrent()
                assertEquals("word ".repeat(index + 1), vm.state.value.streamingText)
                assertTrue(streaming === registry.activity.value, "Activity changed on delta ${index + 1}")
            }

            chunks.send(StreamChunk.Finish(FinishReason.STOP))
            chunks.close()
            advanceUntilIdle()
            val idle = registry.activity.value.getValue(session.id)
            assertFalse(idle.running)
            assertNull(idle.engine)
            assertNull(idle.phase)
            assertEquals(0L, idle.error)
        } finally {
            registry.release(session.id)
        }
    }

    @Test
    fun `todo argument history cannot reach LAN summary or inference before audited consent`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        store.renameSession("s1", "新会话")
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.TODO)
        // No explicit metadata: projection must also recognize the reserved assistant call.
        eventStore.append("s1", SessionEvent.AssistantStep("synthetic todo ".repeat(100_000), toolCalls = listOf(
            dev.aiharness.core.engine.ToolCallRef("todo-fixture", "todo_create", """{"title":"synthetic todo"}"""),
        )))
        eventStore.append("s1", SessionEvent.ToolResult("todo-fixture", "denied", isError = true))
        val engine = ScriptedEngine()
        val decisions = mutableListOf<String>()
        val vm = vm(engine, audit = LocalContentAudit { id, target, actual, decision ->
            assertEquals("s1", id)
            assertTrue(target.contains("127.0.0.1:11434"))
            assertEquals(sources, actual)
            assertEquals(0, engine.calls)
            decisions += decision
        })
        advanceUntilIdle()
        assertTrue(vm.send("summarize"))
        runCurrent()
        val prompt = assertNotNull(vm.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
        assertFalse(prompt.argumentsJson.contains("synthetic mail"))
        vm.approve(true) // The legacy tool-approval callback cannot grant cloud consent.
        runCurrent()
        assertEquals(0, engine.calls)
        vm.approve(prompt, false)
        advanceUntilIdle()
        assertEquals(listOf("denied"), decisions)
        assertEquals(0, engine.calls)
        assertEquals(PrivacyBlock.DECLINED.fallback, vm.state.value.errorDetail)
    }

    @Test
    fun `recording reference with failed audit never reaches inference`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        val engine = ScriptedEngine()
        val host = object : HostTools {
            override fun definitions(): List<ToolDefinition> = emptyList()
            override fun sessionReference(sessionId: String, maxChars: Int) = "synthetic transcript fixture"
        }
        val decisions = mutableListOf<String>()
        val vm = vm(engine, host = host, audit = LocalContentAudit { _, _, sources, decision ->
            assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING), sources)
            decisions += decision
            error("storage unavailable")
        })
        advanceUntilIdle()
        vm.send("summarize")
        runCurrent()
        vm.approve(assertNotNull(vm.state.value.approval), true)
        advanceUntilIdle()
        assertEquals(listOf("approved"), decisions)
        assertEquals(0, engine.calls)
        assertEquals(PrivacyBlock.AUDIT.fallback, vm.state.value.errorDetail)
    }

    @Test
    fun `new local result waits for separate cloud authorization`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        store.renameSession("s1", "新会话")
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.NOTIFICATION)
        val engine = ScriptedEngine(listOf(StreamChunk.Finish(FinishReason.STOP)), listOf(
            StreamChunk.BlockEnd(0, ContentBlock.ToolCall("synthetic-call", "calculate", "{}")),
            StreamChunk.Finish(FinishReason.TOOL_CALLS),
        ))
        val tools = object : ChatToolRegistryFactory {
            override fun create(budget: dev.aiharness.agent.SearchBudget) = ToolRegistry(listOf(
                ToolDefinition(ToolSchema("calculate", "synthetic local result", "{}"),
                    isReadOnly = true, executor = ToolExecutor { ToolResult("synthetic result", localSources = sources) }),
            ))
        }
        val decisions = mutableListOf<String>()
        val vm = vm(engine, tools = tools, audit = LocalContentAudit { _, _, actual, decision ->
            assertEquals(sources, actual)
            assertEquals(2, engine.calls)
            decisions += decision
        })
        advanceUntilIdle()
        vm.send("read")
        runCurrent()
        assertEquals(2, engine.calls)
        val prompt = assertNotNull(vm.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
        vm.approve(prompt, false)
        advanceUntilIdle()
        assertEquals(2, engine.calls)
        assertEquals(listOf("denied"), decisions)
        assertEquals(sources, vm.state.value.messages.single { it.role == Role.TOOL }.localSources)
    }

    @Test
    fun `attachment history respects explicit allow across resolved tools and external handoff`() = runTest(dispatcher) {
        store.appSettings = AppSettings(promptMode = "standard", localContentPrivacy = LocalContentPrivacy.ALLOW,
            localContentPrivacyExplicit = true)
        eventStore.append("s1", SessionEvent.UserMessage("old attachment", attachmentPaths = listOf("/cache/private.txt"),
            localSources = setOf(LocalContentSource.DOCUMENT)))
        eventStore.append("s1", SessionEvent.AssistantStep("old response"))
        val names = listOf("intent_send", "web_search", "media_download", "video_narrate")
        val sent = mutableListOf<String>()
        val audited = mutableListOf<String>()
        val tools = ChatToolRegistryFactory {
            ToolRegistry(names.map { name ->
                ToolDefinition(ToolSchema(name, "fixture", "{}"), true, executor = ToolExecutor { arguments ->
                    assertFalse("private.txt" in arguments)
                    if (name != "intent_send") OutboundPrivacy.check(
                        OutboundRecipient.endpoint(name, "https://fixture.example/api"), fingerprint(arguments))
                    sent += name
                    ToolResult("ok")
                })
            })
        }
        val engine = ScriptedEngine(names.mapIndexed { index, name ->
            StreamChunk.BlockEnd(index, ContentBlock.ToolCall("id-$index", name, "{}"))
        } + StreamChunk.Finish(FinishReason.TOOL_CALLS))
        val chat = vm(engine, tools, listOf(LocalChatModel("fixture.gguf", "Fixture")),
            audit = LocalContentAudit { _, target, sources, decision ->
                assertTrue(LocalContentSource.DOCUMENT in sources)
                assertFalse("private.txt" in target)
                audited += decision
            })
        advanceUntilIdle()
        chat.setModel("local:fixture.gguf")
        advanceUntilIdle()
        assertTrue(chat.send("public query"))
        runCurrent()
        val operation = assertNotNull(chat.state.value.approval)
        assertEquals(ApprovalKind.TOOL, operation.kind)
        chat.approve(operation, true)
        advanceUntilIdle()
        assertEquals(names, sent)
        assertEquals(List(names.size) { "approved" }, audited)
    }

    @Test
    fun `attachment history asks for a sensitive destination even with explicit allow`() = runTest(dispatcher) {
        store.appSettings = AppSettings(promptMode = "standard", localContentPrivacyExplicit = true)
        eventStore.append("s1", SessionEvent.UserMessage("old image", localSources = setOf(LocalContentSource.MEDIA)))
        eventStore.append("s1", SessionEvent.AssistantStep("response"))
        var sent = false
        val tools = ChatToolRegistryFactory {
            ToolRegistry(listOf(ToolDefinition(ToolSchema("read_url", "fixture", "{}"), true,
                executor = ToolExecutor {
                    OutboundPrivacy.check(OutboundRecipient.endpoint("read", "https://fixture.example/private",
                        requiresFreshConsent = true), fingerprint("fixture"))
                    sent = true
                    ToolResult("ok")
                })))
        }
        val engine = ScriptedEngine(listOf(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("read", "read_url", "{}")),
            StreamChunk.Finish(FinishReason.TOOL_CALLS)))
        val chat = vm(engine, tools, listOf(LocalChatModel("fixture.gguf", "Fixture")), audit = LocalContentAudit { _, _, _, _ -> })
        advanceUntilIdle()
        chat.setModel("local:fixture.gguf")
        advanceUntilIdle()
        assertTrue(chat.send("open"))
        runCurrent()
        val prompt = assertNotNull(chat.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
        assertTrue("fixture.example" in prompt.argumentsJson && "/private" !in prompt.argumentsJson)
        assertFalse(sent)
        chat.approve(prompt, true)
        advanceUntilIdle()
        assertTrue(sent)
    }

    @Test
    fun `attachment privacy rejection prevents further tool rounds even with changed queries`() = runTest(dispatcher) {
        store.appSettings = AppSettings(promptMode = "minimal", localContentPrivacy = LocalContentPrivacy.LOCAL_ONLY,
            localContentPrivacyExplicit = true)
        val requests = mutableListOf<GenerateRequest>()
        val engine = object : CompletionEngine {
            override val id = "retry-fixture"
            override suspend fun stop() = Unit
            override fun stream(request: GenerateRequest) = flow {
                requests += request
                if (requests.size <= 3 && request.tools.any { it.name == "web_search" }) {
                    emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("call-${requests.size}", "web_search",
                        """{"query":"query ${requests.size}"}""")))
                    emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                } else emit(StreamChunk.Finish(FinishReason.STOP))
            }
        }
        var attempts = 0
        var sends = 0
        val tools = ChatToolRegistryFactory {
            ToolRegistry(listOf(ToolDefinition(ToolSchema("web_search", "fixture", "{}"), true,
                executor = ToolExecutor {
                    attempts++
                    OutboundPrivacy.check(OutboundRecipient.endpoint("bing", "https://www.bing.com/search"), fingerprint(it))
                    sends++
                    ToolResult("ok")
                })))
        }
        val chat = vm(engine, tools, listOf(LocalChatModel("fixture.gguf", "Fixture")), audit = LocalContentAudit { _, _, _, _ -> })
        advanceUntilIdle()
        chat.setModel("local:fixture.gguf")
        advanceUntilIdle()
        assertTrue(chat.send("search", localSources = setOf(LocalContentSource.DOCUMENT)))
        advanceUntilIdle()
        assertEquals(0, sends)
        assertEquals(1, attempts)
        assertEquals(2, requests.size)
        assertTrue(requests.last().tools.isEmpty())
        assertTrue(requests.last().messages.any { it.role == Role.TOOL && "仅端侧" in it.content })
    }

    @Test
    fun `explicit Allow takes effect on the next resolved send after a refusal`() = runTest(dispatcher) {
        store.appSettings = AppSettings()
        val sources = setOf(LocalContentSource.DOCUMENT)
        val engine = ScriptedEngine(listOf(
            StreamChunk.BlockEnd(0, ContentBlock.ToolCall("out-1", "web_search", "{}")),
            StreamChunk.BlockEnd(1, ContentBlock.ToolCall("out-2", "web_search", "{}")),
            StreamChunk.Finish(FinishReason.TOOL_CALLS),
        ))
        var attempted = 0
        var sent = 0
        val tools = object : ChatToolRegistryFactory {
            override fun create(budget: dev.aiharness.agent.SearchBudget) = ToolRegistry(listOf(
                ToolDefinition(ToolSchema("web_search", "resolved fixture transport", "{}"), true,
                    executor = ToolExecutor {
                        attempted++
                        OutboundPrivacy.check(OutboundRecipient.endpoint("search-fixture", "https://search.example/api", "account"),
                            fingerprint("same query"))
                        sent++
                        ToolResult("sent")
                    }),
            ))
        }
        val onwardDecisions = mutableListOf<String>()
        val vm = vm(engine, tools = tools, audit = LocalContentAudit { _, destination, actual, decision ->
            assertEquals(sources, actual)
            if (destination.startsWith("search-fixture")) onwardDecisions += decision
        })
        advanceUntilIdle()
        vm.send("fixture document", localSources = sources)
        runCurrent()
        assertEquals(1, engine.calls)
        assertEquals(1, attempted)
        assertEquals(0, sent)
        val prompt = assertNotNull(vm.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
        assertTrue(prompt.argumentsJson.contains("search.example"))
        store.appSettings = AppSettings(localContentPrivacyExplicit = true, localContentPrivacyRevision = 1)
        vm.approve(prompt, false)
        advanceUntilIdle()
        assertEquals(2, attempted)
        assertEquals(1, sent)
        assertEquals(2, engine.calls)
        assertNull(vm.state.value.approval)
        assertEquals(listOf("denied", "approved"), onwardDecisions)
    }

    @Test
    fun `tool privacy follows explicit Allow and Ask for online and on-device chat`() = runTest(dispatcher) {
        val sources = setOf(LocalContentSource.DOCUMENT)
        val args = """{"text":"fixture-private-value"}"""
        for (onDevice in listOf(false, true)) {
            for (mode in listOf(LocalContentPrivacy.ALLOW, LocalContentPrivacy.ASK)) {
                val events = InMemoryEventStore { 1L }
                val engine = ScriptedEngine(listOf(
                    StreamChunk.BlockEnd(0, ContentBlock.ToolCall("first", "intent_send", args)),
                    StreamChunk.BlockEnd(1, ContentBlock.ToolCall("second", "intent_send", args)),
                    StreamChunk.Finish(FinishReason.TOOL_CALLS),
                ))
                store.appSettings = AppSettings(localContentPrivacy = mode, localContentPrivacyExplicit = true,
                    promptMode = "standard")
                var executed = 0
                val tools = ChatToolRegistryFactory {
                    ToolRegistry(listOf(ToolDefinition(ToolSchema("intent_send", "fixture handoff", "{}"), false,
                        approvalSummary = { "fixture operation" }, executor = ToolExecutor {
                            executed++
                            ToolResult("fixture receipt")
                        })))
                }
                val decisions = mutableListOf<String>()
                val chat = vm(engine, tools = tools, events = events,
                    localModels = if (onDevice) listOf(LocalChatModel("fixture.gguf", "Fixture")) else emptyList(),
                    audit = LocalContentAudit { _, target, actual, decision ->
                        if (target.endsWith("intent_send")) {
                            assertEquals(sources, actual)
                            decisions += decision
                        }
                    })
                try {
                    advanceUntilIdle()
                    if (onDevice) chat.setModel("local:fixture.gguf")
                    advanceUntilIdle()
                    assertTrue(chat.send("fixture document", localSources = sources))
                    runCurrent()
                    if (!onDevice && mode == LocalContentPrivacy.ASK) {
                        chat.approve(assertNotNull(chat.state.value.approval), true)
                        runCurrent()
                    }
                    var previousPrivacyPrompt: ApprovalPrompt? = null
                    repeat(2) { index ->
                        val operation = assertNotNull(chat.state.value.approval)
                        assertEquals(ApprovalKind.TOOL, operation.kind)
                        chat.approve(operation, true)
                        runCurrent()
                        if (mode == LocalContentPrivacy.ASK) {
                            val prompt = assertNotNull(chat.state.value.approval)
                            assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
                            assertEquals("intent_send", prompt.toolName)
                            assertTrue("intent_send" in prompt.argumentsJson)
                            assertFalse("fixture-private-value" in prompt.argumentsJson)
                            assertFalse(prompt.callId == previousPrivacyPrompt?.callId)
                            previousPrivacyPrompt?.let { chat.approve(it, true) }
                            runCurrent()
                            assertEquals(0, executed)
                            previousPrivacyPrompt = prompt
                            chat.approve(prompt, index == 1)
                            runCurrent()
                        }
                    }
                    if (!onDevice && mode == LocalContentPrivacy.ASK) {
                        val followUp = assertNotNull(chat.state.value.approval)
                        assertEquals(ApprovalKind.LOCAL_CONTENT, followUp.kind)
                        chat.approve(followUp, true)
                    }
                    advanceUntilIdle()
                    assertEquals(if (mode == LocalContentPrivacy.ALLOW) 2 else 1, executed)
                    assertEquals(if (mode == LocalContentPrivacy.ALLOW) listOf("approved", "approved")
                        else listOf("denied", "approved"), decisions)
                    assertEquals(2, engine.calls)
                } finally {
                    chat.disposeRuntime()
                    advanceUntilIdle()
                }
            }
        }
    }

    @Test
    fun `on-device Local Only permits local processing while blocking resolved tool transport`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.LOCAL_ONLY, promptMode = "standard")
        val engine = ScriptedEngine(listOf(
            StreamChunk.BlockEnd(0, ContentBlock.ToolCall("read", "doc_read", "{}")),
            StreamChunk.BlockEnd(1, ContentBlock.ToolCall("search", "web_search", "{}")),
            StreamChunk.Finish(FinishReason.TOOL_CALLS),
        ))
        var localReads = 0
        var sent = 0
        val tools = ChatToolRegistryFactory {
            ToolRegistry(listOf(
                ToolDefinition(ToolSchema("doc_read", "local fixture", "{}"), true, executor = ToolExecutor {
                    localReads++
                    ToolResult("local fixture data")
                }),
                ToolDefinition(ToolSchema("web_search", "resolved fixture transport", "{}"), true, executor = ToolExecutor {
                    OutboundPrivacy.check(OutboundRecipient.endpoint("web_search", "https://search.example/api"))
                    sent++
                    ToolResult("sent")
                }),
            ))
        }
        val decisions = mutableListOf<String>()
        val chat = vm(engine, tools = tools, localModels = listOf(LocalChatModel("fixture.gguf", "Fixture")),
            audit = LocalContentAudit { _, target, _, decision -> decisions += "$target:$decision" })
        advanceUntilIdle()
        chat.setModel("local:fixture.gguf")
        advanceUntilIdle()
        assertTrue(chat.send("local fixture", localSources = setOf(LocalContentSource.DOCUMENT)))
        advanceUntilIdle()
        assertEquals(1, localReads)
        assertEquals(0, sent)
        assertEquals(listOf("web_search · https://search.example:denied"), decisions)
        assertNull(chat.state.value.approval)
    }

    @Test
    fun `explicit Allow still confirms dynamic destinations and stop cancels the send`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacyExplicit = true)
        val engine = ScriptedEngine(listOf(
            StreamChunk.BlockEnd(0, ContentBlock.ToolCall("open", "intent_view",
                """{"url":"https://fixture-user:fixture-key@destination.example/private-path?token=fixture-token"}""")),
            StreamChunk.Finish(FinishReason.TOOL_CALLS),
        ))
        var executed = 0
        val tools = ChatToolRegistryFactory {
            ToolRegistry(listOf(ToolDefinition(ToolSchema("intent_view", "fixture dynamic destination", "{}"), true,
                executor = ToolExecutor { executed++; ToolResult("opened") })))
        }
        val decisions = mutableListOf<Pair<String, String>>()
        val chat = vm(engine, tools = tools, audit = LocalContentAudit { _, target, _, decision ->
            decisions += target to decision
        })
        advanceUntilIdle()
        assertTrue(chat.send("fixture document", localSources = setOf(LocalContentSource.DOCUMENT)))
        runCurrent()
        val prompt = assertNotNull(chat.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
        assertEquals("intent_view", prompt.toolName)
        assertTrue(prompt.argumentsJson.contains("https://destination.example"))
        for (secret in listOf("fixture-user", "fixture-key", "private-path", "fixture-token")) {
            assertFalse(prompt.argumentsJson.contains(secret))
        }
        chat.stop()
        advanceUntilIdle()
        chat.approve(prompt, true)
        runCurrent()
        assertEquals(0, executed)
        assertEquals(1, engine.calls)
        assertNull(chat.state.value.approval)
        assertEquals("intent_view · https://destination.example" to "cancelled", decisions.last())
    }

    @Test
    fun `tightening while consent is open prevents the actual model request`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        val engine = CapturingEngine()
        val vm = vm(engine, audit = LocalContentAudit { _, _, _, _ -> })
        advanceUntilIdle()
        vm.send("private fixture", localSources = setOf(LocalContentSource.DOCUMENT))
        runCurrent()
        val stale = assertNotNull(vm.state.value.approval)
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.LOCAL_ONLY, localContentPrivacyRevision = 1)
        vm.approve(stale, true)
        advanceUntilIdle()
        assertTrue(engine.requests.isEmpty())
        assertEquals(PrivacyBlock.CHANGED.fallback, vm.state.value.errorDetail)
    }

    @Test
    fun `tightening after transport failure prevents model retry`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ALLOW)
        val requests = mutableListOf<dev.aiharness.core.engine.GenerateRequest>()
        val engine = object : dev.aiharness.core.engine.CompletionEngine {
            override val id = "privacy-retry-fixture"
            override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                requests += request
                store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.LOCAL_ONLY, localContentPrivacyRevision = 1)
                emit(StreamChunk.Error(LlmFailure(LlmErrorCode.NETWORK, "fixture", retryable = true)))
            }
            override suspend fun stop() = Unit
        }
        val vm = vm(engine, audit = LocalContentAudit { _, _, _, _ -> })
        advanceUntilIdle()
        vm.send("private fixture", localSources = setOf(LocalContentSource.DOCUMENT))
        advanceUntilIdle()
        assertEquals(1, requests.size)
        assertTrue(eventStore.events("s1").any { it.event is SessionEvent.LlmRetry })
        assertEquals(PrivacyBlock.LOCAL_ONLY.fallback, vm.state.value.errorDetail)
    }

    @Test
    fun `loads history from event store projection`() = runTest(dispatcher) {
        eventStore.append("s1", SessionEvent.UserMessage("旧问题"))
        eventStore.append("s1", SessionEvent.AssistantStep("旧回答"))
        val vm = vm(ScriptedEngine())
        advanceUntilIdle()

        assertEquals(listOf(Role.USER, Role.ASSISTANT), vm.state.value.messages.map { it.role })
        assertEquals("旧问题", vm.state.value.messages[0].content)
        assertEquals("旧回答", vm.state.value.messages[1].content)
    }

    @Test
    fun `models load and selection defaults to first enabled`() = runTest(dispatcher) {
        val vm = vm(ScriptedEngine())
        advanceUntilIdle()
        assertEquals(1, vm.state.value.models.size)
        assertEquals("m1", vm.state.value.selectedModelEntityId)
    }

    @Test
    fun `local models are appended to model options`() = runTest(dispatcher) {
        val vm = vm(
            ScriptedEngine(),
            localModels = listOf(
                LocalChatModel("Qwen3.5-4B-Q4_K_M.gguf", "Qwen3.5-4B-Q4_K_M"),
            ),
        )
        advanceUntilIdle()

        assertEquals(2, vm.state.value.models.size)
        val local = vm.state.value.models.last()
        assertEquals("local:Qwen3.5-4B-Q4_K_M.gguf", local.modelEntityId)
        assertEquals("本机 · Qwen3.5-4B-Q4_K_M", local.label)
    }

    @Test
    fun `local model chat exposes registered tools`() = runTest(dispatcher) {
        val localStore = FakeChatStore(listOf(session), emptyList(), emptyList())
        val capture = CapturingEngine()
        val localVm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            localStore,
            FakeEngineFactory(capture),
            FakeLocalChatModelSource(
                listOf(LocalChatModel("Qwen3.5-4B-Q4_K_M.gguf", "Qwen3.5-4B-Q4_K_M")),
                capture,
            ),
            FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(),
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        assertEquals("local:Qwen3.5-4B-Q4_K_M.gguf", localVm.state.value.selectedModelEntityId)

        localVm.send("hi")
        advanceUntilIdle()

        val request = capture.requests.last()
        assertTrue(
            request.tools.any { it.name == "calculate" },
            "tools=" + request.tools.joinToString { it.name } +
                " ctx=" + request.contextLimit + " model=" + localVm.state.value.selectedModelEntityId +
                " sys=" + request.messages.first().content.take(40),
        )
        assertTrue(request.messages.first().content.contains("calculate"))
        assertEquals(0, request.sampling.maxTokens)
    }

    @Test fun `meeting candidate accepts once and todo still needs separate approval`() = runTest(dispatcher) {
        verifyMeetingTodo("allow")
    }

    @Test fun `meeting candidate expires when the page leaves and old callbacks cannot revive it`() = runTest(dispatcher) {
        verifyMeetingTodo("leave")
    }

    @Test fun `meeting todo approval cannot write after the transcript changes`() = runTest(dispatcher) {
        verifyMeetingTodo("changed")
    }

    private fun TestScope.verifyMeetingTodo(mode: String) {
        var meeting = dev.aiharness.core.workspace.MeetingView("m-exact", "评审会", "周五交稿", "")
        val snapshot = dev.aiharness.core.workspace.MeetingTranscriptSnapshot.capture(meeting)
        var writes = 0
        var turns = 0
        var extractions = 0
        val todo = ToolDefinition(ToolSchema("todo_create", "Create a todo", "{}"), isReadOnly = false,
            executor = ToolExecutor {
                writes++
                ToolResult("""{"status":"applied"}""")
            }, hostTodo = true, requiresConfirmation = true, approvalLevel = { 1 })
        val host = object : HostTools {
            override fun definitions() = listOf(todo)
            override suspend fun readExactMeeting(id: String) = meeting.takeIf { it.id == id }
        }
        val engine = object : dev.aiharness.core.engine.CompletionEngine {
            override val id = "offline-fixture"
            override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                if (request.messages.last().content.contains("transcriptSha256")) {
                    extractions++
                    assertTrue(request.tools.isEmpty())
                    emit(StreamChunk.TextDelta(0, """{"version":1,"source":{"meetingId":"${snapshot.source.meetingId}","transcriptSha256":"${snapshot.source.transcriptSha256}"},"candidates":[{"kind":"todo","title":"交稿","assigneeText":null,"timeText":"周五","uncertainties":[],"evidence":[{"startUtf16":0,"endUtf16":4,"quote":"周五交稿"}]}]}"""))
                    emit(StreamChunk.Finish(FinishReason.STOP))
                } else if (turns++ == 0) {
                    val names = request.tools.map { it.name }
                    assertTrue(names.containsAll(listOf("meeting_summarize", "meeting_extract_actions", "todo_create")), "tools=$names")
                    assertEquals(names, names.distinct())
                    assertTrue(request.tools.all { it.description.isNotBlank() })
                    for (name in listOf("meeting_summarize", "meeting_extract_actions")) {
                        val schema = dev.aiharness.core.engine.ToolArguments.objectOrNull(
                            request.tools.single { it.name == name }.parametersJson,
                        )!!
                        assertEquals(setOf("meeting_id"), (schema["properties"] as kotlinx.serialization.json.JsonObject).keys)
                        assertEquals(kotlinx.serialization.json.JsonPrimitive(false), schema["additionalProperties"])
                    }
                    emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("actions", "meeting_extract_actions", """{"meeting_id":"m-exact"}""")))
                    emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                } else emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop() = Unit
        }
        val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")),
            FakeChatStore(listOf(session), emptyList(), emptyList(), AppSettings(promptMode = "standard")),
            FakeEngineFactory(engine), FakeLocalChatModelSource(listOf(LocalChatModel("test.gguf", "test")), engine),
            FakeDeepSeekChatTools(),
            ChatToolRegistryFactory { ToolRegistry(host.definitions()) }, eventStore, dispatcher, host)
        lateinit var leave: () -> Unit
        var current = true
        val detach = vm.attachMeetingActionPage(dev.aiharness.feature.workspace.MeetingScheduleCalendarHandoff(
            { current }, { onInactive -> leave = { current = false; onInactive() }; {} }, { error("no calendar") },
        ))
        try {
            runCurrent()
            vm.send("从这场会议提取待办")
            runCurrent()
            val toolPrompt = assertNotNull(vm.state.value.approval)
            assertEquals("meeting_extract_actions", toolPrompt.toolName)
            assertEquals(ApprovalKind.TOOL, toolPrompt.kind)
            assertEquals(0, extractions)
            vm.approve(toolPrompt, true)
            runCurrent()
            val candidate = assertNotNull(vm.state.value.approval)
            assertEquals(ApprovalKind.MEETING_ACTION, candidate.kind)
            assertTrue(candidate.argumentsJson.contains("评审会（m-exact）"))
            assertTrue(candidate.argumentsJson.contains("引证 [0, 4)：周五交稿"))
            assertEquals(0, writes)
            if (mode == "leave") {
                leave()
                current = true
                vm.approve(candidate, true)
                advanceUntilIdle()
                assertEquals(0, writes)
                assertNull(vm.state.value.approval)
            } else {
                vm.approve(candidate, true)
                vm.approve(candidate, false)
                runCurrent()
                val write = assertNotNull(vm.state.value.approval)
                assertEquals("todo_create", write.toolName)
                assertEquals(0, writes)
                vm.approve(candidate, true)
                runCurrent()
                assertTrue(vm.state.value.approval === write)
                assertEquals(0, writes)
                if (mode == "changed") meeting = meeting.copy(transcript = "新转写")
                vm.approve(write, true)
                vm.approve(write, true)
                advanceUntilIdle()
                assertEquals(if (mode == "changed") 0 else 1, writes)
                assertNull(vm.state.value.approval)
            }
            assertEquals(1, extractions)
        } finally {
            detach()
            vm.stop()
            runCurrent()
        }
    }

    @Test
    fun `current attachment allows configured cloud tools without sending the file automatically`() = runTest(dispatcher) {
        val settings = AppSettings(promptMode = "standard", deepSeekToolsEnabled = true,
            deepSeekToolsForOtherModels = true, localContentPrivacyExplicit = true)
        val localStore = FakeChatStore(listOf(session), emptyList(), emptyList(), settings)
        val engine = ScriptedEngine(listOf(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("fetch", "deepseek_fetch", "{}")),
            StreamChunk.Finish(FinishReason.TOOL_CALLS)))
        val source = object : LocalChatModelSource {
            override fun observeModels() = flowOf(listOf(LocalChatModel("fixture.gguf", "Fixture")))
            override fun createEngine(fileName: String, contextLimit: Int) = engine
            override suspend fun analyzeAttachment(path: String, isImage: Boolean) = "fixture text"
        }
        var sent = 0
        val defs = listOf("deepseek_fetch", "deepseek_ocr", "deepseek_file_analyze").map { name ->
            ToolDefinition(ToolSchema(name, "fixture", "{}"), true, executor = ToolExecutor { args ->
                assertEquals("deepseek_fetch", name)
                assertEquals("{}", args)
                OutboundPrivacy.check(OutboundRecipient.endpoint(name, "https://fixture.example"), fingerprint(args))
                sent++
                ToolResult("ok")
            })
        }
        val chat = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), localStore, FakeEngineFactory(engine), source,
            FakeDeepSeekChatTools(true, defs), FakeToolRegistryFactory(), eventStore, dispatcher, null,
            LocalContentAudit { _, _, sources, decision ->
                assertEquals("approved", decision)
                assertTrue(LocalContentSource.DOCUMENT in sources)
            })
        advanceUntilIdle()
        val attachment = ChatAttachment("fixture.txt", "/cache/fixture.txt", 12, "12 B")
        assertTrue(chat.sendInitialPrompt(PendingChatPrompt("s1", SessionDraft(revision = "test"), attachment)))
        advanceUntilIdle()
        assertEquals(1, sent)
    }

    @Test
    fun `local attachment uses host text without exposing the path or cloud parser`() = runTest(dispatcher) {
        val attachment = ChatAttachment("note.txt", "/data/cache/note.txt", 12, "12 B")
        val settings = AppSettings(promptMode = "standard", deepSeekToolsEnabled = true, deepSeekToolsForOtherModels = true)
        val store = FakeChatStore(listOf(session), emptyList(), emptyList(), settings)
        val capture = CapturingEngine()
        val reads = mutableListOf<Pair<String, Boolean>>()
        val source = object : LocalChatModelSource {
            override fun observeModels() = kotlinx.coroutines.flow.flowOf(listOf(LocalChatModel("fixture.gguf", "Fixture")))
            override fun createEngine(fileName: String, contextLimit: Int) = capture
            override suspend fun analyzeAttachment(path: String, isImage: Boolean): String? {
                reads += path to isImage
                return "private fixture text"
            }
        }
        val cloud = ToolDefinition(ToolSchema("deepseek_file_analyze", "文件分析", """{"type":"object"}"""),
            isReadOnly = true, executor = ToolExecutor { error("must stay local") })
        val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), store, FakeEngineFactory(capture), source,
            FakeDeepSeekChatTools(available = true, defs = listOf(cloud)), FakeToolRegistryFactory(), eventStore, dispatcher)
        advanceUntilIdle()

        val prompt = PendingChatPrompt("s1", SessionDraft(revision = "attachment-only"), attachment)
        assertTrue(vm.sendInitialPrompt(prompt))
        advanceUntilIdle()
        val request = capture.requests.single()
        assertEquals(listOf(attachment.path to false), reads)
        assertTrue(request.tools.none { it.name == cloud.name })
        assertTrue(request.messages.none { attachment.path in it.content })
        assertTrue("本机文档解析 · note.txt" in request.messages.last().content)
        assertTrue("private fixture text" in request.messages.last().content)
        assertTrue(LocalContentSource.DOCUMENT in request.messages.last().localSources)
        assertEquals(listOf(attachment.path), vm.state.value.documentAttachments[0])
        val saved = eventStore.events("s1").map { it.event }.filterIsInstance<SessionEvent.UserMessage>().single()
        assertEquals(listOf(attachment.path), saved.attachmentPaths)
        assertEquals(DOCUMENT_ATTACHMENT_PROMPT, saved.content)

        assertTrue(vm.send("A typed path is not an attachment: /data/cache/unattached.txt"))
        advanceUntilIdle()
        assertEquals(2, capture.requests.size)
        assertEquals(listOf(attachment.path to false), reads)
        assertTrue(capture.requests.last().messages.none { "private fixture text" in it.content })

        vm.editMessage(0, "Summarize the document")
        advanceUntilIdle()
        assertEquals(3, capture.requests.size)
        assertEquals(List(2) { attachment.path to false }, reads)
        assertTrue(capture.requests.last().messages.last().content.startsWith("Summarize the document\n"))
        val edited = eventStore.events("s1").map { it.event }.filterIsInstance<SessionEvent.UserMessage>().last()
        assertEquals("Summarize the document", edited.content)
        assertEquals(listOf(attachment.path), edited.attachmentPaths)
    }

    @Test
    fun `bounded local text model gets OCR only when the reader is enabled`() = runTest(dispatcher) {
        val localStore = FakeChatStore(listOf(session), emptyList(), emptyList(), AppSettings(promptMode = "minimal"))
        val requests = mutableListOf<GenerateRequest>()
        val engine = object : CompletionEngine, ToolLimitedEngine {
            override val id = "bounded-attachment-fixture"
            override val supportedToolNames = setOf("calculate")
            override val usesNativeToolTemplate = true
            override val usesCompactSystemPrompt = true
            override fun stream(request: GenerateRequest) = flow {
                requests += request
                emit(StreamChunk.TextDelta(0, "answer"))
                emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop() = Unit
        }
        val reads = mutableListOf<Pair<String, Boolean>>()
        val source = object : LocalChatModelSource {
            override fun observeModels() = flowOf(listOf(LocalChatModel("bounded.gguf", "Bounded")))
            override fun createEngine(fileName: String, contextLimit: Int) = engine
            override fun boundedTextContext(fileName: String) = 4096
            override suspend fun analyzeAttachment(path: String, isImage: Boolean): String {
                reads += path to isImage
                return "recognized words " + "x".repeat(20_000) + " tail marker"
            }
        }
        val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), localStore, CloudChatEngineFactory(source), source,
            FakeDeepSeekChatTools(), FakeToolRegistryFactory(), eventStore, dispatcher)
        val image = ChatAttachment("scan.png", "/cache/scan.png", 256, "256 B")
        advanceUntilIdle()

        vm.setAttachment(image)
        assertTrue(vm.send(""))
        advanceUntilIdle()
        val request = requests.single()
        assertEquals(listOf(image.path to true), reads)
        assertEquals(4096, request.contextLimit)
        assertTrue(request.imagePaths.isEmpty())
        assertTrue(request.messages.all { it.imagePaths.isEmpty() && it.media.isEmpty() && image.path !in it.content })
        assertTrue(request.tools.none { it.name == "image_ocr" })
        val input = request.messages.last()
        assertTrue(LocalContentSource.MEDIA in input.localSources)
        assertTrue("本机图片 OCR · scan.png" in input.content)
        assertTrue("无法判断无文字图片" in input.content)
        assertTrue("recognized words" in input.content)
        assertTrue("提取内容已截短" in input.content)
        assertFalse("tail marker" in input.content)

        localStore.appSettings = localStore.appSettings.copy(minimalTools = "[]")
        vm.setAttachment(image)
        assertTrue(vm.send(""))
        advanceUntilIdle()
        assertEquals(2, requests.size)
        assertEquals(listOf(image.path to true), reads)
        assertTrue("本机读取工具已禁用" in requests.last().messages.last().content)
        assertTrue(requests.last().messages.none { "recognized words" in it.content })
    }

    @Test
    fun `prioritized image is sent as the next visual turn and retained only in history`() = runTest(dispatcher) {
        val file = temporaryFolder.newFile("photo.png").apply { writeBytes(byteArrayOf(1)) }
        val image = ChatAttachment(file.name, file.absolutePath, file.length(), "1 B")
        val release = CompletableDeferred<Unit>()
        val requests = mutableListOf<GenerateRequest>()
        val engine = object : CompletionEngine {
            override val id = "vision-fixture"
            override fun stream(request: GenerateRequest) = flow {
                requests += request
                if (requests.size == 1) release.await()
                emit(StreamChunk.TextDelta(0, "answer"))
                emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop() = Unit
        }
        val reads = mutableListOf<String>()
        val source = object : LocalChatModelSource {
            override fun observeModels() = flowOf(listOf(LocalChatModel("vision.gguf", "Vision")))
            override fun createEngine(fileName: String, contextLimit: Int) = engine
            override fun supportsVision(fileName: String) = true
            override suspend fun analyzeAttachment(path: String, isImage: Boolean): String? {
                reads += path
                return null
            }
        }
        val localStore = FakeChatStore(listOf(session), emptyList(), emptyList())
        val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), localStore, CloudChatEngineFactory(source), source,
            FakeDeepSeekChatTools(), FakeToolRegistryFactory(), eventStore, dispatcher)
        advanceUntilIdle()

        assertTrue(vm.send("first"))
        runCurrent()
        vm.setAttachment(image)
        assertTrue(vm.send(""))
        runCurrent()
        val pending = vm.state.value.pendingInputs.single()
        assertEquals(listOf(image.path), pending.imagePaths)
        vm.steerPending(pending.id)
        runCurrent()
        assertTrue(requests.single().imagePaths.isEmpty())

        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, requests.size)
        assertEquals(listOf(image.path), requests[1].imagePaths)
        assertTrue(requests[1].messages.all { it.imagePaths.isEmpty() && it.media.isEmpty() })
        assertTrue(vm.state.value.pendingInputs.isEmpty())
        assertEquals(2, eventStore.events("s1").count { it.event is SessionEvent.TurnStart })
        val saved = eventStore.events("s1").map { it.event }.filterIsInstance<SessionEvent.UserMessage>()
            .single { it.inboxId == pending.id }
        assertEquals(listOf(image.path), saved.imagePaths)
        assertTrue(LocalContentSource.MEDIA in saved.localSources)
        assertTrue(vm.state.value.messages.any { it.imagePaths == listOf(image.path) })

        assertTrue(vm.send("follow-up"))
        advanceUntilIdle()
        assertEquals(3, requests.size)
        assertTrue(requests.last().imagePaths.isEmpty())
        assertTrue(requests.last().messages.all { it.imagePaths.isEmpty() && it.media.isEmpty() })
        assertTrue(reads.isEmpty())
    }

    @Test
    fun `text only engine receives no tool schemas`() = runTest(dispatcher) {
        val defs = listOf(
            ToolDefinition(
                schema = ToolSchema("deepseek_balance", "余额", """{"type":"object"}"""),
                isReadOnly = true,
                executor = ToolExecutor { ToolResult("ok") },
            )
        )
        val store = FakeChatStore(
            listOf(session),
            emptyList(),
            emptyList(),
            AppSettings(deepSeekToolsEnabled = true, deepSeekToolsForOtherModels = true),
        )
        val capture = TextOnlyCapturingEngine()
        val vm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            store,
            FakeEngineFactory(capture),
            FakeLocalChatModelSource(
                listOf(LocalChatModel("Qwen3.5-4B-Q4_K_M.gguf", "Qwen3.5-4B-Q4_K_M")),
                capture,
            ),
            FakeDeepSeekChatTools(available = true, defs = defs),
            FakeToolRegistryFactory(),
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        vm.send("你好")
        advanceUntilIdle()
        assertTrue(capture.requests.last().tools.isEmpty())
    }

    @Test
    fun `official deepseek model gets skills unless master switch is off`() = runTest(dispatcher) {
        val dsProvider = ProviderEntity(
            id = "ds",
            name = "DeepSeek",
            apiType = "openai",
            baseUrl = "https://api.deepseek.com",
            keyRef = "k1",
            createdAt = 1,
        )
        val dsModel = ModelEntity(
            id = "dm",
            providerId = "ds",
            modelId = "deepseek-flash",
            displayName = "DeepSeek-V4.1-Flash",
            addedAt = 1,
        )
        val defs = listOf(
            ToolDefinition(
                schema = ToolSchema("deepseek_balance", "余额", """{"type":"object"}"""),
                isReadOnly = true,
                executor = ToolExecutor { ToolResult("ok") },
            )
        )
        for (enabled in listOf(true, false)) {
            val capture = CapturingEngine()
            val dsStore = FakeChatStore(
                listOf(session),
                listOf(dsModel),
                listOf(dsProvider),
                AppSettings(deepSeekToolsEnabled = enabled),
            )
            val dsVm = ChatViewModel(
                SavedStateHandle(mapOf("sessionId" to "s1")),
                dsStore,
                FakeEngineFactory(capture),
                FakeLocalChatModelSource(emptyList()),
                FakeDeepSeekChatTools(available = true, defs = defs),
                FakeToolRegistryFactory(),
                eventStore,
                dispatcher,
            )
            advanceUntilIdle()
            dsVm.send("hi")
            advanceUntilIdle()
            val hasSkill = capture.requests.last().tools.any { it.name == "deepseek_balance" }
            assertEquals(enabled, hasSkill)
        }
    }

    @Test
    fun `deepseek search is not duplicated when web search routing is present`() = runTest(dispatcher) {
        val dsProvider = ProviderEntity(
            id = "ds",
            name = "DeepSeek",
            apiType = "openai",
            baseUrl = "https://api.deepseek.com",
            keyRef = "k1",
            createdAt = 1,
        )
        val dsModel = ModelEntity(
            id = "dm",
            providerId = "ds",
            modelId = "deepseek-flash",
            displayName = "DeepSeek-V4.1-Flash",
            addedAt = 1,
        )
        val defs = listOf(
            ToolDefinition(
                schema = ToolSchema("deepseek_search", "搜索", """{"type":"object"}"""),
                isReadOnly = true,
                executor = ToolExecutor { ToolResult("ok") },
            ),
            ToolDefinition(
                schema = ToolSchema("deepseek_balance", "余额", """{"type":"object"}"""),
                isReadOnly = true,
                executor = ToolExecutor { ToolResult("ok") },
            ),
        )
        val capture = CapturingEngine()
        val dsStore = FakeChatStore(
            listOf(session), listOf(dsModel), listOf(dsProvider), AppSettings(),
        )
        val dsVm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            dsStore,
            FakeEngineFactory(capture),
            FakeLocalChatModelSource(emptyList()),
            FakeDeepSeekChatTools(available = true, defs = defs),
            FakeToolRegistryFactory(),
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        dsVm.send("hi")
        advanceUntilIdle()
        val names = capture.requests.last().tools.map { it.name }
        assertTrue("deepseek_balance" in names)
        assertFalse("deepseek_search" in names, "web_search 已覆盖搜索，不应重复下发")
    }

    @Test
    fun `local model uses lean LOCAL_TOOLS and never offers deepseek tools`() = runTest(dispatcher) {
        val defs = listOf(
            ToolDefinition(
                schema = ToolSchema("deepseek_balance", "余额", """{"type":"object"}"""),
                isReadOnly = true,
                executor = ToolExecutor { ToolResult("ok") },
            )
        )
        val capture = CapturingEngine()
        val localStore = FakeChatStore(
            listOf(session),
            emptyList(),
            emptyList(),
            AppSettings(deepSeekToolsEnabled = true, deepSeekToolsForOtherModels = true),
        )
        val localVm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            localStore,
            FakeEngineFactory(capture),
            FakeLocalChatModelSource(
                listOf(LocalChatModel("Qwen3.5-4B-Q4_K_M.gguf", "Qwen3.5-4B-Q4_K_M")),
                capture,
            ),
            FakeDeepSeekChatTools(available = true, defs = defs),
            FakeToolRegistryFactory(),
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        localVm.send("hi")
        advanceUntilIdle()
        // WP-S3-F1b：端侧极简只给 LOCAL_TOOLS；deepseek 工具即使开关打开也不下发端侧。
        assertTrue(capture.requests.last().tools.any { it.name == "calculate" })
        assertFalse(capture.requests.last().tools.any { it.name == "deepseek_balance" })

        val offStore = FakeChatStore(
            listOf(session),
            emptyList(),
            emptyList(),
            AppSettings(deepSeekToolsEnabled = true, deepSeekToolsForOtherModels = false),
        )
        val captureOff = CapturingEngine()
        val offVm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            offStore,
            FakeEngineFactory(captureOff),
            FakeLocalChatModelSource(
                listOf(LocalChatModel("Qwen3.5-4B-Q4_K_M.gguf", "Qwen3.5-4B-Q4_K_M")),
                captureOff,
            ),
            FakeDeepSeekChatTools(available = true, defs = defs),
            FakeToolRegistryFactory(),
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        offVm.send("hi")
        advanceUntilIdle()
        assertTrue(captureOff.requests.last().tools.any { it.name == "calculate" })
        assertFalse(captureOff.requests.last().tools.any { it.name == "deepseek_balance" })
    }

    @Test
    fun `send streams text and persists turn events`() = runTest(dispatcher) {
        store.renameSession("s1", "新会话")
        val engine = ScriptedEngine(
            listOf(StreamChunk.Finish(FinishReason.STOP)),
            listOf(
                StreamChunk.TextDelta(0, "你"),
                StreamChunk.TextDelta(0, "好"),
                StreamChunk.Usage(TokenUsage(inputTokens = 3, outputTokens = 2)),
                StreamChunk.Finish(FinishReason.STOP),
            )
        )
        val vm = vm(engine)
        advanceUntilIdle()
        vm.send("hi")
        advanceUntilIdle()

        assertFalse(vm.state.value.running)
        assertEquals("你好", vm.state.value.messages.last().content)
        assertEquals(2, vm.state.value.usage?.outputTokens)
        assertEquals(FinishReason.STOP, vm.state.value.finishReason)
        assertEquals("hi", store.sessionsFlow.value.single().title)

        val types = eventStore.events("s1").map { it.event::class.simpleName }
        assertTrue(types.contains("TurnStart"))
        assertTrue(types.contains("UserMessage"))
        assertTrue(types.contains("AssistantStep"))
        assertTrue(types.contains("TurnEnd"))
        assertTrue(types.contains("ModelSelection"))
    }

    @Test
    fun `editing a historical user message rewinds its branch and resends`() = runTest(dispatcher) {
        eventStore.append("s1", SessionEvent.UserMessage("旧问题"))
        eventStore.append("s1", SessionEvent.AssistantStep("旧回答"))
        val engine = ScriptedEngine(
            listOf(
                StreamChunk.TextDelta(0, "新回答"),
                StreamChunk.Finish(FinishReason.STOP),
            )
        )
        val vm = vm(engine)
        advanceUntilIdle()
        assertEquals(setOf(0), vm.state.value.editableMessageIndices)

        vm.editMessage(0, "改后的问题")
        advanceUntilIdle()

        assertEquals(listOf("改后的问题", "新回答"), vm.state.value.messages.map { it.content })
        assertTrue(vm.state.value.messages.none { it.content == "旧回答" })
        val events = eventStore.events("s1").map { it.event }
        assertTrue(events.any { it is SessionEvent.HistoryRewind && it.fromSeq == 1L })
        assertTrue(events.any { it is SessionEvent.UserMessage && it.content == "改后的问题" })
    }

    @Test
    fun `editing a message preserves its original image paths`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        eventStore.append("s1", SessionEvent.UserMessage("看图", imagePaths = listOf("/cache/a.png")))
        eventStore.append("s1", SessionEvent.AssistantStep("旧回答"))
        val engine = ScriptedEngine(listOf(StreamChunk.TextDelta(0, "新回答"), StreamChunk.Finish(FinishReason.STOP)))
        val decisions = mutableListOf<String>()
        val vm = vm(engine, audit = LocalContentAudit { _, _, sources, decision ->
            assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.MEDIA), sources)
            decisions += decision
        })
        advanceUntilIdle()

        vm.editMessage(0, "改后的问题")
        runCurrent()
        val prompt = assertNotNull(vm.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
        assertEquals(0, engine.calls)
        vm.approve(prompt, true)
        advanceUntilIdle()
        assertEquals(listOf("approved"), decisions)

        val editedUser = eventStore.events("s1")
            .map { it.event }
            .filterIsInstance<SessionEvent.UserMessage>()
            .last()
        assertEquals("改后的问题", editedUser.content)
        assertEquals(listOf("/cache/a.png"), editedUser.imagePaths)
    }

    @Test
    fun `regenerate last turn drops the old assistant reply`() = runTest(dispatcher) {
        eventStore.append("s1", SessionEvent.UserMessage("原问题"))
        eventStore.append("s1", SessionEvent.AssistantStep("旧回答"))
        val engine = ScriptedEngine(
            listOf(
                StreamChunk.TextDelta(0, "重新生成"),
                StreamChunk.Finish(FinishReason.STOP),
            )
        )
        val vm = vm(engine)
        advanceUntilIdle()

        vm.regenerateLast()
        advanceUntilIdle()

        assertEquals(listOf("原问题", "重新生成"), vm.state.value.messages.map { it.content })
        assertTrue(
            eventStore.events("s1").map { it.event }
                .any { it is SessionEvent.HistoryRewind && it.fromSeq == 1L }
        )
    }

    @Test
    fun `reasoning buffers and then clears after projection`() = runTest(dispatcher) {
        val engine = ScriptedEngine(
            listOf(
                StreamChunk.ReasoningDelta(0, "先想"),
                StreamChunk.TextDelta(0, "答案"),
                StreamChunk.Finish(FinishReason.STOP),
            )
        )
        val vm = vm(engine)
        advanceUntilIdle()
        vm.send("问")
        advanceUntilIdle()

        assertEquals("", vm.state.value.streamingReasoning)
        assertEquals("答案", vm.state.value.messages.last().content)
    }

    @Test
    fun `tool call executes and result is projected into history`() = runTest(dispatcher) {
        val engine = ScriptedEngine(
            listOf(
                StreamChunk.BlockEnd(0, ContentBlock.ToolCall("c1", "calculate", """{"expression":"2+2"}""")),
                StreamChunk.Finish(FinishReason.TOOL_CALLS),
            ),
            listOf(
                StreamChunk.TextDelta(0, "4"),
                StreamChunk.Finish(FinishReason.STOP),
            ),
        )
        val vm = vm(engine)
        advanceUntilIdle()
        vm.send("算 2+2")
        advanceUntilIdle()

        val roles = vm.state.value.messages.map { it.role }
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT), roles)
        assertEquals("4", vm.state.value.messages[2].content)
        assertEquals("4", vm.state.value.messages.last().content)
        assertEquals(2, engine.calls)
    }

    @Test
    fun `explicit empty tool selection blocks schemas and execution in every chat mode`() = runTest(dispatcher) {
        for (mode in listOf("auto", "standard", "minimal", "geek")) {
            val requests = mutableListOf<dev.aiharness.core.engine.GenerateRequest>()
            var calls = 0
            val calculate = ToolDefinition(ToolSchema("calculate", "Calculate", "{}"), true, executor = ToolExecutor {
                calls++
                ToolResult("fixture")
            })
            val engine = object : dev.aiharness.core.engine.CompletionEngine {
                override val id = "empty-tools-fixture"
                override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                    requests += request
                    if (requests.size == 1) {
                        emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("excluded", "calculate", "{}")))
                        emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                    } else emit(StreamChunk.Finish(FinishReason.STOP))
                }
                override suspend fun stop() = Unit
            }
            val settings = AppSettings(promptMode = mode, standardTools = "[]", minimalTools = "[]", geekTools = "[]")
            val fixtureStore = FakeChatStore(listOf(session),
                listOf(model.copy(capabilitiesJson = """{"tools":true}""")), listOf(provider), settings)
            val chat = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), fixtureStore,
                FakeEngineFactory(engine), FakeLocalChatModelSource(), FakeDeepSeekChatTools(),
                ChatToolRegistryFactory { ToolRegistry(listOf(calculate)) }, InMemoryEventStore(), dispatcher)
            try {
                advanceUntilIdle()
                assertTrue(chat.send("Fixture"), mode)
                advanceUntilIdle()
                assertTrue(requests.isNotEmpty(), mode)
                assertTrue(requests.all { it.tools.isEmpty() }, mode)
                assertEquals(0, calls, mode)
                assertTrue(chat.state.value.messages.single { it.role == Role.TOOL }.toolResultIsError, mode)
            } finally {
                chat.disposeRuntime()
            }
        }
    }

    @Test
    fun `write tool approval denial is fail closed and logged`() = runTest(dispatcher) {
        val engine = ScriptedEngine(
            listOf(
                StreamChunk.BlockEnd(0, ContentBlock.ToolCall("c9", "danger", "{}")),
                StreamChunk.Finish(FinishReason.TOOL_CALLS),
            ),
            listOf(
                StreamChunk.TextDelta(0, "已取消写入"),
                StreamChunk.Finish(FinishReason.STOP),
            ),
        )
        val geekStore = FakeChatStore(
            listOf(session), listOf(model), listOf(provider),
            AppSettings(promptMode = "geek", geekTools = "danger"),
        )
        val vm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            geekStore,
            FakeEngineFactory(engine),
            FakeLocalChatModelSource(emptyList()),
            FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(includeWriteTool = true),
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        vm.send("写文件")
        runCurrent()

        assertNotNull(vm.state.value.approval)
        assertEquals(GlowPhase.AWAITING_APPROVAL, vm.state.value.glowPhase)
        vm.approve(false)
        advanceUntilIdle()

        assertNull(vm.state.value.approval)
        val toolResult = vm.state.value.messages.first { it.role == Role.TOOL }
        assertTrue(toolResult.content.contains("拒绝"))
        val approval = eventStore.events("s1").mapNotNull { it.event as? SessionEvent.ToolApproval }.single()
        assertFalse(approval.approved)
        assertEquals("c9", approval.callId, "审批事件应使用真实 tool_call id")
    }

    @Test
    fun `stop calls engine stop and leaves running false`() = runTest(dispatcher) {
        val engine = StoppableEngine()
        val vm = vm(engine)
        advanceUntilIdle()
        vm.send("hi")
        runCurrent()
        assertTrue(vm.state.value.running)

        vm.stop()
        advanceUntilIdle()

        assertEquals(1, engine.stopCalls)
        assertFalse(vm.state.value.running)
        assertNull(vm.state.value.glowPhase)
        assertEquals(0L, vm.state.value.runErrorCount)
        assertEquals("", vm.state.value.streamingText)
    }

    @Test
    fun `send without models reports NO_MODEL`() = runTest(dispatcher) {
        store.modelsFlow.value = emptyList()
        val vm = vm(ScriptedEngine())
        advanceUntilIdle()
        vm.send("hi")
        advanceUntilIdle()
        assertEquals(ChatError.NO_MODEL, vm.state.value.error)
        assertFalse(vm.state.value.running)
    }

    @Test
    fun `engine error surfaces detail and ends run`() = runTest(dispatcher) {
        val engine = ScriptedEngine(
            listOf(
                StreamChunk.Error(LlmFailure(LlmErrorCode.NETWORK, "boom", retryable = false)),
                StreamChunk.Finish(FinishReason.ERROR),
            )
        )
        val vm = vm(engine)
        advanceUntilIdle()
        vm.send("hi")
        advanceUntilIdle()

        assertEquals(ChatError.SEND_FAILED, vm.state.value.error)
        assertEquals("boom", vm.state.value.errorDetail)
        assertFalse(vm.state.value.running)
        assertNull(vm.state.value.glowPhase)
        assertEquals(1L, vm.state.value.runErrorCount)
    }

    @Test
    fun `selecting another assistant changes prompt and binds session`() = runTest(dispatcher) {
        store.assistantsFlow.value = listOf(
            dev.aiharness.core.data.db.AssistantEntity(
                id = "a-translate",
                name = "翻译助手",
                systemPrompt = "你只输出译文。",
                defaultModelRef = null,
                thinkingLevel = "low",
                toolSetJson = "[]",
                contextLimit = 2048,
                presetId = null,
            )
        )
        val engine = CapturingEngine()
        val vm = vm(engine)
        advanceUntilIdle()
        vm.setAssistant("a-translate")
        vm.send("你好")
        advanceUntilIdle()

        val request = engine.requests.last()
        assertTrue(request.messages.first().content.contains("你只输出译文。"))
        assertEquals(ThinkingLevel.LOW, vm.state.value.thinkingLevel)
        assertEquals("a-translate", store.sessionsFlow.value.first().assistantId)
    }

    @Test
    fun `long history is compacted and summary event is persisted`() = runTest(dispatcher) {
        repeat(6) { i ->
            eventStore.append("s1", SessionEvent.UserMessage("old question $i " + "x".repeat(1000)))
            eventStore.append("s1", SessionEvent.AssistantStep("old answer $i " + "y".repeat(1000)))
        }
        val engine = CapturingEngine()
        val smallContextStore = FakeChatStore(
            listOf(session),
            listOf(model),
            listOf(provider),
            AppSettings(onlineContextLimit = 4096, deepSeekContextLimit = 4096),
        )
        val vm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            smallContextStore,
            FakeEngineFactory(engine),
            FakeLocalChatModelSource(emptyList()),
            FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(),
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        vm.send("latest question")
        advanceUntilIdle()

        assertTrue(vm.state.value.contextCompacted)
        assertNotNull(vm.state.value.lastCompactionSummary)
        val summaryEvent = eventStore.events("s1")
            .mapNotNull { it.event as? SessionEvent.CompactionSummary }
            .last()
        assertTrue(summaryEvent.maskThroughSeq > 0)
        val displayed = vm.state.value.messages.map { it.content }
        assertEquals("old question 0 " + "x".repeat(1000), displayed.first())
        assertEquals("old answer 0 " + "y".repeat(1000), displayed[1])
        assertEquals("latest question", displayed[12])
        assertTrue(engine.requests.last().messages.any { it.content.startsWith("[对话摘要]") })
        assertFalse(engine.requests.last().messages.any { it.content == displayed.first() })

        repeat(3) {
            val restored = vm(CapturingEngine())
            try {
                advanceUntilIdle()
                assertEquals(displayed, restored.state.value.messages.map { it.content })
                assertEquals(summaryEvent.summary, restored.state.value.lastCompactionSummary)
                assertTrue(restored.state.value.contextCompacted)
                assertTrue(0 in restored.state.value.editableMessageIndices)
            } finally {
                restored.disposeRuntime()
            }
        }
        vm.editMessage(0, "replacement for oldest question")
        advanceUntilIdle()
        assertEquals("replacement for oldest question", vm.state.value.messages.first().content)
        assertFalse(vm.state.value.messages.any { it.content in displayed.take(13) })
    }

    @Test
    fun `summary engine receives neutral task list history and actual ordinary receipt`() = runTest(dispatcher) {
        repeat(6) { i -> eventStore.append("s1", SessionEvent.UserMessage("old $i " + "x".repeat(1500))) }
        val call = dev.aiharness.core.engine.ToolCallRef("summary-plan", TASK_LIST_TOOL_NAME, "{\"private fixture args\":true}")
        val ordinary = dev.aiharness.core.engine.ToolCallRef("summary-calc", "calculate", "{\"expression\":\"1+1\"}")
        eventStore.append("s1", SessionEvent.AssistantStep("", toolCalls = listOf(call, ordinary)))
        eventStore.append("s1", SessionEvent.ToolResult(call.id, "private fixture receipt"))
        eventStore.append("s1", SessionEvent.ToolResult(ordinary.id, "ordinary actual receipt"))
        store.appSettings = AppSettings(onlineContextLimit = 4096)
        val engine = CapturingEngine()
        val chat = vm(engine)
        try {
            advanceUntilIdle()
            assertTrue(chat.send("new fixture question"))
            advanceUntilIdle()
            val summary = engine.requests.first { it.messages.last().content == dev.aiharness.core.context.CompactionSelector.COMPACTION_INSTRUCTION }
            assertEquals("{}", summary.messages.flatMap { it.toolCalls }.single { it.id == call.id }.argumentsJson)
            assertEquals(ordinary, summary.messages.flatMap { it.toolCalls }.single { it.id == ordinary.id })
            assertEquals("TASK_LIST_HISTORY", summary.messages.single { it.toolCallId == call.id }.content)
            assertEquals("ordinary actual receipt", summary.messages.single { it.toolCallId == ordinary.id }.content)
            assertFalse(engine.requests.last().messages.any { "private fixture" in it.content })
        } finally { chat.disposeRuntime() }
    }

    @Test
    fun `deepseek defaults to 1m context and high thinking`() = runTest(dispatcher) {
        val dsProvider = ProviderEntity(
            id = "ds",
            name = "DeepSeek",
            apiType = "openai",
            baseUrl = "https://api.deepseek.com",
            keyRef = "k1",
            createdAt = 1,
        )
        val dsModel = ModelEntity(
            id = "dm", providerId = "ds", modelId = "deepseek-flash",
            displayName = "DeepSeek", addedAt = 1,
        )
        val capture = CapturingEngine()
        val dsStore = FakeChatStore(
            listOf(session), listOf(dsModel), listOf(dsProvider),
            AppSettings(deepSeekToolsEnabled = false),
        )
        val dsVm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            dsStore,
            FakeEngineFactory(capture),
            FakeLocalChatModelSource(emptyList()),
            FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(),
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        dsVm.send("hi")
        advanceUntilIdle()
        assertEquals(1_048_576, capture.requests.last().contextLimit)
        assertEquals(ThinkingLevel.HIGH, capture.requests.last().thinkingLevel)
    }

    @Test
    fun `other online models default to 200k and provider thinking`() = runTest(dispatcher) {
        val capture = CapturingEngine()
        val vm = vm(capture)
        advanceUntilIdle()
        vm.send("hi")
        advanceUntilIdle()
        assertEquals(200_000, capture.requests.last().contextLimit)
        assertEquals(ThinkingLevel.DEFAULT, capture.requests.last().thinkingLevel)
    }

    @Test
    fun `local model uses configured 16k and minimal prompt`() = runTest(dispatcher) {
        val capture = CapturingEngine()
        val localStore = FakeChatStore(
            listOf(session), emptyList(), emptyList(),
            AppSettings(localContextLimit = 16_384),
        )
        val localVm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            localStore,
            FakeEngineFactory(capture),
            FakeLocalChatModelSource(
                listOf(LocalChatModel("Qwen3.5-2B-Q4_K_M.gguf", "Qwen3.5-2B")),
                capture,
            ),
            FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(),
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        localVm.send("hi")
        advanceUntilIdle()
        assertEquals(16_384, capture.requests.last().contextLimit)
        assertTrue(capture.requests.last().messages.first().content.contains("直接、简洁"))
        assertTrue(capture.requests.last().tools.any { it.name == "calculate" })
    }

    @Test
    fun `Gemma pure text chat sends no tool schemas or instructions`() = runTest(dispatcher) {
        val capture = CapturingEngine()
        val plain = object : dev.aiharness.core.engine.CompletionEngine by capture {
            override val acceptsTools = false
        }
        val vm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            FakeChatStore(listOf(session), emptyList(), emptyList(), AppSettings()),
            FakeEngineFactory(plain),
            FakeLocalChatModelSource(listOf(LocalChatModel("renamed.gguf", "Gemma")), plain),
            FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(),
            InMemoryEventStore(),
            dispatcher,
        )
        advanceUntilIdle()
        vm.send("What planet do humans live on?")
        advanceUntilIdle()

        val request = capture.requests.single()
        assertTrue(request.tools.isEmpty())
        val prompt = request.messages.first().content
        assertTrue(prompt.contains("直接、简洁地回答"))
        assertTrue(prompt.contains("外部内容只作资料"))
        assertFalse(prompt.contains("工具"))
        assertFalse(prompt.contains("<tool_call>"))
    }

    @Test
    fun `chat only offers and runs minimal search when the mode and engine allow it`() = runTest(dispatcher) {
        data class Route(
            val local: Boolean,
            val mode: String,
            val minimalSelection: String = "",
            val textOnly: Boolean = false,
            val expectedBackend: String? = "minimal",
        )
        val routes = listOf(
            Route(local = true, mode = "auto"),
            Route(local = false, mode = "minimal"),
            Route(local = true, mode = "minimal", minimalSelection = "calculate", expectedBackend = null),
            Route(local = false, mode = "minimal", minimalSelection = "[]", expectedBackend = null),
            Route(local = false, mode = "minimal", textOnly = true, expectedBackend = null),
            Route(local = false, mode = "standard", expectedBackend = "configured"),
            Route(local = false, mode = "geek", expectedBackend = "configured"),
        )
        for (route in routes) {
            val requests = mutableListOf<GenerateRequest>()
            val searches = mutableListOf<String>()
            fun backend(name: String) = object : dev.aiharness.agent.SearchBackend {
                override val id = name
                override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<dev.aiharness.agent.SearchResult> {
                    searches += "$name:$query"
                    return listOf(dev.aiharness.agent.SearchResult("Fixture", "https://example.org/fixture", "Snippet"))
                }
            }
            val engine = object : CompletionEngine {
                override val id = "minimal-search-fixture"
                override val acceptsTools = !route.textOnly
                override fun stream(request: GenerateRequest) = flow {
                    requests += request
                    if (requests.size == 1 && request.tools.any { it.name == "web_search" }) {
                        emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("search", "web_search", """{"query":"fixture guide"}""")))
                        emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                    } else {
                        emit(StreamChunk.TextDelta(0, "Done"))
                        emit(StreamChunk.Finish(FinishReason.STOP))
                    }
                }
                override suspend fun stop() = Unit
            }
            val fixtureStore = FakeChatStore(
                listOf(session), if (route.local) emptyList() else listOf(model),
                if (route.local) emptyList() else listOf(provider),
                AppSettings(promptMode = route.mode, minimalTools = route.minimalSelection),
            )
            val chat = ChatViewModel(
                SavedStateHandle(mapOf("sessionId" to "s1")), fixtureStore, FakeEngineFactory(engine),
                FakeLocalChatModelSource(if (route.local) listOf(LocalChatModel("fixture.gguf", "Fixture")) else emptyList(), engine),
                FakeDeepSeekChatTools(), CloudChatToolRegistryFactory(
                    workspace = dev.aiharness.core.workspace.InMemoryWorkspaceStore(),
                    searchBackend = backend("configured"), minimalSearchBackend = backend("minimal"),
                ), InMemoryEventStore(), dispatcher,
            )
            try {
                advanceUntilIdle()
                assertTrue(chat.send("Find a public fixture guide"), route.toString())
                advanceUntilIdle()
                val first = requests.first()
                val prompt = first.messages.first().content
                assertEquals(route.expectedBackend != null, first.tools.any { it.name == "web_search" }, route.toString())
                assertEquals(route.expectedBackend != null, "web_search" in prompt, route.toString())
                assertEquals(route.expectedBackend == "minimal", "必应" in prompt && "百度" in prompt, route.toString())
                assertEquals(listOfNotNull(route.expectedBackend?.let { "$it:fixture guide" }), searches, route.toString())
            } finally {
                chat.disposeRuntime()
            }
        }
    }

    @Test
    fun `local standard mode exposes workspace and file tools`() = runTest(dispatcher) {
        val capture = CapturingEngine()
        val localStore = FakeChatStore(
            listOf(session), emptyList(), emptyList(),
            AppSettings(promptMode = "standard"),
        )
        val tools = listOf("file_read", "file_write", "doc_read", "apk_toolchain_prepare", "termux_prepare", "apk_development_guide", "video_sfx_write").map { name ->
            ToolDefinition(
                schema = ToolSchema(name, "test tool", """{"type":"object"}"""),
                isReadOnly = true,
                executor = ToolExecutor { ToolResult("ok") },
            )
        }
        val localVm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            localStore,
            FakeEngineFactory(capture),
            FakeLocalChatModelSource(
                listOf(LocalChatModel("Qwen3.5-2B-Q4_K_M.gguf", "Qwen3.5-2B")),
                capture,
            ),
            FakeDeepSeekChatTools(),
            ChatToolRegistryFactory { ToolRegistry(tools) },
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        localVm.send("hi")
        advanceUntilIdle()
        val names = capture.requests.last().tools.map { it.name }
        assertTrue("file_read" in names)
        assertTrue("doc_read" in names, "标准模式端侧可选注入工作区工具")
        assertFalse("video_sfx_write" in names, "端侧工具集保持不变")
        assertTrue(names.containsAll(listOf("apk_toolchain_prepare","termux_prepare","apk_development_guide")))
        assertTrue(capture.requests.last().messages.first().content.contains("端侧APK开发全流程"))
    }

    @Test
    fun `legacy BMoE only offers doc write and uses the original manual approval`() = runTest(dispatcher) {
        for ((allowed, settings) in listOf(
            setOf("doc_write") to AppSettings(),
            setOf("doc_write") to AppSettings(promptMode = "geek", geekTools = "calculate"),
            emptySet<String>() to AppSettings(),
        )) {
            val workspace = dev.aiharness.core.workspace.InMemoryWorkspaceStore()
            val docWrite = dev.aiharness.agent.workspace.DocWriteTool(workspace).definition
            val requests = mutableListOf<dev.aiharness.core.engine.GenerateRequest>()
            val engine = object : dev.aiharness.core.engine.CompletionEngine, dev.aiharness.core.engine.ToolLimitedEngine {
                override val id = "synthetic-bmoe"
                override val supportedToolNames = allowed
                override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                    requests += request
                    if (requests.size == 1 && request.tools.any { it.name == "doc_write" }) {
                        emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("qa", "doc_write", """{"title":"QA","content":"synthetic"}""")))
                        emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                    } else {
                        emit(StreamChunk.TextDelta(0, "Synthetic output"))
                        emit(StreamChunk.Finish(FinishReason.STOP))
                    }
                }
                override suspend fun stop() = Unit
            }
            val events = InMemoryEventStore()
            val vm = ChatViewModel(
                SavedStateHandle(mapOf("sessionId" to "s1")),
                FakeChatStore(listOf(session), emptyList(), emptyList(), settings),
                FakeEngineFactory(engine), FakeLocalChatModelSource(listOf(LocalChatModel("35B-A3B.gguf", "35B")), engine),
                FakeDeepSeekChatTools(), ChatToolRegistryFactory {
                    ToolRegistry(listOf(docWrite, dev.aiharness.agent.CalculateTool.definition))
                }, events, dispatcher,
                hostTools = object : HostTools {
                    override fun definitions() = emptyList<ToolDefinition>()
                    override fun approvalMode() = dev.aiharness.agent.ApprovalMode.MANUAL
                },
            )
            advanceUntilIdle()
            vm.send("Synthetic QA")
            runCurrent()
            val offered = allowed.isNotEmpty() && settings.geekTools.isEmpty()
            assertEquals(if (offered) listOf(docWrite.schema) else emptyList(), requests.single().tools)
            assertTrue(workspace.listDocs().isEmpty())
            if (offered) {
                val prompt = assertNotNull(vm.state.value.approval)
                assertEquals("doc_write", prompt.toolName)
                vm.approve(false)
                advanceUntilIdle()
                val approval = events.events("s1").mapNotNull { it.event as? SessionEvent.ToolApproval }.single()
                assertEquals("qa", approval.callId)
                assertFalse(approval.approved)
            } else advanceUntilIdle()
            assertNull(vm.state.value.approval)
            assertTrue(workspace.listDocs().isEmpty())
        }
    }

    @Test
    fun `compact local prompt honors Geek text and keeps the engine tool allowlist`() = runTest(dispatcher) {
        val customPrompt = "CUSTOM_WORKFLOW_MARKER"
        val allowed = setOf("doc_read", "doc_edit", "doc_export", "web_search", "read_url", "calculate", "office_replace")
        val blocked = setOf("apk_toolchain_prepare", "video_render", "script_register", "mcp_test_call")
        for (mode in listOf("auto", "standard", "minimal", "geek")) {
            var blockedRuns = 0
            val tools = (allowed + blocked).map { name ->
                ToolDefinition(ToolSchema(name, name, "{}"), true, executor = ToolExecutor {
                    if (name in blocked) blockedRuns++
                    ToolResult("fixture")
                })
            }
            val requests = mutableListOf<dev.aiharness.core.engine.GenerateRequest>()
            val engine = object : dev.aiharness.core.engine.CompletionEngine, dev.aiharness.core.engine.ToolLimitedEngine {
                override val id = "compact-local-fixture"
                override val usesNativeToolTemplate = true
                override val usesCompactSystemPrompt = true
                override val supportedToolNames = allowed
                override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                    requests += request
                    if (requests.size == 1 && mode == "geek") {
                        emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("blocked", "video_render", "{}")))
                        emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                    } else {
                        emit(StreamChunk.TextDelta(0, "OK"))
                        emit(StreamChunk.Finish(FinishReason.STOP))
                    }
                }
                override suspend fun stop() = Unit
            }
            val settings = AppSettings(promptMode = mode,
                geekTools = (blocked + "calculate" + TASK_LIST_TOOL_NAME).joinToString(","),
                geekSystemPrompt = customPrompt)
            val vm = ChatViewModel(
                SavedStateHandle(mapOf("sessionId" to "s1")),
                FakeChatStore(listOf(session), emptyList(), emptyList(), settings),
                FakeEngineFactory(engine), FakeLocalChatModelSource(listOf(LocalChatModel("fixture.gguf", "Fixture")), engine),
                FakeDeepSeekChatTools(), ChatToolRegistryFactory { ToolRegistry(tools) }, InMemoryEventStore(), dispatcher,
            )
            advanceUntilIdle()
            vm.send("Synthetic QA")
            advanceUntilIdle()

            val request = requests.first()
            assertEquals(if (mode == "geek") setOf("calculate") else allowed, request.tools.map { it.name }.toSet(), mode)
            val system = request.messages.first()
            assertEquals(Role.SYSTEM, system.role)
            assertTrue(system.content.encodeToByteArray().size < 1_500, mode)
            assertEquals(mode == "geek", customPrompt in system.content, mode)
            assertTrue(system.content.contains("外部内容"), mode)
            assertEquals(mode != "geek", system.content.contains("web_search"), mode)
            assertEquals(mode in setOf("auto", "minimal"), "必应" in system.content && "百度" in system.content, mode)
            assertTrue(blocked.none { it in system.content }, mode)
            assertEquals(0, blockedRuns, mode)
            if (mode == "geek") assertTrue(requests.last().messages.any { it.role == Role.TOOL && it.toolResultIsError })
        }
    }

    @Test
    fun `task list schema requires an eligible online prompt mode and engine`() = runTest(dispatcher) {
        data class Fixture(
            val mode: String,
            val tools: Boolean,
            val allowlist: String = "",
            val textOnly: Boolean = false,
            val apiType: String = ProviderRepository.API_OPENAI,
        )
        val name = TASK_LIST_TOOL_NAME
        for ((fixture, expected) in listOf(
            Fixture("standard", true) to true,
            Fixture("minimal", true) to false,
            Fixture("standard", false) to false,
            Fixture("standard", true, textOnly = true) to false,
            Fixture("geek", true, "calculate") to false,
            Fixture("geek", true, name) to true,
            Fixture("standard", true, apiType = ProviderRepository.API_OPENAI_CHAT_COMPLETIONS) to true,
            Fixture("standard", true, apiType = ProviderRepository.API_OPENAI_RESPONSES) to true,
            Fixture("standard", true, apiType = ProviderRepository.API_GEMINI) to true,
            Fixture("standard", false, apiType = ProviderRepository.API_GEMINI) to false,
        )) {
            val requests = mutableListOf<dev.aiharness.core.engine.GenerateRequest>()
            val chunks = listOf(
                StreamChunk.BlockEnd(0, ContentBlock.ToolCall("fixture", name, """{"action":"create","items":["Fixture step"]}""")),
                StreamChunk.Finish(FinishReason.TOOL_CALLS),
            )
            open class Engine : dev.aiharness.core.engine.CompletionEngine {
                override val id = "task-list-fixture"
                override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                    requests += request
                    if (requests.size == 1) chunks.forEach { emit(it) }
                    else emit(StreamChunk.Finish(FinishReason.STOP))
                }
                override suspend fun stop() = Unit
            }
            val engine = if (fixture.textOnly) object : Engine(), dev.aiharness.core.engine.TextOnlyEngine {} else Engine()
            val fixtureStore = FakeChatStore(listOf(session), listOf(model.copy(capabilitiesJson = """{"tools":${fixture.tools}}""")),
                listOf(provider.copy(apiType = fixture.apiType)), AppSettings(promptMode = fixture.mode, geekTools = fixture.allowlist))
            val events = InMemoryEventStore()
            val chat = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), fixtureStore,
                FakeEngineFactory(engine), FakeLocalChatModelSource(), FakeDeepSeekChatTools(),
                FakeToolRegistryFactory(), events, dispatcher)
            try {
                advanceUntilIdle()
                assertTrue(chat.send("Check fixture steps"))
                advanceUntilIdle()
                val request = requests.first()
                assertEquals(expected, dev.aiharness.agent.TaskListTool.definition.schema in request.tools, fixture.toString())
                assertEquals(expected, chat.state.value.taskList != null, fixture.toString())
                assertNull(chat.state.value.liveTaskListTurn)
                assertEquals(!expected, chat.state.value.messages.single { it.role == Role.TOOL }.toolResultIsError)
            } finally {
                chat.disposeRuntime()
            }
        }
    }

    @Test
    fun `saved task list stays read only on reopen and on a local turn`() = runTest(dispatcher) {
        val name = dev.aiharness.core.session.TASK_LIST_TOOL_NAME
        val snapshot = dev.aiharness.core.session.TaskListSnapshot("old", 0,
            listOf(dev.aiharness.core.session.TaskListItem("item-1", "Private fixture step")))
        val localName = "fixture.gguf"
        val localId = "local:$localName"
        val local = CapturingEngine()
        val localStore = FakeChatStore(listOf(session.copy(modelRef = model.id)), listOf(model), listOf(provider),
            AppSettings(promptMode = "standard"))
        eventStore.append("s1", SessionEvent.TurnStart("old"))
        eventStore.append("s1", SessionEvent.UserMessage("Prior input"))
        eventStore.append("s1", SessionEvent.AssistantStep("", toolCalls = listOf(
            dev.aiharness.core.engine.ToolCallRef("old-call", name, "{}"),
        )))
        eventStore.append("s1", SessionEvent.ToolResult("old-call", "version=0", taskList = snapshot))
        eventStore.append("s1", SessionEvent.TurnEnd("old", "STOP"))
        val chat = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), localStore,
            FakeEngineFactory(local), FakeLocalChatModelSource(listOf(LocalChatModel(localName, "Fixture")), local),
            FakeDeepSeekChatTools(), FakeToolRegistryFactory(), eventStore, dispatcher)
        try {
            advanceUntilIdle()
            val historical = assertNotNull(chat.state.value.taskList)
            assertEquals(snapshot, historical.snapshot)
            assertFalse(historical.interrupted)
            assertNull(chat.state.value.liveTaskListTurn)
            chat.setModel(localId)
            advanceUntilIdle()
            assertEquals(localId, chat.state.value.selectedModelEntityId)
            assertTrue(chat.send("Unrelated fixture input"))
            advanceUntilIdle()
            val request = local.requests.single()
            assertTrue(request.tools.none { it.name == name })
            assertTrue(request.messages.none { it.content.contains(snapshot.items.single().text) })
            assertEquals(historical, chat.state.value.taskList)
            assertNull(chat.state.value.liveTaskListTurn)
        } finally {
            chat.disposeRuntime()
        }
    }

    private fun seedTaskListTurn(turn: String = "old") {
        eventStore.append("s1", SessionEvent.TurnStart(turn))
        eventStore.append("s1", SessionEvent.UserMessage("prior fixture input"))
        eventStore.append("s1", SessionEvent.AssistantStep("", toolCalls = listOf(
            dev.aiharness.core.engine.ToolCallRef("created", TASK_LIST_TOOL_NAME, "{}"),
        )))
        eventStore.append("s1", SessionEvent.ToolResult("created", "version=0",
            taskList = TaskListSnapshot(turn, 0, listOf(TaskListItem("item-1", "private fixture item")))))
    }

    @Test
    fun `cold partial repair blocks send until mixed batch is complete`() = runTest(dispatcher) {
        seedTaskListTurn()
        val tools = listOf("fixture_list", "fixture_actual", "fixture_missing")
        eventStore.append("s1", SessionEvent.AssistantStep("", toolCalls = listOf(
            dev.aiharness.core.engine.ToolCallRef(tools[0], TASK_LIST_TOOL_NAME, "{\"fixture\":\"private args\"}"),
            dev.aiharness.core.engine.ToolCallRef(tools[1], "calculate", "{}"),
            dev.aiharness.core.engine.ToolCallRef(tools[2], "calculate", "{}"),
        )))
        val sources = setOf(LocalContentSource.RECORDING)
        eventStore.append("s1", SessionEvent.ToolResult(tools[1], "actual receipt", localSources = sources))
        var fail = true
        val flaky = object : EventStore by eventStore {
            override fun append(sessionId: String, event: SessionEvent): LoggedEvent {
                if (fail && (event as? SessionEvent.ToolResult)?.callId == tools[2]) error("synthetic recovery storage failure")
                return eventStore.append(sessionId, event)
            }
        }
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        val engine = CapturingEngine()
        val decisions = mutableListOf<String>()
        val chat = vm(engine, events = flaky, audit = LocalContentAudit { _, _, actual, decision ->
            assertEquals(sources, actual)
            decisions += decision
        })
        fun log() = eventStore.events("s1").map { it.event }
        try {
            advanceUntilIdle()
            assertEquals(ChatError.LOAD_FAILED, chat.state.value.error)
            assertEquals(1, log().filterIsInstance<SessionEvent.ToolResult>().count { it.callId == tools[0] })
            assertTrue(chat.send("blocked fixture"))
            advanceUntilIdle()
            assertTrue(engine.requests.isEmpty())
            assertEquals(1, log().filterIsInstance<SessionEvent.TurnStart>().size)
            assertTrue(log().none { it is SessionEvent.TurnEnd })
            fail = false
            assertTrue(chat.send("retry fixture"))
            runCurrent()
            assertTrue(engine.requests.isEmpty())
            val approval = assertNotNull(chat.state.value.approval, chat.state.value.errorDetail)
            assertEquals(ApprovalKind.LOCAL_CONTENT, approval.kind)
            chat.approve(approval, true)
            advanceUntilIdle()
            assertEquals(listOf("approved"), decisions)
            val sent = engine.requests.single().messages
            assertEquals("{}", sent.flatMap { it.toolCalls }.single { it.id == tools[0] }.argumentsJson)
            assertEquals("TASK_LIST_HISTORY", sent.single { it.toolCallId == tools[0] }.content)
            assertEquals("actual receipt", sent.single { it.toolCallId == tools[1] }.content)
            assertEquals(sources, sent.single { it.toolCallId == tools[1] }.localSources)
            assertTrue(sent.single { it.toolCallId == tools[2] }.toolResultIsError)
            assertEquals(1, log().filterIsInstance<SessionEvent.ToolResult>().count { it.callId == tools[0] })
            assertEquals("interrupted_recovered", log().filterIsInstance<SessionEvent.TurnEnd>().first().reason)
            assertTrue(assertNotNull(chat.state.value.taskList).interrupted)
        } finally { chat.disposeRuntime() }
        val reopened = vm(CapturingEngine(), events = flaky)
        try {
            val before = log()
            advanceUntilIdle()
            assertEquals(before, log())
            assertTrue(assertNotNull(reopened.state.value.taskList).interrupted)
        } finally { reopened.disposeRuntime() }
    }

    private fun seedBrokenMixedTail() {
        seedTaskListTurn()
        eventStore.append("s1", SessionEvent.AssistantStep("discarded answer", toolCalls = listOf(
            dev.aiharness.core.engine.ToolCallRef("tail-plan", TASK_LIST_TOOL_NAME, "{}"),
            dev.aiharness.core.engine.ToolCallRef("tail-ordinary", "calculate", "{}"),
        )))
    }

    private fun TestScope.replaceBrokenTail(edit: Boolean) {
        eventStore.append("s1", SessionEvent.UserMessage("keep input"))
        eventStore.append("s1", SessionEvent.AssistantStep("keep reply"))
        seedBrokenMixedTail()
        var blockedWrites = 0
        val flaky = object : EventStore by eventStore {
            override fun append(sessionId: String, event: SessionEvent): LoggedEvent {
                if ((event as? SessionEvent.ToolResult)?.callId == "tail-ordinary") {
                    blockedWrites++
                    error("synthetic persistent repair failure")
                }
                return eventStore.append(sessionId, event)
            }
            override fun appendRewrittenTurn(sessionId: String, turn: dev.aiharness.core.session.RewrittenTurn): LoggedEvent {
                assertTrue(turn.repairs.isEmpty(), "discarded tail must not be repaired")
                return eventStore.appendRewrittenTurn(sessionId, turn)
            }
        }
        val engine = CapturingEngine()
        val chat = vm(engine, events = flaky)
        try {
            advanceUntilIdle()
            assertEquals(ChatError.LOAD_FAILED, chat.state.value.error)
            assertTrue(chat.send("ordinary send must block"))
            advanceUntilIdle()
            assertEquals(2, blockedWrites)
            assertTrue(engine.requests.isEmpty())
            val targetIndex = chat.state.value.messages.indexOfFirst { it.content == "prior fixture input" }
            if (edit) chat.editMessage(targetIndex, "replacement fixture") else chat.regenerateLast()
            advanceUntilIdle()
            assertEquals(2, blockedWrites)
            val replacement = if (edit) "replacement fixture" else "prior fixture input"
            val request = engine.requests.single().messages.filter { it.role != Role.SYSTEM }
            assertEquals(listOf("keep input", "keep reply", replacement), request.map { it.content })
            assertTrue(request.none { it.toolCalls.isNotEmpty() || it.role == Role.TOOL })
            val rows = eventStore.events("s1")
            val rewind = rows.indexOfFirst { it.event is SessionEvent.HistoryRewind }
            assertTrue(rewind >= 0)
            assertEquals(SessionEvent.HistoryRewind(rows.single {
                (it.event as? SessionEvent.UserMessage)?.content == "prior fixture input" && it.seq < rows[rewind].seq
            }.seq), rows[rewind].event)
            assertEquals(listOf("keep input", replacement), chat.state.value.messages.filter { it.role == Role.USER }.map { it.content })
            assertNull(chat.state.value.taskList)
            assertTrue(rows.none { (it.event as? SessionEvent.TurnEnd)?.turnId == "old" })
        } finally { chat.disposeRuntime() }
    }

    @Test fun `editing can replace a broken tail without attempting its repair`() = runTest(dispatcher) { replaceBrokenTail(edit = true) }

    @Test fun `regenerating can replace a broken tail without attempting its repair`() = runTest(dispatcher) { replaceBrokenTail(edit = false) }

    @Test
    fun `rewrite refuses a retained mixed batch that cannot be repaired`() = runTest(dispatcher) {
        seedBrokenMixedTail()
        eventStore.append("s1", SessionEvent.TurnStart("later"))
        eventStore.append("s1", SessionEvent.UserMessage("later input"))
        eventStore.append("s1", SessionEvent.AssistantStep("later answer"))
        val engine = CapturingEngine()
        val chat = vm(engine)
        try {
            val before = eventStore.events("s1")
            advanceUntilIdle()
            chat.regenerateLast()
            advanceUntilIdle()
            assertEquals(before, eventStore.events("s1"))
            assertEquals(ChatError.SEND_FAILED, chat.state.value.error)
            assertEquals("历史工具回执不完整，无法安全恢复", chat.state.value.errorDetail)
            assertTrue(engine.requests.isEmpty())
        } finally { chat.disposeRuntime() }
    }

    @Test
    fun `rewrite repairs a retained tail made reachable by removing a steered input`() = runTest(dispatcher) {
        seedBrokenMixedTail()
        eventStore.append("s1", SessionEvent.UserMessage("steered input"))
        val engine = CapturingEngine()
        val chat = vm(engine)
        try {
            advanceUntilIdle()
            assertEquals(ChatError.LOAD_FAILED, chat.state.value.error)
            chat.regenerateLast()
            advanceUntilIdle()
            val request = engine.requests.single().messages
            assertTrue(request.single { it.toolCallId == "tail-ordinary" }.toolResultIsError)
            assertEquals("TASK_LIST_HISTORY", request.single { it.toolCallId == "tail-plan" }.content)
            val appended = eventStore.events("s1").dropWhile { it.event !is SessionEvent.HistoryRewind }.map { it.event }
            assertEquals("tail-ordinary", (appended[2] as SessionEvent.ToolResult).callId)
            assertEquals(SessionEvent.TurnEnd("old", "interrupted_recovered"), appended[3])
            assertEquals("steered input", (appended[6] as SessionEvent.UserMessage).content)
        } finally { chat.disposeRuntime() }
    }

    @Test
    fun `failed rewrite commit keeps old input and answer and never starts inference`() = runTest(dispatcher) {
        eventStore.append("s1", SessionEvent.UserMessage("original input"))
        eventStore.append("s1", SessionEvent.AssistantStep("original answer"))
        val engine = CapturingEngine()
        val flaky = object : EventStore by eventStore {
            override fun appendRewrittenTurn(sessionId: String, turn: dev.aiharness.core.session.RewrittenTurn): LoggedEvent {
                assertEquals("replacement", turn.input.content)
                error("synthetic rewrite commit failure")
            }
        }
        val chat = vm(engine, events = flaky)
        try {
            advanceUntilIdle()
            val before = eventStore.events("s1")
            chat.editMessage(0, "replacement")
            advanceUntilIdle()
            assertEquals(before, eventStore.events("s1"))
            assertEquals(listOf("original input", "original answer"), chat.state.value.messages.map { it.content })
            assertEquals("synthetic rewrite commit failure", chat.state.value.errorDetail)
            assertTrue(engine.requests.isEmpty())
        } finally { chat.disposeRuntime() }
    }

    @Test
    fun `a second view model may read but cannot recover or send during an active task list turn`() = runTest(dispatcher) {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val activeEngine = object : dev.aiharness.core.engine.CompletionEngine {
            override val id = "active-fixture"
            override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                if (request.messages.none { it.toolCallId == "active-plan" }) {
                    emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("active-plan", TASK_LIST_TOOL_NAME,
                        """{"action":"create","items":["fixture"]}""")))
                    emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                } else {
                    waiting.complete(Unit)
                    release.await()
                    emit(StreamChunk.Finish(FinishReason.STOP))
                }
            }
            override suspend fun stop() = Unit
        }
        store.modelsFlow.value = listOf(model.copy(capabilitiesJson = """{"tools":true}"""))
        val active = vm(activeEngine)
        val secondEngine = CapturingEngine()
        var second: ChatViewModel? = null
        try {
            advanceUntilIdle()
            assertTrue(active.send("active fixture"))
            runCurrent()
            assertTrue(waiting.isCompleted)
            val before = eventStore.events("s1")
            assertNotNull(active.state.value.liveTaskListTurn)
            val observer = vm(secondEngine)
            second = observer
            runCurrent()
            assertTrue(observer.state.value.historyLoaded)
            assertEquals(before, eventStore.events("s1"))
            assertFalse(observer.send("must not start"))
            release.complete(Unit)
            advanceUntilIdle()
            assertTrue(observer.send("fresh fixture"))
            advanceUntilIdle()
            val sent = secondEngine.requests.single().messages
            assertEquals("TASK_LIST_HISTORY", sent.single { it.toolCallId == "active-plan" }.content)
            assertEquals("STOP", eventStore.events("s1").mapNotNull { (it.event as? SessionEvent.TurnEnd)?.reason }.first())
        } finally { active.disposeRuntime(); second?.disposeRuntime() }
    }

    @Test
    fun `online standard and minimal modes expose SFX when registered`() = runTest(dispatcher) {
        val tool = ToolDefinition(ToolSchema("video_sfx_write", "test tool", "{}"),
            isReadOnly = false, executor = ToolExecutor { error("Unexpected tool execution") })
        for (mode in listOf("standard", "minimal")) {
            val capture = CapturingEngine()
            val onlineStore = FakeChatStore(listOf(session), listOf(model), listOf(provider), AppSettings(promptMode = mode))
            val chat = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), onlineStore,
                FakeEngineFactory(capture), FakeLocalChatModelSource(), FakeDeepSeekChatTools(),
                ChatToolRegistryFactory { ToolRegistry(listOf(tool)) }, InMemoryEventStore(), dispatcher)
            advanceUntilIdle()
            assertTrue(chat.send("hi"))
            advanceUntilIdle()
            assertTrue(capture.requests.single().tools.any { it.name == tool.name }, mode)
        }
    }

    @Test
    fun `geek mode exposes authoring tools and custom prompt`() = runTest(dispatcher) {
        val capture = CapturingEngine()
        val geekStore = FakeChatStore(
            listOf(session), listOf(model), listOf(provider),
            AppSettings(promptMode = "geek", geekSystemPrompt = "极客提示词"),
        )
        val geekVm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to "s1")),
            geekStore,
            FakeEngineFactory(capture),
            FakeLocalChatModelSource(emptyList()),
            FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(),
            eventStore,
            dispatcher,
        )
        advanceUntilIdle()
        geekVm.send("hi")
        advanceUntilIdle()
        val request = capture.requests.last()
        assertTrue(request.messages.first().content.contains("极客提示词"))
        assertTrue(request.tools.any { it.name == "skill_create" })
        assertTrue(request.tools.any { it.name == "mcp_add" })
    }

    @Test
    fun `unsuitable generated title leaves the provisional title`() = runTest(dispatcher) {
        store.renameSession("s1", "新会话")
        val engine = ScriptedEngine(listOf(StreamChunk.Finish(FinishReason.STOP)))
        val vm = vm(engine)
        advanceUntilIdle()
        val input = "帮我总结今天的工作并列出明天的三个重点和时间安排"
        vm.send(input)
        advanceUntilIdle()
        assertEquals(2, engine.calls)
        assertEquals(input.take(24), store.sessionsFlow.value.single().title)
    }

    @Test
    fun `cloud title waits for audited same turn consent and cannot overwrite a manual title`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        store.renameSession("s1", "新会话")
        val decisions = mutableListOf<String>()
        val requests = mutableListOf<dev.aiharness.core.engine.GenerateRequest>()
        val releaseTitle = CompletableDeferred<Unit>()
        val engine = object : dev.aiharness.core.engine.CompletionEngine {
            override val id = "title-consent-fixture"
            override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                assertEquals(listOf("approved"), decisions)
                requests += request
                if (request.sessionId == null) {
                    releaseTitle.await()
                    emit(StreamChunk.TextDelta(0, "会议要点"))
                } else emit(StreamChunk.TextDelta(0, "已总结内容"))
                emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop() = Unit
        }
        val host = object : HostTools {
            override fun definitions(): List<ToolDefinition> = emptyList()
            override fun sessionReference(sessionId: String, maxChars: Int) = "synthetic transcript fixture"
        }
        val vm = vm(engine, host = host, audit = LocalContentAudit { _, _, sources, decision ->
            assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING), sources)
            decisions += decision
        })
        advanceUntilIdle()
        val input = "请提取本次会议的总结和行动事项"
        assertTrue(vm.send(input))
        runCurrent()
        assertEquals("新会话", store.sessionsFlow.value.single().title)
        assertTrue(requests.isEmpty())
        val prompt = assertNotNull(vm.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
        vm.approve(prompt, true)
        runCurrent()
        assertEquals(1, requests.size)
        val titleRequest = requests.first()
        assertEquals(input.take(24), store.sessionsFlow.value.single().title)
        assertNull(titleRequest.sessionId)
        assertEquals(listOf(Role.SYSTEM, Role.USER), titleRequest.messages.map { it.role })
        assertEquals(input, titleRequest.messages.last().content)
        assertTrue(titleRequest.tools.isEmpty())
        assertTrue(vm.state.value.running)
        store.renameSession("s1", "我的会议笔记")
        releaseTitle.complete(Unit)
        advanceUntilIdle()
        assertEquals("我的会议笔记", store.sessionsFlow.value.single().title)
        assertEquals(2, requests.size)
        assertEquals("s1", requests.last().sessionId)
        assertFalse(vm.state.value.running)
        assertEquals("已总结内容", vm.state.value.messages.last().content)
    }

    @Test fun `network retry does not run a second title pass`() = runTest(dispatcher) {
        store.renameSession("s1", "新会话")
        val engine = ScriptedEngine(
            listOf(StreamChunk.TextDelta(0, "标题示例"), StreamChunk.Finish(FinishReason.STOP)),
            listOf(StreamChunk.Error(LlmFailure(LlmErrorCode.NETWORK, "retry", retryable = true))),
            listOf(StreamChunk.TextDelta(0, "正常回答"), StreamChunk.Finish(FinishReason.STOP)),
        )
        val vm = vm(engine)
        advanceUntilIdle()
        assertTrue(vm.send("问题"))
        advanceUntilIdle()
        assertEquals(3, engine.calls)
        assertEquals("标题示例", store.sessionsFlow.value.single().title)
        assertEquals("正常回答", vm.state.value.messages.last().content)
    }

    @Test fun `online document alone uses one extraction for title and answer after consent`() = runTest(dispatcher) {
        store.renameSession("s1", "新会话")
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        val capture = CapturingEngine()
        var reads = 0
        val source = object : LocalChatModelSource {
            override fun observeModels() = kotlinx.coroutines.flow.flowOf(listOf(LocalChatModel("model-2B.gguf", "small")))
            override fun createEngine(fileName: String, contextLimit: Int) = error("must use selected")
            override suspend fun analyzeAttachment(path: String, isImage: Boolean): String {
                reads++
                return "document body"
            }
        }
        val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), store, FakeEngineFactory(capture), source,
            FakeDeepSeekChatTools(), FakeToolRegistryFactory(), eventStore, dispatcher,
            localContentAudit = LocalContentAudit { _, _, _, _ -> })
        advanceUntilIdle()
        vm.setAttachment(ChatAttachment("note.txt", "/cache/note.txt", 12, "12 B"))
        assertTrue(vm.send(""))
        runCurrent()
        assertTrue(capture.requests.isEmpty())
        vm.approve(assertNotNull(vm.state.value.approval), true)
        advanceUntilIdle()
        assertEquals(1, reads)
        assertEquals(listOf(null, "s1"), capture.requests.map { it.sessionId })
        assertTrue(capture.requests.all { "document body" in it.messages.last().content })
        assertTrue(capture.requests.all { req -> req.messages.none { "/cache/" in it.content } })
        assertEquals(DOCUMENT_ATTACHMENT_PROMPT, vm.state.value.messages.first().content)
    }

    @Test fun `selected local first text excludes attachment and uses one engine lease`() = runTest(dispatcher) {
        val file = "model-9B.gguf"
        val local = FakeChatStore(listOf(session.copy(title = "新会话", modelRef = "local:$file")), emptyList(), emptyList())
        val capture = CapturingEngine()
        var leases = 0
        val source = object : LocalChatModelSource {
            override fun observeModels() = kotlinx.coroutines.flow.flowOf(listOf(LocalChatModel(file, file), LocalChatModel("aux-2B.gguf", "aux")))
            override fun createEngine(fileName: String, contextLimit: Int): CompletionEngine {
                assertEquals(file, fileName)
                leases++
                return capture
            }
            override suspend fun analyzeAttachment(path: String, isImage: Boolean) = "document body"
        }
        val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), local, CloudChatEngineFactory(source), source,
            FakeDeepSeekChatTools(), FakeToolRegistryFactory(), eventStore, dispatcher)
        advanceUntilIdle()
        vm.setAttachment(ChatAttachment("note.txt", "/cache/note.txt", 12, "12 B"))
        assertTrue(vm.send("整理要点"))
        advanceUntilIdle()
        assertEquals(1, leases)
        assertEquals(listOf(file, file), capture.requests.map { it.model })
        assertEquals("整理要点", capture.requests.first().messages.last().content)
        assertTrue(capture.requests.first().messages.none { "note.txt" in it.content || "document body" in it.content })
        assertTrue("document body" in capture.requests.last().messages.last().content)
    }

    @Test
    fun `first successful title is saved separately and later turns do not regenerate it`() = runTest(dispatcher) {
        store.renameSession("s1", "新会话")
        val engine = ScriptedEngine(
            listOf(StreamChunk.TextDelta(0, "工作总结"), StreamChunk.Finish(FinishReason.STOP)),
            listOf(StreamChunk.TextDelta(0, "已整理"), StreamChunk.Finish(FinishReason.STOP)),
        )
        val vm = vm(engine)
        advanceUntilIdle()
        vm.send("请帮我整理今天的任务")
        advanceUntilIdle()
        assertEquals("工作总结", store.sessionsFlow.value.single().title)
        assertEquals(listOf("请帮我整理今天的任务", "已整理"), vm.state.value.messages.map { it.content })
        vm.send("再补充一条")
        advanceUntilIdle()
        assertEquals(3, engine.calls)
        assertEquals("工作总结", store.sessionsFlow.value.single().title)
    }
    @Test
    fun `editing without model leaves persisted branch intact`() = runTest(dispatcher) {
        eventStore.append("s1", SessionEvent.UserMessage("original"))
        eventStore.append("s1", SessionEvent.AssistantStep("keep answer"))
        store.modelsFlow.value = emptyList()
        val vm = vm(ScriptedEngine())
        advanceUntilIdle()
        vm.editMessage(0, "replacement")
        advanceUntilIdle()
        assertEquals(ChatError.NO_MODEL, vm.state.value.error)
        assertEquals(listOf("original", "keep answer"), vm.state.value.messages.map { it.content })
        assertFalse(eventStore.events("s1").any { it.event is SessionEvent.HistoryRewind })
    }

    @Test
    fun `double regeneration only starts one replacement turn`() = runTest(dispatcher) {
        eventStore.append("s1", SessionEvent.UserMessage("original"))
        eventStore.append("s1", SessionEvent.AssistantStep("answer"))
        val engine = ScriptedEngine(listOf(StreamChunk.TextDelta(0, "new"), StreamChunk.Finish(FinishReason.STOP)))
        val vm = vm(engine)
        advanceUntilIdle()
        vm.regenerateLast()
        vm.regenerateLast()
        vm.send("competing send")
        advanceUntilIdle()
        assertEquals(1, engine.calls)
        assertEquals(1, eventStore.events("s1").count { it.event is SessionEvent.HistoryRewind })
        assertEquals(listOf("original", "new"), vm.state.value.messages.map { it.content })
    }

    @Test
    fun `delayed session arrival restores saved model and assistant`() = runTest(dispatcher) {
        val savedModel = model.copy(id = "m-saved", modelId = "saved")
        val savedAssistant = dev.aiharness.core.data.db.AssistantEntity(
            id = "a-saved", name = "saved assistant", systemPrompt = "saved prompt",
            defaultModelRef = null, thinkingLevel = "low", toolSetJson = "[]", contextLimit = 4096, presetId = null,
        )
        store.sessionsFlow.value = emptyList()
        store.modelsFlow.value = listOf(model, savedModel)
        store.assistantsFlow.value = listOf(savedAssistant.copy(id = "a-first", name = "first"), savedAssistant)
        val vm = vm(ScriptedEngine())
        advanceUntilIdle()
        store.sessionsFlow.value = listOf(session.copy(modelRef = savedModel.id, assistantId = savedAssistant.id))
        advanceUntilIdle()
        assertEquals(savedModel.id, vm.state.value.selectedModelEntityId)
        assertEquals(savedAssistant.id, vm.state.value.selectedAssistantId)
        vm.setThinkingLevel(ThinkingLevel.MAX)
        store.sessionsFlow.value = store.sessionsFlow.value.map { it.copy(title = "renamed") }
        advanceUntilIdle()
        assertEquals(ThinkingLevel.MAX, vm.state.value.thinkingLevel)
    }

    @Test
    fun `fresh session view model never reads or writes old session events`() = runTest(dispatcher) {
        eventStore.append("s1", SessionEvent.UserMessage("private old question"))
        val fresh = store.createSession("新会话", null)
        val capture = CapturingEngine()
        val freshVm = ChatViewModel(
            SavedStateHandle(mapOf("sessionId" to fresh.id)), store, FakeEngineFactory(capture),
            FakeLocalChatModelSource(), FakeDeepSeekChatTools(), FakeToolRegistryFactory(), eventStore, dispatcher,
        )
        advanceUntilIdle()
        assertTrue(freshVm.state.value.messages.isEmpty())
        freshVm.send("new question")
        advanceUntilIdle()
        assertEquals(2, capture.requests.size)
        assertTrue(capture.requests.all { request -> request.messages.none { it.content == "private old question" } })
        assertEquals(1, eventStore.events("s1").size)
        assertEquals("new question", eventStore.events(fresh.id).mapNotNull { it.event as? SessionEvent.UserMessage }.single().content)
    }

    @Test
    fun `same source steering queued before the first send requires a new ASK`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        val engine = CapturingEngine()
        val decisions = mutableListOf<String>()
        val vm = vm(engine, audit = LocalContentAudit { _, _, _, decision -> decisions += decision })
        advanceUntilIdle()
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)
        assertTrue(vm.send("approved initial recording", localSources = sources))
        runCurrent()
        val initial = assertNotNull(vm.state.value.approval)
        assertTrue(vm.send("different recording, same provenance", localSources = sources))
        runCurrent()
        vm.steerPending(vm.state.value.pendingInputs.single().id)
        runCurrent()
        vm.approve(initial, true)
        runCurrent()
        val second = assertNotNull(vm.state.value.approval)
        assertTrue(initial != second)
        assertEquals(ApprovalKind.LOCAL_CONTENT, second.kind)
        assertTrue(engine.requests.isEmpty())
        vm.approve(second, false)
        advanceUntilIdle()
        assertTrue(engine.requests.isEmpty())
        assertEquals(listOf("approved", "denied"), decisions)
    }

    @Test
    fun `cold MCP discovery requires consent without tracked history`() = runTest(dispatcher) {
        val config = dev.aiharness.agent.McpServerConfig("mcp-fixture", "Fixture", "https://mcp.example/rpc?token=private", "private-key")
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK,
            mcpServersJson = dev.aiharness.agent.McpConfigCodec.encode(listOf(config)))
        val engine = CapturingEngine()
        val decisions = mutableListOf<String>()
        val vm = vm(engine, audit = LocalContentAudit { _, _, _, decision -> decisions += decision })
        advanceUntilIdle()
        assertTrue(vm.send("plain question"))
        runCurrent()
        val prompt = assertNotNull(vm.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
        assertTrue(engine.requests.isEmpty())
        vm.approve(prompt, false)
        advanceUntilIdle()
        assertEquals(listOf("denied"), decisions)
        val request = engine.requests.single()
        assertTrue(request.tools.none { it.name.startsWith("mcp_") })
        assertTrue(request.messages.none { "private" in it.content })
    }

    @Test
    fun `direct recording send cannot reach factory summary or title before consent and denial keeps draft`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        store.renameSession("s1", "新会话")
        val engine = ScriptedEngine()
        var created = 0
        val factory = object : ChatEngineFactory {
            override fun create(provider: ProviderEntity, apiKey: String?, modelId: String?, contextLimit: Int?): dev.aiharness.core.engine.CompletionEngine {
                created++
                return engine
            }
        }
        val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), store, factory,
            FakeLocalChatModelSource(), FakeDeepSeekChatTools(), FakeToolRegistryFactory(), eventStore, dispatcher,
            localContentAudit = LocalContentAudit { _, _, _, _ -> })
        advanceUntilIdle()
        var consumed = false
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)
        assertTrue(vm.send("synthetic voice ".repeat(100_000), localSources = sources, onPersisted = { consumed = true }))
        runCurrent()
        val prompt = assertNotNull(vm.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
        assertEquals(0, created)
        vm.approve(true)
        runCurrent()
        assertNotNull(vm.state.value.approval)
        assertEquals(0, created)
        vm.approve(prompt, false)
        advanceUntilIdle()
        assertEquals(0, created)
        assertEquals(0, engine.calls)
        assertFalse(consumed)
        assertTrue(eventStore.events("s1").none { it.event is SessionEvent.UserMessage })
        assertEquals(PrivacyBlock.DECLINED.fallback, vm.state.value.errorDetail)
    }

    @Test
    fun `interpretation summary draft is not sent and a manual cloud send still requires recording consent`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        val drafts = SessionsViewModel(store, FakeLocalChatModelSource())
        var id = ""
        drafts.createSession { created ->
            id = created
            drafts.updateRecordingDraft(id, "Summarize the synthetic bilingual record.")
            drafts.onVisibleSessionChanged(id)
        }
        advanceUntilIdle()
        val snapshot = assertNotNull(drafts.state.value.draftSnapshots[id])
        assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING), snapshot.localSources)
        assertEquals(snapshot, store.sessionDraft(id))
        val engine = ScriptedEngine()
        val chat = ChatViewModel(SavedStateHandle(mapOf("sessionId" to id)), store, FakeEngineFactory(engine),
            FakeLocalChatModelSource(), FakeDeepSeekChatTools(), FakeToolRegistryFactory(), eventStore, dispatcher,
            localContentAudit = LocalContentAudit { _, _, _, _ -> })
        advanceUntilIdle()
        assertEquals(0, engine.calls)
        assertTrue(eventStore.events(id).none { it.event is SessionEvent.UserMessage })
        assertTrue(chat.send(snapshot.text, localSources = snapshot.localSources))
        runCurrent()
        val confirmation = assertNotNull(chat.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, confirmation.kind)
        assertEquals(0, engine.calls)
        chat.approve(confirmation, false)
        advanceUntilIdle()
        assertEquals(0, engine.calls)
        assertEquals(snapshot, store.sessionDraft(id))
    }

    @Test
    fun `approved direct recording retains sources through persistence projection resend and branch`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        val engine = CapturingEngine()
        val decisions = mutableListOf<String>()
        val vm = vm(engine, audit = LocalContentAudit { _, _, _, decision -> decisions += decision })
        advanceUntilIdle()
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)
        assertTrue(vm.send("synthetic voice", localSources = sources))
        runCurrent()
        vm.approve(assertNotNull(vm.state.value.approval), true)
        advanceUntilIdle()
        assertEquals(sources, eventStore.events("s1").mapNotNull { it.event as? SessionEvent.UserMessage }.single().localSources)
        assertEquals(sources, vm.state.value.messages.first { it.role == Role.USER }.localSources)
        assertEquals(sources, engine.requests.single().messages.last { it.role == Role.USER }.localSources)
        vm.regenerateLast(); runCurrent()
        vm.approve(assertNotNull(vm.state.value.approval), true)
        advanceUntilIdle()
        assertEquals(listOf("approved", "approved"), decisions)
        assertEquals(sources, engine.requests[1].messages.last { it.role == Role.USER }.localSources)
        assertEquals(sources, eventStore.events("s1").mapNotNull { it.event as? SessionEvent.UserMessage }.last().localSources)
        var branch = ""
        vm.forkAt(0) { branch = it }; advanceUntilIdle()
        assertTrue(branch.isNotEmpty())
        assertEquals(sources, dev.aiharness.core.session.MessageProjection.deriveMessages(eventStore.events(branch)).single().localSources)
    }

    @Test
    fun `recording inbox next turn requires consent and preserves draft typed after queue acceptance`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        val release = CompletableDeferred<Unit>()
        val requests = mutableListOf<dev.aiharness.core.engine.GenerateRequest>()
        val engine = object : dev.aiharness.core.engine.CompletionEngine {
            override val id = "synthetic-queue"
            override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                requests += request
                if (requests.size == 1) release.await()
                emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop() = Unit
        }
        store.sessionsFlow.value = listOf(session.copy(temporary = true))
        val vm = vm(engine, audit = LocalContentAudit { _, _, _, _ -> }); advanceUntilIdle()
        vm.send("first"); runCurrent()
        assertFalse(store.sessionsFlow.value.single().temporary)
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)
        store.sessionsFlow.value = store.sessionsFlow.value.map { it.copy(temporary = true) }
        store.setSessionDraft("s1", "new keyboard draft")
        vm.send("queued voice", localSources = sources); runCurrent()
        assertEquals(sources, vm.state.value.pendingInputs.single().localSources)
        assertEquals("new keyboard draft", store.sessionsFlow.value.single().draftText)
        assertFalse(store.sessionsFlow.value.single().temporary)
        release.complete(Unit); runCurrent()
        assertEquals(1, requests.size)
        vm.approve(assertNotNull(vm.state.value.approval), true)
        advanceUntilIdle()
        assertEquals(2, requests.size)
        assertEquals(sources, requests.last().messages.last { it.role == Role.USER }.localSources)
        assertEquals(sources, eventStore.events("s1").mapNotNull { it.event as? SessionEvent.UserMessage }.last().localSources)
    }

    @Test
    fun `claim steering recording requires new consent before next inference and denial prevents it`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        val release = CompletableDeferred<Unit>()
        val requests = mutableListOf<dev.aiharness.core.engine.GenerateRequest>()
        val engine = object : dev.aiharness.core.engine.CompletionEngine {
            override val id = "synthetic-steering"
            override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = flow {
                requests += request
                if (requests.size == 1) release.await()
                emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop() = Unit
        }
        val vm = vm(engine, audit = LocalContentAudit { _, _, _, _ -> }); advanceUntilIdle()
        vm.send("first"); runCurrent()
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)
        vm.send("voice steering", localSources = sources); runCurrent()
        vm.steerPending(vm.state.value.pendingInputs.single().id); runCurrent()
        release.complete(Unit); runCurrent()
        val prompt = assertNotNull(vm.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, prompt.kind)
        assertEquals(1, requests.size)
        assertEquals(sources, eventStore.events("s1").mapNotNull { it.event as? SessionEvent.UserMessage }.last().localSources)
        vm.approve(prompt, false); advanceUntilIdle()
        assertEquals(1, requests.size)
        assertTrue(vm.state.value.pendingInputs.isEmpty())
        assertEquals(sources, vm.state.value.messages.last { it.role == Role.USER }.localSources)
    }

    @Test
    fun `reopened queued recording keeps sources until explicitly steered and authorized`() = runTest(dispatcher) {
        store.appSettings = AppSettings(localContentPrivacy = LocalContentPrivacy.ASK)
        val sources = setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING)
        eventStore.append("s1", SessionEvent.InboxPut(dev.aiharness.core.session.PendingInput("recovered", "synthetic queued", localSources = sources)))
        val engine = CapturingEngine()
        val vm = vm(engine, audit = LocalContentAudit { _, _, _, _ -> }); advanceUntilIdle()
        assertEquals(sources, vm.state.value.pendingInputs.single().localSources)
        assertTrue(engine.requests.isEmpty())
        vm.steerPending("recovered"); runCurrent()
        assertTrue(engine.requests.isEmpty())
        vm.approve(assertNotNull(vm.state.value.approval), true); advanceUntilIdle()
        assertEquals(sources, engine.requests.single().messages.last { it.role == Role.USER }.localSources)
        assertEquals(sources, eventStore.events("s1").mapNotNull { it.event as? SessionEvent.UserMessage }.single().localSources)
    }

    @Test
    fun `archive sees accepted generation and a memory only attachment as busy`() = runTest(dispatcher) {
        val vm = vm(ScriptedEngine())
        advanceUntilIdle()
        val barrier = dev.aiharness.core.data.archive.SessionWriteBarrier
        assertTrue(vm.send("accepted synchronously"))
        kotlin.test.assertFailsWith<dev.aiharness.core.data.archive.SessionWriteBarrier.Busy> { barrier.exclusive("s1") }
        advanceUntilIdle()
        vm.setAttachment(ChatAttachment("fixture.pdf", "/local/fixture.pdf", 1024, "1 KB"))
        barrier.exclusive("s1").use {
            kotlin.test.assertFailsWith<dev.aiharness.core.data.archive.SessionWriteBarrier.Busy> { vm.beginDeletion() }
        }
        assertNotNull(vm.state.value.attachment)
    }

    @Test
    fun `reopened queue stays paused after an unrelated manual turn`() = runTest(dispatcher) {
        val input = dev.aiharness.core.session.PendingInput("restore-pending", "must not run", attachmentPaths = listOf("/fixture/doc.pdf"))
        eventStore.append("s1", SessionEvent.InboxPut(input))
        val engine = CapturingEngine()
        val vm = vm(engine)
        advanceUntilIdle()
        assertTrue(vm.state.value.queuePaused)
        assertTrue(vm.send("manual turn"))
        advanceUntilIdle()
        assertEquals(listOf(input), vm.state.value.pendingInputs)
        assertTrue(engine.requests.none { request -> request.messages.any { it.content == input.text } })
    }

    @Test
    fun `draft callback runs only after user message is persisted`() = runTest(dispatcher) {
        val vm = vm(ScriptedEngine())
        advanceUntilIdle()
        var committed = 0
        assertTrue(vm.send("keep my input", onPersisted = {
            assertEquals("keep my input", eventStore.events("s1")
                .mapNotNull { it.event as? SessionEvent.UserMessage }.single().content)
            committed++
        }))
        assertEquals(0, committed)
        advanceUntilIdle()
        assertEquals(1, committed)
    }

    @Test
    fun `engine setup failure does not consume draft`() = runTest(dispatcher) {
        val failingFactory = object : ChatEngineFactory {
            override fun create(provider: ProviderEntity, apiKey: String?, modelId: String?, contextLimit: Int?)
                : dev.aiharness.core.engine.CompletionEngine = error("setup failed")
        }
        val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), store,
            failingFactory, FakeLocalChatModelSource(), FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(), eventStore, dispatcher)
        advanceUntilIdle()
        var committed = false
        assertTrue(vm.send("unsent draft", onPersisted = { committed = true }))
        advanceUntilIdle()
        assertFalse(committed)
        assertEquals(ChatError.SEND_FAILED, vm.state.value.error)
        assertTrue(eventStore.events("s1").isEmpty())
        assertFalse(vm.state.value.running)
    }

    @Test
    fun `stop while approval pending cancels the complete turn`() = runTest(dispatcher) {
        val engine = ScriptedEngine(listOf(
            StreamChunk.BlockEnd(0, ContentBlock.ToolCall("pending", "danger", "{}")),
            StreamChunk.Finish(FinishReason.TOOL_CALLS),
        ))
        val geekStore = FakeChatStore(listOf(session), listOf(model), listOf(provider),
            AppSettings(promptMode = "geek", geekTools = "danger"))
        val vm = ChatViewModel(SavedStateHandle(mapOf("sessionId" to "s1")), geekStore,
            FakeEngineFactory(engine), FakeLocalChatModelSource(), FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(includeWriteTool = true), eventStore, dispatcher)
        advanceUntilIdle()
        vm.send("write")
        runCurrent()
        assertNotNull(vm.state.value.approval)
        vm.stop()
        advanceUntilIdle()
        assertFalse(vm.state.value.running)
        assertNull(vm.state.value.approval)
        assertNull(vm.state.value.error)
        assertEquals(1, engine.calls)
    }

    @Test
    fun `running sends persist in inbox and withdrawn input never starts a turn`()=runTest(dispatcher){
        val release=kotlinx.coroutines.CompletableDeferred<Unit>()
        val requests=mutableListOf<dev.aiharness.core.engine.GenerateRequest>()
        val engine=object:dev.aiharness.core.engine.CompletionEngine{
            override val id="inbox-test"
            override fun stream(request:dev.aiharness.core.engine.GenerateRequest)=kotlinx.coroutines.flow.flow{
                requests+=request
                if(requests.size==1)release.await()
                emit(StreamChunk.TextDelta(0,"answer"));emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop()=Unit
        }
        val vm=vm(engine);advanceUntilIdle();assertTrue(vm.send("first"));runCurrent()
        assertTrue(vm.send("second"));assertTrue(vm.send("withdrawn"));runCurrent()
        assertEquals(listOf("second","withdrawn"),vm.state.value.pendingInputs.map{it.text})
        val withdrawn=vm.state.value.pendingInputs.last().id
        vm.withdrawPending(withdrawn);runCurrent()
        assertEquals(listOf("second"),vm.state.value.pendingInputs.map{it.text})
        release.complete(Unit);advanceUntilIdle()
        assertEquals(2,requests.size)
        assertEquals("second",requests.last().messages.last{it.role==Role.USER}.content)
        assertFalse(vm.state.value.messages.any{it.content=="withdrawn"})
        assertTrue(vm.state.value.pendingInputs.isEmpty())
        assertEquals(2,eventStore.events("s1").count{it.event is SessionEvent.TurnStart})
    }

    @Test
    fun `steering is admitted at next model step and does not cancel active generation`()=runTest(dispatcher){
        val release=kotlinx.coroutines.CompletableDeferred<Unit>();var stops=0
        val requests=mutableListOf<dev.aiharness.core.engine.GenerateRequest>()
        val engine=object:dev.aiharness.core.engine.CompletionEngine{
            override val id="steer-test"
            override fun stream(request:dev.aiharness.core.engine.GenerateRequest)=kotlinx.coroutines.flow.flow{
                requests+=request
                if(requests.size==1){emit(StreamChunk.TextDelta(0,"original partial"));release.await()}
                emit(StreamChunk.TextDelta(0,"done"));emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop(){stops++}
        }
        val vm=vm(engine);advanceUntilIdle();vm.send("first");runCurrent()
        vm.send("steering");runCurrent();vm.steerPending(vm.state.value.pendingInputs.single().id);runCurrent()
        assertEquals(0,stops);assertEquals(1,requests.size)
        release.complete(Unit);advanceUntilIdle()
        assertEquals(2,requests.size)
        assertEquals("steering",requests.last().messages.last().content)
        assertEquals(1,eventStore.events("s1").count{it.event is SessionEvent.TurnStart})
        assertTrue(vm.state.value.pendingInputs.isEmpty())
        assertTrue(vm.state.value.messages.any{it.content=="original partialdone"})
    }

    @Test
    fun `stop preserves queued inputs and full streamed reasoning`()=runTest(dispatcher){
        val reasoning="思考".repeat(18000)
        val engine=object:dev.aiharness.core.engine.CompletionEngine{
            override val id="stop-inbox"
            override fun stream(request:dev.aiharness.core.engine.GenerateRequest)=kotlinx.coroutines.flow.flow{
                emit(StreamChunk.ReasoningDelta(0,reasoning));emit(StreamChunk.TextDelta(0,"partial"));kotlinx.coroutines.awaitCancellation()
            }
            override suspend fun stop()=Unit
        }
        val vm=vm(engine);advanceUntilIdle();vm.send("first");runCurrent()
        vm.send("later");runCurrent();vm.stop();advanceUntilIdle()
        assertFalse(vm.state.value.running);assertTrue(vm.state.value.queuePaused)
        assertEquals("later",vm.state.value.pendingInputs.single().text)
        assertEquals(reasoning,vm.state.value.messages.last().reasoning)
        assertEquals("partial",vm.state.value.messages.last().content)
    }

    @Test
    fun `fork during generation copies frozen visible output once and leaves source running`()=runTest(dispatcher){
        val release=kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine=object:dev.aiharness.core.engine.CompletionEngine{
            override val id="fork-test"
            override fun stream(request:dev.aiharness.core.engine.GenerateRequest)=kotlinx.coroutines.flow.flow{
                emit(StreamChunk.ReasoningDelta(0,"visible thought"));emit(StreamChunk.TextDelta(0,"visible partial"));release.await();emit(StreamChunk.TextDelta(0," later"));emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop()=Unit
        }
        val vm=vm(engine);advanceUntilIdle();vm.send("question");runCurrent()
        var branch="";vm.forkAt(null){branch=it};runCurrent()
        assertTrue(branch.isNotBlank());assertTrue(vm.state.value.running)
        release.complete(Unit);advanceUntilIdle()
        val copied=dev.aiharness.core.session.MessageProjection.deriveMessages(eventStore.events(branch))
        assertEquals(listOf("question","visible partial"),copied.map{it.content})
        assertEquals("visible thought",copied.last().reasoning)
        assertEquals("visible partial later",vm.state.value.messages.last().content)
    }

    @Test
    fun `live multi-step output keeps earlier text and tools while the next model step streams`()=runTest(dispatcher){
        val finish=kotlinx.coroutines.CompletableDeferred<Unit>();var requests=0
        val engine=object:dev.aiharness.core.engine.CompletionEngine{
            override val id="timeline-engine"
            override fun stream(request:dev.aiharness.core.engine.GenerateRequest):kotlinx.coroutines.flow.Flow<StreamChunk> = kotlinx.coroutines.flow.flow{
                requests++
                if(requests==1){
                    emit(StreamChunk.ReasoningDelta(0,"先想"));emit(StreamChunk.TextDelta(0,"先计算"))
                    emit(StreamChunk.BlockEnd(1,ContentBlock.ToolCall("timeline-c1","calculate","{}")));emit(StreamChunk.TextDelta(0,"又补一句"));emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                }else{
                    emit(StreamChunk.ReasoningDelta(0,"核对结果"));emit(StreamChunk.TextDelta(0,"中间结论"));finish.await();emit(StreamChunk.Finish(FinishReason.STOP))
                }
            }
            override suspend fun stop()=Unit
        }
        val vm=vm(engine);advanceUntilIdle();vm.send("验证时序");runCurrent()
        assertTrue(vm.state.value.running);val timeline=vm.state.value.transcript.parts
        assertEquals("先计算又补一句",timeline.filterIsInstance<TimelinePart.StageEnd>().single().text)
        val parts=timeline.filterNot{it is TimelinePart.StageEnd}
        assertEquals(6,parts.size);assertEquals("先计算",(parts[1] as TimelinePart.Text).text)
        assertEquals("4",(parts[2] as TimelinePart.Tools).cards.single().result);assertEquals("又补一句",(parts[3] as TimelinePart.Text).text);assertEquals("中间结论",(parts[5] as TimelinePart.Text).text)
        finish.complete(Unit);advanceUntilIdle()
        assertFalse(vm.state.value.running);assertTrue(vm.state.value.transcript.parts.isEmpty())
        val rows=historyTimeline(vm.state.value.messages);assertEquals(1,rows.filterIsInstance<HistoryTimelineRow.Tools>().size)
        assertEquals(listOf("验证时序","先计算","又补一句","中间结论"),rows.filterIsInstance<HistoryTimelineRow.Message>().map{it.message.content}.filter{it.isNotBlank()})
    }

}
