package dev.aiharness.feature.chat

import androidx.lifecycle.SavedStateHandle
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.LocalContentPrivacy
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.Role
import dev.aiharness.core.session.EventStore
import dev.aiharness.core.session.InMemoryEventStore
import dev.aiharness.core.session.PendingInput
import dev.aiharness.core.session.SessionDraft
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.ui.effects.GlowEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatModelAndFirstSendTest {
    private val dispatcher = StandardTestDispatcher()
    private val vmInstances = mutableListOf<ChatViewModel>()
    private val online = ProviderEntity("cloud", "Cloud fixture", "openai", "https://fixture.invalid", null, createdAt = 0)
    private val model = ModelEntity("online", online.id, "online-api-id", "Online model", addedAt = 0)
    private val localId = "local:ready.gguf"
    private val retiredFileName = "Qwen3.5-35B-A3B-UD-IQ4_NL.gguf"
    private val retiredId = "local:$retiredFileName"
    private val retiredReason = "原模型已退役，请选择其他模型。"
    private val retiredSource = object : LocalChatModelSource by FakeLocalChatModelSource(
        listOf(LocalChatModel("ready.gguf", "Ready")),
    ) {
        override fun unavailableSelection(fileName: String) = retiredReason.takeIf { fileName == retiredFileName }
    }
    private val draft = SessionDraft("Original draft", revision = "initial-revision")
    private val document = ChatAttachment("fixture.pdf", "/app/cache/file.pdf", 8, "8 B", "application/pdf")
    private val eventLog = InMemoryEventStore()
    private val acceptedInputs = mutableListOf<SessionEvent>()
    private var failNewInput = false
    private val events = object : EventStore by eventLog {
        override fun appendUserInput(sessionId: String, event: SessionEvent): dev.aiharness.core.session.LoggedEvent {
            check(!failNewInput) { "synthetic input persistence failure" }
            return eventLog.appendUserInput(sessionId, event).also { acceptedInputs += event }
        }
    }
    private val audit = mutableListOf<Triple<String, Set<LocalContentSource>, String>>()
    private val store = FakeChatStore(listOf(session("target"), session("other")), listOf(model), listOf(online),
        AppSettings(localContentPrivacy = LocalContentPrivacy.ASK, localContextLimit = 16384))

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() {
        vmInstances.forEach(ChatViewModel::disposeRuntime)
        Dispatchers.resetMain()
    }

    @Test fun `existing chat offers ready local model and reopens on the persisted route then switches back online`() = runTest(dispatcher) {
        val routed = mutableListOf<Pair<String, Int>>()
        val localEngine = TextOnlyCapturingEngine()
        val source = object : LocalChatModelSource {
            override fun observeModels() = kotlinx.coroutines.flow.flowOf(listOf(LocalChatModel("ready.gguf", "Ready")))
            override fun createEngine(fileName: String, contextLimit: Int): CompletionEngine {
                routed += fileName to contextLimit
                return localEngine
            }
        }
        val localFactory = CloudChatEngineFactory(source)
        val onlineEngine = CapturingEngine()
        val factory = object : ChatEngineFactory {
            override fun create(provider: ProviderEntity, apiKey: String?, modelId: String?, contextLimit: Int?): CompletionEngine =
                if (provider.id == online.id) onlineEngine else localFactory.create(provider, apiKey, modelId, contextLimit)
        }
        val first = runtime(factory, source = source)
        store.saveSessionDraft("target", draft)
        events.append("target", SessionEvent.UserMessage("Existing history"))
        advanceUntilIdle()
        assertEquals(model.id, first.state.value.selectedModelEntityId)
        assertEquals(listOf(model.id, localId), first.state.value.models.map { it.modelEntityId })
        first.setModel("local:not-installed.gguf")
        assertEquals(model.id, first.state.value.selectedModelEntityId)
        first.setModel(localId)
        runCurrent()
        assertEquals(localId, store.sessionsFlow.value.first().modelRef)
        first.disposeRuntime()

        val reopened = runtime(factory, source = source)
        advanceUntilIdle()
        assertEquals(localId, reopened.state.value.selectedModelEntityId)
        assertEquals("Existing history", reopened.state.value.messages.single().content)
        assertEquals(draft, store.sessionDraft("target"))
        assertTrue(reopened.send("Run locally"))
        assertEquals(GlowEngine.LOCAL, reopened.state.value.glowEngine)
        reopened.setModel(model.id)
        assertEquals(localId, reopened.state.value.selectedModelEntityId) // Cannot change a running turn.
        advanceUntilIdle()
        assertEquals(listOf("ready.gguf" to 16384), routed)
        assertEquals("ready.gguf", localEngine.requests.single().model)
        assertTrue(onlineEngine.requests.isEmpty())
        reopened.setModel(model.id)
        assertTrue(reopened.send("Run online"))
        assertEquals(GlowEngine.CLOUD, reopened.state.value.glowEngine)
        advanceUntilIdle()
        assertEquals(model.modelId, onlineEngine.requests.single().model)
        val backOnline = runtime(factory, source = source)
        advanceUntilIdle()
        assertEquals(model.id, backOnline.state.value.selectedModelEntityId)
        assertEquals(draft, store.sessionDraft("target"))
    }

    @Test fun `retired binding preserves history and queued input until manual model selection`() = runTest(dispatcher) {
        store.setSessionModel("target", retiredId)
        events.append("target", SessionEvent.UserMessage("Historical question"))
        events.append("target", SessionEvent.AssistantStep("Historical answer"))
        val pending = PendingInput("queued", "Queued question")
        events.append("target", SessionEvent.InboxPut(pending))
        val originalEvents = events.events("target")
        val createdModels = mutableListOf<String?>()
        val engine = CapturingEngine()
        val factory = object : ChatEngineFactory {
            override fun create(provider: ProviderEntity, apiKey: String?, modelId: String?, contextLimit: Int?): CompletionEngine {
                createdModels += modelId
                return engine
            }
        }
        val target = runtime(factory, source = retiredSource)
        advanceUntilIdle()

        val initial = target.state.value
        assertTrue(initial.historyLoaded)
        assertEquals(listOf("Historical question", "Historical answer"), initial.messages.map { it.content })
        assertEquals(setOf(0), initial.editableMessageIndices)
        assertEquals(retiredId, initial.selectedModelEntityId)
        assertEquals(retiredReason, initial.unavailableModelReason)
        assertEquals(listOf(model.id, localId), initial.models.map { it.modelEntityId })
        assertFalse(target.send("New question") { error("retired binding accepted composer input") })
        target.editMessage(0, "Edited question")
        runCurrent()
        target.regenerateLast()
        runCurrent()
        target.steerPending(pending.id)
        advanceUntilIdle()
        target.dismissError()

        assertEquals(retiredReason, target.state.value.unavailableModelReason)
        assertEquals(retiredId, target.state.value.selectedModelEntityId)
        assertEquals(retiredId, store.sessionsFlow.value.first().modelRef)
        assertEquals(initial.messages, target.state.value.messages)
        assertEquals(listOf(pending), target.state.value.pendingInputs)
        assertEquals(originalEvents, events.events("target"))
        assertTrue(createdModels.isEmpty())

        target.setModel(model.id)
        assertNull(target.state.value.unavailableModelReason)
        target.steerPending(pending.id)
        advanceUntilIdle()
        assertEquals(model.id, store.sessionsFlow.value.first().modelRef)
        assertEquals(model.modelId, createdModels.single())
        assertEquals(pending.text, engine.requests.single().messages.last().content)
        assertTrue(target.state.value.pendingInputs.isEmpty())
        assertEquals(initial.messages, target.state.value.messages.take(initial.messages.size))
    }

    @Test fun `initial prompt cannot overwrite a retired model binding or consume its draft`() = runTest(dispatcher) {
        store.setSessionModel("target", retiredId)
        val saved = store.saveSessionDraft("target", draft)
        val factory = object : ChatEngineFactory {
            override fun create(provider: ProviderEntity, apiKey: String?, modelId: String?, contextLimit: Int?): CompletionEngine =
                error("retired binding constructed an engine")
        }
        val target = runtime(factory, source = retiredSource)
        advanceUntilIdle()

        assertFalse(target.sendInitialPrompt(PendingChatPrompt("target", saved, document)) {
            error("retired binding accepted automatic input")
        })
        advanceUntilIdle()
        assertEquals(retiredId, store.sessionsFlow.value.first().modelRef)
        assertEquals(saved, store.sessionDraft("target"))
        assertEquals(retiredReason, target.state.value.unavailableModelReason)
        assertNull(target.state.value.approval)
        assertTrue(events.events("target").isEmpty())
    }

    @Test fun `a saved Qwen4 selection becomes sendable when local options arrive`() = runTest(dispatcher) {
        val fileName = "Qwen4-35B-A3B-UD-IQ2_M-00001-of-00002.gguf"
        val modelRef = "local:$fileName"
        val importHint = "Import both shards."
        val available = MutableSharedFlow<List<LocalChatModel>>(replay = 1)
        val engine = TextOnlyCapturingEngine()
        val source = object : LocalChatModelSource {
            override fun observeModels() = available
            override fun unavailableSelection(fileName: String) = importHint.takeIf { "local:$fileName" == modelRef }
            override fun createEngine(fileName: String, contextLimit: Int): CompletionEngine = engine
        }
        store.setSessionModel("target", modelRef)
        val target = runtime(CloudChatEngineFactory(source), source = source)
        advanceUntilIdle()
        assertEquals(modelRef, target.state.value.selectedModelEntityId)
        assertNull(target.state.value.unavailableModelReason)

        available.emit(emptyList())
        advanceUntilIdle()
        assertEquals(modelRef, target.state.value.selectedModelEntityId)
        assertEquals(importHint, target.state.value.unavailableModelReason)

        available.emit(listOf(LocalChatModel(fileName, "Qwen4 fixture")))
        advanceUntilIdle()
        assertEquals(modelRef, target.state.value.selectedModelEntityId)
        assertNull(target.state.value.unavailableModelReason)
        assertTrue(target.send("Run locally"))
        advanceUntilIdle()
        assertEquals(fileName, engine.requests.single().model)
        assertEquals(modelRef, store.sessionsFlow.value.first().modelRef)
    }

    @Test fun `new chat handoff supports attachment only and keeps the exact draft snapshot`() {
        val empty = SessionDraft("  ", revision = "empty")
        val video = ChatAttachment("fixture.mp4", "/app/files/video.mp4", 8, "8 B", "video/mp4")
        assertNull(PendingChatPrompt.forNewChat("target", empty, null, autoSend = true))
        val documentOnly = assertNotNull(PendingChatPrompt.forNewChat("target", empty, document, autoSend = true))
        assertTrue(documentOnly.autoSend)
        assertEquals(empty, documentOnly.draft)
        assertEquals(document, documentOnly.attachment)
        assertTrue(assertNotNull(PendingChatPrompt.forNewChat("target", empty, video, autoSend = true)).autoSend)
        val exact = assertNotNull(PendingChatPrompt.forNewChat("target", draft, document, autoSend = true))
        assertEquals("target", exact.sessionId)
        assertEquals(draft, exact.draft)
        assertEquals(document, exact.attachment)
        assertTrue(assertNotNull(PendingChatPrompt.forNewChat("target", draft, null, autoSend = true)).autoSend)
        assertNull(PendingChatPrompt.forNewChat("target", draft, null, autoSend = false))
        val lateDocument = assertNotNull(PendingChatPrompt.forNewChat("target", empty, document, autoSend = false))
        assertFalse(lateDocument.autoSend)
        assertEquals(document, lateDocument.attachment)
        assertEquals(empty, lateDocument.draft)
    }

    @Test fun `late media handoff cannot start a turn or consume its stored draft`() = runTest(dispatcher) {
        val engine = CapturingEngine()
        val target = runtime(FakeEngineFactory(engine))
        val video = ChatAttachment("fixture.mp4", "/app/files/video.mp4", 8, "8 B", "video/mp4")
        val saved = store.saveSessionDraft("target", draft)
        val late = assertNotNull(PendingChatPrompt.forNewChat("target", saved, video, autoSend = false))
        advanceUntilIdle()
        assertFalse(target.sendInitialPrompt(late) { error("must not consume draft") })
        advanceUntilIdle()
        assertEquals(saved, store.sessionDraft("target"))
        assertNull(target.state.value.approval)
        assertTrue(acceptedInputs.isEmpty())
        assertTrue(engine.requests.isEmpty())
    }

    @Test fun `session bound document sends exactly once after approval and is never inserted in normal user text`() = runTest(dispatcher) {
        val engine = CapturingEngine()
        val target = runtime(FakeEngineFactory(engine))
        val other = runtime(FakeEngineFactory(engine), id = "other")
        val initial = PendingChatPrompt("target", draft, document)
        var persisted = 0
        advanceUntilIdle()
        assertFalse(other.sendInitialPrompt(initial))
        assertTrue(target.sendInitialPrompt(initial) { persisted++ })
        assertFalse(target.sendInitialPrompt(initial))
        runCurrent()
        assertTrue(engine.requests.isEmpty())
        assertEquals(0, persisted)
        val approval = assertNotNull(target.state.value.approval)
        assertEquals(ApprovalKind.LOCAL_CONTENT, approval.kind)
        assertFalse(approval.argumentsJson.contains(document.path))
        target.approve(approval, true)
        advanceUntilIdle()
        assertEquals(1, persisted)
        assertEquals(listOf(Triple("target", setOf(LocalContentSource.DOCUMENT), "approved")), audit)
        assertFalse(target.sendInitialPrompt(initial))
        assertTrue(events.events("other").isEmpty())
        val request = engine.requests.single()
        assertEquals("target", request.sessionId)
        val user = request.messages.single { it.role == Role.USER }
        assertEquals(draft.text, user.content)
        assertEquals(setOf(LocalContentSource.DOCUMENT), user.localSources)
        assertEquals(1, events.events("target").count { it.event is SessionEvent.UserMessage })
        assertEquals(draft.text, (acceptedInputs.single() as SessionEvent.UserMessage).content)
        assertNull(target.state.value.attachment)
    }

    @Test fun `denied first attachment leaves draft intact and does not call any model or persist the message`() = runTest(dispatcher) {
        val engine = CapturingEngine()
        val target = runtime(FakeEngineFactory(engine))
        store.saveSessionDraft("target", draft)
        advanceUntilIdle()
        assertTrue(target.sendInitialPrompt(PendingChatPrompt("target", draft, document)) { error("must not consume draft") })
        runCurrent()
        target.approve(assertNotNull(target.state.value.approval), false)
        advanceUntilIdle()
        assertEquals(LOCAL_CONTENT_BLOCKED, target.state.value.errorDetail)
        assertEquals(listOf(Triple("target", setOf(LocalContentSource.DOCUMENT), "denied")), audit)
        assertEquals(document, target.state.value.attachment)
        assertEquals(draft, store.sessionDraft("target"))
        assertTrue(engine.requests.isEmpty())
        assertTrue(events.events("target").none { it.event is SessionEvent.UserMessage })
        assertTrue(acceptedInputs.isEmpty())
    }

    @Test fun `queue logs usage on acceptance not on replay and skips failed writes`() = runTest(dispatcher) {
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = object : CompletionEngine {
            override val id = "recency-fixture"
            override fun stream(request: dev.aiharness.core.engine.GenerateRequest) = kotlinx.coroutines.flow.flow {
                release.await()
                emit(dev.aiharness.core.engine.StreamChunk.Finish(dev.aiharness.core.engine.FinishReason.STOP))
            }
            override suspend fun stop() = Unit
        }
        val target = runtime(FakeEngineFactory(engine))
        advanceUntilIdle()
        assertTrue(target.send("first"))
        runCurrent()
        assertEquals("first", (acceptedInputs.single() as SessionEvent.UserMessage).content)
        failNewInput = true
        assertTrue(target.send("not saved") { error("failed queue must not consume draft") })
        runCurrent()
        assertEquals(1, acceptedInputs.size)
        assertTrue(target.state.value.pendingInputs.isEmpty())
        failNewInput = false
        target.dismissError()
        assertTrue(target.send("queued"))
        runCurrent()
        assertEquals("queued", (acceptedInputs.last() as SessionEvent.InboxPut).input.text)
        assertEquals(2, acceptedInputs.size)
        release.complete(Unit)
        advanceUntilIdle()
        assertTrue(target.state.value.pendingInputs.isEmpty())
        assertEquals(2, events.events("target").count { it.event is SessionEvent.UserMessage })
        target.regenerateLast()
        advanceUntilIdle()
        assertEquals(3, events.events("target").count { it.event is SessionEvent.UserMessage })
        assertEquals(2, acceptedInputs.size)
    }

    @Test fun `media only first prompt keeps its video MIME type and provenance`() = runTest(dispatcher) {
        val engine = CapturingEngine()
        val target = runtime(FakeEngineFactory(engine))
        val video = ChatAttachment("fixture.mp4", "/app/files/video.mp4", 8, "8 B", "video/mp4")
        advanceUntilIdle()
        assertTrue(target.sendInitialPrompt(PendingChatPrompt("target", SessionDraft(revision = "media-only"), video)))
        runCurrent()
        assertTrue(engine.requests.isEmpty())
        target.approve(assertNotNull(target.state.value.approval), true)
        runCurrent()
        // The normal media turn adds FILE_PATH to its system context. B1 must separately
        // approve this expanded set before the first model request.
        assertTrue(engine.requests.isEmpty())
        target.approve(assertNotNull(target.state.value.approval), true)
        advanceUntilIdle()
        assertEquals(listOf(
            Triple("target", setOf(LocalContentSource.MEDIA), "approved"),
            Triple("target", setOf(LocalContentSource.MEDIA, LocalContentSource.FILE_PATH), "approved"),
        ), audit)
        val user = engine.requests.single().messages.single { it.role == Role.USER }
        assertEquals(listOf(video.media), user.media)
        assertEquals(LocalContentSource.attachments(emptyList(), user.media), user.localSources)
        assertTrue(user.localSources.isNotEmpty())
    }

    private fun session(id: String) = SessionEntity(id, null, "Already named", model.id, createdAt = 0, updatedAt = 0)

    private fun runtime(factory: ChatEngineFactory, id: String = "target", source: LocalChatModelSource = FakeLocalChatModelSource()): ChatViewModel =
        ChatViewModel(SavedStateHandle(mapOf("sessionId" to id)), store, factory, source, FakeDeepSeekChatTools(),
            FakeToolRegistryFactory(), events, dispatcher, localContentAudit = LocalContentAudit { sessionId, _, sources, decision ->
                audit += Triple(sessionId, sources, decision)
            }).also(vmInstances::add)
}
